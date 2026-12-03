package dev.navigation.path;

import dev.navigation.path.Pathfinder.Block;
import dev.navigation.path.Pathfinder.Goal;
import dev.navigation.path.Pathfinder.Result;
import dev.navigation.path.Pathfinder.Snapshot;
import dev.navigation.path.Pathfinder.Status;
import dev.navigation.path.Pathfinder.Vec;
import dev.navigation.path.TerrainGeometry.Check;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Plans collision-checked flight through loaded terrain. */
public final class FlightPathfinder {
    private static final double EPSILON = 1e-7;
    private static final double STEP = .5;
    private static final double MAX_SEGMENT = 3;
    private static final double MAX_DIRECT_DISTANCE = 512;
    private static final int DEBUG_LIMIT = 1_024;
    private static final int SMOOTH_LOOKAHEAD = 12;
    private static final List<Vec> OFFSETS = List.of(
            new Vec(-STEP, 0, 0), new Vec(STEP, 0, 0), new Vec(0, -STEP, 0), new Vec(0, STEP, 0),
            new Vec(0, 0, -STEP), new Vec(0, 0, STEP));

    private record Visit(Vec point, double travelled, double remaining, Visit parent) {
        double estimate() { return travelled + remaining; }
    }

    private record Connection(Check check, List<Vec> points) {}

    public Result search(Snapshot terrain, Vec start, Goal goal, int maxNodes, BooleanSupplier cancelled,
                         BooleanSupplier budgetExpired, BooleanSupplier nextBudget, Consumer<List<Vec>> debugSample,
                         Consumer<List<Vec>> candidateSample) {
        if (maxNodes < 0) throw new IllegalArgumentException("Node budget cannot be negative");
        if (cancelled.getAsBoolean()) return new Result(Status.CANCELLED, List.of(), List.of());
        if (!supported(goal.x(), goal.y(), goal.z())) return new Result(Status.UNREACHABLE, List.of(), List.of());
        var geometry = new TerrainGeometry(terrain);
        Check startCheck = geometry.clearance(start, start);
        if (startCheck != Check.CLEAR) {
            return new Result(startCheck == Check.UNKNOWN ? Status.UNKNOWN : Status.UNREACHABLE, List.of(), List.of());
        }
        var center = new Block(goal.x(), goal.y(), goal.z());
        if (center.equals(Block.of(start))) return new Result(Status.COMPLETE, List.of(start), List.of());
        var target = new Vec(goal.x() + .5, goal.y(), goal.z() + .5);
        double initialDistance = Pathfinder.distance(start, target);
        if (initialDistance <= MAX_DIRECT_DISTANCE && !budgetExpired.getAsBoolean()) {
            Connection direct = connect(geometry, start, target);
            if (direct.check() == Check.CLEAR) {
                if (cancelled.getAsBoolean()) return new Result(Status.CANCELLED, List.of(), List.of());
                var path = new ArrayList<Vec>(direct.points().size() + 1);
                path.add(start);
                path.addAll(direct.points());
                return new Result(Status.COMPLETE, path, List.of());
            }
        }

        var pending = new PriorityQueue<>(Comparator.comparingDouble(Visit::estimate)
                .thenComparingDouble(Visit::remaining));
        var visited = new HashMap<Vec, Visit>();
        var origin = new Visit(start, 0, initialDistance, null);
        boolean unknown = seed(geometry, origin, target, pending, visited);
        boolean targetUnknown = geometry.clearance(target, target) == Check.UNKNOWN;
        Visit arrival = Block.of(start).within(goal) ? origin : null;
        Visit frontier = null;
        var debug = new ArrayList<Vec>();
        int expanded = 0;
        int left = maxNodes;
        while (!pending.isEmpty()) {
            if (cancelled.getAsBoolean()) return new Result(Status.CANCELLED, List.of(), debug);
            Visit current = pending.remove();
            if (visited.get(current.point()) != current) continue;
            Block block = Block.of(current.point());
            if (block.equals(center)) return complete(geometry, current, debug);
            if (block.within(goal) && closerArrival(current, arrival, goal)) arrival = current;
            if (left == 0 || budgetExpired.getAsBoolean()) {
                if (arrival != null) return complete(geometry, arrival, debug);
                if (maxNodes == 0 || !nextBudget.getAsBoolean()) {
                    return new Result(cancelled.getAsBoolean() ? Status.CANCELLED : Status.LIMIT, List.of(), debug);
                }
                left = maxNodes;
            }
            left--;
            expanded++;
            if (candidateSample != null && expanded % 32 == 0 && current.travelled() <= 60) {
                candidateSample.accept(trace(current));
            }
            if (debugSample != null && debug.size() < DEBUG_LIMIT) {
                debug.add(current.point());
                if (debug.size() % 64 == 0) debugSample.accept(List.copyOf(debug));
            }
            for (Vec offset : OFFSETS) {
                Vec point = current.point();
                double x = point.x() + offset.x(), y = point.y() + offset.y(), z = point.z() + offset.z();
                if (!supported(x, y, z)) continue;
                var neighbor = new Vec(x, y, z);
                Visit previous = visited.get(neighbor);
                if (previous != null && previous.travelled() <= current.travelled() + STEP + EPSILON) continue;
                Check clearance = geometry.clearance(point, neighbor);
                if (clearance == Check.CLEAR) {
                    enqueue(current, neighbor, target, pending, visited);
                } else if (clearance == Check.UNKNOWN) {
                    unknown = true;
                    if (current.remaining() + 1 < initialDistance
                            && (frontier == null || current.remaining() < frontier.remaining())) frontier = current;
                }
            }
        }
        if (arrival != null) return complete(geometry, arrival, debug);
        if (targetUnknown && frontier != null) return new Result(Status.PARTIAL, smooth(geometry, trace(frontier)), debug);
        return new Result(unknown ? Status.UNKNOWN : Status.UNREACHABLE, List.of(), debug);
    }

