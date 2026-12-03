package dev.navigation.path;

import dev.navigation.path.Pathfinder.ActionType;
import dev.navigation.path.Pathfinder.Actions;
import dev.navigation.path.Pathfinder.Block;
import dev.navigation.path.Pathfinder.Box;
import dev.navigation.path.Pathfinder.Cell;
import dev.navigation.path.Pathfinder.Openable;
import dev.navigation.path.Pathfinder.Snapshot;
import dev.navigation.path.Pathfinder.Vec;
import dev.navigation.path.TerrainGeometry.Check;
import dev.navigation.path.TerrainGeometry.Move;
import dev.navigation.path.TerrainGeometry.Movements;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.navigation.path.Pathfinder.distance;
import static dev.navigation.path.Pathfinder.floor;

/** Validates optional moves against the exact edits already taken on each branch. */
final class ActionTerrain {
    private static final double EPSILON = 1.0e-7;
    private static final double WATER_FEET = .8;
    private static final double BREAK_COST = 6;
    private static final double PLACE_COST = 7;
    private static final double WATER_COST = 3;
    private static final double BUCKET_COST = 8;
    private static final double DROP_COST = 2;
    private static final double OPEN_COST = 1;
    private static final int MAX_DROP_DEPTH = 512;
    private static final int EDIT_CACHE_SIZE = 32;
    private static final int[] X = {-1, 1, 0, 0};
    private static final int[] Z = {0, 0, -1, 1};
    private static final Cell AIR = new Cell(true, false, List.of());
    private static final Cell SOLID = new Cell(true, false, List.of(new Box(0, 0, 0, 1, 1, 1)));
    private static final Cell WATER = new Cell(true, true, List.of());

    enum Change { REMOVED, PLACED, WATER, OPEN_LOWER, OPEN_UPPER }

    record State(Map<Block, Change> changes, int placed, int buckets) {
        static final State ORIGINAL = new State(Map.of(), 0, 0);

        State edit(Map<Block, Change> edits, int blocks, int waterBuckets) {
            Map<Block, Change> next = new HashMap<>(changes);
            next.putAll(edits);
            return new State(Map.copyOf(next), placed + blocks, buckets + waterBuckets);
        }
    }

    record Instruction(ActionType type, Block block, int offset) {}

    record Edge(Move move, State terrain, List<Instruction> instructions) {}

    private record View(TerrainGeometry dry, TerrainGeometry wet) {}

    private final Snapshot snapshot;
    private final Actions actions;
    private final boolean hasOpenables;
    private final View original;
    private final LinkedHashMap<State, View> changed = new LinkedHashMap<>(EDIT_CACHE_SIZE, .75f, true);

    ActionTerrain(Snapshot snapshot, Actions actions, TerrainGeometry geometry) {
        this.snapshot = snapshot;
        this.actions = actions;
        hasOpenables = snapshot.hasOpenables();
        original = new View(geometry, geometry(State.ORIGINAL, true));
    }

    boolean possibleTarget(Block target) {
        Block support = below(target);
        boolean canBuildSupport = actions.placeBlocks() && actions.placeableBlocks() > 0
                && (placeable(State.ORIGINAL, support) || actions.breakBlocks() && breakableCollision(State.ORIGINAL, support));
        if (actions.breakBlocks() && (breakableCollision(State.ORIGINAL, target) || breakableCollision(State.ORIGINAL, above(target)))
                || canBuildSupport
                || hasOpenables && (openable(target) != null || openable(support) != null || openable(above(target)) != null)
                || actions.waterLanding() && water(State.ORIGINAL, target)) return true;
        if (original.dry.stands(target).clear().isEmpty()) return false;
        if (hasOpenables || actions.breakBlocks() || actions.placeBlocks() && actions.placeableBlocks() > 0
                || actions.noFallDamage() || actions.waterBuckets() > 0
                || actions.allowedRiskyFallDistance() > TerrainGeometry.MAX_DROP) return true;
        if (!actions.waterLanding()) return false;
        for (int i = 0; i < X.length; i++) {
            Block shore = new Block(target.x() + X[i], target.y(), target.z() + Z[i]);
            if (water(State.ORIGINAL, shore) || water(State.ORIGINAL, below(shore))) return true;
        }
        return false;
    }

