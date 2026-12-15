package advanced_teleport.graph;

import advanced_teleport.graph.GraphData.*;
import advanced_teleport.api.RegistrationBatch;
import advanced_teleport.api.StationStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

class GraphEditorTest {
    private final GraphSettings settings = new GraphSettings(2, 3, 2, 3);
    private Point point(double x, double z) { return new Point("minecraft:overworld", x, 64, z); }
    private Road road(String id, boolean protectedEntry) {
        return new Road(id, "minecraft:overworld", List.of(point(0, 0), point(10, 0)), RoadKind.API, protectedEntry);
    }

    @Test void automaticRescansCannotRemoveOrReplaceProtectedRoads() {
        Road protectedRoad = road("auto:existing", true);
        GraphEditor editor = new GraphEditor(new Snapshot(9, List.of(), List.of(protectedRoad), List.of(), List.of()), settings);
        assertFalse(editor.applyAutomatic(List.of(), Set.of("auto:existing")));
        assertFalse(editor.applyAutomatic(List.of(road("auto:existing", false)), Set.of("auto:existing")));
        assertEquals(protectedRoad, editor.snapshot().roads().get(0));
        assertEquals(9, editor.snapshot().revision());
    }

    @Test void protectedOrphanStationSurvivesAutomaticRoadRemoval() {
        Station protectedStation = new Station("station", "auto:road", point(0, 0), true);
        Station automaticStation = new Station("auto:station", "auto:road", point(10, 0), false);
        GraphEditor editor = new GraphEditor(new Snapshot(0, List.of(), List.of(road("auto:road", false)),
                List.of(protectedStation, automaticStation), List.of()), settings);
        assertTrue(editor.applyAutomatic(List.of(), Set.of("auto:road")));
        assertEquals(List.of(protectedStation), editor.snapshot().stations());
        assertTrue(editor.snapshot().roads().isEmpty());
        assertEquals(1, editor.snapshot().revision());
    }

    @Test void registrationProtectsEntriesAndRejectsOffRoadStation() {
        GraphEditor editor = new GraphEditor(Snapshot.empty(), settings);
        editor.registerRoad(road("api:road", false));
        assertTrue(editor.snapshot().roads().get(0).protectedEntry());
        assertThrows(IllegalArgumentException.class, () -> editor.registerStation(
                new Station("bad", "api:road", point(5, 3), false)));
        assertThrows(IllegalArgumentException.class, () -> editor.registerRoad(road("auto:reserved", true)));
        editor.registerStation(new Station("good", "api:road", point(5, 0), false));
        assertTrue(editor.snapshot().stations().get(0).protectedEntry());
        assertEquals(2, editor.snapshot().revision());
    }

    @Test void unchangedUpdatesDoNotIncrementRevision() {
        GraphEditor editor = new GraphEditor(Snapshot.empty(), settings);
        Road automatic = road("auto:road", false);
        assertTrue(editor.applyAutomatic(List.of(automatic), Set.of("auto:road")));
        assertFalse(editor.applyAutomatic(List.of(automatic), Set.of("auto:road")));
        assertFalse(editor.remove("road", "missing"));
        assertEquals(1, editor.snapshot().revision());
        editor.registerRoad(road("api:road", false));
        editor.registerRoad(road("api:road", false));
        assertEquals(2, editor.snapshot().revision());
        assertTrue(editor.remove("road", "api:road"));
        assertEquals(3, editor.snapshot().revision());
    }

    @Test void onlyAutomaticPortalEntriesCanBeAutomaticallyRemoved() {
        GraphEditor editor = new GraphEditor(Snapshot.empty(), settings);
        PortalLink observed = new PortalLink("auto:portal", point(0, 0), new Point("minecraft:the_nether", 0, 64, 0), true);
        assertTrue(editor.putAutoPortal(observed));
        assertFalse(editor.snapshot().portals().get(0).protectedEntry());
        assertFalse(editor.putAutoPortal(observed));
        editor.registerPortal(new PortalLink("api:portal", observed.first(), observed.second(), false));
        assertFalse(editor.removeAutoPortal("api:portal"));
        assertTrue(editor.removeAutoPortal("auto:portal"));
        assertEquals(3, editor.snapshot().revision());
    }

