package dev.navigation.server;

import dev.navigation.common.NavigationData;
import dev.navigation.common.NavigationData.Destination;
import dev.navigation.common.NavigationData.Snapshot;
import dev.navigation.common.Wire;
import dev.navigation.common.Wire.AssetRequest;
import dev.navigation.common.Wire.Commit;
import dev.navigation.common.Wire.Reply;
import dev.navigation.common.Wire.State;
import dev.navigation.common.Wire.TerrainCell;
import dev.navigation.common.Wire.WorldDenied;
import dev.navigation.common.Wire.WorldQuery;
import dev.navigation.common.Wire.WorldSection;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One service per running server. Call it on the server thread.
 */
public final class NavigationServer<P> implements AutoCloseable {
    private static final int MAX_INPUTS_PER_PLAYER_TICK = 16;
    private static final int MAX_INPUTS_PER_TICK = 192;
    private static final int MAX_TRANSFERS_PER_SESSION = 32;
    private static final int MAX_ASSET_PARTS_PER_TICK = 12;
    private static final int MAX_WORLD_REQUESTS = 16;
    private static final int WORLD_REQUEST_INTERVAL_TICKS = 1;
    private static final int COMMIT_INTERVAL_TICKS = 10;

    public interface Platform<P> {
        P player(UUID id);
        UUID id(P player);
        boolean canSend(P player);
        boolean canEdit(P player);
        Position position(P player);
        boolean valid(Destination destination);
        List<TerrainCell> loadedSection(P player, WorldQuery query);
        void send(P player, byte[] frame);
    }

    public record Position(String dimension, int x, int y, int z) {}

    private static final class Session {
        long inputTick = -1;
        int inputs;
        long lastHello = -20;
        long lastCommit = -COMMIT_INTERVAL_TICKS;
        long lastWorld = -WORLD_REQUEST_INTERVAL_TICKS;
        State state;
        String dimension;
        final LinkedHashMap<String, Transfer> transfers = new LinkedHashMap<>();
    }

    private static final class Transfer {
        final Backgrounds.Image image;
        int index;

        Transfer(Backgrounds.Image image) {
            this.image = image;
        }
    }

    private record PendingSave(UUID playerId, long requestId, Snapshot snapshot, Future<Void> result) {}
    private record PendingReload(Consumer<String> feedback, Future<NavigationFiles.Loaded> result) {}

