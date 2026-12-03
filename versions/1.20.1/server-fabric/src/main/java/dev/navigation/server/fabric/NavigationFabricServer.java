package dev.navigation.server.fabric;

import dev.navigation.common.NavigationData.Destination;
import dev.navigation.common.Wire;
import dev.navigation.common.Wire.TerrainBox;
import dev.navigation.common.Wire.TerrainCell;
import dev.navigation.common.Wire.WorldQuery;
import dev.navigation.fabric.NavigationPayload;
import dev.navigation.server.NavigationServer;
import dev.navigation.server.NavigationServer.Position;
import dev.navigation.server.ServerTerrain;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.fluid.FluidState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.BlockView;
import net.minecraft.world.chunk.WorldChunk;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class NavigationFabricServer implements ModInitializer {
    private static final int EDIT_PERMISSION_LEVEL = 2;
    private static final Set<Block> HAZARDS = Set.of(Blocks.CACTUS, Blocks.CAMPFIRE, Blocks.COBWEB, Blocks.FIRE,
            Blocks.MAGMA_BLOCK, Blocks.POINTED_DRIPSTONE, Blocks.POWDER_SNOW, Blocks.SOUL_CAMPFIRE,
            Blocks.SOUL_FIRE, Blocks.SWEET_BERRY_BUSH, Blocks.WITHER_ROSE, Blocks.SCAFFOLDING,
            Blocks.MOVING_PISTON, Blocks.NETHER_PORTAL, Blocks.END_PORTAL, Blocks.END_GATEWAY);
    private final Map<MinecraftServer, NavigationServer<ServerPlayerEntity>> services = new HashMap<>();

    @Override
    public void onInitialize() {
        var logger = LoggerFactory.getLogger("Navigation");
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            var directory = server.isDedicated()
                    ? FabricLoader.getInstance().getConfigDir().resolve("navigation")
                    : server.getSavePath(WorldSavePath.ROOT).resolve("navigation-server");
            services.put(server, new NavigationServer<>(directory, new FabricPlatform(server), logger::warn));
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            var service = services.remove(server);
            if (service != null) {
                service.close();
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var service = services.get(server);
            if (service != null) {
                service.tick();
            }
        });
        ServerPlayNetworking.registerGlobalReceiver(NavigationPayload.ID, (server, player, handler, buffer, sender) -> {
            byte[] frame = NavigationPayload.copy(buffer);
            server.execute(() -> {
                var service = services.get(server);
                if (service != null && server.getPlayerManager().getPlayer(player.getUuid()) == player) {
                    service.receive(player, frame);
                }
            });
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            var service = services.get(server);
            if (service != null) {
                service.disconnect(handler.player.getUuid());
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) -> {
            dispatcher.register(command("nav"));
            dispatcher.register(command("navigation:nav"));
        });
    }

    private LiteralArgumentBuilder<ServerCommandSource> command(String name) {
        return CommandManager.literal(name).then(CommandManager.literal("reload")
                .requires(source -> source.hasPermissionLevel(EDIT_PERMISSION_LEVEL))
                .executes(context -> reload(context.getSource())));
    }

    private int reload(ServerCommandSource source) {
        var service = services.get(source.getServer());
        if (service == null) {
            source.sendError(Text.literal("길안내 서버 데이터를 아직 사용할 수 없습니다."));
            return 0;
        }
        if (!service.reload(message -> source.sendFeedback(() -> Text.literal(message), false))) {
            return 0;
        }
        source.sendFeedback(() -> Text.literal("길안내 데이터를 다시 불러오는 중입니다."), false);
        return 1;
    }

    private record FabricPlatform(MinecraftServer server) implements NavigationServer.Platform<ServerPlayerEntity> {
        @Override
        public ServerPlayerEntity player(UUID id) {
            return server.getPlayerManager().getPlayer(id);
        }

        @Override
        public UUID id(ServerPlayerEntity player) {
            return player.getUuid();
        }

        @Override
        public boolean canSend(ServerPlayerEntity player) {
            return ServerPlayNetworking.canSend(player, NavigationPayload.ID);
        }

        @Override
        public boolean canEdit(ServerPlayerEntity player) {
            return player.hasPermissionLevel(EDIT_PERMISSION_LEVEL);
        }

        @Override
        public Position position(ServerPlayerEntity player) {
            var block = player.getBlockPos();
            return new Position(dimension(player.getServerWorld()), block.getX(), block.getY(), block.getZ());
        }

        @Override
        public boolean valid(Destination destination) {
            for (var world : server.getWorlds()) {
                if (dimension(world).equals(destination.dimension())) {
                    var position = new BlockPos(destination.x(), destination.y(), destination.z());
                    return world.isInBuildLimit(position) && world.getWorldBorder().contains(position);
                }
            }
            return false;
        }

        @Override
        public List<TerrainCell> loadedSection(ServerPlayerEntity player, WorldQuery query) {
            var world = player.getServerWorld();
            int minX = query.chunkX() * 16;
            int minY = query.sectionY() * 16;
            int minZ = query.chunkZ() * 16;
            if (world.isOutOfHeightLimit(minY) || world.isOutOfHeightLimit(minY + 15)
                    || !world.getWorldBorder().contains(new BlockPos(minX, minY, minZ))
                    || !world.getWorldBorder().contains(new BlockPos(minX + 15, minY, minZ + 15))) {
                return null;
            }
            var chunk = world.getChunkManager().getWorldChunk(query.chunkX(), query.chunkZ());
            if (chunk == null) {
                return null;
            }
            var view = new ShapeView(chunk, query, world.getBottomY(), world.getHeight());
            var position = new BlockPos.Mutable();
            var result = new ArrayList<TerrainCell>(Wire.SECTION_SIZE);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        position.set(minX + x, minY + y, minZ + z);
                        result.add(cell(view, chunk.getBlockState(position), position));
                    }
                }
            }
            return result;
        }

        @Override
        public void send(ServerPlayerEntity player, byte[] frame) {
            ServerPlayNetworking.send(player, NavigationPayload.ID, NavigationPayload.encode(frame));
        }
    }

    private static TerrainCell cell(ShapeView view, BlockState state, BlockPos position) {
        if (state.isAir()) {
            return ServerTerrain.AIR;
        }
        if (!state.getFluidState().isEmpty() || HAZARDS.contains(state.getBlock())) {
            return ServerTerrain.BLOCKED;
        }
        view.incomplete = false;
        var shape = state.getCollisionShape(view, position);
        if (view.incomplete) {
            return ServerTerrain.UNKNOWN;
        }
        if (shape.isEmpty()) {
            return ServerTerrain.AIR;
        }
        var boxes = shape.getBoundingBoxes().stream()
                .map(box -> new TerrainBox(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ)).toList();
        return ServerTerrain.cell(boxes);
    }

    private static String dimension(ServerWorld world) {
        return world.getRegistryKey().getValue().toString();
    }

    private static final class ShapeView implements BlockView {
        private final WorldChunk chunk;
        private final WorldQuery query;
        private final int bottomY;
        private final int height;
        private boolean incomplete;

        ShapeView(WorldChunk chunk, WorldQuery query, int bottomY, int height) {
            this.chunk = chunk;
            this.query = query;
            this.bottomY = bottomY;
            this.height = height;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos position) {
            incomplete = true;
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos position) {
            if (position.getX() >> 4 == query.chunkX()
                    && position.getY() >> 4 == query.sectionY()
                    && position.getZ() >> 4 == query.chunkZ()) {
                return chunk.getBlockState(position);
            }
            incomplete = true;
            return Blocks.AIR.getDefaultState();
        }

        @Override
        public FluidState getFluidState(BlockPos position) {
            return getBlockState(position).getFluidState();
        }

        @Override
        public int getBottomY() {
            return bottomY;
        }

        @Override
        public int getHeight() {
            return height;
        }
    }
}
