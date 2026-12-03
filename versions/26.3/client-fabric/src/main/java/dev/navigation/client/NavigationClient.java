package dev.navigation.client;

import dev.navigation.common.NavigationData;
import dev.navigation.common.NavigationData.Destination;
import dev.navigation.common.NavigationData.Snapshot;
import dev.navigation.common.Wire;
import dev.navigation.fabric.NavigationPayload;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.HitResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import com.mojang.blaze3d.platform.InputConstants;

public final class NavigationClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Navigation Client");
    static final Identifier DEFAULT_MAP_ITEM = Identifier.withDefaultNamespace("recovery_compass");
    private final NavigationController route = new NavigationController();
    private final ClientAssets assets = new ClientAssets();
    private Wire.State state;
    private LocalDestinations local;
    private KeyMapping open;
    private Identifier quickItem = DEFAULT_MAP_ITEM;
    private int tick;
    private int nextHello;
    private String lastActiveId;
    private MapScreen requestedScreen;
    private long saveSequence;
    private PendingSave pendingSave;

    private enum MapScreen { VIEW, EDIT }
    private record PendingSave(long requestId, int deadline, NavigationScreen screen) {}

    @Override
    public void onInitializeClient() {
        loadQuickItem();
        NavigationPayload.register();
        ClientPlayNetworking.registerGlobalReceiver(NavigationPayload.ID, (payload, context) ->
                context.client().execute(() -> receive(context.client(), payload.bytes())));
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> client.execute(() -> {
            reset(client);
            nextHello = tick;
        }));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> reset(client)));
        open = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.navigation.open", InputConstants.KEY_GRAVE, KeyMapping.Category.MISC));
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> MapKeyMigration.migrate(open.saveString(), () -> {
            open.setKey(open.getDefaultKey());
            KeyMapping.resetMapping();
            client.options.save();
        }));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientChunkEvents.CHUNK_LOAD.register((world, chunk) -> route.chunkLoaded(world, chunk.getPos().x(), chunk.getPos().z()));
        ClientChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> route.chunkChanged(world, chunk.getPos().x(), chunk.getPos().z()));
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> NavigationRenderer.renderMeshes(context, route));
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT, Identifier.fromNamespaceAndPath("navigation", "toasts"),
                (context, ticks) -> NavigationRenderer.renderName(context, route, route.renderNotices(context)));
        UseItemCallback.EVENT.register((player, world, hand) -> {
            Minecraft client = Minecraft.getInstance();
            if (client.hitResult != null && client.hitResult.getType() == HitResult.Type.MISS
                    && tryQuickOpen(client, player, world, hand)) {
                return InteractionResult.CONSUME;
            }
            return InteractionResult.PASS;
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (tryQuickOpen(Minecraft.getInstance(), player, world, hand)) {
                // Fabric sends a block-use packet for accepted results. FAIL also stops the vanilla item-use fallback.
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(literal("nav")
                .executes(context -> requestScreen(MapScreen.VIEW))
                .then(literal("edit").executes(context -> requestScreen(MapScreen.EDIT)))
                .then(literal("item").executes(context -> bindQuickItem(context.getSource(), false))
                        .then(literal("clear").executes(context -> bindQuickItem(context.getSource(), true))))
                .then(literal("reload").executes(context -> {
                    Minecraft client = context.getSource().getClient();
                    if (state != null && client.getConnection() != null) {
                        client.getConnection().sendCommand("navigation:nav reload");
                    } else if (client.getSingleplayerServer() != null) {
                        local = null;
                        assets.clear(client);
                        route.stop(client);
                        context.getSource().sendFeedback(Component.literal("지도를 다시 열면 월드의 길안내 데이터를 불러옵니다."));
                    } else {
                        context.getSource().sendError(Component.literal("이 서버의 길안내 서비스에 연결되지 않았습니다."));
                        return 0;
                    }
                    return 1;
                }))
                .then(literal("stop").executes(context -> { route.stop(context.getSource().getClient()); return 1; }))
                .then(literal("debug").executes(context -> {
                    boolean enabled = route.toggleDebug();
                    context.getSource().sendFeedback(Component.literal(enabled ? "길찾기 디버그 표시 켜짐" : "길찾기 디버그 표시 꺼짐"));
                    return 1;
                }))
                .then(literal("status").executes(context -> {
                    var destination = route.destination();
                    context.getSource().sendFeedback(Component.literal(destination == null ? "안내 중인 목적지가 없습니다." : "안내 중 · " + destination.name()));
                    return 1;
                }))));
    }

    private int requestScreen(MapScreen screen) {
        // ChatScreen dismisses the current screen after sending a command.
        requestedScreen = screen;
        return 1;
    }

    private boolean tryQuickOpen(Minecraft client, Player player, Level world, InteractionHand hand) {
        if (!world.isClientSide() || player.isSpectator() || hand != InteractionHand.MAIN_HAND || quickItem == null
                || client.player != player || NavigationGameClient.screen(client) != null || (state == null && !hasLocalMap(client))) {
            return false;
        }
        var stack = player.getMainHandItem();
        if (stack.isEmpty() || !quickItem.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()))) {
            return false;
        }
        requestScreen(MapScreen.VIEW);
        return true;
    }

    private int bindQuickItem(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, boolean clear) {
        var stack = source.getPlayer().getMainHandItem();
        if (!clear && stack.isEmpty()) {
            source.sendError(Component.literal("지도를 열 때 쓸 아이템을 주 손에 들어 주세요."));
            return 0;
        }
        Identifier next = clear ? null : BuiltInRegistries.ITEM.getKey(stack.getItem());
        Path file = quickItemFile();
        try {
            Files.createDirectories(file.getParent());
            Path temporary = Files.createTempFile(file.getParent(), "navigation-item-", ".tmp");
            try {
                Files.writeString(temporary, next == null ? "" : next.toString());
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            quickItem = next;
            source.sendFeedback(Component.literal(clear ? "지도 빠른 열기를 해제했습니다."
                    : stack.getHoverName().getString() + "을(를) 주 손에 들고 블록이나 허공을 우클릭하면 지도가 열립니다."));
            return 1;
        } catch (IOException ex) {
            LOGGER.warn("Could not save quick-open item", ex);
            source.sendError(Component.literal("지도 빠른 열기 설정을 저장할 수 없습니다."));
            return 0;
        }
    }

    private void loadQuickItem() {
        Path file = quickItemFile();
        try {
            if (Files.isRegularFile(file) && Files.size(file) <= 512) {
                String saved = Files.readString(file).strip();
                quickItem = saved.isEmpty() ? null : Identifier.tryParse(saved);
            }
        } catch (IOException ex) {
            LOGGER.warn("Could not load quick-open item", ex);
        }
    }

    private static Path quickItemFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("navigation-quick-item.txt");
    }

    private static boolean hasLocalMap(Minecraft client) {
        return client.getSingleplayerServer() != null && !FabricLoader.getInstance().isModLoaded("navigation-server-fabric");
    }
    private void tick(Minecraft client) {
        tick++;
        if (client.player == null) return;
        if (state == null && tick >= nextHello) {
            nextHello = tick + 40;
            send("HELLO", null);
        }
        if (pendingSave != null && tick >= pendingSave.deadline()) {
            var expired = pendingSave;
            pendingSave = null;
            if (NavigationGameClient.screen(client) == expired.screen() && state != null) {
                expired.screen().onSaveResult(false, "저장 응답 시간이 초과되었습니다. 서버 내용을 확인하세요.", state.snapshot());
            }
            send("HELLO", null);
        }
        route.tick(client, state != null && state.remote(), request -> send("WORLD_QUERY", request));
        if (state != null) assets.tick(tick, name -> send("ASSET_REQUEST", new Wire.AssetRequest(name)));
        syncActive(client);
        if (requestedScreen != null) {
            MapScreen screen = requestedScreen;
            requestedScreen = null;
            open(client, screen == MapScreen.EDIT);
        }
        while (open.consumeClick()) {
            if (NavigationGameClient.screen(client) == null) open(client, false);
        }
    }

    private void syncActive(Minecraft client) {
        String id = route.destination() == null ? null : route.destination().id();
        if (!java.util.Objects.equals(lastActiveId, id)) {
            lastActiveId = id;
            if (NavigationGameClient.screen(client) instanceof NavigationScreen screen) screen.setActiveDestination(id);
        }
        if (NavigationGameClient.screen(client) instanceof NavigationScreen screen) screen.setEstimatedRouteDistance(route.estimatedRouteDistance());
    }

    private void open(Minecraft client, boolean edit) {
        if (client.player == null) return;
        Snapshot snapshot;
        List<String> backgrounds;
        if (state != null) {
            if (edit && !state.editing()) {
                client.player.sendSystemMessage(Component.literal("목적지를 편집할 권한이 없습니다."));
                return;
            }
            snapshot = state.snapshot();
            backgrounds = state.backgrounds();
        } else if (hasLocalMap(client)) {
            if (local == null) local = new LocalDestinations(client.getSingleplayerServer().getWorldPath(LevelResource.ROOT).resolve("navigation"));
            snapshot = local.snapshot;
            backgrounds = local.backgrounds();
        } else {
            send("HELLO", null);
            client.player.sendSystemMessage(Component.literal("이 서버의 길안내 서비스에 연결되지 않았습니다."));
            return;
        }
        boolean serverBacked = state != null;
        LocalDestinations openedLocal = local;
        var screen = new NavigationScreen(snapshot, edit,
                (destination, allowDamage, allowFlight) -> route.start(client, destination, allowDamage, allowFlight),
                () -> route.stop(client), (revision, draft) -> {
                    if (serverBacked != (state != null) || (!serverBacked && openedLocal != local)) {
                        saveReply(client, false, "데이터 원본이 변경되었습니다. 지도를 다시 여세요.", draft);
                    } else save(client, revision, draft);
                }, name -> {
            if (state != null) {
                if (state.backgrounds().contains(name)) assets.request(name);
            } else if (local != null) {
                assets.local(client, local.root.resolve("backgrounds"), name);
            }
            return assets.get(name);
        }, backgrounds);
        screen.setActiveDestination(route.destination() == null ? null : route.destination().id());
        NavigationGameClient.setScreen(client, screen);
    }

    private void save(Minecraft client, long revision, Snapshot draft) {
        try {
            NavigationData.validate(draft);
            if (state != null && state.editing() && NavigationGameClient.screen(client) instanceof NavigationScreen screen) {
                if (pendingSave != null) {
                    saveReply(client, false, "이전 저장 요청의 결과를 기다리는 중입니다.", state.snapshot());
                    return;
                }
                long id = ++saveSequence;
                if (send("COMMIT", new Wire.Commit(id, revision, draft))) {
                    pendingSave = new PendingSave(id, tick + 200, screen);
                } else {
                    saveReply(client, false, "서버와 통신할 수 없습니다.", state.snapshot());
                }
            } else if (state == null && local != null) {
                local.save(revision, draft);
                reconcileRoute(client, local.snapshot);
                saveReply(client, true, "목적지 설정을 저장했습니다.", local.snapshot);
            } else {
                saveReply(client, false, "목적지를 편집할 권한이 없습니다.", state == null ? draft : state.snapshot());
            }
        } catch (RuntimeException | IOException ex) {
            Snapshot current = state != null ? state.snapshot() : local != null ? local.snapshot : draft;
            saveReply(client, false, ex instanceof IOException ? "목적지 파일을 저장할 수 없습니다." : ex.getMessage(), current);
        }
    }

    private void receive(Minecraft client, byte[] bytes) {
        if (client.getConnection() == null) return;
        try {
            Wire.Message message = Wire.decode(bytes);
            switch (message.type()) {
                case "STATE" -> applyState(client, Wire.read(message, Wire.State.class));
                case "REPLY" -> {
                    Wire.Reply reply = Wire.read(message, Wire.Reply.class);
                    if (reply.state() != null) applyState(client, reply.state());
                    if (pendingSave != null && reply.requestId() == pendingSave.requestId()) {
                        PendingSave finished = pendingSave;
                        pendingSave = null;
                        if (state != null && NavigationGameClient.screen(client) == finished.screen()) {
                            finished.screen().onSaveResult(reply.success(), reply.message(), state.snapshot());
                        }
                    }
                }
                case "ASSET_PART" -> { if (state != null) assets.accept(client, Wire.read(message, Wire.AssetPart.class), tick); }
                case "WORLD_SECTION" -> { if (state != null && state.remote()) route.remoteReceived(client, Wire.read(message, Wire.WorldSection.class)); }
                case "WORLD_DENIED" -> route.remoteDenied(Wire.read(message, Wire.WorldDenied.class));
                default -> { }
            }
        } catch (RuntimeException ex) {
            LOGGER.debug("Ignored invalid navigation message", ex);
        }
    }

    private void applyState(Minecraft client, Wire.State incoming) {
        NavigationData.validate(incoming.snapshot());
        if (incoming.backgrounds() == null || incoming.backgrounds().size() > 256
                || incoming.backgrounds().stream().anyMatch(name -> !NavigationData.validBackground(name))) return;
        if (state == null && local != null) {
            if (NavigationGameClient.screen(client) instanceof NavigationScreen) NavigationGameClient.setScreen(client, null);
            route.stop(client);
            local = null;
        }
        if (state == null || state.snapshot().revision() != incoming.snapshot().revision()
                || state.editing() != incoming.editing() || !state.backgrounds().equals(incoming.backgrounds())) {
            assets.setCatalog(client, incoming.backgrounds(), incoming.snapshot().pages());
            route.invalidateRemote(client);
        } else if (state.remote() != incoming.remote()) {
            route.invalidateRemote(client);
        }
        state = incoming;
        reconcileRoute(client, state.snapshot());
        if (NavigationGameClient.screen(client) instanceof NavigationScreen screen) {
            if (screen.editing() && !state.editing()) {
                NavigationGameClient.setScreen(client, null);
                route.notify(client, "편집 권한이 변경되었습니다", "", false);
            } else {
                screen.onServerSnapshot(state.snapshot(), state.backgrounds());
            }
        }
    }

    private void reconcileRoute(Minecraft client, Snapshot snapshot) {
        Destination current = route.destination();
        if (current == null) return;
        Destination updated = snapshot.destinations().stream().filter(item -> item.id().equals(current.id())).findFirst().orElse(null);
        if (updated == null) route.stop(client);
        else if (updated.x() != current.x() || updated.y() != current.y() || updated.z() != current.z()
                || !updated.dimension().equals(current.dimension()) || updated.arrivalSize() != current.arrivalSize()) {
            route.start(client, updated, route.riskyFallEnabled(), route.flightEnabled());
        }
    }

    private static boolean send(String type, Object value) {
        if (!ClientPlayNetworking.canSend(NavigationPayload.ID)) return false;
        ClientPlayNetworking.send(new NavigationPayload(Wire.encode(type, value)));
        return true;
    }

    private static void saveReply(Minecraft client, boolean success, String detail, Snapshot current) {
        if (NavigationGameClient.screen(client) instanceof NavigationScreen screen) screen.onSaveResult(success, detail, current);
    }

    private void reset(Minecraft client) {
        route.disconnect(client);
        assets.clear(client);
        state = null;
        local = null;
        requestedScreen = null;
        pendingSave = null;
        lastActiveId = null;
    }

    private static final class LocalDestinations {
        final Path root;
        final Path file;
        Snapshot snapshot = NavigationData.empty();
        boolean loadFailed;

        LocalDestinations(Path root) {
            this.root = root;
            file = root.resolve("destinations.json");
            if (Files.isRegularFile(file)) {
                try {
                    if (Files.size(file) > 1_000_000) throw new IOException("목적지 파일이 너무 큽니다.");
                    Snapshot loaded = Wire.GSON.fromJson(Files.readString(file), Snapshot.class);
                    NavigationData.validate(loaded);
                    snapshot = loaded;
                } catch (RuntimeException | IOException ex) {
                    loadFailed = true;
                    LOGGER.warn("Could not load local navigation destinations", ex);
                }
            }
        }

        List<String> backgrounds() {
            try (var files = Files.list(root.resolve("backgrounds"))) {
                return files.filter(path -> Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        .map(path -> path.getFileName().toString()).filter(NavigationData::validBackground).sorted().limit(256).toList();
            } catch (IOException ex) {
                return List.of();
            }
        }

        void save(long revision, Snapshot draft) throws IOException {
            if (loadFailed) throw new IllegalStateException("기존 목적지 파일을 읽을 수 없어 저장을 중단했습니다.");
            if (revision != snapshot.revision()) throw new IllegalArgumentException("목적지 데이터가 변경되었습니다.");
            Snapshot next = new Snapshot(revision + 1, draft.pages(), draft.destinations());
            Files.createDirectories(root.resolve("backgrounds"));
            Path temp = Files.createTempFile(root, "destinations-", ".tmp");
            try {
                Files.writeString(temp, Wire.GSON.toJson(next));
                try {
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                snapshot = next;
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }
}
