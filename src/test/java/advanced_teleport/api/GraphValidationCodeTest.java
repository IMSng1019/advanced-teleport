package advanced_teleport.api;

import advanced_teleport.graph.Geometry;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.GraphEditor;
import advanced_teleport.graph.GraphSettings;
import org.junit.jupiter.api.Test;
import java.util.Collections;
import java.util.List;

import static advanced_teleport.api.AtpCode.*;
import static org.junit.jupiter.api.Assertions.*;

class GraphValidationCodeTest {
    private static final String WORLD = "minecraft:overworld";
    private static final Point START = new Point(WORLD, 0, 64, 0);
    private static final Point END = new Point(WORLD, 4, 64, 0);
    private static final Point OFF = new Point(WORLD, 4, 64, 5);
    private static final Point OTHER = new Point("minecraft:the_nether", 0, 64, 0);
    private static final Road ROAD = new Road("demo:road", WORLD, List.of(START, END), RoadKind.API, false);
    private final GraphSettings settings = new GraphSettings(2, 3, 2, 3);

    private static void invalid(AtpCode code, Runnable call) {
        var error = assertThrows(IllegalArgumentException.class, call::run);
        assertSame(code, AtpCode.from(error));
        assertSame(code, AtpCode.from(new RuntimeException("wrapped", error)));
    }

    @Test void valueRecordsDistinguishMalformedIdsPointsDimensionsAndShapes() {
        invalid(INVALID_ID, () -> new Station(" ", ROAD.id(), START, false));
        invalid(INVALID_POINT, () -> new Point(WORLD, Double.NaN, 0, 0));
        invalid(INVALID_DIMENSION, () -> new Point("", 0, 0, 0));
        invalid(INVALID_DIMENSION, () -> new Road("r", WORLD, List.of(START, OTHER), RoadKind.API, false));
        invalid(INVALID_CITY, () -> new City("c", WORLD, List.of(START, END, START), false));
        invalid(INVALID_ROAD, () -> new Road("r", WORLD, List.of(START), RoadKind.RAIL, false));
        invalid(INVALID_PORTAL, () -> new PortalLink("p", START, OTHER, false, new Point(WORLD, 1, 65, 1), OTHER));
        invalid(ID_CONFLICT, () -> new Snapshot(0, List.of(), List.of(ROAD, ROAD), List.of(), List.of()));
        invalid(INVALID_ARGUMENT, () -> new Snapshot(-1, List.of(), List.of(), List.of(), List.of()));
    }

    @Test void missingInputsKeepNullPointerExceptionCompatibility() {
        var entry = assertThrows(NullPointerException.class, () ->
                new RegistrationBatch(List.of(), Collections.singletonList(null), List.of(), List.of()));
        assertSame(INVALID_ROAD, AtpCode.from(entry));
        var marker = assertThrows(NullPointerException.class, () -> RoadCandidate.find(Snapshot.empty(), null, 1));
        assertSame(INVALID_POINT, AtpCode.from(marker));
        var station = assertThrows(NullPointerException.class, () -> new Station("s", ROAD.id(), null, false));
        assertSame(INVALID_STATION, AtpCode.from(station));
    }

    @Test void rejectedEditsAreCodedAndDoNotAlterTheSnapshot() {
        var editor = new GraphEditor(Snapshot.empty(), settings);
        editor.registerRoad(ROAD);
        Snapshot before = editor.snapshot();
        invalid(RESERVED_ID, () -> editor.registerRoad(new Road("auto:x", WORLD, ROAD.points(), ROAD.kind(), false)));
        invalid(INVALID_ROAD, () -> editor.registerRoad(new Road("x", WORLD, List.of(START,START), ROAD.kind(), false)));
        invalid(ID_CONFLICT, () -> editor.registerBatch(
                new RegistrationBatch(List.of(), List.of(ROAD, ROAD), List.of(), List.of())));
        invalid(ROAD_NOT_FOUND, () -> editor.registerStation(new Station("s","missing", START, true)));
        invalid(INVALID_DIMENSION, () -> editor.registerStation(new Station("s", ROAD.id(), OTHER, true)));
        invalid(INVALID_STATION, () -> editor.registerStation(new Station("s", ROAD.id(), OFF, true)));
        invalid(NOT_FOUND, () -> editor.rebindStation("missing", ROAD.id(), START));
        assertSame(before, editor.snapshot());
    }

    @Test void projectionAndStateErrorsAreDistinguishable() {
        Snapshot graph = new Snapshot(1, List.of(), List.of(ROAD), List.of(), List.of());
        invalid(INVALID_ARGUMENT, () -> RoadCandidate.find(graph, START, -1));
        invalid(INVALID_DIMENSION, () -> Geometry.closestOnRoad(OTHER, ROAD));
        invalid(INVALID_PORTAL, () -> Geometry.closestOnRectangle(START, END, new Point(WORLD, 1, 65, 1)));
        invalid(INVALID_STATION, () -> RoadCandidate.project(graph, "s", ROAD.id(), START, END));
        invalid(ROAD_NOT_FOUND, () -> RoadCandidate.project(graph, "s", "missing", START, END));
        var choice = RoadCandidate.find(graph, START, 1).get(0);
        var stale = assertThrows(IllegalStateException.class, () -> choice.bind(Snapshot.empty(),"s"));
        assertSame(STALE_GRAPH, AtpCode.from(stale));
        assertSame(INTERNAL_ERROR, AtpCode.from(new IllegalStateException(stale.getMessage())));
    }

    @Test void nestedWriteIsReportedWithoutRollingBackTheOuterCommit() {
        GraphEditor[] ref = new GraphEditor[1];
        ref[0] = new GraphEditor(Snapshot.empty(), settings, s -> {}, (before, after) -> {
            var nested = assertThrows(IllegalStateException.class, () -> ref[0].remove("road", ROAD.id()));
            assertSame(REENTRANT_WRITE, AtpCode.from(nested));
        });
        ref[0].registerRoad(ROAD);
        assertEquals(1, ref[0].snapshot().revision());
        assertEquals(1, ref[0].snapshot().roads().size());
    }
}
