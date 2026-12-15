package advanced_teleport.api;

import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.GraphEditor;
import advanced_teleport.graph.GraphEngine;
import advanced_teleport.graph.GraphSettings;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StationBindingTest {
    private static final String DIMENSION = "minecraft:overworld";
    private final GraphSettings settings = new GraphSettings(2, 3, 2, 3);
    private Point p(double x, double y, double z) { return new Point(DIMENSION, x, y, z); }
    private Road track(String id, double z) {
        return new Road(id, DIMENSION, List.of(p(.5,64.125,z), p(12.5,64.125,z)), RoadKind.RAIL, false);
    }

    @Test void filtersByDimensionKindAndStableOrderThenProjectsRailAndEvenIceWidth() {
        Road ice = new Road("auto:ice", DIMENSION, List.of(p(.5,65,2),p(4.5,65,2)), RoadKind.ICE, false);
        String other = "minecraft:the_nether";
        Road nether = new Road("other", other, List.of(new Point(other,0,64,1.5),new Point(other,5,64,1.5)), RoadKind.API, false);
        Snapshot graph = new Snapshot(8, List.of(), List.of(track("auto:b",.5), track("auto:a",2.5), ice, nether),
                List.of(), List.of());
        Point marker = p(2.5,64,1.5);
        var rails = RoadCandidate.find(graph, marker, 2, RoadKind.RAIL);
        assertEquals(List.of("auto:a","auto:b"), rails.stream().map(RoadCandidate::roadId).toList());
        assertEquals(3, RoadCandidate.find(graph, marker, 2).size());
        assertEquals(p(2.5,64.125,2.5), rails.get(0).position());
        assertEquals(8, rails.get(0).revision());
        assertEquals(Math.sqrt(1 + .125 * .125), rails.get(1).distance(), 1e-9);
        assertEquals(p(2.5,65,2), RoadCandidate.find(graph, marker, 2, RoadKind.ICE).get(0).position());
        assertTrue(RoadCandidate.find(graph, marker, .5).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> RoadCandidate.find(graph,marker,Double.NaN));
        assertThrows(UnsupportedOperationException.class, rails::clear);
    }

    @Test void staleOrWrongProjectionIsRejectedEvenIfClaimedPointLiesOnRoad() {
        var graph = new Snapshot(3,List.of(),List.of(track("auto:r",.5)),List.of(),List.of());
        var marker = p(1.5,64,.5);
        var selected = RoadCandidate.find(graph, marker, 1).get(0);
        assertEquals(p(1.5,64.125,.5), selected.bind(graph,"s").position());
        assertThrows(IllegalStateException.class, () -> selected.bind(Snapshot.empty(),"s"));
        assertThrows(IllegalArgumentException.class, () -> RoadCandidate.project(graph, "s", "auto:r", marker, p(7.5,64.125,.5)));
        assertThrows(IllegalArgumentException.class, () -> RoadCandidate.project(graph, "s", "missing", marker, selected.position()));
    }

    @Test void stationDisablesOnRoadLossAndReactivatesOnRestorationOrExplicitRebind() {
        var events = new ArrayList<StationChange>();
        var editor = new GraphEditor(Snapshot.empty(), settings, s -> {}, (a,b) -> events.addAll(StationChange.between(a,b)));
        Road rail = track("auto:rail", .5);
        var scan = Set.of(rail.id());
        editor.applyAutomatic(List.of(rail),scan);
        Point marker = p(3.5,64,.5);
        assertThrows(IllegalArgumentException.class, () -> editor.registerStation(new Station("s",rail.id(),marker,false)));
        Station station = RoadCandidate.find(editor.snapshot(), marker, 1).get(0).bind(editor.snapshot(),"s");
        editor.registerStation(station);
        editor.registerStation(station);
        editor.applyAutomatic(List.of(),scan);
        assertTrue(editor.snapshot().stations().get(0).protectedEntry());
        assertEquals(StationStatus.MISSING_ROAD, StationStatus.find(editor.snapshot(),"s"));
        assertTrue(new GraphEngine(editor.snapshot(),settings).resolve(marker, marker,true).isEmpty());
        editor.applyAutomatic(List.of(rail),scan);
        assertTrue(new GraphEngine(editor.snapshot(),settings).resolve(marker, marker,true).isPresent());
        editor.applyAutomatic(List.of(track(rail.id(), 4.5)),scan);
        assertEquals(StationStatus.OFF_ROAD, StationStatus.find(editor.snapshot(),"s"));
        Road replacement = track("auto:new", .5);
        editor.applyAutomatic(List.of(replacement),Set.of(replacement.id()));
        assertThrows(IllegalArgumentException.class, () -> editor.rebindStation("none",replacement.id(),station.position()));
        editor.rebindStation("s",replacement.id(),station.position());
        editor.rebindStation("s",replacement.id(),p(4.5,64.125,.5));
        assertEquals(StationStatus.ACTIVE, StationStatus.find(editor.snapshot(),"s"));
        editor.remove("station","s");
        assertEquals(StationStatus.UNKNOWN, StationStatus.find(editor.snapshot(),"s"));
        assertEquals(List.of(StationStatus.ACTIVE,StationStatus.MISSING_ROAD,StationStatus.ACTIVE,StationStatus.OFF_ROAD,
                StationStatus.ACTIVE,StationStatus.ACTIVE,StationStatus.UNKNOWN), events.stream().map(StationChange::after).toList());
    }
}
