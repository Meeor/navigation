package dev.navigation.path;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Searches a walkable graph built from an immutable collision snapshot. */
public final class Pathfinder {
    private static final int DEBUG_LIMIT = 1_024;
    private static final int DEBUG_SAMPLE_INTERVAL = 64;
    private static final double PREVIEW_RADIUS = 60;
    private static final int WALKING_PROBE_NODES = 6_000;
    private static final long WALKING_PROBE_NANOS = TimeUnit.MILLISECONDS.toNanos(350);
    private static final double EPSILON = 1.0e-7;
    private static final int[] CARDINAL_X = {-1, 1, 0, 0, 0, 0};
    private static final int[] CARDINAL_Y = {0, 0, -1, 1, 0, 0};
    private static final int[] CARDINAL_Z = {0, 0, 0, 0, -1, 1};

    public record Vec(double x, double y, double z) {
        public Vec {
            if (!supportedCoordinate(x) || !supportedCoordinate(y) || !supportedCoordinate(z)) {
                throw new IllegalArgumentException("Position is outside block coordinates");
            }
        }

        private static boolean supportedCoordinate(double value) {
            return value > Integer.MIN_VALUE + 8d && value < Integer.MAX_VALUE - 8d;
        }
    }

    public record Goal(int x, int y, int z, int size) {
        public Goal {
            if (size <= 0 || size % 2 == 0) {
                throw new IllegalArgumentException("Arrival size must be a positive odd integer");
            }
        }
    }

    /** Collision bounds relative to a block. Tall shapes may extend above the block. */
    public record Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {}

    public record Cell(boolean known, boolean hazardous, List<Box> boxes) {
        public Cell {
            boxes = List.copyOf(boxes);
        }
    }

    /** Open collision at the interaction anchor and, for a two-block door, the upper half. */
    public record Openable(Cell lowerOpen, Cell upperOpen) {}

    @FunctionalInterface
    public interface Snapshot {
        Cell cell(int x, int y, int z);

        default boolean breakable(int x, int y, int z) { return false; }
        default boolean placeable(int x, int y, int z) { return false; }
        default boolean attachment(int x, int y, int z) { return false; }
        default boolean water(int x, int y, int z) { return false; }
        default boolean hasOpenables() { return false; }
        default Openable openableAt(int x, int y, int z) { return null; }
    }

    public record Actions(boolean breakBlocks, boolean placeBlocks, boolean waterLanding, boolean noFallDamage,
                          int placeableBlocks, int waterBuckets, double safeFallDistance, double allowedRiskyFallDistance) {
        public static final Actions WALKING = new Actions(false, false, false, false, 0, 0, 0);

        public Actions(boolean breakBlocks, boolean placeBlocks, boolean waterLanding, boolean noFallDamage,
                       int placeableBlocks, int waterBuckets, double safeFallDistance) {
            this(breakBlocks, placeBlocks, waterLanding, noFallDamage, placeableBlocks, waterBuckets, safeFallDistance, 0);
        }

        public Actions {
            if (placeableBlocks < 0 || waterBuckets < 0 || Double.isNaN(safeFallDistance) || safeFallDistance < 0
                    || Double.isNaN(allowedRiskyFallDistance) || allowedRiskyFallDistance < 0) {
                throw new IllegalArgumentException("Invalid player action capabilities");
            }
        }

        boolean enabled() {
            return breakBlocks || placeBlocks && placeableBlocks > 0 || waterLanding || noFallDamage
                    || allowedRiskyFallDistance > TerrainGeometry.MAX_DROP;
        }
    }

    public enum ActionType { BREAK, PLACE, WATER_BUCKET, WATER_LANDING, SAFE_DROP, RISKY_DROP, OPEN_DOOR }

    /** The affected block and the relevant waypoint in the returned path. */
    public record Action(ActionType type, int x, int y, int z, int waypointIndex) {}

    public enum Status { COMPLETE, PARTIAL, UNKNOWN, UNREACHABLE, LIMIT, CANCELLED }

    /** The path starts at the player's actual feet. A complete path ends at the selected stand. */
    public record Result(Status status, List<Vec> path, List<Vec> debugNodes, List<Action> actions) {
        public Result(Status status, List<Vec> path, List<Vec> debugNodes) {
            this(status, path, debugNodes, List.of());
        }