    boolean canStartInWater(Vec point) {
        return actions.waterLanding() && water(State.ORIGINAL, Block.of(point))
                && original.wet.clearance(point, point) == Check.CLEAR;
    }

    Movements walk(State state, Vec from) {
        View view = view(state);
        if (actions.waterLanding() && water(state, Block.of(from))) {
            return swim(state, from, view);
        }
        Movements moves = view.dry.moves(from);
        double dropLimit = ordinaryDropLimit();
        if (dropLimit >= TerrainGeometry.MAX_DROP) return moves;
        return new Movements(moves.clear().stream()
                .filter(move -> from.y() - Pathfinder.lastPoint(move.points()).y() <= dropLimit + EPSILON)
                .toList(), moves.unknown());
    }

    double wallCost(State state, Vec point) {
        View view = view(state);
        return (actions.waterLanding() && water(state, Block.of(point)) ? view.wet : view.dry).wallCost(point);
    }

    List<Edge> moves(State state, Vec from, Movements ordinary) {
        Block origin = Block.of(from);
        if (water(state, origin)) return List.of();
        boolean canPlace = remainingPlacements(state) > 0;
        double ordinaryDrop = ordinaryDropLimit();
        boolean canDrop = actions.waterLanding()
                || actions.noFallDamage() && actions.safeFallDistance() > ordinaryDrop
                || actions.allowedRiskyFallDistance() > ordinaryDrop;
        View view = view(state);
        List<Edge> moves = new ArrayList<>();
        Block ceiling = null;
        if (actions.breakBlocks()) {
            addFloorBreak(moves, state, from, origin);
            ceiling = breakableCeiling(state, origin);
            if (ceiling != null) addCeilingBreak(moves, state, from, ceiling, ordinary);
        }
        if (canPlace) {
            Edge pillar = pillar(state, view.dry, from, origin, ceiling);
            if (pillar != null) moves.add(pillar);
        }
        for (int i = 0; i < X.length; i++) {
            Block next = new Block(origin.x() + X[i], origin.y(), origin.z() + Z[i]);
            if (actions.breakBlocks()) {
                addBreak(moves, state, from, next, ordinary);
                addBreak(moves, state, from, above(next), ordinary);
            }
            if (canPlace) addPlacement(moves, state, view.dry, from, origin, next, X[i], Z[i]);
            if (canDrop) addDrop(moves, state, view, from, next, null);
        }
        if (hasOpenables) addOpenings(moves, state, from, ordinary);
        return moves;
    }

    List<Edge> openings(State state, Vec from, Movements ordinary) {
        if (!hasOpenables || water(state, Block.of(from))) return List.of();
        var edges = new ArrayList<Edge>();
        addOpenings(edges, state, from, ordinary);
        return edges;
    }

    private void addOpenings(List<Edge> edges, State state, Vec from, Movements ordinary) {
        Block origin = Block.of(from);
        for (int y = origin.y() - 1; y <= origin.y() + 2; y++) {
            addOpening(edges, state, from, origin.x(), y, origin.z(), ordinary);
            for (int i = 0; i < X.length; i++) {
                addOpening(edges, state, from, origin.x() + X[i], y, origin.z() + Z[i], ordinary);
            }
        }
    }

    private void addOpening(List<Edge> edges, State state, Vec from, int x, int y, int z, Movements ordinary) {
        Openable door = snapshot.openableAt(x, y, z);
        if (door == null) return;
        Block anchor = new Block(x, y, z);
        Block upper = above(anchor);
        if (state.changes.containsKey(anchor) || !knownDry(state, anchor)
                || door.upperOpen() != null && (state.changes.containsKey(upper) || !knownDry(state, upper))) return;
        State opened = state.edit(door.upperOpen() == null ? Map.of(anchor, Change.OPEN_LOWER)
                : Map.of(anchor, Change.OPEN_LOWER, upper, Change.OPEN_UPPER), 0, 0);
        if (view(opened).dry.standable(from) != Check.CLEAR) return;
        for (Move move : walk(opened, from).clear()) {
            Vec to = Pathfinder.lastPoint(move.points());
            if (ordinary.clear().stream().anyMatch(existing -> Pathfinder.lastPoint(existing.points()).equals(to))) continue;
            edges.add(new Edge(weighted(move, OPEN_COST), opened, List.of(new Instruction(ActionType.OPEN_DOOR, anchor, 0))));
        }
    }

