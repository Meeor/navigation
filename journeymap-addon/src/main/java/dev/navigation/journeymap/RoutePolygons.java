package dev.navigation.journeymap;

import dev.navigation.path.Pathfinder.Vec;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class RoutePolygons {
    // Three blocks keep the route legible at JourneyMap's default minimap zoom.
    private static final int NEAR_EDGE = -1;
    private static final int FAR_EDGE = 2;

    private RoutePolygons() {}

    static Set<List<BlockPos>> project(List<Vec> path) {
        var points = new ArrayList<BlockPos>();
        for (Vec node : path) {
            BlockPos point = BlockPos.ofFloored(node.x(), 0, node.z());
            if (!points.isEmpty() && points.getLast().equals(point)) continue;
            if (points.size() >= 2 && straight(points.get(points.size() - 2), points.getLast(), point)) {
                points.set(points.size() - 1, point);
            } else {
                points.add(point);
            }
        }
        if (points.size() < 2) return Set.of();

        var polygons = new LinkedHashSet<List<BlockPos>>();
        for (int i = 1; i < points.size(); i++) {
            BlockPos start = points.get(i - 1);
            BlockPos end = points.get(i);
            int dx = end.getX() - start.getX();
            int dz = end.getZ() - start.getZ();
            boolean alongX = Math.abs(dx) >= Math.abs(dz);
            int offsetX = alongX ? 0 : 1;
            int offsetZ = alongX ? 1 : 0;
            BlockPos startNear = start.add(offsetX * NEAR_EDGE, 0, offsetZ * NEAR_EDGE);
            BlockPos endNear = end.add(offsetX * NEAR_EDGE, 0, offsetZ * NEAR_EDGE);
            BlockPos startFar = start.add(offsetX * FAR_EDGE, 0, offsetZ * FAR_EDGE);
            BlockPos endFar = end.add(offsetX * FAR_EDGE, 0, offsetZ * FAR_EDGE);
            if (dx * offsetZ - dz * offsetX > 0) {
                polygons.add(List.of(startNear, endNear, endFar, startFar));
            } else {
                polygons.add(List.of(endNear, startNear, startFar, endFar));
            }
        }
        // Cover the join between strips that meet at an angle.
        for (BlockPos point : points) {
            polygons.add(List.of(point.add(NEAR_EDGE, 0, NEAR_EDGE), point.add(FAR_EDGE, 0, NEAR_EDGE),
                    point.add(FAR_EDGE, 0, FAR_EDGE), point.add(NEAR_EDGE, 0, FAR_EDGE)));
        }
        return polygons;
    }

    private static boolean straight(BlockPos a, BlockPos b, BlockPos c) {
        long x1 = b.getX() - a.getX(), z1 = b.getZ() - a.getZ();
        long x2 = c.getX() - b.getX(), z2 = c.getZ() - b.getZ();
        return x1 * z2 == z1 * x2 && x1 * x2 + z1 * z2 > 0;
    }
}