    private final Platform<P> platform;
    private final Consumer<String> warnings;
    private final NavigationFiles files;
    private final ExecutorService disk = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "Navigation storage");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final ArrayDeque<UUID> assetSenders = new ArrayDeque<>();
    private final LinkedHashMap<UUID, WorldQuery> worldRequests = new LinkedHashMap<>();
    private Snapshot snapshot = NavigationData.empty();
    private RemotePolicy remote = RemotePolicy.defaults();
    private Backgrounds backgrounds = Backgrounds.empty();
    private PendingSave pendingSave;
    private PendingReload pendingReload;
    private boolean ready;
    private long tick;
    private int inputs;

    public NavigationServer(Path directory, Platform<P> platform, Consumer<String> warnings) {
        this.files = new NavigationFiles(directory, warnings);
        this.platform = platform;
        this.warnings = warnings;
        try {
            var initial = files.load();
            preflight(initial.snapshot(), initial.backgrounds());
            acceptLoad(initial);
        } catch (IOException | RuntimeException error) {
            warn("길안내 데이터를 열 수 없습니다. 파일을 확인한 뒤 /nav reload를 실행하세요.", error);
        }
    }

    public void receive(P player, byte[] bytes) {
        if (bytes.length == 0 || bytes.length > Wire.MAX_FRAME || !platform.canSend(player)
                || inputs >= MAX_INPUTS_PER_TICK) {
            return;
        }
        UUID id = platform.id(player);
        var session = sessions.computeIfAbsent(id, ignored -> new Session());
        if (session.inputTick != tick) {
            session.inputTick = tick;
            session.inputs = 0;
        }
        if (session.inputs >= MAX_INPUTS_PER_PLAYER_TICK) {
            return;
        }
        session.inputs++;
        inputs++;
        try {
            var message = Wire.decode(bytes);
            if ("HELLO".equals(message.type())) {
                if (tick - session.lastHello >= 20) {
                    session.lastHello = tick;
                    sendState(id, player, session);
                }
                return;
            }
            if (session.state == null) {
                return;
            }
            switch (message.type()) {
                case "COMMIT" -> {
                    NavigationFiles.requireNumber(message.body(), "requestId");
                    message.body().get("requestId").getAsBigDecimal().longValueExact();
                    NavigationFiles.requireNumber(message.body(), "revision");
                    message.body().get("revision").getAsBigDecimal().longValueExact();
                    var proposed = message.body().getAsJsonObject("snapshot");
                    NavigationFiles.requireNumber(proposed, "revision");
                    proposed.get("revision").getAsBigDecimal().longValueExact();
                    commit(id, player, session, Wire.read(message, Commit.class));
                }
                case "ASSET_REQUEST" -> requestAsset(id, player, session, Wire.read(message, AssetRequest.class));
                case "WORLD_QUERY" -> {
                    for (String field : new String[]{"requestId", "chunkX", "sectionY", "chunkZ"}) {
                        RemotePolicy.integer(message.body(), field);
                    }
                    requestWorld(id, player, session, Wire.read(message, WorldQuery.class));
                }
                default -> { }
            }
        } catch (RuntimeException error) {
            // Ignore malformed or unsupported messages. A failed operation returns its result separately.
        }
    }

    public boolean reload(Consumer<String> feedback) {
        if (busy()) {
            feedback.accept("길안내 데이터 작업이 진행 중입니다. 잠시 후 다시 시도하세요.");
            return false;
        }
        pendingReload = new PendingReload(feedback, disk.submit(files::load));
        return true;
    }

    public void disconnect(UUID playerId) {
        sessions.remove(playerId);
        worldRequests.remove(playerId);
        assetSenders.remove(playerId);
    }

    public void tick() {
        tick++;
        inputs = 0;
        finishCommit();
        finishReload();
        if (tick % 20 == 0) {
            for (var entry : sessions.entrySet()) {
                var id = entry.getKey();
                var session = entry.getValue();
                var player = platform.player(id);
                if (session.state != null && player != null && platform.canSend(player)
                        && (session.state.editing() != canEdit(player)
                        || !session.dimension.equals(platform.position(player).dimension()))) {
                    sendState(id, player, session);
                }
            }
        }
        sendAssetParts();
        sendWorldSection();
    }

    private void commit(UUID id, P player, Session session, Commit commit) {
        long requestId = commit == null ? 0 : commit.requestId();
        if (requestId <= 0) return;
        if (tick - session.lastCommit < COMMIT_INTERVAL_TICKS) {
            reply(player, requestId, false, "저장 요청이 너무 잦습니다. 잠시 후 다시 시도하세요.", state(player));
            return;
        }
        session.lastCommit = tick;
        if (!canEdit(player)) {
            reply(player, requestId, false, "길안내 데이터를 편집할 권한이 없습니다.", state(player));
            return;
        }
        if (commit == null || commit.snapshot() == null) {
            reply(player, requestId, false, "저장할 목적지 데이터가 없습니다.", state(player));
            return;
        }
        if (commit.revision() != snapshot.revision() || commit.snapshot().revision() != snapshot.revision()) {
            reply(player, requestId, false, "다른 편집자가 데이터를 변경했습니다. 최신 데이터를 확인하세요.", state(player));
            return;
        }
        if (busy()) {
            reply(player, requestId, false, "길안내 데이터 작업이 진행 중입니다. 잠시 후 다시 시도하세요.", state(player));
            return;
        }
        var proposed = commit.snapshot();
        var next = new Snapshot(snapshot.revision() + 1, proposed.pages(), proposed.destinations());
        try {
            preflight(next, backgrounds);
        } catch (IllegalArgumentException error) {
            reply(player, requestId, false, error.getMessage(), state(player));
            return;
        }
        pendingSave = new PendingSave(id, requestId, next, disk.submit(() -> {
            files.save(next);
            return null;
        }));
    }

    private boolean busy() {
        return pendingSave != null || pendingReload != null;
    }

    private void finishCommit() {
        if (pendingSave == null || !pendingSave.result().isDone()) {
            return;
        }
        var save = pendingSave;
        pendingSave = null;
        var player = platform.player(save.playerId());
        try {
            save.result().get();
            snapshot = save.snapshot();
        } catch (InterruptedException | ExecutionException error) {
            warn("길안내 데이터 저장에 실패했습니다.", error);
            if (player != null && platform.canSend(player)) {
                reply(player, save.requestId(), false, "길안내 데이터 저장에 실패했습니다.", state(player));
            }
            return;
        }
        for (var entry : sessions.entrySet()) {
            UUID id = entry.getKey();
            var current = platform.player(id);
            var session = entry.getValue();
            if (session.state == null || current == null || !platform.canSend(current)) {
                continue;
            }
            if (id.equals(save.playerId())) {
                updateSession(id, current, session);
                reply(current, save.requestId(), true, "저장했습니다.", session.state);
            } else {
                sendState(id, current, session);
            }
        }
    }

    private void finishReload() {
        if (pendingReload == null || !pendingReload.result().isDone()) {
            return;
        }
        var reload = pendingReload;
        pendingReload = null;
        try {
            var loaded = reload.result().get();
            var data = loaded.snapshot();
            long revision = Math.max(snapshot.revision(), data.revision()) + 1;
            var next = new Snapshot(revision, data.pages(), data.destinations());
            preflight(next, loaded.backgrounds());
            files.save(next);
            acceptLoad(new NavigationFiles.Loaded(next, loaded.remote(), loaded.backgrounds()));
        } catch (InterruptedException | ExecutionException | IOException | IllegalArgumentException error) {
            warn("길안내 데이터 다시 불러오기에 실패했습니다.", error);
            reload.feedback().accept("길안내 데이터를 다시 불러오지 못했습니다. 서버 로그를 확인하세요.");
            return;
        }
        for (var entry : sessions.entrySet()) {
            var player = platform.player(entry.getKey());
            if (entry.getValue().state != null && player != null && platform.canSend(player)) {
                sendState(entry.getKey(), player, entry.getValue());
            }
        }
        reload.feedback().accept("길안내 데이터를 다시 불러왔습니다.");
    }

    private void acceptLoad(NavigationFiles.Loaded loaded) {
        snapshot = loaded.snapshot();
        remote = loaded.remote();
        backgrounds = loaded.backgrounds();
        ready = true;
    }

    private void preflight(Snapshot data, Backgrounds images) {
        NavigationData.validate(data);
        for (var destination : data.destinations()) {
            if (!platform.valid(destination)) {
                throw new IllegalArgumentException("목적지 " + destination.id() + "의 차원 또는 좌표를 확인하세요.");
            }
        }
        var largest = new State(data, false, images.names(), false);
        Wire.encode("STATE", largest);
        Wire.encode("REPLY", new Reply(Long.MAX_VALUE, false, "가".repeat(100), largest));
    }

    private State state(P player) {
        boolean editing = canEdit(player);
        var names = editing ? backgrounds.names() : snapshot.pages().stream()
                .map(NavigationData.Page::background)
                .filter(backgrounds.images()::containsKey).distinct().sorted().toList();
        return new State(snapshot, editing, names, remote.available(platform.position(player).dimension()));
    }

    private boolean canEdit(P player) {
        return ready && platform.canEdit(player);
    }

    private void updateSession(UUID id, P player, Session session) {
        var previous = session.state;
        var next = state(player);
        String dimension = platform.position(player).dimension();
        if (previous == null || previous.snapshot().revision() != next.snapshot().revision()
                || !previous.backgrounds().equals(next.backgrounds())) {
            session.transfers.clear();
            assetSenders.remove(id);
        }
        if (previous == null || previous.snapshot().revision() != next.snapshot().revision()
                || !dimension.equals(session.dimension)) {
            worldRequests.remove(id);
        }
        session.state = next;
        session.dimension = dimension;
    }

    private void sendState(UUID id, P player, Session session) {
        updateSession(id, player, session);
        send(player, "STATE", session.state);
    }

    private void reply(P player, long requestId, boolean success, String message, State state) {
        send(player, "REPLY", new Reply(requestId, success, message, state));
    }

    private void requestAsset(UUID id, P player, Session session, AssetRequest request) {
        if (request == null || !NavigationData.validBackground(request.name())
                || session.transfers.size() >= MAX_TRANSFERS_PER_SESSION
                || !assetAllowed(player, request.name())) {
            return;
        }
        var image = backgrounds.images().get(request.name());
        if (image != null) {
            if (session.transfers.isEmpty()) {
                assetSenders.addLast(id);
            }
            session.transfers.putIfAbsent(image.name(), new Transfer(image));
        }
    }

    private boolean assetAllowed(P player, String name) {
        return canEdit(player) || snapshot.pages().stream().anyMatch(page -> name.equals(page.background()));
    }

    private void sendAssetParts() {
        int attempts = Math.min(assetSenders.size(), MAX_ASSET_PARTS_PER_TICK);
        for (int i = 0; i < attempts; i++) {
            UUID id = assetSenders.removeFirst();
            var session = sessions.get(id);
            var player = platform.player(id);
            if (session == null || player == null || !platform.canSend(player) || session.transfers.isEmpty()) {
                if (session != null) {
                    session.transfers.clear();
                }
                continue;
            }
            var entry = session.transfers.entrySet().iterator().next();
            var transfer = entry.getValue();
            if (assetAllowed(player, entry.getKey())) {
                send(player, "ASSET_PART", transfer.image.part(transfer.index));
                transfer.index++;
            } else {
                transfer.index = transfer.image.parts();
            }
            if (transfer.index >= transfer.image.parts()) {
                session.transfers.remove(entry.getKey());
            }
            if (!session.transfers.isEmpty()) {
                assetSenders.addLast(id);
            }
        }
    }

    private void requestWorld(UUID id, P player, Session session, WorldQuery query) {
        if (query == null || tick - session.lastWorld < WORLD_REQUEST_INTERVAL_TICKS) {
            return;
        }
        session.lastWorld = tick;
        if (worldRequests.size() >= MAX_WORLD_REQUESTS || worldRequests.containsKey(id) || !worldAllowed(player, session, query)) {
            denyWorld(player, query);
            return;
        }
        worldRequests.put(id, query);
    }

    private boolean worldAllowed(P player, Session session, WorldQuery query) {
        var position = platform.position(player);
        return session.state.remote() && session.state.snapshot().revision() == snapshot.revision()
                && position.dimension().equals(session.dimension)
                && remote.permits(position.dimension(), position.x(), position.y(), position.z(), query)
                && snapshot.destinations().stream().anyMatch(destination -> destination.id().equals(query.destinationId())
                && position.dimension().equals(destination.dimension()));
    }

    private void sendWorldSection() {
        var requests = worldRequests.entrySet().iterator();
        if (!requests.hasNext()) {
            return;
        }
        var entry = requests.next();
        UUID id = entry.getKey();
        var query = entry.getValue();
        requests.remove();
        var player = platform.player(id);
        var session = sessions.get(id);
        if (session == null || player == null || !platform.canSend(player)) {
            return;
        }
        if (worldAllowed(player, session, query)) {
            try {
                var cells = platform.loadedSection(player, query);
                if (cells != null) {
                    var reply = new WorldSection(query.requestId(), query.dimension(), query.chunkX(),
                            query.sectionY(), query.chunkZ(), Wire.packSection(cells));
                    send(player, "WORLD_SECTION", reply);
                    return;
                }
            } catch (RuntimeException error) {
                // A section with unsupported shapes or excess compressed bytes is unavailable for routing.
            }
        }
        denyWorld(player, query);
    }

    private void denyWorld(P player, WorldQuery query) {
        send(player, "WORLD_DENIED", new WorldDenied(query.requestId()));
    }

    private void send(P player, String type, Object body) {
        platform.send(player, Wire.encode(type, body));
    }

    private void warn(String message, Exception error) {
        var cause = error instanceof ExecutionException && error.getCause() != null ? error.getCause() : error;
        warnings.accept(message + " " + cause.getMessage());
        if (error instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        sessions.clear();
        assetSenders.clear();
        worldRequests.clear();
        disk.shutdown();
        try {
            if (!disk.awaitTermination(5, TimeUnit.SECONDS)) {
                disk.shutdownNow();
            }
        } catch (InterruptedException error) {
            disk.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