    private Openable openable(Block anchor) {
        return snapshot.openableAt(anchor.x(), anchor.y(), anchor.z());
    }

    private Block breakableCeiling(State state, Block origin) {
        Block ceiling = above(above(origin));
        if (!breakableCollision(state, ceiling) || !closedToHazards(state, ceiling)) return null;
        return stableAfterRemoval(state, above(ceiling)) ? ceiling : null;
    }

    private void addCeilingBreak(List<Edge> moves, State state, Vec from, Block ceiling, Movements ordinary) {
        State after = state.edit(Map.of(ceiling, Change.REMOVED), 0, 0);
        for (Move move : view(after).dry.moves(from).clear()) {
            Vec destination = Pathfinder.lastPoint(move.points());
            if (destination.y() <= from.y() + EPSILON
                    || ordinary.clear().stream().anyMatch(existing -> Pathfinder.lastPoint(existing.points()).equals(destination))) continue;
            moves.add(new Edge(weighted(move, BREAK_COST), after, List.of(new Instruction(ActionType.BREAK, ceiling, 0))));
        }
    }

    int remainingPlacements(State state) {
        return actions.placeBlocks() ? actions.placeableBlocks() - state.placed : 0;
    }

    boolean hasBlockEdits() {
        return actions.breakBlocks() || remainingPlacements(State.ORIGINAL) > 0;
    }

    Edge pillar(State state, Vec from) {
        if (remainingPlacements(state) <= 0) return null;
        Block origin = Block.of(from);
        Block ceiling = actions.breakBlocks() ? breakableCeiling(state, origin) : null;
        return pillar(state, view(state).dry, from, origin, ceiling);
    }

    private Edge pillar(State state, TerrainGeometry dry, Vec from, Block origin, Block ceiling) {
        if (!canFitColumn(from, origin) || !placeable(state, origin) || !attachment(state, below(origin))) return null;
        Vec apex = new Vec(from.x(), origin.y() + 1.12, from.z());
        Vec top = new Vec(from.x(), origin.y() + 1, from.z());
        List<Instruction> instructions = new ArrayList<>(2);
        if (dry.clearance(from, apex) != Check.CLEAR) {
            if (ceiling == null) return null;
            state = state.edit(Map.of(ceiling, Change.REMOVED), 0, 0);
            if (view(state).dry.clearance(from, apex) != Check.CLEAR) return null;
            instructions.add(new Instruction(ActionType.BREAK, ceiling, 0));
        }
        State after = state.edit(Map.of(origin, Change.PLACED), 1, 0);
        TerrainGeometry placed = view(after).dry;
        if (placed.standable(top) != Check.CLEAR || placed.clearance(apex, top) != Check.CLEAR) return null;
        instructions.add(new Instruction(ActionType.PLACE, origin, 0));
        var move = new Move(List.of(apex, top), distance(from, apex) + distance(apex, top));
        double extra = PLACE_COST + (instructions.size() == 2 ? BREAK_COST : 0);
        return new Edge(weighted(move, extra), after, List.copyOf(instructions));
    }

    private void addFloorBreak(List<Edge> moves, State state, Vec from, Block origin) {
        Block support = below(origin);
        // The hitbox must fit inside the opening without touching neighboring floor blocks.
        if (!canFitColumn(from, origin) || !breakable(state, support)
                || !sidesKnownDry(state, support) || !knownDry(state, origin)) return;
        State after = state.edit(Map.of(support, Change.REMOVED), 0, 0);
        addDrop(moves, after, view(after), from, origin, support);
    }

    private static boolean canFitColumn(Vec point, Block column) {
        return Math.abs(point.y() - column.y()) <= EPSILON
                && Math.abs(point.x() - column.x() - .5) <= .2 + EPSILON
                && Math.abs(point.z() - column.z() - .5) <= .2 + EPSILON;
    }

