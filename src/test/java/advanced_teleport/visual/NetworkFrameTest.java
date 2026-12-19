package advanced_teleport.visual;

import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.GraphEngine;
import advanced_teleport.graph.GraphSettings;
import org.junit.jupiter.api.Test;

import java.util.List;

import static advanced_teleport.visual.NetworkFrame.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class NetworkFrameTest {
    private static final String DIM = "minecraft:overworld";
    private static final GraphSettings SETTINGS = new GraphSettings(2, 3, 2, 3);
    private final NetworkFrame.History history = new NetworkFrame.History();

    private static Point at(double x, double z) { return new Point(DIM, x, 64, z); }

    private static Road road(String id, int z) {
        return new Road(id, DIM, List.of(at(0, z), at(10, z)), RoadKind.ICE, false);
    }

    private NetworkFrame frame(Point source, Snapshot graph, boolean strict, long tick) {
        return new NetworkFrame(source, 32, graph, new GraphEngine(graph, SETTINGS), strict, history, tick);
    }

    private long lines(NetworkFrame frame, NetworkFrame.Kind kind) {
        return frame.lines.stream().filter(line -> line.color() == kind.color).count();
    }

    @Test void classifiesLocalFeaturesAndFollowsStrictDepartureRules() {
        var city = new City("A", DIM, List.of(at(-2,-2), at(2,-2), at(2,2), at(-2,2)), true);
        var gate = new PortalLink("gate", at(9,0), new Point("minecraft:the_nether", 1,64,1), false);
        var station = new Station("station", "rail", at(10,0), true);
        var graph = new Snapshot(2, List.of(city), List.of(road("rail", 0), road("cut", 12)),
                List.of(station), List.of(gate));
        var active = frame(at(0,0), graph, false, 0);
        active.pending(2, 65, 3);
        assertEquals("A", active.city);
        assertTrue(active.access);
        for (var kind : NetworkFrame.Kind.values()) assertTrue(lines(active, kind) > 0, kind.name());
        var strict = frame(at(0,0), graph, true, 4);
        assertFalse(strict.access);
        assertEquals(0, lines(strict, OPEN));
        assertEquals(1, lines(frame(at(10,0), graph, true, 8), OPEN));
    }

    @Test void clipsLongEdgesAndOmitsRemoteAndCrossDimensionRoads() {
        var nether = "minecraft:the_nether";
        var road = new Road("long", DIM, List.of(at(-1_000_000,0), at(1_000_000,0)), RoadKind.API, true);
        var other = new Road("other", nether, List.of(new Point(nether,0,64,0), new Point(nether,1,64,0)), RoadKind.API, true);
        var graph = new Snapshot(3, List.of(), List.of(road, other, road("far", 200)), List.of(), List.of());
        var frame = frame(at(0,0), graph, false, 0);
        assertEquals(1, frame.lines.size());
        var line = frame.lines.get(0);
        assertEquals(-32, line.x(), .01);
        assertEquals(32, line.x2(), .01);
        assertEquals(1, line.dx());
        assertTrue(frame(at(0,200), graph, false, 4).lines.stream().noneMatch(l -> l.color() == CLOSED.color));
    }

    @Test void showsBrokenRoadTemporarilyAndClearsOnRepairOrWorldChange() {
        var graph = new Snapshot(1, List.of(), List.of(road("rail", 0)), List.of(), List.of());
        var gone = new Snapshot(2, List.of(), List.of(), List.of(), List.of());
        frame(at(0,0), graph, false, 0);
        assertEquals(1, lines(frame(at(0,0), gone, false, 4), CLOSED));
        assertEquals(0, lines(frame(at(0,0), graph, false, 8), CLOSED));
        assertEquals(1, lines(frame(at(0,0), gone, false, 12), CLOSED));
        assertTrue(frame(at(0,0), gone, false, 112).lines.isEmpty());
        frame(at(0,0), graph, false, 116);
        history.clear();
        assertTrue(frame(at(0,0), gone, false, 120).lines.isEmpty());
    }
}