    public boolean canArriveWithin(Snapshot terrain, Vec from, Vec to, double radius) {
        return Pathfinder.distance(from, to) <= radius && new TerrainGeometry(terrain).clearance(from, to) == Check.CLEAR;
    }

    /** Returns the verified waypoints after the start, including the connection point. */
    public List<Vec> clearConnection(Snapshot terrain, Vec from, Vec to, double maxDistance) {
        if (Pathfinder.distance(from, to) > maxDistance) return List.of();
        return connect(new TerrainGeometry(terrain), from, to).points();
    }

    private static boolean supported(double x, double y, double z) {
        return supported(x) && supported(y) && supported(z);
    }

    private static boolean supported(double value) {
        return value > Integer.MIN_VALUE + 8d && value < Integer.MAX_VALUE - 8d;
    }

    private static boolean seed(TerrainGeometry geometry, Visit origin, Vec target,
                                PriorityQueue<Visit> pending, Map<Vec, Visit> visited) {
        Vec start = origin.point();
        double x = Math.floor(start.x() * 2) / 2;
        double y = Math.floor(start.y() * 2) / 2;
        double z = Math.floor(start.z() * 2) / 2;
        boolean unknown = false;
        for (double dx : new double[]{0, STEP}) {
            for (double dy : new double[]{0, STEP}) {
                for (double dz : new double[]{0, STEP}) {
                    if (!supported(x + dx, y + dy, z + dz)) continue;
                    var point = new Vec(x + dx, y + dy, z + dz);
                    Check clearance = geometry.clearance(start, point);
                    if (clearance == Check.CLEAR) {
                        if (point.equals(start)) {
                            visited.put(start, origin);
                            pending.add(origin);
                        } else enqueue(origin, point, target, pending, visited);
                    } else if (clearance == Check.UNKNOWN) unknown = true;
                }
            }
        }
        return unknown;
    }

    private static void enqueue(Visit parent, Vec point, Vec target, PriorityQueue<Visit> pending, Map<Vec, Visit> visited) {
        double distance = parent.travelled() + Pathfinder.distance(parent.point(), point);
        var visit = new Visit(point, distance, Pathfinder.distance(point, target), parent);
        visited.put(point, visit);
        pending.add(visit);
    }

    private static boolean closerArrival(Visit candidate, Visit current, Goal goal) {
        if (current == null) return true;
        long rank = Block.of(candidate.point()).rank(goal);
        long currentRank = Block.of(current.point()).rank(goal);
        return rank < currentRank || rank == currentRank && candidate.travelled() < current.travelled() - EPSILON;
    }

    private static Result complete(TerrainGeometry geometry, Visit arrival, List<Vec> debug) {
        return new Result(Status.COMPLETE, smooth(geometry, trace(arrival)), debug);
    }

    private static List<Vec> trace(Visit end) {
        var points = new ArrayDeque<Vec>();
        for (Visit visit = end; visit != null; visit = visit.parent()) points.addFirst(visit.point());
        return List.copyOf(points);
    }

    private static List<Vec> smooth(TerrainGeometry geometry, List<Vec> path) {
        var route = new ArrayList<Vec>();
        route.add(path.getFirst());
        int index = 0;
        while (index < path.size() - 1) {
            int next = Math.min(index + SMOOTH_LOOKAHEAD, path.size() - 1);
            Connection connection = connect(geometry, path.get(index), path.get(next));
            while (connection.check() != Check.CLEAR && next > index + 1) {
                connection = connect(geometry, path.get(index), path.get(--next));
            }
            route.addAll(connection.points());
            index = next;
        }
        return route;
    }

    private static Connection connect(TerrainGeometry geometry, Vec from, Vec to) {
        int count = Math.max(1, (int) Math.ceil(Pathfinder.distance(from, to) / MAX_SEGMENT));
        var points = new ArrayList<Vec>(count);
        Vec previous = from;
        for (int step = 1; step <= count; step++) {
            double t = (double) step / count;
            Vec point = step == count ? to : new Vec(from.x() + (to.x() - from.x()) * t,
                    from.y() + (to.y() - from.y()) * t, from.z() + (to.z() - from.z()) * t);
            Check clearance = geometry.clearance(previous, point);
            if (clearance != Check.CLEAR) return new Connection(clearance, List.of());
            points.add(point);
            previous = point;
        }
        return new Connection(Check.CLEAR, points);
    }
}