    private void addBreak(List<Edge> moves, State state, Vec from, Block target, Movements ordinary) {
        Block head = above(target);
        List<Block> removed = new ArrayList<>(2);
        if (breakableCollision(state, head)) removed.add(head);
        if (breakableCollision(state, target)) removed.add(target);
        if (removed.isEmpty()) return;
        // Solid material above the opening must remain a stable block after the edit.
        if (!stableAfterRemoval(state, above(removed.get(0)))) return;
        Map<Block, Change> edits = new HashMap<>();
        for (Block block : removed) {
            if (!closedToHazards(state, block)) return;
            edits.put(block, Change.REMOVED);
        }
        State after = state.edit(edits, 0, 0);
        TerrainGeometry modified = geometry(after, false);
        if (modified.standable(from) != Check.CLEAR) return;
        List<Instruction> instructions = removed.stream()
                .map(block -> new Instruction(ActionType.BREAK, block, 0)).toList();
        for (Vec to : modified.stands(target).clear()) {
            if (ordinary.clear().stream().anyMatch(move -> Pathfinder.lastPoint(move.points()).equals(to))) continue;
            Move move = modified.walk(from, to);
            if (move != null) {
                moves.add(new Edge(weighted(move, BREAK_COST * removed.size()), after, instructions));
            }
        }
    }

    private boolean closedToHazards(State state, Block block) {
        return sidesKnownDry(state, block) && knownDry(state, below(block)) && knownDry(state, above(block));
    }

    private boolean sidesKnownDry(State state, Block block) {
        for (int i = 0; i < X.length; i++) {
            if (!knownDry(state, new Block(block.x() + X[i], block.y(), block.z() + Z[i]))) return false;
        }
        return true;
    }

    private boolean knownDry(State state, Block block) {
        Cell cell = cell(state, block);
        return cell.known() && !cell.hazardous();
    }

    private boolean stableAfterRemoval(State state, Block block) {
        Cell cap = cell(state, block);
        return cap.known() && !cap.hazardous()
                && (cap.boxes().isEmpty() || attachment(state, block) || breakableCollision(state, block));
    }

    private void addPlacement(List<Edge> moves, State state, TerrainGeometry dry, Vec from, Block origin, Block target,
                              int dx, int dz) {
        Block base = below(origin);
        Block placement = below(target);
        if (Math.abs(from.y() - origin.y()) > EPSILON || !placeable(state, placement) || !attachment(state, base)) return;
        Vec edge = new Vec(dx == 0 ? from.x() : origin.x() + .5 + .6 * dx, from.y(),
                dz == 0 ? from.z() : origin.z() + .5 + .6 * dz);
        // The player must be able to sneak far enough over the edge to see the attachment face.
        if (dry.standable(edge) != Check.CLEAR
                || !edge.equals(from) && dry.walk(from, edge) == null) return;
        State after = state.edit(Map.of(placement, Change.PLACED), 1, 0);
        TerrainGeometry modified = geometry(after, false);
        Vec to = center(target, 0);
        Move move = modified.walk(edge, to);
        if (move != null) {
            if (!edge.equals(from)) {
                List<Vec> approach = new ArrayList<>();
                approach.add(edge);
                approach.addAll(move.points());
                move = new Move(List.copyOf(approach), distance(from, edge) + move.distance());
            }
            moves.add(new Edge(weighted(move, PLACE_COST), after, List.of(
                    new Instruction(ActionType.PLACE, placement, edge.equals(from) ? 0 : 1))));
        }
    }

