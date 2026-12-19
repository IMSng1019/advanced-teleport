package advanced_teleport.storage;

import advanced_teleport.detection.DetectorSettings;
import advanced_teleport.graph.GraphData.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import java.sql.DriverManager;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

class AsyncGraphStoreTest {
    @TempDir Path temporary;

    @Test void onlineBackupContainsPendingWritesAndStaysIndependent() throws Exception {
        Path database = temporary.resolve("live.sqlite");
        DetectorSettings settings = DetectorSettings.defaults();
        Path copy;
        try (var store = new AsyncGraphStore(database, settings)) {
            var result = store.maintain(example(), settings, true).get(10, java.util.concurrent.TimeUnit.SECONDS);
            copy = result.backup();
            assertEquals(1, result.revision());
            assertEquals(temporary.resolve("backups"), copy.getParent());
            assertTrue(copy.getFileName().toString().endsWith(".sqlite"));
            assertThrows(IllegalArgumentException.class, () -> store.maintain(Snapshot.empty(), settings, true));
            assertNull(store.maintain(example(), settings, false).get().backup());
            store.submit(new Snapshot(2, List.of(), List.of(), List.of(), List.of()), settings);
        }
        try (var store = new AsyncGraphStore(copy, settings)) {
            assertEquals(example(), store.initial());
        }
    }

