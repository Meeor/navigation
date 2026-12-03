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
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class NavigationFabricServer implements ModInitializer {
    private static final Permission EDIT = new Permission.HasCommandLevel(PermissionLevel.GAMEMASTERS);
    private static final Set<Block> HAZARDS = Set.of(Blocks.CACTUS, Blocks.CAMPFIRE, Blocks.COBWEB, Blocks.FIRE,
            Blocks.MAGMA_BLOCK, Blocks.POINTED_DRIPSTONE, Blocks.POWDER_SNOW, Blocks.SOUL_CAMPFIRE,
            Blocks.SOUL_FIRE, Blocks.SWEET_BERRY_BUSH, Blocks.WITHER_ROSE, Blocks.SCAFFOLDING,
            Blocks.MOVING_PISTON, Blocks.NETHER_PORTAL, Blocks.END_PORTAL, Blocks.END_GATEWAY);
    private final Map<MinecraftServer, NavigationServer<ServerPlayer>> services = new HashMap<>();

    @Override
    public void onInitialize() {
        NavigationPayload.register();
        var logger = LoggerFactory.getLogger("Navigation");
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            var directory = server.isDedicatedServer()
                    ? FabricLoader.getInstance().getConfigDir().resolve("navigation")
                    : server.getWorldPath(LevelResource.ROOT).resolve("navigation-server");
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
        ServerPlayNetworking.registerGlobalReceiver(NavigationPayload.ID, (payload, context) -> {
            var service = services.get(context.server());
            if (service != null) {
                service.receive(context.player(), payload.bytes());
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            var service = services.get(server);
            if (service != null) {
                service.disconnect(handler.player.getUUID());
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) -> {
            dispatcher.register(command("nav"));
            dispatcher.register(command("navigation:nav"));
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> command(String name) {
        return Commands.literal(name).then(Commands.literal("reload")
                .requires(source -> source.permissions().hasPermission(EDIT))
                .executes(context -> reload(context.getSource())));
    }

    private int reload(CommandSourceStack source) {
        var service = services.get(source.getServer());
        if (service == null) {
            source.sendFailure(Component.literal("길안내 서버 데이터를 아직 사용할 수 없습니다."));
            return 0;
        }
        if (!service.reload(message -> source.sendSuccess(() -> Component.literal(message), false))) {
            return 0;
        }
        source.sendSuccess(() -> Component.literal("길안내 데이터를 다시 불러오는 중입니다."), false);
        return 1;
    }

    private record FabricPlatform(MinecraftServer server) implements NavigationServer.Platform<ServerPlayer> {
        @Override
        public ServerPlayer player(UUID id) {
            return server.getPlayerList().getPlayer(id);
        }

        @Override
        public UUID id(ServerPlayer player) {
            return player.getUUID();
        }

        @Override
        public boolean canSend(ServerPlayer player) {
            return ServerPlayNetworking.canSend(player, NavigationPayload.ID);
        }

        @Override
        public boolean canEdit(ServerPlayer player) {
            return player.permissions().hasPermission(EDIT);
        }

        @Override
        public Position position(ServerPlayer player) {
            var block = player.blockPosition();
            return new Position(dimension(player.level()), block.getX(), block.getY(), block.getZ());
        }

        @Override
        public boolean valid(Destination destination) {
            for (var world : server.getAllLevels()) {
                if (dimension(world).equals(destination.dimension())) {
                    var position = new BlockPos(destination.x(), destination.y(), destination.z());
                    return world.isInWorldBounds(position) && world.getWorldBorder().isWithinBounds(position);
                }
            }
            return false;
        }

        @Override
        public List<TerrainCell> loadedSection(ServerPlayer player, WorldQuery query) {
            var world = player.level();
            int minX = query.chunkX() * 16;
            int minY = query.sectionY() * 16;
            int minZ = query.chunkZ() * 16;
            if (!world.isInsideBuildHeight(minY) || !world.isInsideBuildHeight(minY + 15)
                    || !world.getWorldBorder().isWithinBounds(new BlockPos(minX, minY, minZ))
                    || !world.getWorldBorder().isWithinBounds(new BlockPos(minX + 15, minY, minZ + 15))) {
                return null;
            }
            var chunk = world.getChunkSource().getChunkNow(query.chunkX(), query.chunkZ());
            if (chunk == null) {
                return null;
            }
            var view = new ShapeView(chunk, query, world.getMinY(), world.getHeight());
            var position = new BlockPos.MutableBlockPos();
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
        public void send(ServerPlayer player, byte[] frame) {
            ServerPlayNetworking.send(player, new NavigationPayload(frame));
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
        var boxes = shape.toAabbs().stream()
                .map(box -> new TerrainBox(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ)).toList();
        return ServerTerrain.cell(boxes);
    }

    private static String dimension(ServerLevel world) {
        return world.dimension().identifier().toString();
    }

    private static final class ShapeView implements BlockGetter {
        private final LevelChunk chunk;
        private final WorldQuery query;
        private final int bottomY;
        private final int height;
        private boolean incomplete;

        ShapeView(LevelChunk chunk, WorldQuery query, int bottomY, int height) {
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
            return Blocks.AIR.defaultBlockState();
        }

        @Override
        public FluidState getFluidState(BlockPos position) {
            return getBlockState(position).getFluidState();
        }

        @Override
        public int getMinY() {
            return bottomY;
        }

        @Override
        public int getHeight() {
            return height;
        }
    }
}
