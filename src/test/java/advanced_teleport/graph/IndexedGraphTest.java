package advanced_teleport.graph;

import advanced_teleport.api.RoadCandidate;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.GraphEngine.RouteStep;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class IndexedGraphTest {
    private static final String DIM = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private static final GraphSettings SETTINGS = new GraphSettings(0, 3, 0, 3);

    private static Point p(double x, double z) { return new Point(DIM, x, 64, z); }
    private static Road road(String id, Point... points) {
        return new Road(id, points[0].dimension(), List.of(points), RoadKind.API, true);
    }
    private static Snapshot snapshot(List<Road> roads) {
        return new Snapshot(1, List.of(), roads, List.of(), List.of());
    }

    @Test void includesTouchingNegativeAndOversizeBoxesOnlyOnceAndRespectsDimension() {
        var span = road("span", p(-64, -16), p(64, 32));
        var large = road("long", p(-1_000_000, 0), p(1_000_000, 0));
        var other = road("other", new Point(NETHER, 0, 64, 0), new Point(NETHER, 16, 64, 0));
        var far = road("far", p(80, 8), p(96, 8));
        var graph = snapshot(List.of(span, large, other, far));
        var index = RoadSpatialIndex.of(graph);
        assertEquals(List.of(span), index.inBox(DIM, -65, -17, -64, -16));
        var matches = index.inBox(DIM, -40, -10, 48, 16);
        assertEquals(2, matches.size());
        assertEquals(Set.of(span, large), Set.copyOf(matches));
        assertEquals(List.of(span, large, far), index.inBox(DIM, -Double.MAX_VALUE, -1, Double.MAX_VALUE, 10));
        assertEquals(List.of(other), index.inBox(NETHER, 16, 0, 16, 0));
        assertThrows(UnsupportedOperationException.class, () -> index.clear());
        assertSame(large, index.byId("long"));
        assertNull(index.byId("missing"));
        assertEquals("long", RoadCandidate.find(graph, p(-80, 0), 0).get(0).roadId());
    }

    @Test void sharedListSurvivesDeltaAndNoOpObservations() {
        var a = new Road("auto:one", DIM, List.of(p(0, 0), p(1, 0)), RoadKind.ICE, false);
        var base = snapshot(List.of(a));
        var editor = new GraphEditor(base, SETTINGS);
        assertFalse(editor.applyAutomatic(List.of(a), Set.of(a.id())));
        assertSame(base, editor.snapshot());
        editor.registerStation(new Station("station", a.id(), p(0, 0), true));
        var next = editor.snapshot();
        assertSame(base.roads(), next.roads());
        var applied = GraphDelta.between(base, next).apply(base);
        assertSame(base.roads(), applied.roads());
        GraphEngine old = new GraphEngine(base, SETTINGS);
        GraphEngine fresh = old.updated(applied, SETTINGS);
        assertEquals(0, fresh.initializedRoadCount());
        assertTrue(old.activeStations().isEmpty());
        assertEquals(1, fresh.activeStations().size());
        assertEquals(fresh.activeStations(), fresh.reachableStations(p(0, 0), true));
    }

    @Test void reusesIntactEdgesOnAppendAndDisconnectsAnEditedBridge() {
        List<Road> roads = new ArrayList<>();
        for (int i = 0; i < 200; i++) roads.add(road("r" + i, p(i, 0), p(i + 1, 0)));
        var original = new GraphEngine(snapshot(roads), SETTINGS);
        roads.add(road("end", p(200, 0), p(201, 0)));
        var longer = original.updated(snapshot(roads), SETTINGS);
        assertEquals(1, longer.initializedRoadCount());
        assertTrue(longer.sameNetwork(p(0, 0), false, p(201, 0)));
        assertFalse(original.hasAccess(p(201, 0), false));
        assertEquals(List.of(new RouteStep(null, RoadKind.API, null, 201)),
                longer.route(p(0, 0), false, p(201, 0)));
        roads.set(100, road("r100", p(100, 20), p(101, 20)));
        var split = longer.updated(snapshot(roads), SETTINGS);
        assertFalse(split.sameNetwork(p(0, 0), false, p(201, 0)));
        assertEquals(p(100, 0), split.resolve(p(0, 0), p(201, 0), false).orElseThrow());
        assertTrue(split.route(p(0, 0), false, p(201, 0)).isEmpty());
        var bridged = split.updated(snapshot(roads), new GraphSettings(1, 3, 0, 3));
        assertTrue(bridged.sameNetwork(p(0, 0), false, p(201, 0)));
    }

    @Test void routeProvidesCityAndPortalWitnessInOrderAndLosesItAfterPortalDeletion() {
        var city = new City("origin", DIM, List.of(p(-10, -2), p(1, -2), p(1, 2), p(-10, 2)), true);
        Point exit = new Point(NETHER, 1, 64, 2), end = new Point(NETHER, 100, 64, 2);
        Road east = road("east", p(0, 0), p(10, 0)), west = road("west", exit, end);
        var portal = new PortalLink("gate", p(11, 0), exit, true);
        var base = new Snapshot(1, List.of(city), List.of(east, west), List.of(), List.of(portal));
        var graph = new GraphEngine(base, SETTINGS);
        List<RouteStep> expected = List.of(new RouteStep("origin", null, null, 1),
                new RouteStep(null, RoadKind.API, null, 1), new RouteStep(null, null, "gate", 1),
                new RouteStep(null, RoadKind.API, null, 1));
        assertEquals(expected, graph.route(p(-5, 0), false, end));
        var reordered = graph.updated(new Snapshot(2, base.cities(), List.of(west, east), List.of(), base.portals()), SETTINGS);
        assertEquals(expected, reordered.route(p(-5, 0), false, end));
        var lost = graph.updated(new Snapshot(3, base.cities(), base.roads(), List.of(), List.of()), SETTINGS);
        assertFalse(lost.sameNetwork(p(-5, 0), false, end));
        assertTrue(lost.route(p(-5, 0), false, end).isEmpty());
    }

    @Test void alternateEdgesSurviveRandomEditsJustAsInFreshGraphs() {
        var random = new Random(8849);
        var roads = new ArrayList<>(IntStream.range(0, 60)
                .mapToObj(i -> road("r" + i, p(i % 10, i / 10), p(i % 10 + 1, i / 10))).toList());
        var settings = new GraphSettings(1, 2, .5, 2);
        var current = new GraphEngine(snapshot(roads), settings);
        for (int edit = 0; edit < 70; edit++) {
            roads.remove(random.nextInt(roads.size()));
            int x = random.nextInt(35) - 10, z = random.nextInt(12);
            roads.add(road("new" + edit, p(x, z), p(x + 1, z)));
            Collections.shuffle(roads, random);
            var next = snapshot(roads);
            current = current.updated(next, settings);
            var fresh = new GraphEngine(next, settings);
            for (Road road : roads) {
                Point source = road.points().get(0);
                assertEquals(fresh.reachableRoads(source, false), current.reachableRoads(source, false));
            }
        }
    }

    @Test void longPolylinesConnectOnlyAtAnActualCrossing() {
        Point[] diagonal = IntStream.range(0, 2048).mapToObj(i -> p(i, i)).toArray(Point[]::new);
        Point[] parallel = IntStream.range(0, 2048).mapToObj(i -> p(i, i + 8)).toArray(Point[]::new);
        var first = road("a", diagonal);
        var graph = new GraphEngine(snapshot(List.of(first, road("b", parallel))), SETTINGS);
        assertFalse(graph.sameNetwork(diagonal[0], false, parallel[0]));
        parallel[1024] = p(1024, 1023);
        var changed = graph.updated(snapshot(List.of(first, road("b", parallel))), SETTINGS);
        assertTrue(changed.sameNetwork(diagonal[0], false, parallel[0]));
    }
}