    @Test void checkDetectsOrphanedGeometryWithoutReplacingTheLiveFile() throws Exception {
        Path database = temporary.resolve("broken.sqlite");
        try (var store = new AsyncGraphStore(database);
             var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var stmt = connection.createStatement()) {
            stmt.execute("PRAGMA foreign_keys=OFF");
            stmt.execute("INSERT INTO road_points VALUES ('unknown', 0, 1, 2, 3)");
            var error = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> store.maintain(Snapshot.empty(), null, false).get());
            assertTrue(error.getCause().getMessage().contains("foreign key"));
        }
    }

    private Snapshot example() {
        String dimension = "minecraft:overworld";
        Point start = new Point(dimension, 0.5, 64, 1.5);
        List<Point> points = List.of(start, new Point(dimension, 1.5, 64, 1.5));
        Road ice = new Road("auto:ice:minecraft:overworld:0:63:0:x", dimension, points, RoadKind.ICE, false);
        Road api = new Road("mod:line", dimension, points, RoadKind.API, true);
        Station station = new Station("mod:station", ice.id(), start, true);
        return new Snapshot(1, List.of(), List.of(ice, api), List.of(station), List.of());
    }

    @Test void coldStartRechecksRulesAndKeepsProtectedOrphans() throws Exception {
        Path database = temporary.resolve("rules.sqlite");
        var old = DetectorSettings.defaults();
        var changed = new DetectorSettings(1, 2, 3, 5, 5);
        Snapshot snapshot = example();
        try (var store = new AsyncGraphStore(database, old)) {
            store.submit(snapshot, old);
        }
        try (var store = new AsyncGraphStore(database, old)) {
            assertEquals(snapshot, store.initial());
        }
        try (var store = new AsyncGraphStore(database, changed)) {
            Snapshot fresh = store.initial();
            assertEquals(snapshot.revision() + 1, fresh.revision());
            assertEquals(List.of(snapshot.roads().get(1)), fresh.roads());
            assertEquals(snapshot.stations(), fresh.stations());
            store.submit(fresh, changed);
        }
        try (var store = new AsyncGraphStore(database, changed)) {
            assertEquals(snapshot.revision() + 1, store.initial().revision());
        }
    }

    @Test void unsignedLegacyRoadsRequireRevalidationBeforeUse() throws Exception {
        Path database = temporary.resolve("old.sqlite");
        try (var store = new GraphStore(database)) { store.save(example()); }
        try (var store = new AsyncGraphStore(database, DetectorSettings.defaults())) {
            assertEquals(List.of(example().roads().get(1)), store.initial().roads());
            assertEquals(example().stations(), store.initial().stations());
        }
    }

    @Test void upgradingRailContinuityRuleRetiresOnlyAutomaticRails() throws Exception {
        var settings = DetectorSettings.defaults();
        var old = example();
        Road ice = old.roads().get(0);
        Road rail = new Road("auto:rail:minecraft:overworld:0:64:0:1:0", ice.dimension(),
                ice.points(), RoadKind.RAIL, false);
        Road protectedRail = new Road("api:rail", rail.dimension(), rail.points(), RoadKind.RAIL, true);
        Station orphan = new Station("mod:old", rail.id(), rail.points().get(0), true);
        Snapshot input = new Snapshot(17, List.of(), List.of(ice, rail, protectedRail), List.of(orphan), List.of());
        Path file = temporary.resolve("old-rail.sqlite");
        try (var store = new GraphStore(file)) {
            store.save(input, "detector-v1/" + settings);
        }
        try (var store = new AsyncGraphStore(file, settings)) {
            assertEquals(List.of(ice, protectedRail), store.initial().roads());
            assertEquals(input.stations(), store.initial().stations());
            assertEquals(18, store.initial().revision());
            store.submit(store.initial(), settings);
        }
        try (var store = new AsyncGraphStore(file, settings)) {
            assertEquals(18, store.initial().revision());
        }
    }

    @Test void pendingEditsRemoveOnlyAffectedAutomaticSegmentsOnStop() throws Exception {
        Path database = temporary.resolve("pending.sqlite");
        Snapshot graph = example();
        var settings = DetectorSettings.defaults();
        var pending = new RoadRecovery(settings);
        pending.mark("minecraft:the_nether", 0, 63, 0);
        pending.mark("minecraft:overworld", 300, 63, 0);
        assertSame(graph, pending.invalidate(graph));
        pending.mark("minecraft:overworld", 0, 64, -1);
        try (var store = new AsyncGraphStore(database, settings)) {
            store.submit(graph, settings);
            store.submit(pending.invalidate(graph), settings);
        }
        try (var store = new AsyncGraphStore(database, settings)) {
            assertEquals(List.of(graph.roads().get(1)), store.initial().roads());
            assertEquals(graph.stations(), store.initial().stations());
        }
    }
    @Test void closeFlushesNewestSubmittedGraphAndPreservesItOnReopen()throws Exception {
        Path database=temporary.resolve("async.sqlite");Snapshot newest=Snapshot.empty();
        try(AsyncGraphStore store=new AsyncGraphStore(database)) {
            assertEquals(Snapshot.empty(),store.initial());
            for(int i=1;i<=100;i++){
                Road road=new Road("r","minecraft:overworld",List.of(new Point("minecraft:overworld",0,64,0),
                        new Point("minecraft:overworld",i,64,0)),RoadKind.API,true);
                newest=new Snapshot(i,List.of(),List.of(road),List.of(),List.of());store.submit(newest);
            }
        }
        try(GraphStore store=new GraphStore(database)){assertEquals(newest,store.load());}
        try(AsyncGraphStore store=new AsyncGraphStore(database)){assertEquals(newest,store.initial());assertTrue(store.healthy());}
    }
    @Test void failedBackgroundWriteIsVisibleAndLaterSubmissionCanRecover()throws Exception {
        Path database=temporary.resolve("recovery.sqlite");
        Road road=new Road("r","minecraft:overworld",List.of(new Point("minecraft:overworld",0,64,0),new Point("minecraft:overworld",1,64,0)),RoadKind.API,true);
        Snapshot target=new Snapshot(1,List.of(),List.of(road),List.of(),List.of());
        try(AsyncGraphStore store=new AsyncGraphStore(database);
            var connection=DriverManager.getConnection("jdbc:sqlite:"+database);var sql=connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_road BEFORE INSERT ON roads BEGIN SELECT RAISE(ABORT,'test rejection'); END");
            store.submit(target);await(()->store.failure()!=null);
            assertFalse(store.healthy());assertEquals(0,store.persistedRevision());
            sql.execute("DROP TRIGGER reject_road");store.submit(target);
            await(()->store.persistedRevision()==1&&store.healthy());
        }
        try(GraphStore store=new GraphStore(database)){assertEquals(target,store.load());}
    }
    private static void await(BooleanSupplier condition)throws Exception {
        long deadline=System.nanoTime()+5_000_000_000L;
        while(!condition.getAsBoolean()&&System.nanoTime()<deadline)Thread.sleep(5);
        assertTrue(condition.getAsBoolean(),"Background persistence did not reach the expected state");
    }
}
