package dev.navigation.client;

import dev.navigation.client.mixin.TrapdoorBlockType;
import dev.navigation.common.Wire;
import dev.navigation.path.Pathfinder.Action;
import dev.navigation.path.Pathfinder.ActionType;
import dev.navigation.path.Pathfinder.Box;
import dev.navigation.path.Pathfinder.Cell;
import dev.navigation.path.Pathfinder.Openable;
import dev.navigation.path.Pathfinder.Snapshot;
import dev.navigation.path.Pathfinder.Vec;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FallingBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.StairsBlock;
import net.minecraft.block.StainedGlassPaneBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class ClientTerrain {
    static final Cell UNKNOWN = new Cell(false, false, List.of());
    private static final Cell EMPTY = new Cell(true, false, List.of());
    private static final Cell SOLID = new Cell(true, false, List.of(new Box(0, 0, 0, 1, 1, 1)));
    private static final Cell HAZARD = new Cell(true, true, List.of());
    static final int BASE_SEARCH_CHUNKS = 12;
    private static final int CHUNK_AREA = 16 * 16;
    private static final byte REMOVABLE = 1, OPEN = 2, SUPPORT = 4, WATER = 8;

    record Section(int x, int y, int z) {}
    enum ActionState { PENDING, SATISFIED, INVALID }

    private record CapturedOpening(Openable opened, Cell lowerClosed, Cell upperClosed) {}

    private static final class Column {
        private static final byte FULL_CUBE = 1;
        private static final byte UNSAFE = 2;
        private static final byte CUSTOM_SHAPE = 3;

        private final byte[] kinds;
        private final Map<Integer, Cell> shapes = new HashMap<>();

        Column(int height) {
            kinds = new byte[height * CHUNK_AREA];
        }

        void add(int index, Cell cell, byte actionFlags) {
            byte kind = cell == EMPTY ? 0 : cell == SOLID ? FULL_CUBE : cell == HAZARD ? UNSAFE : CUSTOM_SHAPE;
            kinds[index] = (byte) (kind | actionFlags << 2);
            if (kind == CUSTOM_SHAPE) {
                shapes.put(index, cell);
            }
        }

        Cell get(int index) {
            return switch (kinds[index] & 3) {
                case FULL_CUBE -> SOLID;
                case UNSAFE -> HAZARD;
                case CUSTOM_SHAPE -> shapes.get(index);
                default -> EMPTY;
            };
        }

        boolean allows(int index, byte flag) {
            return ((kinds[index] >> 2) & flag) != 0;
        }
    }

    static final class Capture implements Snapshot {
        private final int originChunkX, originChunkZ;
        private final int chunkX, chunkZ, chunkWidth, y, height;
        private final Column[] columns;
        private final boolean goalWithinBaseRange;
        private final int worldBottom;
        private final int worldTop;
        private final boolean captureBreakability;
        private final Set<Section> missing = new LinkedHashSet<>();
        private final Set<Section> usedRemote = new LinkedHashSet<>();
        private final Map<Section, List<Cell>> capturedRemote = new HashMap<>();
        private final Long2ObjectOpenHashMap<CapturedOpening> openables = new Long2ObjectOpenHashMap<>();
        private final BlockPos.Mutable pos = new BlockPos.Mutable();
        private int column;
        private int index;

        Capture(ClientWorld world, Vec feet, int goalX, int goalY, int goalZ, int size, int renderChunks,
                boolean captureBreakability) {
            int fx = floor(feet.x()), fy = floor(feet.y()), fz = floor(feet.z());
            worldBottom = world.getBottomY();
            worldTop = (world.getTopY() - 1);
            this.captureBreakability = captureBreakability;
            int radius = Math.max(renderChunks, BASE_SEARCH_CHUNKS);
            originChunkX = fx >> 4;
            originChunkZ = fz >> 4;
            chunkX = originChunkX - radius;
            chunkZ = originChunkZ - radius;
            chunkWidth = 1 + radius * 2;
            columns = new Column[chunkWidth * chunkWidth];
            goalWithinBaseRange = Math.abs((goalX >> 4) - originChunkX) <= BASE_SEARCH_CHUNKS
                    && Math.abs((goalZ >> 4) - originChunkZ) <= BASE_SEARCH_CHUNKS;
            int searchY = goalWithinBaseRange ? goalY : MathHelper.clamp(goalY, fy - 32, fy + 32);
            int extra = Math.min(12, size / 2 + 4);
            y = MathHelper.clamp(Math.min(fy, searchY) - extra, worldBottom, worldTop);
            int top = Math.min(worldTop, Math.max(fy, searchY) + extra);
            height = Math.max(1, top - y + 1);
        }

        boolean goalWithinBaseRange() {
            return goalWithinBaseRange;
        }

        boolean advance(ClientWorld world, Map<Section, List<Cell>> remote) {
            long deadline = System.nanoTime() + 2_500_000L;
            while (column < columns.length && System.nanoTime() < deadline) {
                int cx = chunkX + column % chunkWidth, cz = chunkZ + column / chunkWidth;
                WorldChunk loaded = chunk(world, cx, cz);
                if (loaded == null) {
                    columns[column] = null;
                    captureRemote(cx, cz, remote);
                } else {
                    if (columns[column] == null) columns[column] = new Column(height);
                    Column cells = columns[column];
                    int columnSize = height * CHUNK_AREA;
                    while (index < columnSize) {
                        if ((index & 127) == 0 && System.nanoTime() >= deadline) return false;
                        int by = y + index / CHUNK_AREA;
                        if ((index & (CHUNK_AREA - 1)) == 0
                                && loaded.getSectionArray()[(by >> 4) - (worldBottom >> 4)].isEmpty()) {
                            int end = Math.min(columnSize, index + (16 - (by & 15)) * CHUNK_AREA);
                            Arrays.fill(cells.kinds, index, end, (byte) (OPEN << 2));
                            index = end;
                            continue;
                        }
                        int bx = (cx << 4) + (index & 15);
                        int bz = (cz << 4) + ((index >> 4) & 15);
                        pos.set(bx, by, bz);
                        var state = loaded.getBlockState(pos);
                        Cell cell = read(world, state, pos);
                        cells.add(index, cell, actionFlags(world, state, pos, cell, captureBreakability));
                        captureOpening(world, loaded, state, cell);
                        index++;
                    }
                }
                column++;
                index = 0;
            }
            return column == columns.length;
        }

        private void captureRemote(int cx, int cz, Map<Section, List<Cell>> remote) {
            for (int cy = y >> 4; cy <= (y + height - 1) >> 4; cy++) {
                Section section = new Section(cx, cy, cz);
                List<Cell> stored = remote.get(section);
                if (stored == null) {
                    missing.add(section);
                } else {
                    usedRemote.add(section);
                    capturedRemote.put(section, stored);
                }
            }
        }

        private void captureOpening(ClientWorld world, WorldChunk loaded, BlockState state, Cell cell) {
            if (cell.hazardous() || !handOpenable(state) || state.get(Properties.OPEN)) return;
            if (state.getBlock() instanceof DoorBlock) {
                if (state.get(DoorBlock.HALF) != DoubleBlockHalf.LOWER || pos.getY() + 1 >= y + height) return;
                BlockPos upperPos = pos.up();
                BlockState upper = loaded.getBlockState(upperPos);
                if (!matchingDoorHalves(state, upper) || upper.get(Properties.OPEN)) return;
                Cell upperClosed = read(world, upper, upperPos);
                Cell lowerOpen = read(world, state.with(Properties.OPEN, true), pos);
                Cell upperOpen = read(world, upper.with(Properties.OPEN, true), upperPos);
                if (!upperClosed.hazardous() && !lowerOpen.hazardous() && !upperOpen.hazardous()) {
                    openables.put(pos.asLong(), new CapturedOpening(new Openable(lowerOpen, upperOpen), cell, upperClosed));
                }
            } else {
                Cell opened = read(world, state.with(Properties.OPEN, true), pos);
                if (!opened.hazardous()) openables.put(pos.asLong(), new CapturedOpening(new Openable(opened, null), cell, null));
            }
        }

        Set<Section> missing() {
            return Set.copyOf(missing);
        }

        boolean remoteInvalid(Set<Section> available) {
            return !available.containsAll(usedRemote);
        }

        boolean centeredOn(Vec position) {
            return (floor(position.x()) >> 4) == originChunkX && (floor(position.z()) >> 4) == originChunkZ;
        }

        boolean coversChunk(int cx, int cz) {
            return cx >= chunkX && cx - chunkX < chunkWidth && cz >= chunkZ && cz - chunkZ < chunkWidth;
        }

        boolean matchesBlock(ClientWorld world, BlockPos pos, BlockState state) {
            int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
            if (by < y || by - y >= height || !coversChunk(bx >> 4, bz >> 4)) return true;
            Cell current = read(world, state, pos);
            if (!cell(bx, by, bz).equals(current)) return false;
            byte flags = actionFlags(world, state, pos, current, captureBreakability);
            return breakable(bx, by, bz) == ((flags & REMOVABLE) != 0)
                    && placeable(bx, by, bz) == ((flags & OPEN) != 0)
                    && attachment(bx, by, bz) == ((flags & SUPPORT) != 0)
                    && water(bx, by, bz) == ((flags & WATER) != 0);
        }

        @Override
        public Cell cell(int bx, int by, int bz) {
            if (by < worldBottom || by > worldTop) return HAZARD;
            int cx = bx >> 4, cz = bz >> 4;
            int dx = cx - chunkX, dy = by - y, dz = cz - chunkZ;
            if (dx < 0 || dx >= chunkWidth || dy < 0 || dy >= height || dz < 0 || dz >= chunkWidth) return UNKNOWN;
            Column cells = columns[dz * chunkWidth + dx];
            if (cells != null) return cells.get(dy * CHUNK_AREA + (bz & 15) * 16 + (bx & 15));
            List<Cell> stored = capturedRemote.get(new Section(cx, by >> 4, cz));
            return stored == null ? UNKNOWN : stored.get(sectionIndex(bx, by, bz));
        }

        @Override public boolean breakable(int x, int y, int z) { return allows(x, y, z, REMOVABLE); }
        @Override public boolean placeable(int x, int y, int z) { return allows(x, y, z, OPEN); }
        @Override public boolean attachment(int x, int y, int z) { return allows(x, y, z, SUPPORT); }
        @Override public boolean water(int x, int y, int z) { return allows(x, y, z, WATER); }
        @Override public boolean hasOpenables() { return !openables.isEmpty(); }

        @Override
        public Openable openableAt(int x, int y, int z) {
            var door = openables.get(BlockPos.asLong(x, y, z));
            if (door == null || !cell(x, y, z).equals(door.lowerClosed())
                    || door.upperClosed() != null && !cell(x, y + 1, z).equals(door.upperClosed())) return null;
            return door.opened();
        }

        private boolean allows(int bx, int by, int bz, byte flag) {
            int dx = (bx >> 4) - chunkX, dy = by - y, dz = (bz >> 4) - chunkZ;
            if (dx < 0 || dx >= chunkWidth || dy < 0 || dy >= height || dz < 0 || dz >= chunkWidth) return false;
            Column cells = columns[dz * chunkWidth + dx];
            return cells != null && cells.allows(dy * CHUNK_AREA + (bz & 15) * 16 + (bx & 15), flag);
        }
    }

    static Cell live(ClientWorld world, Map<Section, List<Cell>> remote, BlockPos.Mutable pos, int x, int y, int z) {
        if (y < world.getBottomY() || y > (world.getTopY() - 1)) return HAZARD;
        WorldChunk chunk = chunk(world, x >> 4, z >> 4);
        if (chunk != null) return read(world, chunk.getBlockState(pos.set(x, y, z)), pos);
        var stored = remote.get(new Section(x >> 4, y >> 4, z >> 4));
        return stored == null ? UNKNOWN : stored.get(sectionIndex(x, y, z));
    }

    static boolean stableBuildingBlock(ClientWorld world, BlockState state, BlockPos pos) {
        return !(state.getBlock() instanceof FallingBlock) && !state.hasBlockEntity()
                && read(world, state, pos) == SOLID;
    }

    static ActionState actionState(ClientWorld world, Action action) {
        var pos = new BlockPos(action.x(), action.y(), action.z());
        WorldChunk loaded = chunk(world, action.x() >> 4, action.z() >> 4);
        if (loaded == null) return ActionState.INVALID;
        var state = loaded.getBlockState(pos);
        byte flags = action.type() == ActionType.OPEN_DOOR ? 0
                : actionFlags(world, state, pos, read(world, state, pos), action.type() == ActionType.BREAK);
        return switch (action.type()) {
            case BREAK -> actionState(flags, OPEN, REMOVABLE);
            case PLACE -> actionState(flags, SUPPORT, OPEN);
            case WATER_BUCKET -> actionState(flags, WATER, OPEN);
            case WATER_LANDING -> (flags & WATER) != 0 ? ActionState.SATISFIED : ActionState.INVALID;
            case SAFE_DROP, RISKY_DROP -> ActionState.SATISFIED;
            case OPEN_DOOR -> openingState(loaded, pos, state);
        };
    }

    private static ActionState openingState(WorldChunk loaded, BlockPos pos, BlockState state) {
        if (!handOpenable(state) || !state.getFluidState().isEmpty()) return ActionState.INVALID;
        if (state.getBlock() instanceof DoorBlock) {
            BlockState upper = loaded.getBlockState(pos.up());
            if (!matchingDoorHalves(state, upper)) return ActionState.INVALID;
            if (!upper.get(Properties.OPEN)) return ActionState.PENDING;
        }
        return state.get(Properties.OPEN) ? ActionState.SATISFIED : ActionState.PENDING;
    }

    private static boolean handOpenable(BlockState state) {
        if (state.getBlock() instanceof DoorBlock) return DoorBlock.canOpenByHand(state);
        if (state.getBlock() instanceof TrapdoorBlock trapdoor) {
            return ((TrapdoorBlockType) trapdoor).navigation$getBlockSetType().canOpenByHand();
        }
        return state.getBlock() instanceof FenceGateBlock;
    }

    private static boolean matchingDoorHalves(BlockState lower, BlockState upper) {
        return lower.get(DoorBlock.HALF) == DoubleBlockHalf.LOWER && upper.isOf(lower.getBlock())
                && lower.with(DoorBlock.HALF, DoubleBlockHalf.UPPER).with(Properties.OPEN, false)
                        .equals(upper.with(Properties.OPEN, false));
    }

    static boolean sourceWater(ClientWorld world, BlockPos pos) {
        WorldChunk loaded = chunk(world, pos.getX() >> 4, pos.getZ() >> 4);
        if (loaded == null) return false;
        var state = loaded.getBlockState(pos);
        return state.isOf(Blocks.WATER) && state.getFluidState().isStill();
    }

    private static ActionState actionState(byte flags, byte complete, byte pending) {
        if ((flags & complete) != 0) return ActionState.SATISFIED;
        return (flags & pending) != 0 ? ActionState.PENDING : ActionState.INVALID;
    }

    private static WorldChunk chunk(ClientWorld world, int x, int z) {
        return world.getChunkManager().getChunk(x, z, ChunkStatus.FULL, false);
    }

    private static int sectionIndex(int x, int y, int z) {
        return ((y & 15) * 16 + (z & 15)) * 16 + (x & 15);
    }

    private static byte actionFlags(ClientWorld world, BlockState state, BlockPos pos, Cell cell, boolean captureBreakability) {
        if (state.isAir() || cell == EMPTY && state.isReplaceable()) return OPEN;
        if (state.isOf(Blocks.WATER) && state.getFluidState().isStill()) return WATER;
        if (state.getBlock() instanceof FallingBlock) return 0;
        byte flags = cell == SOLID ? SUPPORT : 0;
        if (captureBreakability && (cell == SOLID || !cell.hazardous() && !cell.boxes().isEmpty()
                && (state.isOf(Blocks.GLASS_PANE) || state.getBlock() instanceof StainedGlassPaneBlock
                || state.getBlock() instanceof SlabBlock || state.getBlock() instanceof StairsBlock))
                && !state.hasBlockEntity() && state.getHardness(world, pos) >= 0) {
            flags |= REMOVABLE;
        }
        return flags;
    }

    private static Cell read(ClientWorld world, BlockState state, BlockPos pos) {
        if (state.isAir()) return EMPTY;
        if (!state.getFluidState().isEmpty() || state.isOf(Blocks.POWDER_SNOW) || state.isOf(Blocks.CACTUS)
                || state.isOf(Blocks.MAGMA_BLOCK) || state.isOf(Blocks.FIRE) || state.isOf(Blocks.SOUL_FIRE)
                || state.isOf(Blocks.CAMPFIRE) || state.isOf(Blocks.SOUL_CAMPFIRE) || state.isOf(Blocks.SWEET_BERRY_BUSH)
                || state.isOf(Blocks.WITHER_ROSE) || state.isOf(Blocks.POINTED_DRIPSTONE) || state.isOf(Blocks.COBWEB)
                || state.isOf(Blocks.NETHER_PORTAL) || state.isOf(Blocks.END_PORTAL) || state.isOf(Blocks.END_GATEWAY)
                || state.isOf(Blocks.SCAFFOLDING) || state.isOf(Blocks.MOVING_PISTON)) return HAZARD;
        if (state.isFullCube(world, pos)) return SOLID;
        var shape = state.getCollisionShape(world, pos);
        if (shape.isEmpty()) return EMPTY;
        var boxes = new ArrayList<Box>();
        for (var box : shape.getBoundingBoxes()) {
            if (box.minX < 0 || box.minY < 0 || box.minZ < 0 || box.maxX > 1 || box.maxY > 1.5 || box.maxZ > 1) return HAZARD;
            boxes.add(new Box(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ));
        }
        return new Cell(true, false, List.copyOf(boxes));
    }

    static List<Cell> decode(String packed) {
        return Wire.unpackSection(packed).stream().map(cell -> new Cell(cell.known(), cell.hazardous(),
                cell.boxes().stream().map(box -> new Box(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())).toList())).toList();
    }

    static int floor(double value) {
        return (int) Math.floor(value);
    }
}