    private void addDrop(List<Edge> moves, State state, View view, Vec from, Block column, Block floorBreak) {
        boolean vertical = floorBreak != null;
        boolean usingFallProtection = actions.noFallDamage() || actions.allowedRiskyFallDistance() > 0;
        double ordinaryDrop = ordinaryDropLimit();
        double dryDepth = Math.max(ordinaryDrop, usingFallProtection ? actions.safeFallDistance() : 0);
        double maxDepth = actions.waterLanding() ? MAX_DROP_DEPTH : Math.max(dryDepth, actions.allowedRiskyFallDistance());
        int depth = (int) Math.min(MAX_DROP_DEPTH, Math.ceil(maxDepth) + 2);
        for (int dy = 0; dy <= depth; dy++) {
            Block target = new Block(column.x(), column.y() - dy, column.z());
            Cell cell = cell(state, target);
            if (!cell.known()) return;
            if (actions.waterLanding() && water(state, target)) {
                Move drop = drop(view.wet, from, center(target, WATER_FEET), vertical);
                if (drop != null) moves.add(dropEdge(drop, state, ActionType.WATER_LANDING, target, WATER_COST, floorBreak));
                return;
            }
            if (cell.hazardous() || full(cell)) return;
            Cell below = cell(state, below(target));
            if (cell.boxes().isEmpty() && below.boxes().isEmpty()) continue;
            // The first reachable surface absorbs the fall. Never plan to pass through it.
            boolean landed = false;
            for (Vec to : view.dry.stands(target).clear()) {
                double height = from.y() - to.y();
                if (!vertical && height <= ordinaryDrop + EPSILON) continue;
                Move drop = drop(view.dry, from, to, vertical);
                if (drop == null) continue;
                if (vertical && view.dry.standable(Pathfinder.lastPoint(drop.points())) != Check.CLEAR) continue;
                landed = true;
                if (vertical && height <= ordinaryDrop + EPSILON) {
                    moves.add(dropEdge(drop, state, null, target, 0, floorBreak));
                } else if (usingFallProtection && height <= actions.safeFallDistance() + EPSILON) {
                    moves.add(dropEdge(drop, state, ActionType.SAFE_DROP, target, DROP_COST, floorBreak));
                } else {
                    if (actions.waterLanding() && state.buckets < actions.waterBuckets()
                            && Math.abs(to.y() - target.y()) <= EPSILON && placeable(state, target)
                            && attachment(state, below(target))) {
                        State after = state.edit(Map.of(target, Change.WATER), 0, 1);
                        Move wetDrop = drop(geometry(after, true), from, center(target, WATER_FEET), vertical);
                        if (wetDrop != null) {
                            moves.add(dropEdge(wetDrop, after, ActionType.WATER_BUCKET, target, BUCKET_COST, floorBreak));
                        }
                    }
                    if (height <= actions.allowedRiskyFallDistance()) {
                        moves.add(dropEdge(drop, state, ActionType.RISKY_DROP, target, 18 + height, floorBreak));
                    }
                }
            }
            if (landed) return;
        }
    }

    private double ordinaryDropLimit() {
        return actions.noFallDamage() ? Math.min(TerrainGeometry.MAX_DROP, actions.safeFallDistance()) : TerrainGeometry.MAX_DROP;
    }

    private static Move drop(TerrainGeometry geometry, Vec from, Vec to, boolean vertical) {
        if (!vertical) return geometry.drop(from, to);
        Vec landing = new Vec(from.x(), to.y(), from.z());
        if (landing.y() >= from.y() - EPSILON || geometry.clearance(from, landing) != Check.CLEAR) return null;
        return new Move(List.of(landing), from.y() - landing.y());
    }

    private Movements swim(State state, Vec from, View view) {
        Block origin = Block.of(from);
        double surface = origin.y() + WATER_FEET;
        Block overhead = above(origin);
        List<Move> moves = new ArrayList<>();
        if (water(state, overhead)) {
            Vec higher = new Vec(from.x(), overhead.y() + WATER_FEET, from.z());
            if (view.wet.clearance(from, higher) == Check.CLEAR) {
                moves.add(new Move(List.of(higher), distance(from, higher) + WATER_COST));
            }
        }
        for (int i = 0; i < X.length; i++) {
            Block next = new Block(origin.x() + X[i], origin.y(), origin.z() + Z[i]);
            if (water(state, next)) addSwim(moves, view.wet, from, center(next, WATER_FEET), surface);
            for (int y = origin.y(); y <= origin.y() + 1; y++) {
                for (Vec stand : view.dry.stands(new Block(next.x(), y, next.z())).clear()) {
                    if (stand.y() >= surface - 1 - EPSILON && stand.y() <= surface + .6 + EPSILON) {
                        addSwim(moves, view.wet, from, stand, surface);
                    }
                }
            }
        }
        return new Movements(moves, false);
    }

