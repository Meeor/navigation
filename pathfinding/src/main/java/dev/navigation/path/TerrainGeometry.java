package dev.navigation.path;

import dev.navigation.path.Pathfinder.Block;
import dev.navigation.path.Pathfinder.Box;
import dev.navigation.path.Pathfinder.Cell;
import dev.navigation.path.Pathfinder.Snapshot;
import dev.navigation.path.Pathfinder.Vec;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static dev.navigation.path.Pathfinder.distance;
import static dev.navigation.path.Pathfinder.floor;

/** Standing points and swept player collision boxes for a collision snapshot. */
final class TerrainGeometry {
    private static final double EPSILON = 1.0e-7;
    private static final double HALF_WIDTH = 0.3;
    private static final double BODY_HEIGHT = 1.8;
    private static final double MAX_SHAPE_TOP = 1.5;
    private static final double MAX_STEP = 0.6;
    private static final double MAX_JUMP = 1.0;
    static final double MAX_DROP = 3.0;
    private static final double MAX_HORIZONTAL = Math.sqrt(2);
    private static final double COMFORTABLE_WALL_DISTANCE = 2;
    private static final double WALL_COST_PER_BLOCK = .45;
    private static final double[] CENTER = {.5};
    private static final double[] OFFSETS = {.5, .2, .8};
    private static final Box UNKNOWN_BOX = new Box(0, 0, 0, 1, MAX_SHAPE_TOP, 1);
    private static final Box HAZARD_BOX = new Box(0, 0, 0, 1, 1, 1);

    enum Check { CLEAR, UNKNOWN, BLOCKED }

    record Stands(List<Vec> clear, List<Vec> uncertain, boolean unknownSupport) {
        boolean unknown() {
            return unknownSupport || !uncertain.isEmpty();
        }
    }

    record Move(List<Vec> points, double distance) {}

    record Movements(List<Move> clear, boolean unknown) {}

    private record Motion(List<Vec> points, Check check) {}

    private static final Motion NO_MOTION = new Motion(List.of(), Check.BLOCKED);

    private record Interval(double enter, double exit) {
        private static final Interval FULL = new Interval(0, 1);

        Interval intersect(Interval other) {
            if (other == null) {
                return null;
            }
            double lower = Math.max(enter, other.enter);
            double upper = Math.min(exit, other.exit);
            return lower <= upper ? new Interval(lower, upper) : null;
        }
    }

    private final Snapshot snapshot;
    private final Map<Block, Stands> stands = new HashMap<>();
    private final Map<Vec, Double> wallCosts = new HashMap<>();

    TerrainGeometry(Snapshot snapshot) {
        this.snapshot = snapshot;
    }

    Stands stands(Block block) {
        return stands.computeIfAbsent(block, this::findStands);
    }

    double wallCost(Vec point) {
        return wallCosts.computeIfAbsent(point, this::findWallCost);
    }

    private double findWallCost(Vec point) {
        double nearest = COMFORTABLE_WALL_DISTANCE * COMFORTABLE_WALL_DISTANCE;
        double ankles = point.y() + .05;
        double head = point.y() + BODY_HEIGHT;
        for (int x = floor(point.x() - COMFORTABLE_WALL_DISTANCE); x <= floor(point.x() + COMFORTABLE_WALL_DISTANCE); x++) {
            for (int z = floor(point.z() - COMFORTABLE_WALL_DISTANCE); z <= floor(point.z() + COMFORTABLE_WALL_DISTANCE); z++) {
                if (horizontalGapSquared(point, x, z, HAZARD_BOX) >= nearest) continue;
                for (int y = floor(ankles - MAX_SHAPE_TOP); y <= floor(head); y++) {
                    Cell cell = snapshot.cell(x, y, z);
                    if (!cell.known()) continue;
                    if (cell.hazardous() && y + 1 > ankles && y < head) {
                        nearest = Math.min(nearest, horizontalGapSquared(point, x, z, HAZARD_BOX));
                    }
                    for (Box box : cell.boxes()) {
                        if (y + box.maxY() > ankles && y + box.minY() < head) {
                            nearest = Math.min(nearest, horizontalGapSquared(point, x, z, box));
                        }
                    }
                }
            }
        }
        return WALL_COST_PER_BLOCK * (1 - Math.sqrt(nearest) / COMFORTABLE_WALL_DISTANCE);
    }

