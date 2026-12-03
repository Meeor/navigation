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
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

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
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private int column;
        private int index;

        Capture(ClientLevel world, Vec feet, int goalX, int goalY, int goalZ, int size, int renderChunks,
                boolean captureBreakability) {
            int fx = floor(feet.x()), fy = floor(feet.y()), fz = floor(feet.z());
            worldBottom = world.getMinY();
            worldTop = world.getMaxY();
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
            int searchY = goalWithinBaseRange ? goalY : Math.clamp(goalY, fy - 32, fy + 32);
            int extra = Math.min(12, size / 2 + 4);
            y = Math.clamp(Math.min(fy, searchY) - extra, worldBottom, worldTop);
            int top = Math.min(worldTop, Math.max(fy, searchY) + extra);
            height = Math.max(1, top - y + 1);
        }

        boolean goalWithinBaseRange() {
            return goalWithinBaseRange;
        }

        boolean advance(ClientLevel world, Map<Section, List<Cell>> remote) {
            long deadline = System.nanoTime() + 2_500_000L;
            while (column < columns.length && System.nanoTime() < deadline) {
                int cx = chunkX + column % chunkWidth, cz = chunkZ + column / chunkWidth;
                LevelChunk loaded = chunk(world, cx, cz);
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
                                && loaded.getSections()[(by >> 4) - (worldBottom >> 4)].hasOnlyAir()) {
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

        private void captureOpening(ClientLevel world, LevelChunk loaded, BlockState state, Cell cell) {
            if (cell.hazardous() || !handOpenable(state) || state.getValue(BlockStateProperties.OPEN)) return;
            if (state.getBlock() instanceof DoorBlock) {
                if (state.getValue(DoorBlock.HALF) != DoubleBlockHalf.LOWER || pos.getY() + 1 >= y + height) return;
                BlockPos upperPos = pos.above();
                BlockState upper = loaded.getBlockState(upperPos);
                if (!matchingDoorHalves(state, upper) || upper.getValue(BlockStateProperties.OPEN)) return;
                Cell upperClosed = read(world, upper, upperPos);
                Cell lowerOpen = read(world, state.setValue(BlockStateProperties.OPEN, true), pos);
                Cell upperOpen = read(world, upper.setValue(BlockStateProperties.OPEN, true), upperPos);
                if (!upperClosed.hazardous() && !lowerOpen.hazardous() && !upperOpen.hazardous()) {
                    openables.put(pos.asLong(), new CapturedOpening(new Openable(lowerOpen, upperOpen), cell, upperClosed));
                }
            } else {
                Cell opened = read(world, state.setValue(BlockStateProperties.OPEN, true), pos);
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

        boolean matchesBlock(ClientLevel world, BlockPos pos, BlockState state) {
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

    static Cell live(ClientLevel world, Map<Section, List<Cell>> remote, BlockPos.MutableBlockPos pos, int x, int y, int z) {
        if (y < world.getMinY() || y > world.getMaxY()) return HAZARD;
        LevelChunk chunk = chunk(world, x >> 4, z >> 4);
        if (chunk != null) return read(world, chunk.getBlockState(pos.set(x, y, z)), pos);
        var stored = remote.get(new Section(x >> 4, y >> 4, z >> 4));
        return stored == null ? UNKNOWN : stored.get(sectionIndex(x, y, z));
    }

    static boolean stableBuildingBlock(ClientLevel world, BlockState state, BlockPos pos) {
        return !(state.getBlock() instanceof FallingBlock) && !state.hasBlockEntity()
                && read(world, state, pos) == SOLID;
    }

    static ActionState actionState(ClientLevel world, Action action) {
        var pos = new BlockPos(action.x(), action.y(), action.z());
        LevelChunk loaded = chunk(world, action.x() >> 4, action.z() >> 4);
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

    private static ActionState openingState(LevelChunk loaded, BlockPos pos, BlockState state) {
        if (!handOpenable(state) || !state.getFluidState().isEmpty()) return ActionState.INVALID;
        if (state.getBlock() instanceof DoorBlock) {
            BlockState upper = loaded.getBlockState(pos.above());
            if (!matchingDoorHalves(state, upper)) return ActionState.INVALID;
            if (!upper.getValue(BlockStateProperties.OPEN)) return ActionState.PENDING;
        }
        return state.getValue(BlockStateProperties.OPEN) ? ActionState.SATISFIED : ActionState.PENDING;
    }

    private static boolean handOpenable(BlockState state) {
        if (state.getBlock() instanceof DoorBlock) return DoorBlock.isWoodenDoor(state);
        if (state.getBlock() instanceof TrapDoorBlock trapdoor) {
            return ((TrapdoorBlockType) trapdoor).navigation$getBlockSetType().canOpenByHand();
        }
        return state.getBlock() instanceof FenceGateBlock;
    }

    private static boolean matchingDoorHalves(BlockState lower, BlockState upper) {
        return lower.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER && upper.is(lower.getBlock())
                && lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER).setValue(BlockStateProperties.OPEN, false)
                        .equals(upper.setValue(BlockStateProperties.OPEN, false));
    }

    static boolean sourceWater(ClientLevel world, BlockPos pos) {
        LevelChunk loaded = chunk(world, pos.getX() >> 4, pos.getZ() >> 4);
        if (loaded == null) return false;
        var state = loaded.getBlockState(pos);
        return state.is(Blocks.WATER) && state.getFluidState().isSource();
    }

    private static ActionState actionState(byte flags, byte complete, byte pending) {
        if ((flags & complete) != 0) return ActionState.SATISFIED;
        return (flags & pending) != 0 ? ActionState.PENDING : ActionState.INVALID;
    }

    private static LevelChunk chunk(ClientLevel world, int x, int z) {
        return world.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
    }

    private static int sectionIndex(int x, int y, int z) {
        return ((y & 15) * 16 + (z & 15)) * 16 + (x & 15);
    }

    private static byte actionFlags(ClientLevel world, BlockState state, BlockPos pos, Cell cell, boolean captureBreakability) {
        if (state.isAir() || cell == EMPTY && state.canBeReplaced()) return OPEN;
        if (state.is(Blocks.WATER) && state.getFluidState().isSource()) return WATER;
        if (state.getBlock() instanceof FallingBlock) return 0;
        byte flags = cell == SOLID ? SUPPORT : 0;
        if (captureBreakability && (cell == SOLID || !cell.hazardous() && !cell.boxes().isEmpty()
                && (state.is(Blocks.GLASS_PANE) || state.getBlock() instanceof StainedGlassPaneBlock
                || state.getBlock() instanceof SlabBlock || state.getBlock() instanceof StairBlock))
                && !state.hasBlockEntity() && state.getDestroySpeed(world, pos) >= 0) {
            flags |= REMOVABLE;
        }
        return flags;
    }

    private static Cell read(ClientLevel world, BlockState state, BlockPos pos) {
        if (state.isAir()) return EMPTY;
        if (!state.getFluidState().isEmpty() || state.is(Blocks.POWDER_SNOW) || state.is(Blocks.CACTUS)
                || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE)
                || state.is(Blocks.CAMPFIRE) || state.is(Blocks.SOUL_CAMPFIRE) || state.is(Blocks.SWEET_BERRY_BUSH)
                || state.is(Blocks.WITHER_ROSE) || state.is(Blocks.POINTED_DRIPSTONE) || state.is(Blocks.COBWEB)
                || state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY)
                || state.is(Blocks.SCAFFOLDING) || state.is(Blocks.MOVING_PISTON)) return HAZARD;
        if (state.isCollisionShapeFullBlock(world, pos)) return SOLID;
        var shape = state.getCollisionShape(world, pos);
        if (shape.isEmpty()) return EMPTY;
        var boxes = new ArrayList<Box>();
        for (var box : shape.toAabbs()) {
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
