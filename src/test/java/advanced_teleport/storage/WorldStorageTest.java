package advanced_teleport.storage;

import advanced_teleport.graph.GraphData.Snapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorldStorageTest {
    @TempDir Path temporary;
    private Path root() { return temporary.resolve("advanced_teleport"); }
    private WorldStorage open(Path save, String endpoint) throws IOException {
        return WorldStorage.open(root(), temporary, save, endpoint);
    }
    private Path legacy(String endpoint) throws Exception {
        Path db = DataPaths.worldDirectory(root(), endpoint, "world").resolve("graph.sqlite");
        try (GraphStore store = new GraphStore(db)) {
            store.save(new Snapshot(12, List.of(), List.of(), List.of(), List.of()));
        }
        return db;
    }

    @Test void earlyServerSetupUsesPropertiesUnlessPortWasExplicit() {
        assertEquals("127.0.0.1:25566", WorldStorage.endpoint("127.0.0.1", -1, 25566));
        assertEquals("0.0.0.0:25570", WorldStorage.endpoint("", 25570, 25566));
    }

    @Test void changingEndpointOrMovingSaveKeepsGraphAndNetworkIdPrivate() throws Exception {
        Path world = Files.createDirectories(temporary.resolve("private/season/world"));
        var first = open(world, "127.0.0.1:25565");
        assertEquals(first.id(), UUID.fromString(first.id()).toString());
        assertTrue(first.database().getParent().getFileName().toString().startsWith("127_0_0_1_25565+world-"));
        assertEquals(first, open(world, "127.0.0.1:25566"));
        Path moved = Files.move(world, temporary.resolve("relocated"));
        assertEquals(first, open(moved, "singleplayer"));
    }

    @Test void copiedOrRecreatedWorldDoesNotShareTheOldGraph() throws Exception {
        Path save = Files.createDirectories(temporary.resolve("world"));
        var first = open(save, "singleplayer");
        Path copy = Files.createDirectories(temporary.resolve("copy"));
        Files.copy(save.resolve("advanced_teleport.id"), copy.resolve("advanced_teleport.id"));
        var clone = open(copy, "singleplayer");
        assertNotEquals(first.id(), clone.id());
        assertEquals(clone, open(copy, "singleplayer"));
        Files.move(save, temporary.resolve("backup"));
        assertNotEquals(first.id(), open(Files.createDirectory(save), "singleplayer").id());
    }

    @Test void migratedLegacyDatabaseRemainsAnUntouchedOneTimeBackup() throws Exception {
        Path old = legacy("0.0.0.0:-1");
        byte[] bytes = Files.readAllBytes(old);
        Path save = Files.createDirectories(temporary.resolve("world"));
        Files.createFile(save.resolve("level.dat"));
        Files.createFile(save.resolve("level.dat_old"));
        var upgraded = open(save, "127.0.0.1:25565");
        try (GraphStore store = new GraphStore(upgraded.database())) {
            assertEquals(12, store.load().revision());
            store.save(Snapshot.empty());
        }
        assertArrayEquals(bytes, Files.readAllBytes(old));
        Files.move(save, temporary.resolve("old-world"));
        Files.createFile(Files.createDirectory(save).resolve("level.dat"));
        Files.createFile(save.resolve("level.dat_old"));
        var fresh = open(save, "127.0.0.1:25565");
        try (GraphStore store = new GraphStore(fresh.database())) {
            assertEquals(Snapshot.empty(), store.load());
        }
    }

    @Test void ambiguousOrUncheckpointedLegacyGraphsAreNotSilentlyImported() throws Exception {
        Path save = Files.createDirectories(temporary.resolve("world"));
        Files.createFile(save.resolve("level.dat"));
        Files.createFile(Files.createDirectory(save.resolve("region")).resolve("r.0.0.mca"));
        Path legacy = legacy("0.0.0.0:-1");
        Path wal = Files.createFile(legacy.resolveSibling("graph.sqlite-wal"));
        assertThrows(IOException.class, () -> open(save, "0.0.0.0:25565"));
        Files.move(wal, temporary.resolve("old-wal"));
        legacy("0.0.0.0:25565");
        assertThrows(IOException.class, () -> open(save, "0.0.0.0:25565"));
    }

    @Test void firstLevelDatAloneCannotClaimADeletedWorldsLegacyDatabase() throws Exception {
        Path old = legacy("0.0.0.0:-1");
        Path save = Files.createDirectories(temporary.resolve("world"));
        Files.createFile(save.resolve("level.dat"));
        var fresh = open(save, "0.0.0.0:25565");
        assertFalse(Files.exists(fresh.database()));
        assertFalse(Files.exists(old.resolveSibling("migrated-to.id")));
        try (GraphStore store = new GraphStore(old)) {
            assertEquals(12, store.load().revision());
        }
    }

    @Test void invalidIdIsNeverSilentlyReplaced() throws Exception {
        Path save = Files.createDirectories(temporary.resolve("world"));
        Path id = Files.writeString(save.resolve("advanced_teleport.id"), "invalid");
        assertThrows(IOException.class, () -> open(save, "singleplayer"));
        assertEquals("invalid", Files.readString(id));
    }

    private Path existingWorld() throws IOException {
        Path save=Files.createDirectories(temporary.resolve("world"));
        Files.createFile(save.resolve("level.dat_old"));
        return save;
    }

    @Test void importedWorldWithUuidDoesNotClaimAnUnrelatedLegacyDatabase() throws Exception {
        Path save=existingWorld();
        String id=UUID.randomUUID().toString();
        Files.writeString(save.resolve("advanced_teleport.id"),id);
        Path old=legacy("0.0.0.0:-1");
        var world=open(save,"0.0.0.0:25565");
        assertEquals(id,world.id());
        assertFalse(Files.exists(world.database()));
        assertFalse(Files.exists(old.resolveSibling("migrated-to.id")));
    }

    @Test void firstUpgradeCanChangePortWithoutImportingSingleplayerOrOtherWorlds() throws Exception {
        Path save=existingWorld();
        Path old=legacy("0.0.0.0:25566");
        Path single=legacy("singleplayer");
        Path other=DataPaths.worldDirectory(root(),"0.0.0.0:25567","season/world");
        Files.createDirectories(other);
        Files.copy(old,other.resolve("graph.sqlite"));
        var world=open(save,"127.0.0.1:25568");
        assertArrayEquals(Files.readAllBytes(old),Files.readAllBytes(world.database()));
        assertEquals(world.id(),Files.readString(old.resolveSibling("migrated-to.id")));
        assertFalse(Files.exists(single.resolveSibling("migrated-to.id")));
        assertFalse(Files.exists(other.resolve("migrated-to.id")));
        assertEquals(world,open(save,"127.0.0.1:25569"));
    }

    @Test void singleplayerDoesNotSearchDedicatedServerPorts() throws Exception {
        Path save=existingWorld();
        Path old=legacy("0.0.0.0:25566");
        var world=open(save,"singleplayer");
        assertFalse(Files.exists(world.database()));
        assertFalse(Files.exists(old.resolveSibling("migrated-to.id")));
    }

    @Test void twoPreviousPortsRequireDisambiguationBeforeClaimingEither() throws Exception {
        Path save=existingWorld();
        Path first=legacy("0.0.0.0:25566"),second=legacy("0.0.0.0:25567");
        assertThrows(IOException.class,()->open(save,"0.0.0.0:25568"));
        assertFalse(Files.exists(first.resolveSibling("migrated-to.id")));
        assertFalse(Files.exists(second.resolveSibling("migrated-to.id")));
        assertFalse(Files.exists(save.resolve("advanced_teleport.id")));
    }

    @Test void interruptedMigrationResumesTheSelectedGraphWithoutReassigningItsUuid() throws Exception {
        Path save=existingWorld();
        Path old=legacy("0.0.0.0:25566");
        String id=UUID.randomUUID().toString();
        Path pending=Files.writeString(save.resolve("advanced_teleport.id.pending"),
                id+"\n"+old.getParent().getFileName());
        Files.writeString(old.resolveSibling("migrated-to.id"),id);
        Path unrelated=legacy("0.0.0.0:25567");
        var restored=open(save,"0.0.0.0:25568");
        assertEquals(id,restored.id());
        assertArrayEquals(Files.readAllBytes(old),Files.readAllBytes(restored.database()));
        assertFalse(Files.exists(pending));
        assertFalse(Files.exists(unrelated.resolveSibling("migrated-to.id")));
        assertEquals(restored,open(save,"0.0.0.0:25569"));
    }

    @Test void interruptedMigrationCannotFallBackToAnotherDatabase() throws Exception {
        Path save=existingWorld();
        Path old=legacy("singleplayer");
        String id=UUID.randomUUID().toString();
        Path pending=Files.writeString(save.resolve("advanced_teleport.id.pending"),
                id+"\n"+old.getParent().getFileName());
        Path other=legacy("0.0.0.0:25567");
        assertThrows(IOException.class,()->open(save,"0.0.0.0:25567"));
        assertTrue(Files.exists(pending));
        assertFalse(Files.exists(save.resolve("advanced_teleport.id")));
        assertFalse(Files.exists(other.resolveSibling("migrated-to.id")));
        assertEquals(id,open(save,"singleplayer").id());
    }
}