    private static double horizontalGapSquared(Vec point, int x, int z, Box box) {
        double dx = Math.max(0, Math.max(x + box.minX() - point.x(), point.x() - x - box.maxX()));
        double dz = Math.max(0, Math.max(z + box.minZ() - point.z(), point.z() - z - box.maxZ()));
        return dx * dx + dz * dz;
    }

    private Stands findStands(Block block) {
        Cell below = snapshot.cell(block.x(), block.y() - 1, block.z());
        Cell same = snapshot.cell(block.x(), block.y(), block.z());
        Cell above = snapshot.cell(block.x(), block.y() + 1, block.z());
        TreeSet<Double> heights = new TreeSet<>();
        addTops(heights, below, block.y() - 1, block.y());
        addTops(heights, same, block.y(), block.y());
        boolean unknownSupport = (!below.known() || !same.known()) && !fullBlock(same);
        if (heights.isEmpty()) {
            return new Stands(List.of(), List.of(), unknownSupport);
        }

        double[] offsets = irregular(below) || irregular(same) || irregular(above) ? OFFSETS : CENTER;
        List<Vec> clear = new ArrayList<>();
        List<Vec> uncertain = new ArrayList<>();
        for (double height : heights) {
            for (double x : offsets) {
                for (double z : offsets) {
                    if (!coversCenter(below, block.y() - 1, x, height, z)
                            && !coversCenter(same, block.y(), x, height, z)) {
                        continue;
                    }
                    Vec point = new Vec(block.x() + x, height, block.z() + z);
                    switch (clearance(point, point)) {
                        case CLEAR -> clear.add(point);
                        case UNKNOWN -> uncertain.add(point);
                        case BLOCKED -> { }
                    }
                }
            }
        }
        return new Stands(List.copyOf(clear), List.copyOf(uncertain), unknownSupport);
    }

    private static void addTops(TreeSet<Double> heights, Cell cell, int baseY, int feetY) {
        if (!cell.known() || cell.hazardous()) {
            return;
        }
        for (Box box : cell.boxes()) {
            double top = baseY + box.maxY();
            if (floor(top) == feetY) {
                heights.add(top);
            }
        }
    }

    private static boolean coversCenter(Cell cell, int baseY, double x, double y, double z) {
        if (!cell.known() || cell.hazardous()) {
            return false;
        }
        for (Box box : cell.boxes()) {
            if (Math.abs(baseY + box.maxY() - y) <= EPSILON && x >= box.minX() && x <= box.maxX()
                    && z >= box.minZ() && z <= box.maxZ()) {
                return true;
            }
        }
        return false;
    }

    private static boolean irregular(Cell cell) {
        return cell.boxes().stream().anyMatch(box -> box.minX() > 0 || box.maxX() < 1
                || box.minZ() > 0 || box.maxZ() < 1);
    }

    private static boolean fullBlock(Cell cell) {
        return cell.known() && (cell.hazardous() || cell.boxes().stream().anyMatch(box -> box.minX() <= 0
                && box.maxX() >= 1 && box.minY() <= 0 && box.maxY() >= 1 && box.minZ() <= 0 && box.maxZ() >= 1));
    }