    private static void addSwim(List<Move> moves, TerrainGeometry wet, Vec from, Vec to, double surface) {
        Vec rise = new Vec(from.x(), Math.max(from.y(), Math.max(surface, to.y())), from.z());
        if (wet.clearance(from, rise) == Check.CLEAR && wet.clearance(rise, to) == Check.CLEAR) {
            List<Vec> points = rise.equals(from) ? List.of(to) : List.of(rise, to);
            moves.add(new Move(points, distance(from, rise) + distance(rise, to) + WATER_COST));
        }
    }

    private static Edge dropEdge(Move move, State state, ActionType type, Block target, double cost, Block floorBreak) {
        var instructions = new ArrayList<Instruction>(2);
        if (floorBreak != null) instructions.add(new Instruction(ActionType.BREAK, floorBreak, 0));
        if (type != null) instructions.add(new Instruction(type, target, move.points().size() - 1));
        return new Edge(weighted(move, cost + (floorBreak == null ? 0 : BREAK_COST)), state, List.copyOf(instructions));
    }

    private static Move weighted(Move move, double cost) {
        return new Move(move.points(), move.distance() + cost);
    }

    private View view(State state) {
        if (state.changes.isEmpty()) return original;
        View view = changed.get(state);
        if (view != null) return view;
        if (changed.size() >= EDIT_CACHE_SIZE) changed.remove(changed.keySet().iterator().next());
        view = new View(geometry(state, false), geometry(state, true));
        changed.put(state, view);
        return view;
    }

    private TerrainGeometry geometry(State state, boolean admitWater) {
        return new TerrainGeometry((x, y, z) -> {
            Block block = new Block(x, y, z);
            return admitWater && water(state, block) ? AIR : cell(state, block);
        });
    }

    private Cell cell(State state, Block block) {
        Change change = state.changes.get(block);
        if (change == null) return snapshot.cell(block.x(), block.y(), block.z());
        return switch (change) {
            case REMOVED -> AIR;
            case PLACED -> SOLID;
            case WATER -> WATER;
            case OPEN_LOWER -> openable(block).lowerOpen();
            case OPEN_UPPER -> openable(below(block)).upperOpen();
        };
    }

    private boolean breakable(State state, Block block) {
        return markedRemovable(state, block) && full(cell(state, block));
    }

    private boolean breakableCollision(State state, Block block) {
        if (!markedRemovable(state, block)) return false;
        Cell cell = cell(state, block);
        return cell.known() && !cell.hazardous() && !cell.boxes().isEmpty();
    }

    private boolean markedRemovable(State state, Block block) {
        return !state.changes.containsKey(block) && snapshot.breakable(block.x(), block.y(), block.z());
    }

    private boolean placeable(State state, Block block) {
        Change change = state.changes.get(block);
        if (change != null) return change == Change.REMOVED;
        if (!snapshot.placeable(block.x(), block.y(), block.z())) return false;
        return knownDry(state, block) && cell(state, block).boxes().isEmpty();
    }

    private boolean attachment(State state, Block block) {
        Change change = state.changes.get(block);
        if (change != null) return change == Change.PLACED;
        return snapshot.attachment(block.x(), block.y(), block.z()) && full(cell(state, block));
    }

    private boolean water(State state, Block block) {
        Change change = state.changes.get(block);
        if (change != null) return change == Change.WATER;
        if (!snapshot.water(block.x(), block.y(), block.z())) return false;
        Cell cell = snapshot.cell(block.x(), block.y(), block.z());
        return cell.known() && cell.boxes().isEmpty();
    }

    private static boolean full(Cell cell) {
        return cell.known() && !cell.hazardous() && cell.boxes().contains(SOLID.boxes().get(0));
    }

    private static Block below(Block block) {
        return new Block(block.x(), block.y() - 1, block.z());
    }

    private static Block above(Block block) {
        return new Block(block.x(), block.y() + 1, block.z());
    }

    private static Vec center(Block block, double height) {
        return new Vec(block.x() + .5, block.y() + height, block.z() + .5);
    }
}