        public Result {
            path = List.copyOf(path);
            debugNodes = List.copyOf(debugNodes);
            actions = List.copyOf(actions);
        }
    }

    public Result search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled) {
        return search(terrain, start, goal, maxNodes, cancelled, () -> false, Actions.WALKING, true, null, null);
    }

    /** Receives bounded, immutable progress samples on the search worker. Null disables sampling. */
    public Result search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled,
                         Consumer<List<Vec>> debugSample) {
        return search(terrain, start, goal, maxNodes, cancelled, debugSample, null);
    }

    /** Candidate samples are real branches of the search tree, separate from the final route. */
    public Result search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled,
                         Consumer<List<Vec>> debugSample, Consumer<List<Vec>> candidateSample) {
        return search(terrain, start, goal, maxNodes, cancelled, Actions.WALKING, debugSample, candidateSample);
    }

    public Result search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled, Actions actions,
                         Consumer<List<Vec>> debugSample, Consumer<List<Vec>> candidateSample) {
        return search(terrain, start, goal, maxNodes, cancelled, () -> false, actions, debugSample, candidateSample);
    }

    public Result search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled,
                         BooleanSupplier budgetExpired, Actions actions,
                         Consumer<List<Vec>> debugSample, Consumer<List<Vec>> candidateSample) {
        return search(terrain, start, goal, maxNodes, cancelled, budgetExpired, actions,
                debugSample != null, debugSample, candidateSample);
    }

    private Result search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled,
                          BooleanSupplier budgetExpired, Actions actions, boolean collectDebug, Consumer<List<Vec>> debugSample,
                          Consumer<List<Vec>> candidateSample) {
        return search(terrain, start, goal, maxNodes, cancelled, budgetExpired, () -> false, actions, collectDebug,
                debugSample, candidateSample);
    }

    /** The worker may wait inside nextBudget. Returning true renews its budget without discarding visited nodes. */
    public Result searchContinuing(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled,
                                   BooleanSupplier budgetExpired, BooleanSupplier nextBudget, Actions actions,
                                   Consumer<List<Vec>> debugSample, Consumer<List<Vec>> candidateSample) {
        if (maxNodes >= 64 && (actions.breakBlocks() || actions.placeBlocks() && actions.placeableBlocks() > 0)) {
            // Ask for the exact destination so a walk to a fallback cannot hide a center reachable by edits.
            var exactGoal = new Goal(goal.x(), goal.y(), goal.z(), 1);
            var withoutEdits = new Actions(false, false, actions.waterLanding(), actions.noFallDamage(), 0, 0,
                    actions.safeFallDistance());
            long began = System.nanoTime();
            Result walking = search(terrain, start, exactGoal, Math.min(maxNodes / 8, WALKING_PROBE_NODES), cancelled,
                    () -> budgetExpired.getAsBoolean() || System.nanoTime() - began >= WALKING_PROBE_NANOS,
                    withoutEdits, null, null);
            if (walking.status() == Status.COMPLETE || walking.status() == Status.CANCELLED) return walking;
        }
        return search(terrain, start, goal, maxNodes, cancelled, budgetExpired, nextBudget, actions, debugSample != null,
                debugSample, candidateSample);
    }

    private Result search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled,
                          BooleanSupplier budgetExpired, BooleanSupplier nextBudget, Actions actions, boolean collectDebug,
                          Consumer<List<Vec>> debugSample, Consumer<List<Vec>> candidateSample) {
        Objects.requireNonNull(terrain, "terrain");
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(goal, "goal");
        Objects.requireNonNull(cancelled, "cancelled");
        Objects.requireNonNull(budgetExpired, "budgetExpired");
        Objects.requireNonNull(nextBudget, "nextBudget");
        Objects.requireNonNull(actions, "actions");
        if (maxNodes < 0) {
            throw new IllegalArgumentException("Node budget cannot be negative");
        }
        return new Search(terrain, start, goal, maxNodes, cancelled, budgetExpired, nextBudget, actions,
                collectDebug, debugSample, candidateSample).run();
    }

    public boolean blockedAlong(Snapshot terrain, Vec from, Vec to) {
        return new TerrainGeometry(terrain).clearance(from, to) == TerrainGeometry.Check.BLOCKED;
    }

    public boolean canArriveWithin(Snapshot terrain, Vec from, Vec to, double radius) {
        return distance(from, to) <= radius && new TerrainGeometry(terrain).canWalkNearby(from, to, radius);
    }

    record Block(int x, int y, int z) {
        static Block of(Vec point) {
            return new Block(floor(point.x), floor(point.y), floor(point.z));
        }

        long rank(Goal goal) {
            long dx = (long) x - goal.x;
            long dy = (long) y - goal.y;
            long dz = (long) z - goal.z;
            return dx * dx + dy * dy + dz * dz;
        }

        boolean within(Goal goal) {
            long radius = goal.size / 2L;
            return Math.abs((long) x - goal.x) <= radius && Math.abs((long) y - goal.y) <= radius
                    && Math.abs((long) z - goal.z) <= radius;
        }
    }

    private record Position(Vec point, ActionTerrain.State terrain) {}

    private record Visit(Vec point, double distance, Visit parent, List<Vec> edge, ActionTerrain.State terrain,
                         List<ActionTerrain.Instruction> instructions, boolean conditional) {
        Object position() { return position(point, terrain); }

        static Object position(Vec point, ActionTerrain.State terrain) {
            return terrain == ActionTerrain.State.ORIGINAL ? point : new Position(point, terrain);
        }
    }

    private record QueueEntry(Visit visit, double estimate, double remaining, long sequence) {}

    private record Attempt(Status status, Visit end) {}

    private static final class Search {
        private final TerrainGeometry geometry;
        private final ActionTerrain actionTerrain;
        private final Visit start;
        private final Goal goal;
        private final BooleanSupplier cancelled;
        private final BooleanSupplier budgetExpired;
        private final BooleanSupplier nextBudget;
        private final int maxNodes;
        private final List<Vec> debug;
        private final Consumer<List<Vec>> debugSample;
        private final Consumer<List<Vec>> candidateSample;
        private int remaining;
        private int remainingTargetProbes;
        private int expanded;
        private Visit bestVerifiedArrival;
        private long bestVerifiedRank = Long.MAX_VALUE;

        Search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled,
               BooleanSupplier budgetExpired, BooleanSupplier nextBudget, Actions actions, boolean collectDebug, Consumer<List<Vec>> debugSample,
               Consumer<List<Vec>> candidateSample) {
            geometry = new TerrainGeometry(terrain);
            actionTerrain = actions.enabled() || terrain.hasOpenables() ? new ActionTerrain(terrain, actions, geometry) : null;
            this.start = new Visit(start, 0, null, List.of(), ActionTerrain.State.ORIGINAL, List.of(), false);
            this.goal = goal;
            this.cancelled = cancelled;
            this.budgetExpired = budgetExpired;
            this.nextBudget = nextBudget;
            this.maxNodes = maxNodes;
            debug = collectDebug ? new ArrayList<>() : null;
            this.debugSample = debugSample;
            this.candidateSample = candidateSample;
            remaining = maxNodes;
            remainingTargetProbes = Math.max(1, maxNodes);
        }

        Result run() {
            if (cancelled.getAsBoolean()) {
                return result(Status.CANCELLED, null);
            }
            TerrainGeometry.Check startCheck = geometry.standable(start.point);
            if (actionTerrain != null && startCheck != TerrainGeometry.Check.CLEAR
                    && actionTerrain.canStartInWater(start.point)) {
                startCheck = TerrainGeometry.Check.CLEAR;
            }
            if (startCheck != TerrainGeometry.Check.CLEAR) {
                return result(startCheck == TerrainGeometry.Check.UNKNOWN ? Status.UNKNOWN : Status.UNREACHABLE, null);
            }

            Block center = new Block(goal.x, goal.y, goal.z);
            if (center.equals(Block.of(start.point))) {
                return result(Status.COMPLETE, start);
            }
            rememberArrival(start);
            RankedBlocks ranked = new RankedBlocks(goal, center);
            while (!ranked.isEmpty()) {
                if (cancelled.getAsBoolean()) {
                    return result(Status.CANCELLED, null);
                }
                if (budgetExpired.getAsBoolean() && !renewBudget()) return resultAtLimit();
                long rank = ranked.firstRank();
                Set<Block> targets = new HashSet<>();
                do {
                    if (remainingTargetProbes % 64 == 0) {
                        if (cancelled.getAsBoolean()) return result(Status.CANCELLED, null);
                    }
                    if ((remainingTargetProbes == 0
                            || remainingTargetProbes % 64 == 0 && budgetExpired.getAsBoolean()) && !renewBudget()) {
                        return resultAtLimit();
                    }
                    remainingTargetProbes--;
                    Block candidate = ranked.next();
                    if (possibleTarget(candidate)) {
                        targets.add(candidate);
                    }
                } while (!ranked.isEmpty() && ranked.firstRank() == rank);
                if (targets.isEmpty()) {
                    continue;
                }
                Attempt attempt = route(targets, rank == 0, rank == 0);
                if (rank != 0 && attempt.status == Status.COMPLETE && needsWallClearance(attempt.end) && remaining > 0) {
                    // The arrival block was already chosen by raw route cost within this rank.
                    remaining = Math.min(remaining, 2_000);
                    Attempt centered = route(Set.of(Block.of(attempt.end.point)), true, true);
                    if (centered.status == Status.COMPLETE || centered.status == Status.CANCELLED) attempt = centered;
                }
                if (attempt.status == Status.LIMIT && cancelled.getAsBoolean()) return result(Status.CANCELLED, null);
                if (attempt.status != Status.UNREACHABLE) {
                    return result(attempt.status, attempt.end);
                }
            }
            return result(Status.UNREACHABLE, null);
        }

        private Result resultAtLimit() {
            if (cancelled.getAsBoolean()) return result(Status.CANCELLED, null);
            Attempt attempt = atLimit(null);
            return result(attempt.status, attempt.end);
        }

        private Attempt atLimit(Visit closest) {
            return bestVerifiedArrival == null ? new Attempt(Status.LIMIT, closest)
                    : new Attempt(Status.COMPLETE, bestVerifiedArrival);
        }

        private boolean renewBudget() {
            if (bestVerifiedArrival != null || cancelled.getAsBoolean() || !nextBudget.getAsBoolean()
                    || cancelled.getAsBoolean()) return false;
            remaining = maxNodes;
            remainingTargetProbes = Math.max(1, maxNodes);
            return true;
        }

        private void rememberArrival(Visit visit) {
            Block block = Block.of(visit.point);
            if (!block.within(goal)) return;
            long rank = block.rank(goal);
            if (bestVerifiedArrival == null || rank < bestVerifiedRank
                    || rank == bestVerifiedRank && visit.distance < bestVerifiedArrival.distance) {
                bestVerifiedRank = rank;
                bestVerifiedArrival = visit;
            }
        }

        private boolean possibleTarget(Block candidate) {
            if (candidate.equals(Block.of(start.point))) {
                return true;
            }
            if (!Vec.supportedCoordinate(candidate.x) || !Vec.supportedCoordinate(candidate.y)
                    || !Vec.supportedCoordinate(candidate.z)) {
                return false;
            }
            return geometry.canEnter(candidate, start.point)
                    || actionTerrain != null && actionTerrain.possibleTarget(candidate);
        }

        private boolean needsWallClearance(Visit end) {
            for (Visit current = end; current.parent != null; current = current.parent) {
                if (current.instructions.isEmpty() && wallCost(current.terrain, current.point) > 0) return true;
            }
            return false;
        }

        private double wallCost(ActionTerrain.State terrain, Vec point) {
            return actionTerrain == null ? geometry.wallCost(point) : actionTerrain.wallCost(terrain, point);
        }

        private Attempt route(Set<Block> targets, boolean exact, boolean preferWallClearance) {
            Block target = exact ? targets.iterator().next() : null;
            if (target != null && actionTerrain != null && remaining >= 9) {
                Visit straight = actionTerrain.hasBlockEdits() ? straightRoute(target) : null;
                boolean lookForPillar = target.y - start.point.y > 2
                        && actionTerrain.remainingPlacements(start.terrain) > 0;
                if (straight != null || lookForPillar) {
                    Attempt direct = route(targets, true, preferWallClearance, target, straight);
                    if (direct.status == Status.COMPLETE || direct.status == Status.CANCELLED || direct.status == Status.LIMIT) return direct;
                }
            }
            return route(targets, exact, preferWallClearance, null, null);
        }

        private Attempt route(Set<Block> targets, boolean exact, boolean preferWallClearance, Block pillarTarget, Visit straight) {
            PriorityQueue<QueueEntry> pending = new PriorityQueue<>(Comparator.comparingDouble(QueueEntry::estimate)
                    .thenComparingDouble(QueueEntry::remaining).thenComparingLong(QueueEntry::sequence));
            Map<Object, Visit> best = new HashMap<>();
            double initial = distanceToTargets(start.point, targets);
            pending.add(new QueueEntry(start, initial, initial, 0));
            best.put(start.position(), start);
            long sequence = 1;
            Visit closest = start;
            double closestDistance = initial;
            Visit frontier = null;
            double frontierDistance = Double.POSITIVE_INFINITY;
            double unknownBound = Double.POSITIVE_INFINITY;
            Visit matched = null;
            Visit verifiedPillar = straight;
            int probeRemaining = Math.min(straight == null ? 768 : 48, remaining / 3);
            while (!pending.isEmpty()) {
                if (cancelled.getAsBoolean()) {
                    return new Attempt(Status.CANCELLED, null);
                }
                if (budgetExpired.getAsBoolean() && !renewBudget()) return atLimit(closest);
                QueueEntry entry = pending.remove();
                Visit current = entry.visit;
                if (best.get(current.position()) != current) {
                    continue;
                }
                if (verifiedPillar != null && (probeRemaining == 0 || remaining == 0
                        || entry.estimate >= verifiedPillar.distance - EPSILON)) {
                    return new Attempt(Status.COMPLETE, verifiedPillar);
                }
                if (matched != null && entry.estimate >= matched.distance - EPSILON) {
                    break;
                }
                if (targets.contains(Block.of(current.point))) {
                    if (exact) {
                        sampleCandidate(current);
                        return new Attempt(Status.COMPLETE, current);
                    }
                    matched = current;
                    continue;
                }
                if (entry.remaining < closestDistance - EPSILON) {
                    closest = current;
                    closestDistance = entry.remaining;
                }
                if (remaining == 0 && (maxNodes == 0 || !renewBudget())) {
                    return atLimit(closest);
                }
                if (pillarTarget != null && probeRemaining-- == 0) break;
                remaining--;
                expanded++;
                if (expanded % (expanded < 64 ? 8 : 32) == 0) sampleCandidate(current);
                if (debug != null && debug.size() < DEBUG_LIMIT) {
                    debug.add(current.point);
                    if (debugSample != null && debug.size() % DEBUG_SAMPLE_INTERVAL == 0) {
                        debugSample.accept(List.copyOf(debug));
                    }
                }
                TerrainGeometry.Movements moves = actionTerrain == null ? geometry.moves(current.point)
                        : actionTerrain.walk(current.terrain, current.point);
                if (pillarTarget != null) {
                    Visit pillar = tryPillar(current, pillarTarget);
                    if (pillar != null && (verifiedPillar == null || pillar.distance < verifiedPillar.distance)) {
                        if (verifiedPillar == null) probeRemaining = Math.min(probeRemaining, 48);
                        verifiedPillar = pillar;
                        rememberArrival(pillar);
                    }
                }
                if (moves.unknown()) {
                    unknownBound = Math.min(unknownBound, entry.estimate);
                    double score = entry.remaining + 2 * Math.abs(floor(current.point.y) - goal.y);
                    if (score < frontierDistance - EPSILON && isUsefulFrontier(current.point)) {
                        frontier = current;
                        frontierDistance = score;
                    }
                }
                for (TerrainGeometry.Move move : moves.clear()) {
                    sequence = enqueue(current, move, current.terrain, List.of(), best, pending, targets, sequence,
                            preferWallClearance);
                }
                if (actionTerrain != null) {
                    List<ActionTerrain.Edge> edges = pillarTarget == null
                            ? actionTerrain.moves(current.terrain, current.point, moves)
                            : actionTerrain.openings(current.terrain, current.point, moves);
                    for (ActionTerrain.Edge edge : edges) {
                        sequence = enqueue(current, edge.move(), edge.terrain(), edge.instructions(),
                                best, pending, targets, sequence, false);
                    }
                }
            }
            if (verifiedPillar != null) return new Attempt(Status.COMPLETE, verifiedPillar);
            if (matched != null && unknownBound >= matched.distance - EPSILON) {
                sampleCandidate(matched);
                return new Attempt(Status.COMPLETE, matched);
            }
            boolean targetDataIncomplete = targets.stream().anyMatch(target -> geometry.stands(target).unknown());
            if (frontier != null && targetDataIncomplete) {
                sampleCandidate(frontier);
                return new Attempt(frontier == start ? Status.UNKNOWN : Status.PARTIAL, frontier);
            }
            if (Double.isFinite(unknownBound)) return new Attempt(Status.UNKNOWN, null);
            return new Attempt(Status.UNREACHABLE, null);
        }

        private Visit straightRoute(Block target) {
            int gap = horizontalGap(start.point, target);
            if (gap > 96) return null;
            Visit leveled = moveToLevel(start, target.y);
            Visit bestLine = finishStraight(leveled, target);
            if (bestLine != null) rememberArrival(bestLine);
            if (gap == 0 || searchStopped()) return bestLine;
            Visit approached = finishStraight(start, target);
            if (approached != null && (bestLine == null || approached.distance < bestLine.distance)) {
                rememberArrival(approached);
                return approached;
            }
            return bestLine;
        }

        private Visit finishStraight(Visit from, Block target) {
            if (from == null) return null;
            Visit aligned = straightApproach(from, target);
            return aligned == null ? null : moveToLevel(aligned, target.y);
        }

        private Visit moveToLevel(Visit from, int y) {
            int levels = y - Block.of(from.point).y;
            if (levels > remaining || levels > actionTerrain.remainingPlacements(from.terrain)) return null;
            Visit top = from;
            if (levels != 0) {
                Block column = Block.of(from.point);
                Vec center = new Vec(column.x + .5, from.point.y, column.z + .5);
                if (!center.equals(top.point)) {
                    TerrainGeometry.Move move = actionTerrain.walk(top.terrain, top.point).clear().stream()
                            .filter(candidate -> lastPoint(candidate.points()).equals(center)).findFirst().orElse(null);
                    if (move != null) top = extend(top, move, top.terrain, List.of());
                }
            }
            if (levels < 0) return descendColumn(top, y);
            for (int i = 0; i < levels; i++) {
                if (searchStopped()) return null;
                ActionTerrain.Edge edge = actionTerrain.pillar(top.terrain, top.point);
                if (edge == null) return null;
                remaining--;
                top = extend(top, edge.move(), edge.terrain(), edge.instructions());
            }
            return top;
        }

        private Visit descendColumn(Visit from, int y) {
            Visit current = from;
            while (Block.of(current.point).y > y) {
                if (searchStopped() || remaining == 0) return null;
                Block column = Block.of(current.point);
                var ordinary = actionTerrain.walk(current.terrain, current.point);
                ActionTerrain.Edge drop = actionTerrain.moves(current.terrain, current.point, ordinary).stream()
                        .filter(edge -> {
                            Block landing = Block.of(lastPoint(edge.move().points()));
                            return landing.x == column.x && landing.z == column.z && landing.y >= y && landing.y < column.y;
                        })
                        .min(Comparator.comparingDouble(edge -> lastPoint(edge.move().points()).y()))
                        .orElse(null);
                if (drop == null) return null;
                remaining--;
                current = extend(current, drop.move(), drop.terrain(), drop.instructions());
            }
            return current;
        }

        private Visit straightApproach(Visit from, Block target) {
            Visit current = from;
            while (horizontalGap(current.point, target) != 0) {
                if (searchStopped() || remaining == 0) return null;
                int gap = horizontalGap(current.point, target);
                double maxY = Math.max(current.point.y, target.y);
                var moves = actionTerrain.walk(current.terrain, current.point);
                TerrainGeometry.Move walk = moves.clear().stream()
                        .filter(move -> towardColumn(move, target, gap, maxY))
                        .min(Comparator.comparingDouble(move -> lineCost(move, target)))
                        .orElse(null);
                if (walk != null) {
                    current = extend(current, walk, current.terrain, List.of());
                } else {
                    ActionTerrain.Edge step = actionTerrain.moves(current.terrain, current.point, moves).stream()
                            .filter(edge -> towardColumn(edge.move(), target, gap, maxY))
                            .min(Comparator.comparingDouble(edge -> lineCost(edge.move(), target)))
                            .orElse(null);
                    if (step == null) return null;
                    current = extend(current, step.move(), step.terrain(), step.instructions());
                }
                remaining--;
            }
            return current;
        }

        private boolean searchStopped() {
            return cancelled.getAsBoolean() || budgetExpired.getAsBoolean() && !renewBudget();
        }

        private static boolean towardColumn(TerrainGeometry.Move move, Block target, int gap, double maxY) {
            Vec end = lastPoint(move.points());
            return end.y <= maxY + 1e-7 && horizontalGap(end, target) < gap;
        }

        private static double lineCost(TerrainGeometry.Move move, Block target) {
            Vec end = lastPoint(move.points());
            return move.distance() + horizontalGap(end, target) + .25 * Math.abs(end.y - target.y);
        }

        private static int horizontalGap(Vec point, Block target) {
            Block block = Block.of(point);
            return Math.abs(block.x - target.x) + Math.abs(block.z - target.z);
        }

        private static Visit extend(Visit base, TerrainGeometry.Move move, ActionTerrain.State terrain,
                                    List<ActionTerrain.Instruction> instructions) {
            return new Visit(lastPoint(move.points()), base.distance + move.distance(), base, move.points(),
                    terrain, instructions, base.conditional || !instructions.isEmpty());
        }

        private Visit tryPillar(Visit base, Block target) {
            Block column = Block.of(base.point);
            int horizontalGap = Math.abs(column.x - target.x) + Math.abs(column.z - target.z);
            int required = target.y - column.y - horizontalGap;
            if (horizontalGap > 1 || required <= 0 || required > remaining
                    || required > actionTerrain.remainingPlacements(base.terrain)) return null;
            Visit top = base;
            while (!searchStopped()) {
                Block stand = Block.of(top.point);
                if (stand.equals(target)) return top;
                if (horizontalGap != 0 && stand.y >= target.y - 1) {
                    for (TerrainGeometry.Move move : actionTerrain.walk(top.terrain, top.point).clear()) {
                        Vec end = lastPoint(move.points());
                        if (Block.of(end).equals(target)) {
                            return new Visit(end, top.distance + move.distance(), top, move.points(),
                                    top.terrain, List.of(), true);
                        }
                    }
                }
                if (stand.y >= target.y || remaining == 0) return null;
                ActionTerrain.Edge step = actionTerrain.pillar(top.terrain, top.point);
                if (step == null) return null;
                remaining--;
                top = new Visit(lastPoint(step.move().points()), top.distance + step.move().distance(),
                        top, step.move().points(), step.terrain(), step.instructions(), true);
            }
            return null;
        }

        private long enqueue(Visit current, TerrainGeometry.Move move, ActionTerrain.State terrain,
                             List<ActionTerrain.Instruction> instructions, Map<Object, Visit> best,
                             PriorityQueue<QueueEntry> pending, Set<Block> targets, long sequence, boolean preferWallClearance) {
            Vec destination = lastPoint(move.points());
            double travelled = current.distance + move.distance();
            Object position = Visit.position(destination, terrain);
            Visit previous = best.get(position);
            if (previous != null && previous.distance <= travelled + EPSILON) {
                return sequence;
            }
            if (preferWallClearance) {
                travelled += move.distance() * (wallCost(current.terrain, current.point) + wallCost(terrain, destination)) / 2;
                if (previous != null && previous.distance <= travelled + EPSILON) return sequence;
            }
            boolean conditional = current.conditional || !instructions.isEmpty();
            Visit next = new Visit(destination, travelled, current, move.points(), terrain, instructions, conditional);
            rememberArrival(next);
            best.put(position, next);
            double heuristic = distanceToTargets(destination, targets);
            pending.add(new QueueEntry(next, travelled + heuristic, heuristic, sequence));
            return sequence + 1;
        }

        private void sampleCandidate(Visit end) {
            if (candidateSample == null) return;
            Visit visible = end;
            while (visible.parent != null && (visible.conditional || distance(visible.point, start.point) > PREVIEW_RADIUS)) {
                visible = visible.parent;
            }
            if (visible.parent != null) candidateSample.accept(trace(visible, 96));
        }

        private boolean isUsefulFrontier(Vec point) {
            // Do not guide to the area underneath or above the destination before a floor connection is known.
            int floorDifference = Math.abs(floor(point.y) - goal.y);
            double dx = point.x - (goal.x + .5);
            double dz = point.z - (goal.z + .5);
            int near = Math.max(3, goal.size / 2 + 1);
            return floorDifference < 2 || dx * dx + dz * dz > near * near;
        }

        private Result result(Status status, Visit end) {
            if (end == null || end == start && status != Status.COMPLETE) {
                return new Result(status, List.of(), debugNodes());
            }
            List<Vec> path = trace(end, Integer.MAX_VALUE);
            ArrayDeque<Action> instructions = new ArrayDeque<>();
            int waypoint = path.size();
            for (Visit current = end; current.parent != null; current = current.parent) {
                waypoint -= current.edge.size();
                for (int i = current.instructions.size() - 1; i >= 0; i--) {
                    ActionTerrain.Instruction instruction = current.instructions.get(i);
                    Block block = instruction.block();
                    instructions.addFirst(new Action(instruction.type(), block.x, block.y, block.z,
                            waypoint + instruction.offset()));
                }
            }
            return new Result(status, path, debugNodes(), List.copyOf(instructions));
        }

        private List<Vec> trace(Visit end, int limit) {
            ArrayDeque<Vec> points = new ArrayDeque<>();
            for (Visit current = end; current != null && points.size() < limit; current = current.parent) {
                if (current.parent == null) {
                    points.addFirst(current.point);
                } else {
                    for (int i = current.edge.size() - 1; i >= 0 && points.size() < limit; i--) {
                        points.addFirst(current.edge.get(i));
                    }
                }
            }
            return List.copyOf(points);
        }

        private List<Vec> debugNodes() {
            return debug == null ? List.of() : debug;
        }
    }

    /** Enumerates only the ranks needed to find or rule out a candidate. */
    private static final class RankedBlocks {
        private final Goal goal;
        private final PriorityQueue<Block> queue;
        private final Set<Block> visited = new HashSet<>();

        RankedBlocks(Goal goal, Block center) {
            this.goal = goal;
            queue = new PriorityQueue<>(Comparator.comparingLong((Block block) -> block.rank(goal))
                    .thenComparingInt(Block::x).thenComparingInt(Block::y).thenComparingInt(Block::z));
            visited.add(center);
            queue.add(center);
        }

        boolean isEmpty() {
            return queue.isEmpty();
        }

        long firstRank() {
            return queue.element().rank(goal);
        }

        Block next() {
            Block block = queue.remove();
            for (int i = 0; i < CARDINAL_X.length; i++) {
                long x = (long) block.x + CARDINAL_X[i];
                long y = (long) block.y + CARDINAL_Y[i];
                long z = (long) block.z + CARDINAL_Z[i];
                if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || y < Integer.MIN_VALUE
                        || y > Integer.MAX_VALUE || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) {
                    continue;
                }
                Block next = new Block((int) x, (int) y, (int) z);
                if (next.within(goal) && visited.add(next)) {
                    queue.add(next);
                }
            }
            return block;
        }
    }

    private static double distanceToTargets(Vec point, Set<Block> targets) {
        double nearest = Double.POSITIVE_INFINITY;
        for (Block target : targets) {
            double dx = axisDistance(point.x, target.x);
            double dy = axisDistance(point.y, target.y);
            double dz = axisDistance(point.z, target.z);
            nearest = Math.min(nearest, dx * dx + dy * dy + dz * dz);
        }
        return Math.sqrt(nearest);
    }

    private static double axisDistance(double point, int min) {
        return Math.max(0, Math.max(min - point, point - (min + 1d)));
    }

    static Vec lastPoint(List<Vec> points) {
        return points.get(points.size() - 1);
    }

    static double distance(Vec from, Vec to) {
        return Math.sqrt(square(from.x - to.x) + square(from.y - to.y) + square(from.z - to.z));
    }

    private static double square(double value) {
        return value * value;
    }

    static int floor(double value) {
        return (int) Math.floor(value);
    }
}