    boolean canEnter(Block target, Vec start) {
        Stands destination = stands(target);
        if (destination.unknown()) return true;
        for (Vec to : destination.clear()) {
            if (couldMove(start, to)) return true;
            for (int x = target.x() - 1; x <= target.x() + 1; x++) {
                for (int z = target.z() - 1; z <= target.z() + 1; z++) {
                    for (int y = floor(to.y() - MAX_JUMP); y <= floor(to.y() + MAX_DROP); y++) {
                        Block source = new Block(x, y, z);
                        if (source.equals(target)) continue;
                        Stands nearby = stands(source);
                        if (nearby.unknown() || nearby.clear().stream().anyMatch(from -> couldMove(from, to))) return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean couldMove(Vec from, Vec to) {
        return motion(from, to, MAX_HORIZONTAL).check() != Check.BLOCKED;
    }

    Move walk(Vec from, Vec to) {
        Motion motion = motion(from, to, MAX_HORIZONTAL);
        return motion.check() == Check.CLEAR ? new Move(motion.points(), length(from, motion.points())) : null;
    }

    boolean canWalkNearby(Vec from, Vec to, double radius) {
        if (standable(from) != Check.CLEAR || standable(to) != Check.CLEAR) return false;
        return from.equals(to) || motion(from, to, radius).check() == Check.CLEAR;
    }

    Move drop(Vec from, Vec to) {
        Block origin = Block.of(from);
        Block destination = Block.of(to);
        if (from.y() - to.y() <= MAX_STEP + EPSILON
                || Math.abs(origin.x() - destination.x()) + Math.abs(origin.z() - destination.z()) != 1
                || Math.hypot(from.x() - to.x(), from.z() - to.z()) > MAX_HORIZONTAL + EPSILON) {
            return null;
        }
        List<Vec> points = descent(from, to);
        return checkMove(from, points) == Check.CLEAR ? new Move(points, length(from, points)) : null;
    }

    Movements moves(Vec from) {
        List<Move> clear = new ArrayList<>();
        boolean unknown = false;
        Block origin = Block.of(from);
        for (int x = origin.x() - 1; x <= origin.x() + 1; x++) {
            for (int z = origin.z() - 1; z <= origin.z() + 1; z++) {
                for (int y = floor(from.y() - MAX_DROP); y <= floor(from.y() + MAX_JUMP); y++) {
                    Block block = new Block(x, y, z);
                    Stands positions = stands(block);
                    if (positions.unknownSupport() && openToUnknownSupport(from, block)) {
                        unknown = true;
                    }
                    for (Vec to : positions.uncertain()) {
                        unknown |= couldMove(from, to);
                    }
                    for (Vec to : positions.clear()) {
                        Motion motion = motion(from, to, MAX_HORIZONTAL);
                        switch (motion.check()) {
                            case CLEAR -> clear.add(new Move(motion.points(), length(from, motion.points())));
                            case UNKNOWN -> unknown = true;
                            case BLOCKED -> { }
                        }
                    }
                }
            }
        }
        return new Movements(clear, unknown);
    }

    private boolean openToUnknownSupport(Vec from, Block block) {
        // A missing support block can contain a top of any height. Test whether the
        // horizontal approach is conclusively sealed by a known full wall.
        if (Block.of(from).x() != block.x() && Block.of(from).z() != block.z()
                && (from.y() < block.y() || from.y() >= block.y() + 1)) {
            return false;
        }
        Cell adjacent = snapshot.cell(block.x(), floor(from.y()), block.z());
        Cell head = snapshot.cell(block.x(), floor(from.y()) + 1, block.z());
        return !fullBlock(adjacent) || !fullBlock(head);
    }

    private Motion motion(Vec from, Vec to, double maxHorizontal) {
        List<Vec> points = trajectory(from, to, maxHorizontal);
        if (points.isEmpty()) return NO_MOTION;
        Check check = checkMove(from, points);
        if (check == Check.BLOCKED && to.y() - from.y() > MAX_STEP + EPSILON) {
            // A head bump can shorten the jump and still leave room to land on the step.
            points = jumpArc(from, to, to.y() + .1);
            check = checkMove(from, points);
        }
        return new Motion(points, check);
    }

    private List<Vec> trajectory(Vec from, Vec to, double maxHorizontal) {
        double dy = to.y() - from.y();
        double horizontal = Math.hypot(to.x() - from.x(), to.z() - from.z());
        if (horizontal <= EPSILON || horizontal > maxHorizontal + EPSILON
                || dy > MAX_JUMP + EPSILON || dy < -MAX_DROP - EPSILON) {
            return List.of();
        }
        if (Math.abs(dy) <= EPSILON) {
            return List.of(to);
        }
        Block source = Block.of(from);
        Block target = Block.of(to);
        if (source.x() != target.x() && source.z() != target.z()) {
            return List.of();
        }
        if (dy > MAX_STEP + EPSILON) {
            if (horizontal > 1.0 + EPSILON || source.x() == target.x() && source.z() == target.z()) {
                return List.of();
            }
            return jumpArc(from, to, from.y() + 1.24);
        }
        if (dy > 0) {
            return List.of(new Vec(from.x(), to.y(), from.z()), to);
        }
        if (dy < -MAX_STEP - EPSILON) {
            return descent(from, to);
        }
        return List.of(new Vec(to.x(), from.y(), to.z()), to);
    }

    private static List<Vec> jumpArc(Vec from, Vec to, double apex) {
        return List.of(new Vec(from.x(), from.y() + .42, from.z()),
                interpolate(from, to, .1, Math.min(from.y() + .75, apex)),
                interpolate(from, to, .18, Math.min(from.y() + 1.002, apex)),
                interpolate(from, to, .34, Math.min(from.y() + 1.16, apex)),
                interpolate(from, to, .5, apex), interpolate(from, to, .68, to.y()), to);
    }

    private List<Vec> descent(Vec from, Vec to) {
        Coverage launch = coverage(from, to, from.y(), from.y());
        if (launch.until > EPSILON && launch.until < 1 - EPSILON) {
            double horizontal = Math.hypot(from.x() - to.x(), from.z() - to.z());
            double beyondLedge = Math.min(1, launch.until + 4 * EPSILON / horizontal);
            return List.of(interpolate(from, to, beyondLedge, from.y()), to);
        }
        return List.of(new Vec(to.x(), from.y(), to.z()), to);
    }

    private static Vec interpolate(Vec from, Vec to, double along, double height) {
        return new Vec(from.x() + (to.x() - from.x()) * along, height,
                from.z() + (to.z() - from.z()) * along);
    }

    private Check checkMove(Vec from, List<Vec> points) {
        Vec to = Pathfinder.lastPoint(points);
        Check result = Check.CLEAR;
        Vec previous = from;
        for (Vec point : points) {
            result = combine(result, clearance(previous, point));
            if (result == Check.BLOCKED) {
                return result;
            }
            previous = point;
        }
        if (Math.abs(to.y() - from.y()) <= MAX_STEP + EPSILON) {
            result = combine(result, supportAcross(from, to));
        } else if (to.y() > from.y()) {
            result = combine(result, supportAcross(points.get(points.size() - 2), to));
        } else {
            // Falling begins once the hitbox leaves the support surface. Clear the
            // whole remaining descent corridor so gravity cannot bring the player
            // into an obstacle between the checked upper and lower waypoints.
            Vec ledge = points.get(0);
            Vec bottom = new Vec(ledge.x(), to.y(), ledge.z());
            result = combine(result, clearance(ledge, bottom));
            result = combine(result, clearance(bottom, to));
            Coverage source = coverage(from, to, from.y(), from.y());
            if (source.until < .5 - EPSILON) {
                result = combine(result, source.unknown ? Check.UNKNOWN : Check.BLOCKED);
            }
        }
        return result;
    }

    private static double length(Vec from, List<Vec> points) {
        Vec previous = from;
        double sum = 0;
        for (Vec point : points) {
            sum += distance(previous, point);
            previous = point;
        }
        return sum;
    }

    Check standable(Vec point) {
        return combine(clearance(point, point), support(point));
    }

    Check support(Vec point) {
        return supportAcross(point, point);
    }

    private Check supportAcross(Vec from, Vec to) {
        Coverage available = coverage(from, to, from.y(), to.y());
        if (available.until >= 1 - EPSILON) {
            return Check.CLEAR;
        }
        return available.unknown ? Check.UNKNOWN : Check.BLOCKED;
    }

    private record Coverage(double until, boolean unknown) {}

    private Coverage coverage(Vec from, Vec to, double firstHeight, double lastHeight) {
        List<Interval> coverage = new ArrayList<>();
        boolean unknown = false;
        for (int x = floor(Math.min(from.x(), to.x()) - HALF_WIDTH + EPSILON);
             x <= floor(Math.max(from.x(), to.x()) + HALF_WIDTH - EPSILON); x++) {
            for (int z = floor(Math.min(from.z(), to.z()) - HALF_WIDTH + EPSILON);
                 z <= floor(Math.max(from.z(), to.z()) + HALF_WIDTH - EPSILON); z++) {
                for (int y = floor(Math.min(firstHeight, lastHeight) - MAX_SHAPE_TOP + EPSILON);
                     y <= floor(Math.max(firstHeight, lastHeight) - EPSILON); y++) {
                    Cell cell = snapshot.cell(x, y, z);
                    if (!cell.known()) {
                        unknown = true;
                    } else if (!cell.hazardous()) {
                        for (Box box : cell.boxes()) {
                            double top = y + box.maxY();
                            if (Math.abs(top - firstHeight) <= EPSILON || Math.abs(top - lastHeight) <= EPSILON) {
                                Interval interval = supportInterval(from, to, x, z, box);
                                if (interval != null) {
                                    coverage.add(interval);
                                }
                            }
                        }
                    }
                }
            }
        }
        coverage.sort(Comparator.comparingDouble(Interval::enter));
        double covered = 0;
        for (Interval interval : coverage) {
            if (interval.enter() > covered + EPSILON) {
                break;
            }
            covered = Math.max(covered, interval.exit());
        }
        return new Coverage(covered, unknown);
    }

    private static Interval supportInterval(Vec from, Vec to, int x, int z, Box box) {
        Interval alongX = axis(from.x(), to.x(), x + box.minX() - HALF_WIDTH + EPSILON,
                x + box.maxX() + HALF_WIDTH - EPSILON);
        return alongX == null ? null : alongX.intersect(axis(from.z(), to.z(),
                z + box.minZ() - HALF_WIDTH + EPSILON, z + box.maxZ() + HALF_WIDTH - EPSILON));
    }

    Check clearance(Vec from, Vec to) {
        boolean unknown = false;
        for (int x = floor(Math.min(from.x(), to.x()) - HALF_WIDTH + EPSILON);
             x <= floor(Math.max(from.x(), to.x()) + HALF_WIDTH - EPSILON); x++) {
            for (int z = floor(Math.min(from.z(), to.z()) - HALF_WIDTH + EPSILON);
                 z <= floor(Math.max(from.z(), to.z()) + HALF_WIDTH - EPSILON); z++) {
                for (int y = floor(Math.min(from.y(), to.y()) - MAX_SHAPE_TOP + EPSILON);
                     y <= floor(Math.max(from.y(), to.y()) + BODY_HEIGHT - EPSILON); y++) {
                    Cell cell = snapshot.cell(x, y, z);
                    if (!cell.known()) {
                        unknown |= intersects(from, to, x, y, z, UNKNOWN_BOX, EPSILON);
                        continue;
                    }
                    if (cell.hazardous() && intersects(from, to, x, y, z, HAZARD_BOX, -EPSILON)) {
                        return Check.BLOCKED;
                    }
                    for (Box box : cell.boxes()) {
                        if (intersects(from, to, x, y, z, box, EPSILON)) {
                            return Check.BLOCKED;
                        }
                    }
                }
            }
        }
        return unknown ? Check.UNKNOWN : Check.CLEAR;
    }

    private static Check combine(Check first, Check second) {
        if (first == Check.BLOCKED || second == Check.BLOCKED) {
            return Check.BLOCKED;
        }
        return first == Check.UNKNOWN || second == Check.UNKNOWN ? Check.UNKNOWN : Check.CLEAR;
    }

    private static boolean intersects(Vec from, Vec to, int x, int y, int z, Box box, double margin) {
        Interval alongX = axis(from.x(), to.x(), x + box.minX() - HALF_WIDTH + margin,
                x + box.maxX() + HALF_WIDTH - margin);
        if (alongX == null) {
            return false;
        }
        Interval horizontal = alongX.intersect(axis(from.z(), to.z(), z + box.minZ() - HALF_WIDTH + margin,
                z + box.maxZ() + HALF_WIDTH - margin));
        return horizontal != null && horizontal.intersect(axis(from.y(), to.y(),
                y + box.minY() - BODY_HEIGHT + margin, y + box.maxY() - margin)) != null;
    }

    private static Interval axis(double from, double to, double min, double max) {
        double delta = to - from;
        if (Math.abs(delta) <= EPSILON) {
            return from >= min && from <= max ? Interval.FULL : null;
        }
        double start = (min - from) / delta;
        double end = (max - from) / delta;
        double enter = Math.max(0, Math.min(start, end));
        double exit = Math.min(1, Math.max(start, end));
        return enter <= exit ? new Interval(enter, exit) : null;
    }
}