    @Test void scansDoNotModifyUnexaminedRoadsOrAcceptUnexpectedIds() {
        GraphEditor editor = new GraphEditor(Snapshot.empty(), settings);
        editor.applyAutomatic(List.of(road("auto:far", false)), Set.of("auto:far"));
        assertFalse(editor.applyAutomatic(List.of(), Set.of("auto:near")));
        assertThrows(IllegalArgumentException.class,
                () -> editor.applyAutomatic(List.of(road("auto:unexpected", false)), Set.of("auto:near")));
        assertEquals(1, editor.snapshot().roads().size());
        assertEquals(1, editor.snapshot().revision());
    }

    @Test void newRoadsMustBeOpenAndNondegenerateWhileOldGraphsRemainEditable() {
        Point a = point(0, 0), b = point(4, 0), c = point(4, 4);
        Road old = new Road("legacy", a.dimension(), List.of(a, a), RoadKind.API, true);
        Snapshot initial = new Snapshot(3, List.of(), List.of(old), List.of(), List.of());
        GraphEditor editor = new GraphEditor(initial, settings);
        for (List<Point> points : List.of(List.of(a, a), List.of(a, b, c, a), List.of(a, b, b, c))) {
            assertThrows(IllegalArgumentException.class, () ->
                    editor.registerRoad(new Road("bad", a.dimension(), points, RoadKind.API, false)));
        }
        Point wrong = new Point("Not a dimension", 0, 0, 0);
        assertThrows(IllegalArgumentException.class, () ->
                editor.registerPortal(new PortalLink("bad-dimension", a, wrong, true)));
        assertSame(initial, editor.snapshot());
        editor.registerRoad(road("working", true));
        assertTrue(editor.remove("road", old.id()));
        assertEquals(List.of(road("working", true)), editor.snapshot().roads());
    }

    @Test void atomicBatchValidatesAgainstProposedRoadsAndNotifiesOnce() {
        var observed = new ArrayList<Snapshot>();
        GraphEditor editor = new GraphEditor(Snapshot.empty(), settings, s -> {}, (before, after) -> {
            assertEquals(before.revision() + 1, after.revision());
            observed.add(after);
        });
        Road road = road("demo:line", false);
        Station west = new Station("demo:west", road.id(), point(0, 0), false);
        Station east = new Station("demo:east", road.id(), point(10, 0), false);
        var batch = new RegistrationBatch(List.of(), List.of(road), List.of(west, east), List.of());
        assertTrue(editor.registerBatch(batch));
        assertFalse(editor.registerBatch(batch));
        assertEquals(List.of(editor.snapshot()), observed);
        assertTrue(editor.snapshot().stations().stream().allMatch(Station::protectedEntry));
        assertTrue(editor.snapshot().roads().get(0).protectedEntry());
        var updated = new Road(road.id(), road.dimension(), List.of(point(0, 0), point(5, 0)), RoadKind.API, true);
        assertThrows(IllegalArgumentException.class, () -> editor.registerBatch(
                new RegistrationBatch(List.of(), List.of(updated), List.of(west, east), List.of())));
        assertThrows(IllegalArgumentException.class, () -> editor.registerBatch(
                new RegistrationBatch(List.of(), List.of(updated, road), List.of(), List.of())));
        assertEquals(List.of(editor.snapshot()), observed);
        assertEquals(StationStatus.ACTIVE, StationStatus.find(editor.snapshot(), east.id()));
    }

    @Test void rejectedCapacityNeverPublishesPartialBatchOrEvents() {
        Snapshot initial = Snapshot.empty();
        var editor = new GraphEditor(initial, settings, s -> {
            if (s.roads().size() + s.stations().size() > 1) throw new IllegalStateException("Full");
        }, (before, after) -> fail("Rejected batch reached listeners"));
        assertThrows(IllegalStateException.class, () -> editor.registerBatch(new RegistrationBatch(
                List.of(), List.of(road("r", false)), List.of(new Station("s", "r", point(1, 0), false)), List.of())));
        assertSame(initial, editor.snapshot());
    }

    @Test void listenersCanReadCommittedStateButCannotStartNestedMutations() {
        GraphEditor[] ref = new GraphEditor[1];
        ref[0] = new GraphEditor(Snapshot.empty(), settings, s -> {}, (old, next) -> {
            assertSame(next, ref[0].snapshot());
            assertThrows(IllegalStateException.class, () -> ref[0].remove("road", "r"));
        });
        ref[0].registerRoad(road("r", false));
        assertEquals(1, ref[0].snapshot().roads().size());
    }
}
