package dev.navigation.path;

import dev.navigation.path.Pathfinder.Box;
import dev.navigation.path.Pathfinder.Cell;
import dev.navigation.path.Pathfinder.Goal;
import dev.navigation.path.Pathfinder.Snapshot;
import dev.navigation.path.Pathfinder.Status;
import dev.navigation.path.Pathfinder.Vec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FlightPathfinderTest {
    private static final Cell AIR = new Cell(true, false, List.of());
    private static final Cell SOLID = new Cell(true, false, List.of(new Box(0, 0, 0, 1, 1, 1)));
    private static final Cell UNKNOWN = new Cell(false, false, List.of());
    private final FlightPathfinder engine = new FlightPathfinder();

    @Test
    void directFlightCanStartAndFinishInMidairWithBoundedSegments() {
        Snapshot open = (x, y, z) -> AIR;
        Vec start = new Vec(.37, 3.01, .53);
        Vec end = new Vec(.5, 16, .5);
        var result = engine.search(open, start, new Goal(0, 16, 0, 1), 8,
                () -> false, () -> false, () -> false, null, null);
        assertEquals(Status.COMPLETE, result.status());
        assertEquals(start, result.path().get(0));
        assertEquals(end, Pathfinder.lastPoint(result.path()));
        assertSegmentsClear(open, result.path());
        assertTrue(engine.canArriveWithin(open, new Vec(.5, 15, .5), end, 1.5));
    }

    @Test
    void safelyFliesAroundAnObstacleAcrossContinuations() {
        Snapshot tunnel = (x, y, z) -> x < 0 || x > 8 || y <= 0 || y >= 5 || z < 0 || z > 6
                || x == 3 && z < 5 ? SOLID : AIR;
        Vec start = new Vec(1.5, 2, 2.5);
        var goal = new Goal(6, 2, 2, 1);
        var renewals = new AtomicInteger();
        var result = engine.search(tunnel, start, goal, 15, () -> false, () -> false,
                () -> renewals.incrementAndGet() <= 150, null, null);
        assertEquals(Status.COMPLETE, result.status());
        assertTrue(renewals.get() > 0);
        assertTrue(result.path().stream().anyMatch(point -> point.z() >= 5.3));
        assertSegmentsClear(tunnel, result.path());
    }

    @Test
    void partialFlightStopsBeforeUnloadedTerrainAndCannotArriveThroughAWall() {
        Snapshot tunnel = (x, y, z) -> y <= 0 || y >= 4 || z != 0 || x < 0 ? SOLID : x >= 5 ? UNKNOWN : AIR;
        var result = engine.search(tunnel, new Vec(.5, 1, .5), new Goal(7, 1, 0, 1), 1_000,
                () -> false, () -> false, () -> false, null, null);
        assertEquals(Status.PARTIAL, result.status());
        assertTrue(Pathfinder.lastPoint(result.path()).x() < 5);
        assertSegmentsClear(tunnel, result.path());
        Snapshot wall = (x, y, z) -> x == 1 ? SOLID : AIR;
        assertFalse(engine.canArriveWithin(wall, new Vec(.7, 1, .5), new Vec(2.3, 1, .5), 2));
    }

    @Test
    void reconnectsWithBoundedSegmentsOnlyThroughKnownClearTerrain() {
        Vec start = new Vec(.5, 4, .5);
        Vec rejoin = new Vec(12.5, 6, .5);
        Snapshot open = (x, y, z) -> AIR;
        var connection = engine.clearConnection(open, start, rejoin, 64);
        assertFalse(connection.isEmpty());
        assertEquals(rejoin, Pathfinder.lastPoint(connection));
        assertTrue(engine.canArriveWithin(open, start, connection.get(0), 3.001));
        assertSegmentsClear(open, connection);
        assertTrue(engine.clearConnection((x, y, z) -> x == 7 ? SOLID : AIR, start, rejoin, 64).isEmpty());
        assertTrue(engine.clearConnection((x, y, z) -> x == 7 ? UNKNOWN : AIR, start, rejoin, 64).isEmpty());
        assertTrue(engine.clearConnection(open, start, rejoin, 10).isEmpty());
    }

    private void assertSegmentsClear(Snapshot snapshot, List<Vec> path) {
        for (int i = 1; i < path.size(); i++) {
            assertTrue(engine.canArriveWithin(snapshot, path.get(i - 1), path.get(i), 3.001));
        }
    }
}
