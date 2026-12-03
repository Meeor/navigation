package dev.navigation.path;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.navigation.path.Pathfinder.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class PathfinderTest {
    private static final Pathfinder.Box CUBE = new Pathfinder.Box(0, 0, 0, 1, 1, 1);
    private static final Pathfinder.Cell AIR = new Pathfinder.Cell(true, false, List.of());
    private static final Pathfinder.Cell STONE = new Pathfinder.Cell(true, false, List.of(CUBE));
    private static final Pathfinder.Cell PANE = shape(new Pathfinder.Box(.4375, 0, 0, .5625, 1, 1));
    private static final Pathfinder.Cell UNKNOWN_CELL = new Pathfinder.Cell(false, false, List.of());
    private final Pathfinder pathfinder = new Pathfinder();

    @Test
    void selectsExactNegativeBlockEvenWhenStartingInsideArrivalCube() {
        World world = new World().floor(-4, -1, -3, -3);
        var result = search(world, -1, 1, -3, -3, 1, -3, 5, 500);
        assertEnd(result, -3, 1, -3);
    }

    @Test
    void fallbackRanksThreeDimensionalBlockDistanceBeforeRouteLength() {
        World world = new World().floor(0, 5, 0, 0);
        world.put(5, 1, 0, STONE).put(5, 2, 0, STONE).put(5, 3, 0, STONE);
        var result = search(world, 2, 1, 0, 5, 1, 0, 5, 500);
        assertEnd(result, 4, 1, 0);
    }

    @Test
    void equalRankUsesShortestActualRouteInsteadOfClosestStartOnMap() {
        World world = new World().floor(0, 4, 0, 4);
        world.wall(2, 1).wall(2, 2).wall(2, 3).wall(0, 1).wall(1, 1).wall(0, 2);
        assertEnd(search(world, 1, 1, 0, 1, 1, 2, 1, 1000), 1, 1, 2);
        var result = search(world, 1, 1, 0, 2, 1, 2, 3, 1000);
        assertEnd(result, 3, 1, 2);
    }

    @Test
    void prefersTheMiddleOfAWideCorridorEvenWhenBothEndsAreAlongAWall() {
        World world = new World().floor(0, 18, 0, 4);
        for (int x = 0; x <= 18; x++) world.wall(x, -1).wall(x, 5);
        var result = search(world, 0, 1, 0, 18, 1, 0, 1, 2_000);
        assertEnd(result, 18, 1, 0);
        assertTrue(result.path().stream().filter(point -> point.x() >= 5 && point.x() <= 13)
                .allMatch(point -> point.z() >= 2 && point.z() <= 3));
    }

    @Test
    void stillUsesTheOnlyOneBlockDoorwayInAWideCorridor() {
        World world = new World().floor(0, 18, 0, 4);
        for (int x = 0; x <= 18; x++) world.wall(x, -1).wall(x, 5);
        for (int z = 1; z <= 4; z++) world.wall(9, z);
        var result = search(world, 0, 1, 2, 18, 1, 2, 1, 2_000);
        assertEnd(result, 18, 1, 2);
        assertTrue(result.path().stream().anyMatch(point -> point.x() == 9.5 && point.z() == .5));
    }

    @Test
    void aKnownLowerPriorityPointCannotReplaceUnknownCenter() {
        World world = new World().floor(0, 3, 0, 0).put(4, 0, 0, UNKNOWN_CELL);
        var result = search(world, 0, 1, 0, 4, 1, 0, 3, 500);
        assertEquals(PARTIAL, result.status());
        assertEquals(3.5, Pathfinder.lastPoint(result.path()).x(), 0.3);
    }

    @Test
    void knownGoalBeyondWallDoesNotPublishAnUnrelatedFrontier() {
        World world = new World().floor(0, 8, 0, 0).wall(4, 0).put(3, 0, 1, UNKNOWN_CELL);
        var result = search(world, 0, 1, 0, 7, 1, 0, 1, 1000);
        assertEquals(UNKNOWN, result.status());
        assertTrue(result.path().isEmpty());
    }

    @Test
    void sealedDestinationIsUnreachableEvenWithUnrelatedUnloadedGround() {
        World world = new World().floor(0, 12, 0, 8).put(-1, 0, 4, UNKNOWN_CELL);
        for (int x = 6; x <= 8; x++) {
            for (int z = 3; z <= 5; z++) {
                if (x != 7 || z != 4) world.wall(x, z);
            }
        }
        world.put(7, 4, 4, STONE);
        var result = search(world, 0, 1, 4, 7, 1, 4, 1, 1000);
        assertEquals(UNREACHABLE, result.status());
        assertTrue(result.path().isEmpty());
    }

    @Test
    void explorationPreviewUsesConnectedWaypoints() {
        World world = new World().floor(0, 12, 0, 0);
        var traces = new java.util.ArrayList<java.util.List<Pathfinder.Vec>>();
        var result = pathfinder.search(world, at(0, 1, 0), new Pathfinder.Goal(11, 1, 0, 1),
                500, () -> false, null, traces::add);
        assertEnd(result, 11, 1, 0);
        assertTrue(traces.stream().filter(trace -> trace.size() > 1).distinct().count() >= 2);
        for (var trace : traces) {
            for (int i = 1; i < trace.size(); i++) {
                assertTrue(Pathfinder.distance(trace.get(i - 1), trace.get(i)) <= Math.sqrt(2));
            }
        }
    }

    @Test
    void distantCandidateSamplesRemainVisibleNearTheSearchOrigin() {
        World world = new World().floor(0, 200, 0, 0);
        var traces = new java.util.ArrayList<List<Pathfinder.Vec>>();
        var result = pathfinder.search(world, at(0, 1, 0), new Pathfinder.Goal(200, 1, 0, 1),
                1000, () -> false, null, traces::add);
        assertEnd(result, 200, 1, 0);
        assertFalse(traces.isEmpty());
        assertTrue(traces.get(traces.size() - 1).stream().allMatch(point -> point.x() <= 60.5));
    }

    @Test
    void nodeLimitDoesNotConfirmLowerPriorityPointAndCancellationDoesNotEmitRoute() {
        World world = new World().floor(0, 10, 0, 0);
        assertEquals(LIMIT, search(world, 0, 1, 0, 10, 1, 0, 3, 2).status());
        var cancelled = pathfinder.search(world, at(0, 1, 0), new Pathfinder.Goal(3, 1, 0, 3), 100, () -> true);
        assertEquals(CANCELLED, cancelled.status());
        assertTrue(cancelled.path().isEmpty());
    }

    @Test
    void nodeLimitUsesTheClosestVerifiedPointWithinTheConfiguredArrivalVolume() {
        World world = new World().floor(0, 6, 0, 0);
        assertEnd(search(world, 0, 1, 0, 5, 1, 0, 7, 2), 2, 1, 0);
    }

    @Test
    void arrivalRadiusUsesAConnectedFootpathUpToOneAndAHalfBlocks() {
        World floor = new World().floor(0, 2, 0, 0);
        var target = at(2, 1, 0);
        var nearby = new Pathfinder.Vec(1, 1, .5);
        assertTrue(pathfinder.canArriveWithin(floor, nearby, target, 1.5));
        assertFalse(pathfinder.canArriveWithin(floor, new Pathfinder.Vec(.95, 1, .5), target, 1.5));
        World divided = new World().floor(0, 2, 0, 0)
                .put(1, 1, 0, shape(new Pathfinder.Box(.45, 0, 0, .55, 1, 1)));
        assertFalse(pathfinder.canArriveWithin(divided, nearby, target, 1.5));
    }

    @Test
    void deadlineKeepsTheVerifiedArrivalWithoutTreatingCancellationAsSuccess() {
        World world = new World().floor(0, 6, 0, 0);
        var start = at(0, 1, 0);
        var goal = new Pathfinder.Goal(2, 1, 0, 5);
        var limited = pathfinder.search(world, start, goal, 500, () -> false, () -> true,
                Pathfinder.Actions.WALKING, null, null);
        assertEnd(limited, 0, 1, 0);
        assertEquals(CANCELLED, pathfinder.search(world, start, goal, 500, () -> true, () -> true,
                Pathfinder.Actions.WALKING, null, null).status());
    }

    @Test
    void renewsNodeBudgetAcrossASerpentineDetourWithoutRevisitingItsStart() {
        World world = new World().floor(0, 35, 0, 0).floor(35, 35, 0, 4)
                .floor(0, 35, 4, 4).floor(0, 0, 4, 8).floor(0, 35, 8, 8);
        var start = at(0, 1, 0);
        var goal = new Pathfinder.Goal(35, 1, 8, 1);
        assertEquals(LIMIT, pathfinder.search(world, start, goal, 24, () -> false).status());
        var renewals = new AtomicInteger();
        var result = pathfinder.searchContinuing(world, start, goal, 24, () -> false, () -> false,
                () -> renewals.getAndIncrement() < 5, Pathfinder.Actions.WALKING, null, null);
        assertEnd(result, 35, 1, 8);
        assertTrue(renewals.get() >= 3);
        assertTrue(result.path().stream().anyMatch(p -> p.x() < 1 && p.z() > 4));
    }

    @Test
    void renewsTimeBudgetAndContinuesAlongDifferentPartsOfARoute() {
        World world = new World().floor(0, 55, 0, 0);
        var elapsed = new AtomicBoolean();
        var renewals = new AtomicInteger();
        var sampledEnds = new java.util.ArrayList<Double>();
        var result = pathfinder.searchContinuing(world, at(0, 1, 0), new Pathfinder.Goal(55, 1, 0, 1),
                1_000, () -> false, elapsed::get, () -> {
                    elapsed.set(false);
                    return renewals.incrementAndGet() <= 5;
                }, Pathfinder.Actions.WALKING, null, candidate -> {
                    if (sampledEnds.size() < 3) {
                        sampledEnds.add(Pathfinder.lastPoint(candidate).x());
                        elapsed.set(true);
                    }
                });
        assertEnd(result, 55, 1, 0);
        assertEquals(3, renewals.get());
        assertTrue(sampledEnds.get(0) < sampledEnds.get(1) && sampledEnds.get(1) < sampledEnds.get(2));
    }

    @Test
    void acceptsAVerifiedArrivalInsteadOfRequestingMoreBudget() {
        World world = new World().floor(0, 6, 0, 0);
        var fallback = pathfinder.searchContinuing(world, at(0, 1, 0), new Pathfinder.Goal(5, 1, 0, 7),
                2, () -> false, () -> false, () -> fail("Verified fallback should finish without another slice"),
                Pathfinder.Actions.WALKING, null, null);
        assertEnd(fallback, 2, 1, 0);
    }

    @Test
    void cancellationAtTheBudgetBoundaryNeverPublishesAPartialRoute() {
        World world = new World().floor(0, 12, 0, 0);
        var cancelled = new AtomicBoolean();
        var result = pathfinder.searchContinuing(world, at(0, 1, 0), new Pathfinder.Goal(12, 1, 0, 1),
                2, cancelled::get, () -> false, () -> {
                    cancelled.set(true);
                    return false;
                }, Pathfinder.Actions.WALKING, null, null);
        assertEquals(CANCELLED, result.status());
        assertTrue(result.path().isEmpty());
    }

    @Test
    void keepsThePlannedBridgeAndMiningActionsAcrossBudgetBoundaries() {
        World world = new World().floor(0, 2, 0, 0).floor(4, 9, 0, 0).wall(5, 0);
        var terrain = new Pathfinder.Snapshot() {
            @Override public Pathfinder.Cell cell(int x, int y, int z) { return world.cell(x, y, z); }
            @Override public boolean attachment(int x, int y, int z) { return world.attachment(x, y, z); }
            @Override public boolean breakable(int x, int y, int z) { return x == 5 && y >= 1 && world.breakable(x, y, z); }
            @Override public boolean placeable(int x, int y, int z) { return x == 3 && y == 0 && z == 0; }
        };
        var actions = new Pathfinder.Actions(true, true, false, false, 1, 0, 0);
        var renewals = new AtomicInteger();
        var result = pathfinder.searchContinuing(terrain, at(0, 1, 0), new Pathfinder.Goal(9, 1, 0, 1),
                8, () -> false, () -> false, () -> renewals.getAndIncrement() < 5, actions, null, null);
        assertEnd(result, 9, 1, 0);
        assertTrue(renewals.get() >= 1);
        assertEquals(1, result.actions().stream().filter(action -> action.type() == Pathfinder.ActionType.PLACE).count());
        assertTrue(result.actions().stream().anyMatch(action -> action.type() == Pathfinder.ActionType.BREAK));
    }

    @Test
    void sameHorizontalColumnStillRespectsFloorSeparation() {
        World world = new World().floor(0, 0, 0, 0).put(0, 3, 0, STONE);
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 0, 4, 0, 1, 500).status());
    }

    @Test
    void doesNotGuideToUnknownContinuationDirectlyBelowAnUpperFloorGoal() {
        World world = new World().floor(0, 4, 0, 0)
                .put(5, 0, 0, UNKNOWN_CELL)
                .put(4, 3, 0, UNKNOWN_CELL);
        var result = search(world, 0, 1, 0, 4, 4, 0, 1, 500);
        assertEquals(UNKNOWN, result.status());
        assertTrue(result.path().isEmpty());
    }

    @Test
    void walksAcrossSlabAndTwoSuccessiveStairRisers() {
        World world = new World().floor(0, 3, 0, 0);
        world.put(1, 1, 0, shape(new Pathfinder.Box(0, 0, 0, 1, .5, 1),
                new Pathfinder.Box(.5, .5, 0, 1, 1, 1)));
        world.put(2, 1, 0, STONE).put(2, 2, 0, shape(new Pathfinder.Box(0, 0, 0, 1, .5, 1),
                new Pathfinder.Box(.5, .5, 0, 1, 1, 1))).put(3, 1, 0, STONE).put(3, 2, 0, STONE);
        var result = search(world, 0, 1, 0, 3, 3, 0, 1, 500);
        assertEnd(result, 3, 3, 0);
        assertTrue(result.path().stream().anyMatch(point -> point.y() == 1.5 || point.y() == 2.5));
    }

    @Test
    void refusesDiagonalsThroughTwoSolidCorners() {
        World world = new World().floor(0, 1, 0, 1).wall(0, 1).wall(1, 0);
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 1, 1, 1, 1, 500).status());
    }

    @Test
    void flatGridShortestPathMatchesIndependentDijkstra() {
        var walls = java.util.Set.of(new Tile(2, 0), new Tile(2, 1), new Tile(2, 2),
                new Tile(4, 3), new Tile(4, 4), new Tile(4, 5));
        World world = new World().floor(0, 6, 0, 6);
        walls.forEach(tile -> world.wall(tile.x(), tile.z()));
        var start = new Tile(0, 0);
        var goal = new Tile(6, 6);
        var result = search(world, start.x(), 1, start.z(), goal.x(), 1, goal.z(), 1, 5000);
        assertEnd(result, goal.x(), 1, goal.z());
        double distance = 0;
        for (int index = 1; index < result.path().size(); index++) {
            var previous = result.path().get(index - 1);
            var next = result.path().get(index);
            assertEquals(1, next.y(), 1e-6);
            distance += Math.hypot(previous.x() - next.x(), previous.z() - next.z());
        }
        assertEquals(referenceDistance(start, goal, walls), distance, 1e-6);
    }

    private record Tile(int x, int z) {
        boolean inside() { return x >= 0 && x <= 6 && z >= 0 && z <= 6; }
    }

    private record Candidate(Tile tile, double distance) {}

    private static double referenceDistance(Tile start, Tile goal, java.util.Set<Tile> walls) {
        var queue = new java.util.PriorityQueue<Candidate>(java.util.Comparator.comparingDouble(Candidate::distance));
        var visited = new java.util.HashSet<Tile>();
        queue.add(new Candidate(start, 0));
        while (!queue.isEmpty()) {
            Candidate candidate = queue.remove();
            Tile current = candidate.tile();
            if (!visited.add(current)) continue;
            if (current.equals(goal)) return candidate.distance();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    var next = new Tile(current.x() + dx, current.z() + dz);
                    if (!next.inside() || walls.contains(next)) continue;
                    if (dx != 0 && dz != 0 && (walls.contains(new Tile(next.x(), current.z()))
                            || walls.contains(new Tile(current.x(), next.z())))) continue;
                    queue.add(new Candidate(next, candidate.distance() + Math.hypot(dx, dz)));
                }
            }
        }
        return Double.POSITIVE_INFINITY;
    }

    @Test
    void respectsOpenDoorGeometryClosedDoorAndCeiling() {
        World world = new World().floor(0, 2, 0, 0);
        var openDoor = shape(new Pathfinder.Box(0, 0, 0, 1, 1, .1875));
        world.put(1, 1, 0, openDoor).put(1, 2, 0, openDoor);
        assertEnd(search(world, 0, 1, 0, 2, 1, 0, 1, 500), 2, 1, 0);
        var closedDoor = shape(new Pathfinder.Box(0, 0, 0, .1875, 1, 1));
        world.put(1, 1, 0, closedDoor).put(1, 2, 0, closedDoor);
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 2, 1, 0, 1, 500).status());
        world.put(1, 1, 0, AIR).put(1, 2, 0, shape(new Pathfinder.Box(0, .5, 0, 1, 1, 1)));
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 2, 1, 0, 1, 500).status());
    }

    @Test
    void jumpRequiresHeadroomAndDropRequiresSafeLanding() {
        World world = new World().floor(0, 1, 0, 0).put(1, 1, 0, STONE);
        assertEnd(search(world, 0, 1, 0, 1, 2, 0, 1, 500), 1, 2, 0);
        world.put(0, 3, 0, STONE);
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 1, 2, 0, 1, 500).status());

        World drop = new World().put(0, 2, 0, STONE).put(1, 0, 0, STONE);
        assertEnd(search(drop, 0, 3, 0, 1, 1, 0, 1, 500), 1, 1, 0);
        drop.put(0, 3, 0, STONE);
        assertEnd(search(drop, 0, 4, 0, 1, 1, 0, 1, 500), 1, 1, 0);
        drop.put(1, 0, 0, new Pathfinder.Cell(true, true, List.of(CUBE)));
        assertEquals(UNREACHABLE, search(drop, 0, 3, 0, 1, 1, 0, 1, 500).status());
    }

    @Test
    void jumpsFromACarpetIntoATwoBlockDoorwayWhenTheCeilingShortensTheArc() {
        var carpet = shape(new Pathfinder.Box(0, 0, 0, 1, .0625, 1));
        World world = new World().put(0, 0, 0, STONE).put(0, 1, 0, carpet)
                .put(1, 1, 0, STONE).put(1, 4, 0, STONE)
                .put(2, 1, 0, STONE);
        var start = new Pathfinder.Vec(.5, 1.0625, .5);
        var goal = new Pathfinder.Goal(2, 2, 0, 1);
        var reachable = pathfinder.search(world, start, goal, 500, () -> false);
        assertEnd(reachable, 2, 2, 0);
        assertTrue(reachable.path().stream().anyMatch(point -> point.y() > 2));

        world.put(1, 3, 0, shape(new Pathfinder.Box(0, .5, 0, 1, 1, 1)));
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false).status());
    }

    @Test
    void keepsActualStartAndDoesNotUseAnUnknownShorterTie() {
        World world = new World().floor(0, 5, 0, 1).wall(4, 0);
        var start = new Pathfinder.Vec(.2, 1, .6);
        var known = pathfinder.search(world, start, new Pathfinder.Goal(4, 1, 0, 3), 1000, () -> false);
        assertEquals(start, known.path().get(0));
        assertEnd(known, 3, 1, 0);
        world.put(2, 0, 0, UNKNOWN_CELL);
        var uncertain = pathfinder.search(world, start, new Pathfinder.Goal(4, 1, 0, 3), 1000, () -> false);
        assertTrue(uncertain.status() == PARTIAL || uncertain.status() == UNKNOWN);
    }

    @Test
    void nearestCandidateUsesVerticalDistanceInArrivalVolume() {
        World world = new World().floor(0, 2, 0, 0).put(2, 1, 0, STONE);
        var result = search(world, 0, 1, 0, 2, 1, 0, 3, 500);
        assertEnd(result, 1, 1, 0);

        World below = new World().put(0, 0, 0, STONE).put(1, 0, 0, STONE).put(2, 0, 0, STONE);
        assertEnd(search(below, 0, 1, 0, 2, 2, 0, 5, 500), 2, 1, 0);
    }

    @Test
    void emitsOptionalImmutableProgressSamples() {
        World world = new World().floor(0, 150, 0, 0);
        var samples = new java.util.ArrayList<List<Pathfinder.Vec>>();
        var result = pathfinder.search(world, at(0, 1, 0), new Pathfinder.Goal(150, 1, 0, 1), 1000,
                () -> false, samples::add);
        assertEnd(result, 150, 1, 0);
        assertFalse(samples.isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> samples.get(0).clear());
        assertTrue(result.debugNodes().size() >= samples.get(samples.size() - 1).size());
        var disabled = pathfinder.search(world, at(0, 1, 0), new Pathfinder.Goal(150, 1, 0, 1), 1000,
                () -> false, null);
        assertTrue(disabled.debugNodes().isEmpty());
    }

    @Test
    void annotatesOnlyConfirmedBreakableObstaclesAndPrefersWalkingDetour() {
        World tunnel = new World().floor(0, 2, 0, 0).wall(1, 0);
        var start = at(0, 1, 0);
        var goal = new Pathfinder.Goal(2, 1, 0, 1);
        var breaking = new Pathfinder.Actions(true, false, false, false, 0, 0, 0);
        assertEquals(UNREACHABLE, pathfinder.search(tunnel, start, goal, 500, () -> false).status());
        var result = pathfinder.search(tunnel, start, goal, 500, () -> false, breaking, null, null);
        assertEnd(result, 2, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.BREAK, 1, 2, 0, 1),
                new Pathfinder.Action(Pathfinder.ActionType.BREAK, 1, 1, 0, 1)), result.actions());
        assertThrows(UnsupportedOperationException.class, () -> result.actions().clear());

        tunnel.floor(0, 2, 1, 1);
        var detour = pathfinder.search(tunnel, start, goal, 500, () -> false, breaking, null, null);
        assertEnd(detour, 2, 1, 0);
        assertTrue(detour.actions().isEmpty());

        World uncertain = new World().floor(0, 2, 0, 0).wall(1, 0).put(1, 2, 1, UNKNOWN_CELL);
        var unsafe = pathfinder.search(uncertain, start, goal, 500, () -> false, breaking, null, null);
        assertNotEquals(COMPLETE, unsafe.status());
        assertTrue(unsafe.actions().isEmpty());
    }

    @Test
    void checksForAWalkingRouteFirstWithoutSkippingAnExactGoalThatNeedsEdits() {
        World world = new World().floor(0, 4, 0, 14);
        for (int z = 0; z < 14; z++) world.wall(2, z);
        var start = at(1, 1, 0);
        var actions = new Pathfinder.Actions(true, true, false, false, 32, 0, 0);
        var detour = pathfinder.searchContinuing(world, start, new Pathfinder.Goal(3, 1, 0, 1), 20_000,
                () -> false, () -> false, () -> false, actions, null, null);
        assertEnd(detour, 3, 1, 0);
        assertTrue(detour.actions().isEmpty());
        assertTrue(detour.path().stream().anyMatch(point -> point.z() >= 14));

        var blockedCenter = pathfinder.searchContinuing(world, start, new Pathfinder.Goal(2, 1, 0, 3), 20_000,
                () -> false, () -> false, () -> false, actions, null, null);
        assertEnd(blockedCenter, 2, 1, 0);
        assertTrue(blockedCenter.actions().stream().anyMatch(action -> action.type() == Pathfinder.ActionType.BREAK));
    }

    @Test
    void lateralBreakCanClearAPartialCollisionAtTheDestination() {
        World tunnel = new World().floor(0, 2, 0, 0).put(1, 1, 0, PANE).put(1, 2, 0, PANE);
        var roof = shape(CUBE);
        for (int x = 0; x <= 2; x++) tunnel.put(x, 3, 0, roof);
        var start = at(0, 1, 0);
        var goal = new Pathfinder.Goal(1, 1, 0, 1);
        var breaking = new Pathfinder.Actions(true, false, false, false, 0, 0, 0);
        assertEquals(UNREACHABLE, pathfinder.search(tunnel, start, goal, 500, () -> false).status());
        var result = pathfinder.search(tunnel, start, goal, 500, () -> false, breaking, null, null);
        assertEnd(result, 1, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.BREAK, 1, 2, 0, 1),
                new Pathfinder.Action(Pathfinder.ActionType.BREAK, 1, 1, 0, 1)), result.actions());
    }

    @Test
    void placedBridgeSupportsLaterMovesAndRespectsInventory() {
        World world = new World().put(0, 0, 0, STONE).put(3, 0, 0, STONE);
        var start = at(0, 1, 0);
        var goal = new Pathfinder.Goal(3, 1, 0, 1);
        var oneBlock = new Pathfinder.Actions(false, true, false, false, 1, 0, 0);
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false, oneBlock, null, null).status());

        var twoBlocks = new Pathfinder.Actions(false, true, false, false, 2, 0, 0);
        var result = pathfinder.search(world, start, goal, 500, () -> false, twoBlocks, null, null);
        assertEnd(result, 3, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.PLACE, 1, 0, 0, 2),
                new Pathfinder.Action(Pathfinder.ActionType.PLACE, 2, 0, 0, 4)), result.actions());
        assertEquals(1.1, result.path().get(1).x(), 1e-6);
    }

    @Test
    void miningTheFloorRequiresAVerifiedSafeDrop() {
        World world = new World().put(0, 4, 0, STONE).put(0, 0, 0, STONE);
        var start = at(0, 5, 0);
        var goal = new Pathfinder.Goal(0, 1, 0, 1);
        var breakOnly = new Pathfinder.Actions(true, false, false, false, 0, 0, 0);
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false, breakOnly, null, null).status());
        var safe = new Pathfinder.Actions(true, false, false, true, 0, 0, 4);
        var result = pathfinder.search(world, start, goal, 500, () -> false, safe, null, null);
        assertEnd(result, 0, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.BREAK, 0, 4, 0, 1),
                new Pathfinder.Action(Pathfinder.ActionType.SAFE_DROP, 0, 1, 0, 1)), result.actions());
        World shortDrop = new World().put(0, 4, 0, STONE).put(0, 2, 0, STONE);
        var shortGoal = new Pathfinder.Goal(0, 3, 0, 1);
        assertEnd(pathfinder.search(shortDrop, start, shortGoal, 500, () -> false, breakOnly, null, null), 0, 3, 0);
    }

    @Test
    void honorsReducedFallProtectionForBothSteppingOffAndMiningThroughAShortDrop() {
        var start = at(0, 3, 0);
        var protection = new Pathfinder.Actions(true, false, true, true, 0, 0, 1);
        World ledge = new World().put(0, 2, 0, STONE).put(1, 0, 0, STONE);
        var ledgeGoal = new Pathfinder.Goal(1, 1, 0, 1);
        assertEnd(pathfinder.search(ledge, start, ledgeGoal, 500, () -> false), 1, 1, 0);
        assertEquals(UNREACHABLE, pathfinder.search(ledge, start, ledgeGoal, 500, () -> false,
                protection, null, null).status());

        World shaft = new World().put(0, 2, 0, STONE).put(0, 0, 0, STONE);
        var shaftGoal = new Pathfinder.Goal(0, 1, 0, 1);
        assertEquals(UNREACHABLE, pathfinder.search(shaft, start, shaftGoal, 500, () -> false,
                protection, null, null).status());
        var bucket = new Pathfinder.Actions(true, false, true, true, 0, 1, 1);
        var landing = pathfinder.search(shaft, start, shaftGoal, 500, () -> false, bucket, null, null);
        assertEnd(landing, 0, 1, 0);
        assertTrue(landing.actions().stream().anyMatch(action -> action.type() == Pathfinder.ActionType.WATER_BUCKET));
    }

    @Test
    void findsAllFloorBreaksThroughTwoThreeAndOneHundredLayers() {
        var mining = new Pathfinder.Actions(true, false, true, true, 0, 0, Double.POSITIVE_INFINITY);
        var start = at(0, 240, 0);
        for (int layers : List.of(2, 3, 100)) {
            for (boolean spaced : List.of(false, true)) {
                World world = new World();
                var expectedBreaks = new java.util.ArrayList<Integer>();
                var expectedLongLandings = new java.util.ArrayList<Integer>();
                int y = 240;
                for (int i = 0; i < layers; i++) {
                    world.put(0, y - 1, 0, STONE);
                    expectedBreaks.add(y - 1);
                    int drop = spaced ? (i % 2 == 0 ? 4 : 2) : 1;
                    y -= drop;
                    if (drop == 4) expectedLongLandings.add(y);
                }
                world.put(0, y - 1, 0, shape(CUBE));
                var goal = new Pathfinder.Goal(0, y, 0, 1);
                var result = pathfinder.search(world, start, goal, 2_000, () -> false, mining, null, null);
                assertEnd(result, 0, y, 0);
                assertEquals(expectedBreaks, result.actions().stream()
                        .filter(action -> action.type() == Pathfinder.ActionType.BREAK).map(Pathfinder.Action::y).toList());
                assertEquals(expectedLongLandings, result.actions().stream()
                        .filter(action -> action.type() == Pathfinder.ActionType.SAFE_DROP).map(Pathfinder.Action::y).toList());

                world.put(0, expectedBreaks.get(layers / 2), 0, shape(CUBE));
                var blocked = pathfinder.search(world, start, goal, 2_000, () -> false, mining, null, null);
                assertEquals(UNREACHABLE, blocked.status());
                assertTrue(blocked.actions().isEmpty());
            }
        }
    }

    @Test
    void buildsUpwardAndClearsAnObstructionOnlyWhenBothActionsAreEnabled() {
        World world = new World().put(0, 0, 0, STONE);
        var start = at(0, 1, 0);
        var goal = new Pathfinder.Goal(0, 2, 0, 1);
        var placeOnly = new Pathfinder.Actions(false, true, false, false, 1, 0, 0);
        var breakOnly = new Pathfinder.Actions(true, false, false, false, 0, 0, 0);
        var both = new Pathfinder.Actions(true, true, false, false, 1, 0, 0);
        var open = pathfinder.search(world, start, goal, 500, () -> false, placeOnly, null, null);
        assertEnd(open, 0, 2, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.PLACE, 0, 1, 0, 1)), open.actions());
        world.put(0, 3, 0, STONE);
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false, placeOnly, null, null).status());
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false, breakOnly, null, null).status());
        var blocked = pathfinder.search(world, start, goal, 500, () -> false, both, null, null);
        assertEnd(blocked, 0, 2, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.BREAK, 0, 3, 0, 1),
                new Pathfinder.Action(Pathfinder.ActionType.PLACE, 0, 1, 0, 1)), blocked.actions());
    }

    @Test
    void findsATallPillarFromAnOpenFloorWithinASmallSearchBudget() {
        World world = new World().floor(-15, 15, -15, 15);
        var start = at(0, 1, 0);
        var goal = new Pathfinder.Goal(7, 21, 0, 1);
        var enoughBlocks = new Pathfinder.Actions(false, true, false, false, 20, 0, 0);
        var result = pathfinder.search(world, start, goal, 450, () -> false, enoughBlocks, null, null);
        assertEnd(result, 7, 21, 0);
        assertEquals(20, result.actions().size());
        assertTrue(result.actions().stream().allMatch(action -> action.type() == Pathfinder.ActionType.PLACE));
    }

    @Test
    void reachesAnElevatedPlatformFromAPillarBesideIt() {
        World world = new World().floor(-15, 15, -15, 15).put(7, 20, 0, STONE);
        var start = at(0, 1, 0);
        var goal = new Pathfinder.Goal(7, 21, 0, 1);
        var enoughBlocks = new Pathfinder.Actions(false, true, false, false, 20, 0, 0);
        var result = pathfinder.search(world, start, goal, 450, () -> false, enoughBlocks, null, null);
        assertEnd(result, 7, 21, 0);
        assertEquals(19, result.actions().size());
        assertTrue(result.actions().stream().allMatch(action -> action.x() != 7 || action.z() != 0));
    }

    @Test
    void climbsFromMinus53ThroughThreeCeilingLayersBeforeWalkingToAnOffsetGoal() {
        World world = new World().put(-4, -54, -7, STONE);
        for (int x = -8; x <= 12; x++) {
            for (int z = -8; z <= -6; z++) {
                for (int y = -33; y <= -31; y++) world.put(x, y, z, STONE);
            }
        }
        var start = at(-4, -53, -7);
        var goal = new Pathfinder.Goal(7, -30, -7, 1);
        var buildAndBreak = new Pathfinder.Actions(true, true, false, false, 23, 0, 0);
        var result = pathfinder.search(world, start, goal, 480, () -> false, buildAndBreak, null, null);
        assertEnd(result, 7, -30, -7);
        assertEquals(List.of(-33, -32, -31), result.actions().stream()
                .filter(action -> action.type() == Pathfinder.ActionType.BREAK).map(Pathfinder.Action::y).toList());
        assertTrue(result.actions().stream().allMatch(action -> action.x() == -4 && action.z() == -7));
    }

    @Test
    void digsAShortHorizontalApproachBeforeClimbingThroughABuriedDestination() {
        World world = new World();
        for (int x = -5; x <= 15; x++) {
            for (int z = -5; z <= 5; z++) {
                for (int y = -56; y <= -27; y++) world.put(x, y, z, STONE);
            }
        }
        world.put(0, -53, 0, AIR).put(0, -52, 0, AIR);
        world.put(0, -44, 0, new Pathfinder.Cell(true, false, List.of(CUBE)));
        var start = at(0, -53, 0);
        var goal = new Pathfinder.Goal(7, -30, 0, 1);
        var buildAndBreak = new Pathfinder.Actions(true, true, false, false, 23, 0, 0);
        var result = pathfinder.search(world, start, goal, 480, () -> false, buildAndBreak, null, null);
        assertEnd(result, 7, -30, 0);
        assertTrue(result.actions().stream().anyMatch(action -> action.type() == Pathfinder.ActionType.BREAK
                && action.y() == -53 && action.x() > 0));
        assertTrue(result.actions().stream().anyMatch(action -> action.type() == Pathfinder.ActionType.PLACE));
    }

    @Test
    void reachesShoreFromSourceWaterAndRequiresBucketForDryLanding() {
        World world = new World().put(0, 5, 0, STONE).put(1, 0, 0, STONE).put(2, 0, 0, STONE);
        var start = at(0, 6, 0);
        var goal = new Pathfinder.Goal(2, 1, 0, 1);
        var noBucket = new Pathfinder.Actions(false, false, true, false, 0, 0, 0);
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false, noBucket, null, null).status());

        var bucket = new Pathfinder.Actions(false, false, true, false, 0, 1, 0);
        var withBucket = pathfinder.search(world, start, goal, 500, () -> false, bucket, null, null);
        assertEnd(withBucket, 2, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.WATER_BUCKET, 1, 1, 0, 2)), withBucket.actions());
        assertEquals(6, withBucket.path().get(1).y(), 1e-6);

        world.put(1, 1, 0, World.WATER);
        var withSource = pathfinder.search(world, start, goal, 500, () -> false, noBucket, null, null);
        assertEnd(withSource, 2, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.WATER_LANDING, 1, 1, 0, 2)), withSource.actions());
        assertEnd(pathfinder.search(world, new Pathfinder.Vec(1.5, 1.4, .5), goal,
                500, () -> false, noBucket, null, null), 2, 1, 0);
    }

    @Test
    void passesAHandOpenableDoorOnlyAfterValidatingBothRotatedHalves() {
        var closed = shape(new Pathfinder.Box(.4375, 0, 0, .5625, 1, 1));
        var open = shape(new Pathfinder.Box(0, 0, 0, 1, 1, .1875));
        var world = new World().floor(0, 2, 0, 0).put(1, 1, 0, closed).put(1, 2, 0, closed);
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 2, 1, 0, 1, 500).status());
        world.openable(1, 1, 0, new Pathfinder.Openable(open, closed));
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 2, 1, 0, 1, 500).status());
        world.openable(1, 1, 0, new Pathfinder.Openable(open, open));
        var result = search(world, 0, 1, 0, 2, 1, 0, 1, 500);
        assertEnd(result, 2, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.OPEN_DOOR, 1, 1, 0, 1)), result.actions());
    }

    @Test
    void opensAPassableTrapdoorAtItsOwnHeightWithoutTreatingItAsEmpty() {
        var closed = shape(new Pathfinder.Box(0, 0, 0, 1, .1875, 1));
        var open = shape(new Pathfinder.Box(0, 0, 0, 1, 1, .1875));
        var world = new World().floor(0, 2, 0, 0).put(1, 2, 0, closed).put(1, 3, 0, STONE)
                .openable(1, 2, 0, new Pathfinder.Openable(open, null));
        var result = search(world, 0, 1, 0, 1, 1, 0, 1, 500);
        assertEnd(result, 1, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.OPEN_DOOR, 1, 2, 0, 1)), result.actions());
    }

    @Test
    void traversesAnOpenFenceGateOnlyWhenThereIsSupportingTerrain() {
        var closedGate = shape(new Pathfinder.Box(.375, 0, 0, .625, 1.5, 1));
        var world = new World().floor(0, 2, 0, 0).put(1, 1, 0, closedGate);
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 2, 1, 0, 1, 500).status());

        world.openable(1, 1, 0, new Pathfinder.Openable(AIR, null));
        var result = search(world, 0, 1, 0, 2, 1, 0, 1, 500);
        assertEnd(result, 2, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.OPEN_DOOR, 1, 1, 0, 1)), result.actions());

        world.put(1, 0, 0, AIR);
        assertEquals(UNREACHABLE, search(world, 0, 1, 0, 2, 1, 0, 1, 500).status());
    }

    @Test
    void onlyMarksDropsWithinActualFallProtectionWhenEnabled() {
        World world = new World().put(0, 4, 0, STONE).put(1, 0, 0, STONE);
        var start = at(0, 5, 0);
        var goal = new Pathfinder.Goal(1, 1, 0, 1);
        var disabled = new Pathfinder.Actions(false, false, false, false, 0, 0, Double.POSITIVE_INFINITY);
        var unsafe = new Pathfinder.Actions(false, false, false, true, 0, 0, 2);
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false, disabled, null, null).status());
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false, unsafe, null, null).status());
        var safe = new Pathfinder.Actions(false, false, false, true, 0, 0, 4);
        var result = pathfinder.search(world, start, goal, 500, () -> false, safe, null, null);
        assertEnd(result, 1, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.SAFE_DROP, 1, 1, 0, 2)), result.actions());
        var risky = new Pathfinder.Actions(false, false, false, false, 0, 0, 3, 4);
        var allowed = pathfinder.search(world, start, goal, 500, () -> false, risky, null, null);
        assertEnd(allowed, 1, 1, 0);
        assertEquals(List.of(new Pathfinder.Action(Pathfinder.ActionType.RISKY_DROP, 1, 1, 0, 2)), allowed.actions());
        var overBudget = new Pathfinder.Actions(false, false, false, false, 0, 0, 3, 3.99);
        assertEquals(UNREACHABLE, pathfinder.search(world, start, goal, 500, () -> false, overBudget, null, null).status());
    }

    private Pathfinder.Result search(World world, int sx, int sy, int sz,
                                     int x, int y, int z, int size, int budget) {
        return pathfinder.search(world, at(sx, sy, sz), new Pathfinder.Goal(x, y, z, size), budget, () -> false);
    }

    private static Pathfinder.Vec at(int x, int y, int z) {
        return new Pathfinder.Vec(x + .5, y, z + .5);
    }

    private static void assertEnd(Pathfinder.Result result, int x, int y, int z) {
        assertEquals(COMPLETE, result.status());
        var end = Pathfinder.lastPoint(result.path());
        assertEquals(x, (int) Math.floor(end.x()));
        assertEquals(y, (int) Math.floor(end.y()));
        assertEquals(z, (int) Math.floor(end.z()));
    }

    private static Pathfinder.Cell shape(Pathfinder.Box... boxes) {
        return new Pathfinder.Cell(true, false, List.of(boxes));
    }

    private static final class World implements Pathfinder.Snapshot {
        private static final Pathfinder.Cell WATER = new Pathfinder.Cell(true, true, List.of());

        private record Block(int x, int y, int z) {}
        private final Map<Block, Pathfinder.Cell> cells = new HashMap<>();
        private final Map<Block, Pathfinder.Openable> openables = new HashMap<>();

        World floor(int minX, int maxX, int minZ, int maxZ) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    put(x, 0, z, STONE);
                }
            }
            return this;
        }

        World wall(int x, int z) {
            return put(x, 1, z, STONE).put(x, 2, z, STONE).put(x, 3, z, STONE);
        }

        World put(int x, int y, int z, Pathfinder.Cell cell) {
            cells.put(new Block(x, y, z), cell);
            return this;
        }

        World openable(int x, int y, int z, Pathfinder.Openable door) {
            openables.put(new Block(x, y, z), door);
            return this;
        }

        @Override
        public Pathfinder.Cell cell(int x, int y, int z) {
            return cells.getOrDefault(new Block(x, y, z), AIR);
        }

        @Override
        public boolean breakable(int x, int y, int z) {
            var cell = cell(x, y, z);
            return cell == STONE || cell == PANE;
        }

        @Override
        public boolean placeable(int x, int y, int z) {
            return cell(x, y, z) == AIR;
        }

        @Override
        public boolean attachment(int x, int y, int z) {
            return cell(x, y, z).equals(STONE);
        }

        @Override
        public boolean water(int x, int y, int z) {
            return cell(x, y, z) == WATER;
        }

        @Override public boolean hasOpenables() { return !openables.isEmpty(); }
        @Override public Pathfinder.Openable openableAt(int x, int y, int z) {
            return openables.get(new Block(x, y, z));
        }
    }
}
