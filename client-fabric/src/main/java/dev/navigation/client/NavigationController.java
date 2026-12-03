package dev.navigation.client;

import dev.navigation.common.NavigationData.Destination;
import dev.navigation.common.Wire;
import dev.navigation.path.FlightPathfinder;
import dev.navigation.path.Pathfinder;
import dev.navigation.path.Pathfinder.Action;
import dev.navigation.path.Pathfinder.ActionType;
import dev.navigation.path.Pathfinder.Actions;
import dev.navigation.path.Pathfinder.Cell;
import dev.navigation.path.Pathfinder.Goal;
import dev.navigation.path.Pathfinder.Result;
import dev.navigation.path.Pathfinder.Status;
import dev.navigation.path.Pathfinder.Vec;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.ScreenRect;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Items;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.GameMode;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.rule.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class NavigationController {
    private static final Logger LOGGER = LoggerFactory.getLogger(NavigationController.class);
    private static final int SEARCH_NODES = 200_000;
    private static final int ROUTE_LOOKAHEAD = 20;
    private static final double ARRIVAL_RADIUS = 1.5;
    private static final double OFF_ROUTE_RADIUS = 2.25;
    private static final double FLIGHT_OFF_ROUTE_RADIUS = 1.25;
    private static final double FLIGHT_REJOIN_DISTANCE = 64;
    private static final int FLIGHT_REJOIN_CANDIDATES = 8;
    private static final double FLIGHT_REJOIN_HEIGHT_MARGIN = .25;
    private static final double FALL_DISTANCE_MARGIN = 2e-6;
    private static final int MAX_NO_PATH_RETRIES = 5;
    private static final int CONTINUATION_DELAY = 5;
    private static final long SEARCH_SLICE_NANOS = TimeUnit.SECONDS.toNanos(4);
    private static final String SEARCH_LIMIT = "가능한 길을 모두 확인하지 못했습니다";
    private static final int PREVIEW_TICKS = 20;
    private static final Pathfinder ENGINE = new Pathfinder();
    private static final FlightPathfinder FLIGHT_ENGINE = new FlightPathfinder();
    private final int nodesPerSlice;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Navigation search");
        thread.setDaemon(true);
        return thread;
    });
    private final LinkedHashMap<ClientTerrain.Section, TimedSection> remote = new LinkedHashMap<>();
    private final Map<Integer, PendingSection> requests = new HashMap<>();
    private final Map<ClientTerrain.Section, Integer> lastRequest = new HashMap<>();
    private final BlockPos.Mutable mutable = new BlockPos.Mutable();
    private Destination destination;
    private ClientWorld world;
    private ClientTerrain.Capture capture;
    private ClientTerrain.Capture routeTerrain;
    private ClientTerrain.Capture searchTerrain;
    private boolean searchTerrainChanged;
    private boolean continuedSearch;
    private SearchContinuation continuation;
    private int continueAt;
    private Future<?> inProgress;
    private Vec start;
    private Vec lastExtensionOrigin;
    private List<Vec> path = List.of();
    private List<Action> routeActions = List.of();
    private final Map<Long, Cell> completedEdits = new HashMap<>();
    private final Set<Action> performedEdits = new HashSet<>();
    private int actionIndex;
    private Actions lastAbilities;
    private boolean singleplayerFallDamageDisabled;
    private boolean allowRiskyFall;
    private boolean allowFlight;
    private RouteMode routeMode = RouteMode.WALKING;
    private List<Vec> debugNodes = List.of();
    private Status pathStatus;
    private int progress;
    private int validatedUntil;
    private int tick;
    private int retryAt;
    private int requestNumber;
    private int nextRequestAt;
    private int extensionAt;
    private int failedSearches;
    private boolean extending;
    private int explorationUntil;
    private int lastExplorationFrameTick = Integer.MIN_VALUE;
    private ClientWorld explorationWorld;
    private CandidateSequence candidateSequence = new CandidateSequence();
    private List<Vec> explorationPath = List.of();
    private List<Vec> previousExplorationPath = List.of();
    private boolean debug;
    private boolean waiting;
    private long generation;
    private final NavigationToast toast = new NavigationToast();
    private boolean guided;
    private volatile DebugProgress debugProgress;

    NavigationController() {
        this(SEARCH_NODES);
    }

    NavigationController(int nodesPerSlice) {
        this.nodesPerSlice = nodesPerSlice;
    }

    private record TimedSection(List<Cell> cells, int until) {}
    private record FailureReason(String title, String detail) {}
    private record PendingSection(long generation, ClientTerrain.Section section, int timeout) {}
    private record DebugProgress(long generation, List<Vec> points) {}
    private record FlightJoin(int nextWaypoint, Vec point, double distanceSquared, boolean reversesAltitude) {}
    private static final class CandidateSequence {
        private final List<List<Vec>> frames = new ArrayList<>();
        private final Vec continuationFrom;
        private int next;

        CandidateSequence() { this(null); }

        CandidateSequence(Vec continuationFrom) {
            this.continuationFrom = continuationFrom;
        }

        synchronized void offer(List<Vec> points) {
            if (continuationFrom != null) {
                int first = -1;
                double closest = .5 * .5;
                for (int i = 0; i + 1 < points.size(); i++) {
                    Vec point = points.get(i);
                    if (Math.abs(point.y() - continuationFrom.y()) > .18) continue;
                    double distance = distanceSquared(point, continuationFrom);
                    if (distance < closest) {
                        closest = distance;
                        first = i;
                    }
                }
                if (first < 0 || distanceSquared(points.getLast(), continuationFrom) < .5 * .5) return;
                points = points.subList(first, points.size());
            }
            if (points.size() < 2 || !frames.isEmpty() && frames.getLast().equals(points)) return;
            if (frames.size() == 8) {
                frames.removeFirst();
                next = Math.max(0, next - 1);
            }
            frames.add(points);
        }

        synchronized List<Vec> next(boolean repeat) {
            if (repeat && next == frames.size()) next = 0;
            return next < frames.size() ? frames.get(next++) : List.of();
        }
    }

    Destination destination() { return destination; }
    boolean riskyFallEnabled() { return allowRiskyFall; }
    boolean flightEnabled() { return allowFlight; }
    private enum RouteMode { WALKING, CREATIVE_FLIGHT, SPECTATOR_FLIGHT }

    boolean flightRoute() { return routeMode != RouteMode.WALKING; }
    boolean debug() { return debug; }
    List<Vec> debugNodes() { return debugNodes; }
    ClientWorld explorationWorld() { return explorationWorld; }
    List<List<Vec>> explorationPaths() {
        if (explorationPath.isEmpty()) return List.of();
        return previousExplorationPath.isEmpty() ? List.of(explorationPath)
                : List.of(previousExplorationPath, explorationPath);
    }
    List<Vec> remainingPath() {
        int first = Math.min(progress, path.size());
        return path.subList(first, Math.max(first, Math.min(validatedUntil, path.size())));
    }
    List<Action> nextActions() {
        if (actionIndex >= routeActions.size()) return List.of();
        Action next = routeActions.get(actionIndex);
        if (next.waypointIndex() > validatedUntil + 1) return List.of();
        var visible = new ArrayList<Action>();
        Vec approach = actionApproach(next);
        boolean shaft = sameColumn(next, approach) && (next.type() == ActionType.PLACE
                || next.type() == ActionType.BREAK && next.y() >= approach.y() + 1.8);
        for (int i = actionIndex; i < routeActions.size() && visible.size() < 5; i++) {
            Action action = routeActions.get(i);
            boolean sameStep = action.waypointIndex() == next.waypointIndex();
            boolean nearbyBreak = action.type() == ActionType.BREAK && next.type() == ActionType.BREAK
                    && !sameColumn(next, approach) && actionApproach(action).y() == approach.y()
                    && action.y() >= approach.y() && distanceToEdit(approach, action) <= 4.25 * 4.25;
            boolean shaftEdit = shaft && sameColumn(action, approach) && distanceToEdit(approach, action) <= 4.25 * 4.25
                    && (action.type() == ActionType.BREAK && action.y() >= approach.y() + 1.8
                    || action.type() == ActionType.PLACE);
            if (!sameStep && !nearbyBreak && !shaftEdit) break;
            if (action.type() == ActionType.PLACE && action != next) continue;
            if (!performedEdits.contains(action)) visible.add(action);
        }
        return visible;
    }

    private static boolean changesTerrain(Action action) {
        return action.type() == ActionType.BREAK || action.type() == ActionType.PLACE
                || action.type() == ActionType.OPEN_DOOR;
    }

    private static boolean sameColumn(Action action, Vec point) {
        return action.x() == ClientTerrain.floor(point.x()) && action.z() == ClientTerrain.floor(point.z());
    }

    private static double distanceToEdit(Vec point, Action action) {
        return distanceSquared(new Vec(point.x(), point.y() + 1.62, point.z()),
                new Vec(action.x() + .5, action.y() + .5, action.z() + .5));
    }

    private static long editKey(Action action) {
        return BlockPos.asLong(action.x(), action.y(), action.z());
    }

    Vec actionApproach(Action action) {
        return path.get(Math.clamp(action.waypointIndex() - 1, 0, path.size() - 1));
    }
    ClientWorld activeWorld() { return world; }

    double estimatedRouteDistance() {
        if (pathStatus != Status.COMPLETE) return Double.NaN;
        double distance = 0;
        for (int i = progress + 1; i < path.size(); i++) distance += Math.sqrt(distanceSquared(path.get(i - 1), path.get(i)));
        return distance;
    }

    void start(MinecraftClient client, Destination target) {
        start(client, target, false);
    }

    void start(MinecraftClient client, Destination target, boolean allowRiskyFall) {
        start(client, target, allowRiskyFall, false);
    }

    void start(MinecraftClient client, Destination target, boolean allowRiskyFall, boolean allowFlight) {
        if (client.player == null || client.world == null) return;
        clear(client, null);
        if (!dimension(client.world).equals(target.dimension())) {
            announceFailure(client, "목적지가 다른 차원에 있습니다", "목적지의 차원에서 안내를 시작하세요.");
            return;
        }
        destination = target;
        world = client.world;
        this.allowRiskyFall = allowRiskyFall;
        this.allowFlight = allowFlight;
        refreshFallRule(client);
        notify(client, "안내를 시작합니다", target.name(), false);
        sound(client, SoundEvents.BLOCK_AMETHYST_BLOCK_CHIME, 1.1f, .45f);
        plan(client, false);
    }

    void stop(MinecraftClient client) {
        if (destination != null) clear(client, "안내를 종료했습니다");
        else resetExploration(null);
    }

    void disconnect(MinecraftClient client) {
        clear(client, null);
        remote.clear();
    }

    boolean toggleDebug() {
        debug = !debug;
        if (!debug) debugNodes = List.of();
        return debug;
    }

    private void plan(MinecraftClient client, boolean repeat) {
        plan(client, repeat, false);
    }

    private void plan(MinecraftClient client, boolean repeat, boolean offRoute) {
        cancelWork();
        path = List.of();
        routeActions = List.of();
        completedEdits.clear();
        performedEdits.clear();
        actionIndex = 0;
        lastAbilities = null;
        routeMode = routeModeFor(client);
        debugNodes = List.of();
        pathStatus = null;
        routeTerrain = null;
        progress = 0;
        validatedUntil = 0;
        waiting = false;
        resetExploration(world);
        if (routeMode == RouteMode.SPECTATOR_FLIGHT) {
            start = feet(client);
            Vec end = new Vec(destination.x() + .5, destination.y(), destination.z() + .5);
            accept(client, null, new Result(Status.COMPLETE, List.of(start, end), List.of()), false, null);
            return;
        }
        beginCapture(client);
        if (offRoute) {
            toast.finishProgress();
            notify(client, "경로를 벗어났습니다", "경로를 재탐색합니다.", false);
        } else {
            notify(client, repeat ? "경로를 재탐색합니다" : "경로를 탐색 중입니다", retryDetail(destination.name()), true);
        }
    }

    private void beginCapture(MinecraftClient client) {
        start = feet(client);
        lastExtensionOrigin = start;
        extensionAt = tick + 65;
        capture = new ClientTerrain.Capture(world, start, destination.x(), destination.y(), destination.z(),
                destination.arrivalSize(), client.options.getClampedViewDistance(), !flightRoute());
    }

    private boolean movedOutsideCaptureHeight(Vec feet) {
        if (!flightRoute()) return Math.abs(start.y() - feet.y()) > 2;
        double targetY = capture.goalWithinBaseRange() ? destination.y()
                : Math.clamp(destination.y(), start.y() - 32, start.y() + 32);
        return feet.y() < Math.min(start.y(), targetY) - 2 || feet.y() > Math.max(start.y(), targetY) + 2;
    }

    private boolean updateRouteMode(MinecraftClient client) {
        if (routeMode == routeModeFor(client)) return false;
        failedSearches = 0;
        plan(client, true);
        return true;
    }

    void chunkLoaded(ClientWorld loadedWorld, int chunkX, int chunkZ) {
        if (destination == null || world != loadedWorld) return;
        chunkChanged(loadedWorld, chunkX, chunkZ);
        if (pathStatus == Status.PARTIAL) extensionAt = tick;
        if (waiting) retryAt = tick;
    }

    void chunkChanged(ClientWorld changedWorld, int chunkX, int chunkZ) {
        if (world == changedWorld && searchTerrain != null && searchTerrain.coversChunk(chunkX, chunkZ)) {
            searchTerrainChanged = true;
        }
    }

    void tick(MinecraftClient client, boolean useRemote, Consumer<Wire.WorldQuery> request) {
        tick++;
        advanceExploration(client.world);
        if (destination == null) return;
        if (world != client.world || client.player == null) {
            clear(client, null);
            return;
        }
        if (updateRouteMode(client)) return;
        if (routeMode == RouteMode.SPECTATOR_FLIGHT) {
            trackSpectator(client, feet(client));
            return;
        }
        if (!flightRoute() && tick % 20 == 0) refreshFallRule(client);
        DebugProgress snapshot = debugProgress;
        if (debug && inProgress != null && snapshot != null && snapshot.generation() == generation) debugNodes = snapshot.points();
        if (!useRemote) remote.clear();
        remote.values().removeIf(section -> section.until() <= tick);
        if (dependsOnMissingRemote()) plan(client, true);
        requests.values().removeIf(pending -> pending.timeout() <= tick);
        if (waiting && tick >= retryAt) plan(client, true);
        if (continuation != null && tick >= continueAt) resumeSearch(client);
        if (capture != null && canStartSearch(client)) {
            Vec feet = feet(client);
            if (!capture.centeredOn(feet) || movedOutsideCaptureHeight(feet)) beginCapture(client);
            if (capture.advance(world, remoteCells()) && inProgress == null) {
                ClientTerrain.Capture terrain = capture;
                capture = null;
                search(client, terrain);
            }
        }
        if (useRemote && (waiting || pathStatus == Status.PARTIAL) && routeTerrain != null && tick >= nextRequestAt
                && requests.isEmpty()) fetchNext(request);
        if (!path.isEmpty() && tick % 3 == 0) track(client);
        if (lastAbilities != null && tick % 3 == 0 && client.player.isOnGround()) {
            Actions now = abilities(client, destination);
            if (!lastAbilities.equals(now)) {
                if (canFinishWith(now)) lastAbilities = now;
                else plan(client, true);
            }
        }
        if (pathStatus == Status.PARTIAL && capture == null && inProgress == null && (flightRoute() || client.player.isOnGround())
                && actionIndex >= routeActions.size()
                && (tick >= extensionAt || distanceSquared(lastExtensionOrigin, feet(client)) >= 16)) {
            extending = true;
            debugProgress = null;
            candidateSequence = new CandidateSequence(path.getLast());
            explorationPath = List.of();
            previousExplorationPath = List.of();
            explorationWorld = world;
            beginCapture(client);
        }
    }

    private void search(MinecraftClient client, ClientTerrain.Capture terrain) {
        long token = generation;
        Destination target = destination;
        Vec origin = feet(client);
        start = origin;
        lastExtensionOrigin = origin;
        boolean collectDebug = debug;
        CandidateSequence preview = candidateSequence;
        boolean useFlight = flightRoute();
        Actions abilities = useFlight ? null : abilities(client, target);
        boolean canEdit = !useFlight && canEditBlocks(client);
        lastAbilities = abilities;
        searchTerrain = terrain;
        ((TerrainChanges) world).navigation$onBlockChanged((pos, state) -> {
            if (!searchTerrainChanged && !terrain.matchesBlock(world, pos, state)) searchTerrainChanged = true;
        });
        inProgress = worker.submit(() -> {
            var goal = new Goal(target.x(), target.y(), target.z(), target.arrivalSize());
            var budget = new SearchBudget();
            try {
                Consumer<List<Vec>> reportDebug = collectDebug ? points -> debugProgress = new DebugProgress(token, points) : null;
                Result result = useFlight
                        ? FLIGHT_ENGINE.search(terrain, origin, goal, nodesPerSlice, Thread.currentThread()::isInterrupted,
                                budget::expired, () -> awaitContinuation(client, token, budget), reportDebug, preview::offer)
                        : ENGINE.searchContinuing(terrain, origin, goal, nodesPerSlice, Thread.currentThread()::isInterrupted,
                                budget::expired, () -> awaitContinuation(client, token, budget), abilities, reportDebug, preview::offer);
                if (Thread.currentThread().isInterrupted()) return;
                if (result.status() == Status.CANCELLED) result = new Result(Status.LIMIT, List.of(), List.of());
                if (result.status() == Status.PARTIAL && terrain.goalWithinBaseRange()) {
                    result = new Result(Status.UNKNOWN, List.of(), result.debugNodes());
                }
                FailureReason failure = !useFlight && result.status() == Status.UNREACHABLE
                        ? diagnoseFailure(terrain, origin, goal, abilities, canEdit) : null;
                Result completed = result;
                client.execute(() -> {
                    if (generation == token && destination != null && world == client.world) {
                        if (updateRouteMode(client)) return;
                        if (continuedSearch && !continuationIsCurrent(client)) restartFromCurrentTerrain(client);
                        else accept(client, terrain, completed, collectDebug, failure);
                    }
                });
            } catch (RuntimeException ex) {
                if (Thread.currentThread().isInterrupted()) return;
                LOGGER.error("Navigation search failed", ex);
                client.execute(() -> {
                    if (generation != token || destination == null || world != client.world) return;
                    clear(client, "경로 탐색 중 오류가 발생했습니다", "안내를 종료했습니다.", false);
                });
            }
        });
    }

    private static final class SearchBudget {
        private long deadline = System.nanoTime() + SEARCH_SLICE_NANOS;

        boolean expired() { return System.nanoTime() >= deadline; }

        void renew() { deadline = System.nanoTime() + SEARCH_SLICE_NANOS; }
    }

    private static final class SearchContinuation {
        private final Semaphore ready = new Semaphore(0);
        private boolean granted;

        void decide(boolean granted) {
            this.granted = granted;
            ready.release();
        }

        boolean await() throws InterruptedException {
            ready.acquire();
            return granted;
        }
    }

    private boolean awaitContinuation(MinecraftClient client, long token, SearchBudget budget) {
        var permit = new SearchContinuation();
        client.execute(() -> {
            if (generation != token || destination == null || world != client.world || failedSearches >= MAX_NO_PATH_RETRIES) {
                permit.decide(false);
                return;
            }
            failedSearches++;
            continuation = permit;
            continueAt = tick + CONTINUATION_DELAY;
            notify(client, "경로를 재탐색합니다", retryDetail("앞서 살펴본 곳부터 이어서 찾습니다."), true);
        });
        try {
            if (!permit.await()) return false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
        // A continuation is granted only by the client tick after it checks the saved snapshot.
        if (Thread.currentThread().isInterrupted()) return false;
        budget.renew();
        return true;
    }

    private void resumeSearch(MinecraftClient client) {
        if (!continuationIsCurrent(client)) {
            restartFromCurrentTerrain(client);
            return;
        }
        SearchContinuation permit = continuation;
        continuation = null;
        continuedSearch = true;
        permit.decide(true);
    }

    private boolean continuationIsCurrent(MinecraftClient client) {
        if (searchTerrainChanged || !canStartSearch(client)) return false;
        Vec current = feet(client);
        if (flightRoute()) return FLIGHT_ENGINE.canArriveWithin(searchTerrain, current, start, OFF_ROUTE_RADIUS);
        return ClientTerrain.floor(start.y()) == ClientTerrain.floor(current.y())
                && distanceSquared(start, current) <= .5 * .5
                && lastAbilities.equals(abilities(client, destination));
    }

    private void restartFromCurrentTerrain(MinecraftClient client) {
        if (extending) {
            cancelWork();
            extensionAt = tick;
        } else {
            plan(client, true);
        }
    }

    private static FailureReason diagnoseFailure(ClientTerrain.Capture terrain, Vec origin, Goal goal, Actions abilities,
                                                boolean canEdit) {
        int available = abilities.placeableBlocks();
        if (abilities.placeBlocks() && available != Integer.MAX_VALUE) {
            var moreBlocks = new Actions(abilities.breakBlocks(), true, abilities.waterLanding(), abilities.noFallDamage(),
                    Integer.MAX_VALUE, abilities.waterBuckets(), abilities.safeFallDistance(), abilities.allowedRiskyFallDistance());
            Result alternative = verifyAlternative(terrain, origin, goal, moreBlocks);
            long needed = requiredBlocks(alternative);
            if (alternative.status() == Status.COMPLETE && needed > available) {
                return new FailureReason("설치에 필요한 블록이 부족합니다",
                        blockCounts(needed, available) + " 안내를 종료했습니다.");
            }
        }
        FailureReason fall = diagnoseFall(terrain, origin, goal, abilities);
        if (fall != null || !canEdit || abilities.breakBlocks() && abilities.placeBlocks()) return fall;
        var both = new Actions(true, true, abilities.waterLanding(), abilities.noFallDamage(), abilities.placeableBlocks(),
                abilities.waterBuckets(), abilities.safeFallDistance(), abilities.allowedRiskyFallDistance());
        Result unlocked = verifyAlternative(terrain, origin, goal, both);
        if (unlocked.status() != Status.COMPLETE && available != Integer.MAX_VALUE) {
            var bothWithMaterials = new Actions(true, true, abilities.waterLanding(), abilities.noFallDamage(),
                    Integer.MAX_VALUE, abilities.waterBuckets(), abilities.safeFallDistance(), abilities.allowedRiskyFallDistance());
            unlocked = verifyAlternative(terrain, origin, goal, bothWithMaterials);
        }
        if (unlocked.status() != Status.COMPLETE) return null;
        boolean needBreak = !abilities.breakBlocks() && unlocked.actions().stream().anyMatch(action -> action.type() == ActionType.BREAK);
        long neededBlocks = requiredBlocks(unlocked);
        boolean needPlace = !abilities.placeBlocks() && neededBlocks > 0;
        if (!needBreak && !needPlace) return null;
        String options = needBreak && needPlace ? "블록 파괴 허용과 블록 설치 허용"
                : needBreak ? "블록 파괴 허용" : "블록 설치 허용";
        String requirements = neededBlocks > available ? blockCounts(neededBlocks, available) + " " : "";
        return new FailureReason(options + " 옵션이 꺼져 있습니다", requirements + "안내를 종료했습니다.");
    }

    private static long requiredBlocks(Result result) {
        return result.actions().stream().filter(action -> action.type() == ActionType.PLACE).count();
    }

    private static String blockCounts(long needed, int available) {
        return "확인한 경로에 블록 " + needed + "개 필요 · 보유 " + available + "개.";
    }

    private static FailureReason diagnoseFall(ClientTerrain.Capture terrain, Vec origin, Goal goal, Actions abilities) {
        if (!Double.isFinite(abilities.safeFallDistance())) return null;
        var simulated = new Actions(abilities.breakBlocks(), abilities.placeBlocks(), abilities.waterLanding(),
                abilities.noFallDamage(), abilities.placeableBlocks(), abilities.waterBuckets(), abilities.safeFallDistance(),
                Double.POSITIVE_INFINITY);
        Result alternative = verifyAlternative(terrain, origin, goal, simulated);
        if (alternative.status() != Status.COMPLETE) return null;
        for (Action action : alternative.actions()) {
            if (action.type() != ActionType.RISKY_DROP || action.waypointIndex() == 0) continue;
            int i = action.waypointIndex();
            double height = alternative.path().get(i - 1).y() - alternative.path().get(i).y();
            if (height <= abilities.safeFallDistance()) continue;
            return new FailureReason("이동 경로를 찾았으나", "이동 중 낙하 피해로 사망할 가능성이 있어 안내를 종료합니다.");
        }
        return null;
    }

    private static Result verifyAlternative(ClientTerrain.Capture terrain, Vec origin, Goal goal, Actions simulated) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300);
        return ENGINE.search(terrain, origin, goal, 12_000, Thread.currentThread()::isInterrupted,
                () -> System.nanoTime() >= deadline, simulated, null, null);
    }

    private void resetExploration(ClientWorld previewWorld) {
        candidateSequence = new CandidateSequence();
        explorationPath = List.of();
        previousExplorationPath = List.of();
        explorationUntil = 0;
        explorationWorld = previewWorld;
    }

    private void advanceExploration(ClientWorld currentWorld) {
        if (explorationWorld == null) return;
        boolean active = capture != null || inProgress != null;
        if (explorationWorld != currentWorld || !active && (hasActiveGuide() || tick >= explorationUntil)) {
            resetExploration(null);
            return;
        }
        if (lastExplorationFrameTick == tick) return;
        List<Vec> next = candidateSequence.next(!active);
        if (!next.isEmpty()) {
            lastExplorationFrameTick = tick;
            if (!next.equals(explorationPath)) {
                previousExplorationPath = explorationPath;
                explorationPath = next;
            }
        }
    }

    private boolean hasActiveGuide() {
        if (pathStatus == Status.COMPLETE) return !path.isEmpty();
        return pathStatus == Status.PARTIAL && progress + 1 < Math.min(path.size(), validatedUntil);
    }

    private void accept(MinecraftClient client, ClientTerrain.Capture terrain, Result result, boolean sampled,
                        FailureReason failure) {
        boolean extension = extending;
        finishSearch();
        explorationUntil = tick + PREVIEW_TICKS;
        if (distanceSquared(start, feet(client)) > 6 * 6 && (!flightRoute() || result.status() != Status.COMPLETE)) {
            if (!extension) plan(client, true);
            else advanceExploration(client.world);
            return;
        }
        if (extension && (result.status() == Status.LIMIT
                || result.status() == Status.PARTIAL && !extendsBeyondCurrent(result.path()))) {
            if (++failedSearches > MAX_NO_PATH_RETRIES) {
                clear(client, result.status() == Status.LIMIT ? "다음 구간으로 갈 수 있는 길을 모두 확인하지 못했습니다"
                        : "나머지 구간으로 이어지는 길을 찾지 못했습니다", retryEndDetail(), true);
            } else {
                notify(client, "다음 구간을 계속 찾고 있습니다", retryDetail("확인된 구간을 따라 이동하세요."), true);
            }
            advanceExploration(client.world);
            return;
        }
        debugNodes = sampled && debug ? result.debugNodes() : List.of();
        routeTerrain = terrain;
        pathStatus = result.status();
        path = result.path();
        routeActions = result.actions();
        completedEdits.clear();
        performedEdits.clear();
        actionIndex = 0;
        progress = 0;
        validatedUntil = 0;
        switch (result.status()) {
            case COMPLETE -> {
                failedSearches = 0;
                long token = generation;
                if (!path.isEmpty()) track(client);
                if (destination != null && generation == token && !path.isEmpty()) {
                    toast.finishProgress();
                    if (routeActions.stream().anyMatch(action -> action.type() == ActionType.RISKY_DROP) && !guided) {
                        notify(client, "낙하 피해가 예상되는 경로로 안내합니다", destination.name(), false);
                    } else if (reachedExactBlock(path.getLast())) {
                        notify(client, guided ? "새 경로로 안내합니다" : "안내선을 따라 이동하세요", destination.name(), false);
                    } else {
                        notify(client, "목적지 근처로 안내합니다", "목적지에서 가장 가까운 곳까지 안내선을 따라 이동하세요.", false);
                    }
                    if (guided && !extension) sound(client, SoundEvents.ENTITY_EXPERIENCE_ORB_PICKUP, .8f, .48f);
                    guided = true;
                }
            }
            case PARTIAL -> {
                failedSearches = 0;
                notify(client, "목적지까지 경로를 확인 중입니다", "확인된 구간까지만 안내합니다.", true);
                if (!path.isEmpty()) track(client);
            }
            case UNKNOWN -> {
                waitForRetry(client, "아직 살펴보지 못한 구간이 있습니다", "잠시 후 다시 확인합니다.");
            }
            case LIMIT -> {
                path = List.of();
                waitForRetry(client, SEARCH_LIMIT, "잠시 후 다시 탐색합니다.");
            }
            case UNREACHABLE -> {
                if (failure == null) {
                    clear(client, "목적지까지 갈 수 있는 길이 없습니다", "길이 막혀 있어 안내를 종료했습니다.", true);
                } else {
                    clear(client, failure.title(), failure.detail(), true);
                }
            }
            case CANCELLED -> clear(client, null);
        }
        advanceExploration(client.world);
    }

    private void waitForRetry(MinecraftClient client, String title, String detail) {
        if (++failedSearches > MAX_NO_PATH_RETRIES) {
            clear(client, title, retryEndDetail(), true);
            return;
        }
        waiting = true;
        retryAt = tick + 100;
        notify(client, title, retryDetail(detail), true);
    }

    private String retryDetail(String detail) {
        return failedSearches > 0 ? detail + " (" + failedSearches + "/" + MAX_NO_PATH_RETRIES + ")" : detail;
    }

    private static String retryEndDetail() {
        return MAX_NO_PATH_RETRIES + "번 다시 탐색한 뒤 안내를 종료했습니다.";
    }

    private boolean reachedExactBlock(Vec end) {
        return ClientTerrain.floor(end.x()) == destination.x() && ClientTerrain.floor(end.y()) == destination.y()
                && ClientTerrain.floor(end.z()) == destination.z();
    }

    private void finishSearch() {
        inProgress = null;
        if (searchTerrain != null) ((TerrainChanges) world).navigation$onBlockChanged(null);
        searchTerrain = null;
        searchTerrainChanged = false;
        continuedSearch = false;
        continuation = null;
        extending = false;
    }

    private boolean extendsBeyondCurrent(List<Vec> candidate) {
        if (candidate.size() < 2) return false;
        Vec target = new Vec(destination.x() + .5, destination.y(), destination.z() + .5);
        return Math.sqrt(distanceSquared(candidate.getLast(), target)) + .25
                < Math.sqrt(distanceSquared(path.getLast(), target));
    }

    private void track(MinecraftClient client) {
        Vec feet = feet(client);
        if (routeMode == RouteMode.SPECTATOR_FLIGHT) {
            trackSpectator(client, feet);
            return;
        }
        Map<ClientTerrain.Section, List<Cell>> sections = remoteCells();
        int actionBoundary = actionBoundary(client, feet, sections);
        if (actionBoundary < 0) return;
        Vec end = path.getLast();
        Pathfinder.Snapshot live = (x, y, z) -> ClientTerrain.live(world, sections, mutable, x, y, z);
        double endX = feet.x() - end.x();
        double endZ = feet.z() - end.z();
        boolean floatingAtEnd = client.player.isTouchingWater()
                && ClientTerrain.sourceWater(world, BlockPos.ofFloored(end.x(), end.y(), end.z()));
        boolean atEnd = flightRoute() ? FLIGHT_ENGINE.canArriveWithin(live, feet, end, .42)
                : ClientTerrain.floor(feet.x()) == ClientTerrain.floor(end.x())
                && ClientTerrain.floor(feet.y() + 1e-5) == ClientTerrain.floor(end.y() + 1e-5)
                && ClientTerrain.floor(feet.z()) == ClientTerrain.floor(end.z())
                && endX * endX + endZ * endZ <= .42 * .42
                && (floatingAtEnd || Math.abs(feet.y() - end.y()) < .18 && client.player.isOnGround());
        boolean nearbyArrival = !atEnd && pathStatus == Status.COMPLETE && actionIndex >= routeActions.size()
                && (flightRoute() ? FLIGHT_ENGINE.canArriveWithin(live, feet, end, ARRIVAL_RADIUS)
                        : client.player.isOnGround() && distanceSquared(feet, end) <= ARRIVAL_RADIUS * ARRIVAL_RADIUS
                                && ENGINE.canArriveWithin(live, feet, end, ARRIVAL_RADIUS));
        if ((atEnd || nearbyArrival) && pathStatus == Status.COMPLETE) {
            if (flightRoute() || unchanged(end, end, sections)) {
                arrive(client);
            } else plan(client, true);
            return;
        }
        if (atEnd && pathStatus == Status.PARTIAL) {
            if (progress < path.size() - 1) {
                if ((capture != null || inProgress != null) && distanceSquared(start, end) > .5 * .5) {
                    cancelWork();
                    resetExploration(world);
                }
                extensionAt = tick;
            }
            progress = path.size() - 1;
            validatedUntil = path.size();
            return;
        }
        int last = Math.min(progress + 6, Math.min(actionBoundary + 1, path.size() - 1));
        double minimum = Double.POSITIVE_INFINITY;
        int next = progress;
        for (int index = Math.max(0, progress - 1); index <= last; index++) {
            Vec a = path.get(index);
            Vec b = path.get(Math.min(path.size() - 1, index + 1));
            double distance = distanceToSegment(feet, a, b);
            if (distance < minimum) {
                minimum = distance;
                next = index;
            }
        }
        double offRouteRadius = flightRoute() ? FLIGHT_OFF_ROUTE_RADIUS : OFF_ROUTE_RADIUS;
        if (minimum > offRouteRadius * offRouteRadius) {
            if (flightRoute() && reconnectFlight(feet, live)) return;
            plan(client, true, true);
            return;
        }
        progress = Math.min(actionBoundary, Math.max(progress, next));
        int lookahead = Math.min(actionBoundary, progress + ROUTE_LOOKAHEAD);
        for (int index = progress; index < lookahead; index++) {
            Vec from = path.get(index), to = path.get(index + 1);
            boolean valid = flightRoute()
                    ? FLIGHT_ENGINE.canArriveWithin(live, from, to, Double.POSITIVE_INFINITY)
                    : unchanged(from, to, sections);
            if (!valid) {
                boolean blocked = ENGINE.blockedAlong(live, from, to);
                plan(client, true);
                if (blocked) notify(client, "앞길이 막혔습니다", "다른 경로를 찾고 있습니다.", false);
                return;
            }
        }
        validatedUntil = lookahead + 1;
    }

    private boolean reconnectFlight(Vec feet, Pathfinder.Snapshot live) {
        var candidates = new ArrayList<FlightJoin>();
        double goalY = path.getLast().y();
        addFlightJoin(candidates, feet, path.get(progress), progress + 1, goalY);
        for (int i = progress + 1; i < path.size(); i++) {
            Vec from = path.get(i - 1), to = path.get(i);
            Vec projected = closestOnSegment(feet, from, to);
            if (!projected.equals(from) && !projected.equals(to)) addFlightJoin(candidates, feet, projected, i, goalY);
            if (feet.y() > Math.min(from.y(), to.y()) && feet.y() < Math.max(from.y(), to.y())) {
                double fraction = (feet.y() - from.y()) / (to.y() - from.y());
                var level = new Vec(from.x() + fraction * (to.x() - from.x()), feet.y(), from.z() + fraction * (to.z() - from.z()));
                if (!level.equals(projected)) addFlightJoin(candidates, feet, level, i, goalY);
            }
            addFlightJoin(candidates, feet, to, i + 1, goalY);
        }
        // Try joins between the player and destination heights before going back up or down.
        candidates.sort(Comparator.comparing(FlightJoin::reversesAltitude).thenComparingDouble(FlightJoin::distanceSquared)
                .thenComparing(Comparator.comparingInt(FlightJoin::nextWaypoint).reversed()));
        int levelAttempts = 0;
        int reversalAttempts = 0;
        for (FlightJoin join : candidates) {
            if (join.reversesAltitude() ? reversalAttempts++ >= FLIGHT_REJOIN_CANDIDATES
                    : levelAttempts++ >= FLIGHT_REJOIN_CANDIDATES) continue;
            List<Vec> connection = FLIGHT_ENGINE.clearConnection(live, feet, join.point(), FLIGHT_REJOIN_DISTANCE);
            if (connection.isEmpty()) continue;
            var joined = new ArrayList<Vec>(1 + connection.size() + path.size() - join.nextWaypoint());
            joined.add(feet);
            if (!feet.equals(join.point())) joined.addAll(connection);
            validatedUntil = joined.size();
            joined.addAll(path.subList(join.nextWaypoint(), path.size()));
            path = List.copyOf(joined);
            progress = 0;
            return true;
        }
        return false;
    }

    private static void addFlightJoin(List<FlightJoin> candidates, Vec feet, Vec point, int nextWaypoint, double goalY) {
        double distance = distanceSquared(feet, point);
        if (distance <= FLIGHT_REJOIN_DISTANCE * FLIGHT_REJOIN_DISTANCE) {
            boolean reversesAltitude = point.y() < Math.min(feet.y(), goalY) - FLIGHT_REJOIN_HEIGHT_MARGIN
                    || point.y() > Math.max(feet.y(), goalY) + FLIGHT_REJOIN_HEIGHT_MARGIN;
            candidates.add(new FlightJoin(nextWaypoint, point, distance, reversesAltitude));
        }
    }

    private void trackSpectator(MinecraftClient client, Vec feet) {
        Vec end = path.getLast();
        if (distanceSquared(feet, end) <= ARRIVAL_RADIUS * ARRIVAL_RADIUS) {
            arrive(client);
            return;
        }
        path = List.of(feet, end);
        validatedUntil = path.size();
    }

    private void arrive(MinecraftClient client) {
        sound(client, SoundEvents.ENTITY_PLAYER_LEVELUP, 1.1f, .35f);
        clear(client, "목적지에 도착했습니다");
    }

    private int actionBoundary(MinecraftClient client, Vec feet, Map<ClientTerrain.Section, List<Cell>> sections) {
        for (Action action : nextActions()) {
            if (changesTerrain(action) && observeEdit(action, sections) == ClientTerrain.ActionState.INVALID) {
                plan(client, true);
                return -1;
            }
        }
        while (actionIndex < routeActions.size()) {
            Action action = routeActions.get(actionIndex);
            int waypoint = action.waypointIndex();
            boolean landing = action.type() == ActionType.SAFE_DROP || action.type() == ActionType.WATER_LANDING
                    || action.type() == ActionType.WATER_BUCKET || action.type() == ActionType.RISKY_DROP;
            if (changesTerrain(action)) {
                var state = observeEdit(action, sections);
                if (state == ClientTerrain.ActionState.INVALID) {
                    plan(client, true);
                    return -1;
                }
                if (state == ClientTerrain.ActionState.PENDING) return waypoint - 1;
                actionIndex++;
                continue;
            }
            if (landing) {
                var state = ClientTerrain.actionState(world, action);
                if (state == ClientTerrain.ActionState.INVALID) {
                    plan(client, true);
                    return -1;
                }
                Vec landAt = path.get(waypoint);
                boolean landed = state == ClientTerrain.ActionState.SATISFIED
                        && distanceSquared(feet, landAt) < 1.25 * 1.25
                        && (client.player.isOnGround() || client.player.isTouchingWater());
                if (landed && action.type() == ActionType.WATER_BUCKET) {
                    plan(client, true);
                    return -1;
                }
                if (!landed) return action.type() == ActionType.WATER_BUCKET ? waypoint - 1 : waypoint;
            }
            actionIndex++;
        }
        return path.size() - 1;
    }

    private ClientTerrain.ActionState observeEdit(Action action, Map<ClientTerrain.Section, List<Cell>> sections) {
        var state = ClientTerrain.actionState(world, action);
        if (state == ClientTerrain.ActionState.INVALID
                || state == ClientTerrain.ActionState.PENDING && performedEdits.contains(action)) {
            return ClientTerrain.ActionState.INVALID;
        }
        boolean openable = action.type() == ActionType.OPEN_DOOR;
        boolean satisfied = state == ClientTerrain.ActionState.SATISFIED;
        if (openable && !rememberOpenableTerrain(action, sections, satisfied)) return ClientTerrain.ActionState.INVALID;
        if (satisfied) {
            if (!openable) {
                completedEdits.put(editKey(action), ClientTerrain.live(world, sections, mutable, action.x(), action.y(), action.z()));
            }
            performedEdits.add(action);
        }
        return state;
    }

    private boolean rememberOpenableTerrain(Action action, Map<ClientTerrain.Section, List<Cell>> sections, boolean opened) {
        int x = action.x(), y = action.y(), z = action.z();
        var opening = routeTerrain.openableAt(x, y, z);
        if (opening == null) return false;
        Cell lower = ClientTerrain.live(world, sections, mutable, x, y, z);
        if (!matchesOpening(lower, opening.lowerOpen(), opened, x, y, z)) return false;
        Cell upper = opening.upperOpen() == null ? null : ClientTerrain.live(world, sections, mutable, x, y + 1, z);
        if (upper != null && !matchesOpening(upper, opening.upperOpen(), opened, x, y + 1, z)) return false;
        // Accept either known shape while a door's two halves synchronize, but keep its action pending.
        completedEdits.put(editKey(action), lower);
        if (upper != null) completedEdits.put(BlockPos.asLong(x, y + 1, z), upper);
        return true;
    }

    private boolean matchesOpening(Cell live, Cell openedShape, boolean opened, int x, int y, int z) {
        return live.equals(openedShape) || !opened && live.equals(routeTerrain.cell(x, y, z));
    }

    private boolean canFinishWith(Actions now) {
        if (path.isEmpty()) return false;
        int blocks = 0, buckets = 0;
        for (int i = actionIndex; i < routeActions.size(); i++) {
            Action action = routeActions.get(i);
            switch (action.type()) {
                case BREAK -> {
                    if (!now.breakBlocks() && !performedEdits.contains(action)) return false;
                }
                case PLACE -> {
                    if (!performedEdits.contains(action)) blocks++;
                }
                case WATER_BUCKET -> buckets++;
                case SAFE_DROP -> {
                    if (now.safeFallDistance() < dropHeight(action)) return false;
                }
                case RISKY_DROP -> {
                    if (Math.max(now.allowedRiskyFallDistance(), now.safeFallDistance()) < dropHeight(action)) return false;
                }
                case OPEN_DOOR, WATER_LANDING -> { }
            }
        }
        return blocks <= now.placeableBlocks() && buckets <= now.waterBuckets();
    }

    private double dropHeight(Action action) {
        return actionApproach(action).y() - path.get(action.waypointIndex()).y();
    }

    private boolean unchanged(Vec a, Vec b, Map<ClientTerrain.Section, List<Cell>> sections) {
        for (int x = ClientTerrain.floor(Math.min(a.x(), b.x()) - .31); x <= ClientTerrain.floor(Math.max(a.x(), b.x()) + .31); x++) {
            for (int z = ClientTerrain.floor(Math.min(a.z(), b.z()) - .31); z <= ClientTerrain.floor(Math.max(a.z(), b.z()) + .31); z++) {
                for (int y = ClientTerrain.floor(Math.min(a.y(), b.y()) - 1.50); y <= ClientTerrain.floor(Math.max(a.y(), b.y()) + 1.80); y++) {
                    Cell expected = completedEdits.isEmpty() ? null : completedEdits.get(BlockPos.asLong(x, y, z));
                    if (expected == null) expected = routeTerrain.cell(x, y, z);
                    if (!ClientTerrain.live(world, sections, mutable, x, y, z).equals(expected)) return false;
                }
            }
        }
        return true;
    }

    private void fetchNext(Consumer<Wire.WorldQuery> request) {
        var candidates = new ArrayList<>(routeTerrain.missing());
        candidates.sort(Comparator.comparingDouble(section -> sectionScore(section, start, destination)));
        for (ClientTerrain.Section section : candidates) {
            if (remote.containsKey(section) || tick - lastRequest.getOrDefault(section, tick - 200) < 180) continue;
            int id = ++requestNumber;
            requests.put(id, new PendingSection(generation, section, tick + 80));
            lastRequest.put(section, tick);
            nextRequestAt = tick + 15;
            request.accept(new Wire.WorldQuery(id, destination.id(), destination.dimension(), section.x(), section.y(), section.z()));
            break;
        }
    }

    void remoteDenied(Wire.WorldDenied denial) {
        requests.remove(denial.requestId());
    }

    void remoteReceived(MinecraftClient client, Wire.WorldSection section) {
        PendingSection pending = requests.remove(section.requestId());
        if (destination == null || pending == null || pending.generation() != generation || client.world != world) return;
        var key = new ClientTerrain.Section(section.chunkX(), section.sectionY(), section.chunkZ());
        if (!key.equals(pending.section()) || !section.dimension().equals(destination.dimension())) return;
        List<Cell> cells;
        try {
            cells = ClientTerrain.decode(section.packedBase64());
        } catch (IllegalArgumentException ex) {
            return;
        }
        if (remote.size() >= 96) remote.pollFirstEntry();
        remote.put(key, new TimedSection(cells, tick + 220));
        chunkChanged(client.world, key.x(), key.z());
        if (waiting) retryAt = Math.min(retryAt, tick + 1);
        if (pathStatus == Status.PARTIAL) extensionAt = tick;
    }

    private void clearRemote() {
        remote.clear();
        requests.clear();
        lastRequest.clear();
    }

    void invalidateRemote(MinecraftClient client) {
        clearRemote();
        if (destination != null && client.world == world && client.player != null && dependsOnMissingRemote()) plan(client, true);
    }

    private boolean dependsOnMissingRemote() {
        return capture != null && capture.remoteInvalid(remote.keySet())
                || searchTerrain != null && searchTerrain.remoteInvalid(remote.keySet())
                || routeTerrain != null && routeTerrain.remoteInvalid(remote.keySet());
    }

    private Map<ClientTerrain.Section, List<Cell>> remoteCells() {
        var result = new HashMap<ClientTerrain.Section, List<Cell>>();
        remote.forEach((key, section) -> result.put(key, section.cells()));
        return result;
    }

    private static double sectionScore(ClientTerrain.Section section, Vec from, Destination target) {
        Vec center = new Vec(section.x() * 16.0 + 8, section.y() * 16.0 + 8, section.z() * 16.0 + 8);
        return distanceToSegment(center, from, new Vec(target.x() + .5, target.y(), target.z() + .5))
                + .15 * distanceSquared(center, from);
    }

    private void cancelWork() {
        generation++;
        debugProgress = null;
        requests.clear();
        capture = null;
        if (inProgress != null) inProgress.cancel(true);
        finishSearch();
    }

    private void clear(MinecraftClient client, String message) {
        clear(client, message, null, false);
    }

    private void clear(MinecraftClient client, String message, String failureDetail, boolean keepExploration) {
        String name = destination == null ? "" : destination.name();
        cancelWork();
        destination = null;
        world = null;
        path = List.of();
        routeActions = List.of();
        completedEdits.clear();
        performedEdits.clear();
        actionIndex = 0;
        lastAbilities = null;
        singleplayerFallDamageDisabled = false;
        allowRiskyFall = false;
        allowFlight = false;
        routeMode = RouteMode.WALKING;
        debugNodes = List.of();
        pathStatus = null;
        routeTerrain = null;
        waiting = false;
        progress = 0;
        validatedUntil = 0;
        clearRemote();
        guided = false;
        failedSearches = 0;
        if (!keepExploration) resetExploration(null);
        if (failureDetail != null) {
            announceFailure(client, message, failureDetail);
        } else if (message != null) {
            toast.finishProgress();
            notify(client, message, name, false);
        } else {
            toast.clear();
        }
    }

    private void announceFailure(MinecraftClient client, String title, String detail) {
        toast.finishProgress();
        notify(client, title, detail, false);
        client.inGameHud.getChatHud().addMessage(Text.literal("[길안내] " + title + " " + detail));
        sound(client, SoundEvents.BLOCK_AMETHYST_BLOCK_BREAK, .72f, .55f);
    }

    void notify(MinecraftClient client, String title, String label, boolean busy) {
        toast.show(title, label, busy, client.getToastManager().getNotificationDisplayTimeMultiplier());
    }

    ScreenRect renderNotices(DrawContext context) {
        return toast.render(context, MinecraftClient.getInstance());
    }

    private static void sound(MinecraftClient client, SoundEvent event, float pitch, float volume) {
        client.getSoundManager().play(PositionedSoundInstance.master(event, pitch, volume));
    }

    static String dimension(ClientWorld world) {
        return world.getRegistryKey().getValue().toString();
    }

    private boolean canStartSearch(MinecraftClient client) {
        return flightRoute() || client.player.isOnGround() || client.player.isTouchingWater();
    }

    private RouteMode routeModeFor(MinecraftClient client) {
        return allowFlight ? flightModeFor(client) : RouteMode.WALKING;
    }

    static boolean canUseFlight(MinecraftClient client) {
        return flightModeFor(client) != RouteMode.WALKING;
    }

    private static RouteMode flightModeFor(MinecraftClient client) {
        if (client == null || client.interactionManager == null) return RouteMode.WALKING;
        return switch (client.interactionManager.getCurrentGameMode()) {
            case CREATIVE -> RouteMode.CREATIVE_FLIGHT;
            case SPECTATOR -> RouteMode.SPECTATOR_FLIGHT;
            default -> RouteMode.WALKING;
        };
    }

    private Actions abilities(MinecraftClient client, Destination target) {
        var player = client.player;
        GameMode mode = client.interactionManager == null ? null : client.interactionManager.getCurrentGameMode();
        boolean canModify = canEditBlocks(client);
        boolean canPlace = canModify && target.allowPlace();
        boolean canUseBucket = canModify
                && !client.world.getEnvironmentAttributes().getAttributeValue(
                        EnvironmentAttributes.WATER_EVAPORATES_GAMEPLAY, player.getBlockPos());
        boolean countBlocks = canModify && mode != GameMode.CREATIVE;
        int blocks = mode == GameMode.CREATIVE ? Integer.MAX_VALUE : 0;
        int buckets = 0;
        var inventory = player.getInventory();
        if (canUseBucket || countBlocks) {
            for (int slot = 0; slot < inventory.size(); slot++) {
                var stack = inventory.getStack(slot);
                if (canUseBucket && stack.isOf(Items.WATER_BUCKET)) buckets += stack.getCount();
                if (countBlocks && stack.getItem() instanceof BlockItem item
                        && ClientTerrain.stableBuildingBlock(client.world, item.getBlock().getDefaultState(), player.getBlockPos())) {
                    blocks += stack.getCount();
                }
            }
        }
        double multiplier = player.getAttributeValue(EntityAttributes.FALL_DAMAGE_MULTIPLIER);
        boolean fallDamageDisabled = player.getAbilities().invulnerable || singleplayerFallDamageDisabled || multiplier == 0;
        double baseSafeFall = fallDamageDisabled
                ? Double.POSITIVE_INFINITY : Math.max(0, player.getAttributeValue(EntityAttributes.SAFE_FALL_DISTANCE));
        // Vanilla rounds damage down after adding 1e-6 to the fall distance. Leave room for collision tolerances.
        double safeFall = fallDamageDisabled ? baseSafeFall
                : Math.max(0, baseSafeFall + 1 / multiplier - FALL_DISTANCE_MARGIN);
        double riskyFall = allowRiskyFall
                ? baseSafeFall + Math.ceil(player.getHealth() + player.getAbsorptionAmount()) / Math.max(multiplier, 1e-6) - 1e-4
                : 0;
        return new Actions(canModify && target.allowBreak(), canPlace, true,
                true, blocks, buckets, safeFall, Math.max(0, riskyFall));
    }

    private static boolean canEditBlocks(MinecraftClient client) {
        GameMode mode = client.interactionManager == null ? null : client.interactionManager.getCurrentGameMode();
        return mode == GameMode.SURVIVAL || mode == GameMode.CREATIVE;
    }

    private void refreshFallRule(MinecraftClient client) {
        if (client.getServer() == null) return;
        var server = client.getServer();
        var currentWorld = world;
        var key = currentWorld.getRegistryKey();
        server.execute(() -> {
            var serverWorld = server.getWorld(key);
            boolean disabled = serverWorld != null && !serverWorld.getGameRules().getValue(GameRules.FALL_DAMAGE);
            client.execute(() -> {
                if (world == currentWorld && client.getServer() == server) singleplayerFallDamageDisabled = disabled;
            });
        });
    }

    private static Vec feet(MinecraftClient client) {
        return new Vec(client.player.getX(), client.player.getY(), client.player.getZ());
    }

    private static double distanceSquared(Vec a, Vec b) {
        double x = a.x() - b.x(), y = a.y() - b.y(), z = a.z() - b.z();
        return x * x + y * y + z * z;
    }

    private static double distanceToSegment(Vec point, Vec a, Vec b) {
        return distanceSquared(point, closestOnSegment(point, a, b));
    }

    private static Vec closestOnSegment(Vec point, Vec a, Vec b) {
        double x = b.x() - a.x(), y = b.y() - a.y(), z = b.z() - a.z();
        double length = x * x + y * y + z * z;
        if (length == 0) return a;
        double fraction = ((point.x() - a.x()) * x + (point.y() - a.y()) * y + (point.z() - a.z()) * z) / length;
        if (fraction <= 0) return a;
        if (fraction >= 1) return b;
        return new Vec(a.x() + fraction * x, a.y() + fraction * y, a.z() + fraction * z);
    }
}
