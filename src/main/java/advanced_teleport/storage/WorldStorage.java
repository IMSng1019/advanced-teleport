package advanced_teleport.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/** Stable per-save identity. Only the opaque UUID is sent to remote clients. */
public record WorldStorage(String id, Path database) {
    private static final String MARKER = "advanced_teleport.id";
    private static final String DATABASE = "graph.sqlite";
    private record Migration(String id,String sourceFolder) {}

    public static String endpoint(String address, int commandPort, int configuredPort) {
        return (address == null || address.isBlank() ? "0.0.0.0" : address)
                + ":" + (commandPort >= 0 ? commandPort : configuredPort);
    }

    public static WorldStorage open(Path root, Path savesDirectory, Path save, String endpoint) throws IOException {
        root = Files.createDirectories(root).toAbsolutePath().normalize();
        // Match the legacy logical path, including Windows short names and symlinked saves.
        save = save.toAbsolutePath().normalize();
        Path marker = save.resolve(MARKER);
        Path pending = save.resolve(MARKER + ".pending");
        boolean known = Files.exists(marker);
        Migration retry = Files.exists(pending) ? readMigration(pending) : null;
        String id = known ? readId(marker) : retry != null ? retry.id() : UUID.randomUUID().toString();
        if (retry != null && !retry.id().equals(id))
            throw new IOException("Conflicting ATP migration and world identities in " + save);
        Path directory = locate(root, id);
        // A moved world retains its UUID. A copy whose original is still present gets a fresh one.
        boolean copy = directory != null && anotherSaveExists(directory, save, id);
        if (copy) {
            if (retry != null) throw new IOException("Finish ATP migration on the original save before copying " + save);
            id = UUID.randomUUID().toString();
            directory = null;
        }
        if (directory == null) {
            String label = save.getFileName() == null ? "world" : save.getFileName().toString();
            directory = root.resolve(DataPaths.safe(endpoint) + "+" + DataPaths.safe(label) + "-" + id);
        }
        Path database = directory.resolve(DATABASE);
        // An imported save with a UUID must never inherit a previous occupant's graph.
        // Record the exact source before claiming it. The final UUID is published last.
        if (!Files.exists(database) && (retry != null || !known && existingSave(save))) {
            Path legacy = legacyDatabase(root, endpoint, DataPaths.worldIdentity(savesDirectory, save), id, retry);
            if (legacy != null) {
                if (retry == null) createText(pending, id + "\n" + legacy.getParent().getFileName());
                Files.createDirectories(directory);
                migrate(legacy, database, id);
            } else if (retry != null) {
                throw new IOException("Cannot resume ATP migration. Restore the original database " + retry.sourceFolder());
            }
        }
        Files.createDirectories(directory);
        // Only used locally to distinguish copying from relocating a save.
        Path owner = directory.resolve("save-location");
        if (!Files.exists(owner) || !Files.readString(owner).equals(save.toString())) {
            replaceText(owner, save.toString());
        }
        if (!known) createText(marker, id);
        else if (copy) replaceText(marker, id);
        Files.deleteIfExists(pending);
        return new WorldStorage(id, database);
    }

    private static boolean existingSave(Path save) throws IOException {
        // Both 1.20.4 launchers write level.dat before SERVER_STARTING, even for a new save.
        if (Files.isRegularFile(save.resolve("level.dat_old"))) return true;
        Path region = save.resolve("region");
        if (!Files.isDirectory(region)) return false;
        try (var files = Files.newDirectoryStream(region, "*.mca")) {
            return files.iterator().hasNext();
        }
    }

    private static String readId(Path marker) throws IOException {
        return parseId(marker,Files.readString(marker).strip());
    }

    private static Migration readMigration(Path pending) throws IOException {
        String[] parts=Files.readString(pending).split("\n",-1);
        if (parts.length != 2 || parts[1].isBlank()) throw new IOException("Invalid ATP migration file " + pending);
        return new Migration(parseId(pending,parts[0]),parts[1]);
    }

    private static String parseId(Path marker,String text) throws IOException {
        try {
            if (UUID.fromString(text).toString().equals(text)) return text;
        } catch (IllegalArgumentException ignored) { }
        throw new IOException("Invalid ATP world identity in " + marker);
    }

    private static Path locate(Path root, String id) throws IOException {
        try (var entries = Files.list(root)) {
            var matches = entries.filter(path -> path.getFileName().toString().endsWith("-" + id))
                    .filter(Files::isDirectory).toList();
            if (matches.size() > 1) throw new IOException("Multiple ATP directories for " + id + ": " + matches);
            return matches.isEmpty() ? null : matches.get(0);
        }
    }

    private static boolean anotherSaveExists(Path directory, Path save, String id) throws IOException {
        Path owner = directory.resolve("save-location");
        if (!Files.isRegularFile(owner)) return false;
        Path previous = Path.of(Files.readString(owner));
        Path previousMarker = previous.resolve(MARKER);
        return Files.isRegularFile(previousMarker) && !Files.isSameFile(previous, save)
                && id.equals(readId(previousMarker));
    }

    private static Path legacyDatabase(Path root, String endpoint, String identity, String id, Migration retry) throws IOException {
        var addresses = new LinkedHashSet<String>();
        addresses.add(endpoint);
        if (!endpoint.equals("singleplayer")) {
            // Older servers initialized before applying server.properties.
            // The old --port may have changed. Extract only potential ports and recompute
            // the exact directory including the hash of the entire legacy save identity.
            String prefix = DataPaths.safe("0.0.0.0:");
            try (var files = Files.newDirectoryStream(root, prefix + "*+*")) {
                for (Path entry : files) {
                    String name = entry.getFileName().toString();
                    int separator = name.indexOf('+');
                    if (separator <= prefix.length()) continue;
                    try {
                        int port = Integer.parseInt(name.substring(prefix.length(), separator));
                        if (port >= -1 && port <= 65535) addresses.add("0.0.0.0:" + port);
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
        var matches = new ArrayList<Path>();
        for (String address : addresses) {
            Path directory = DataPaths.worldDirectory(root, address, identity);
            // Never resolve an arbitrary path supplied by a save. Only match locally derived names.
            if (retry != null && !directory.getFileName().toString().equals(retry.sourceFolder())) continue;
            Path database = directory.resolve(DATABASE);
            Path claim = directory.resolve("migrated-to.id");
            if (!Files.isRegularFile(database) || Files.exists(claim) && !id.equals(readId(claim))) continue;
            for (String suffix : List.of("-wal", "-journal")) {
                if (Files.exists(directory.resolve(DATABASE + suffix))) {
                    throw new IOException("Recover and close legacy SQLite database before migration: " + database);
                }
            }
            matches.add(database);
        }
        if (matches.size() > 1) throw new IOException("Multiple legacy ATP databases. Keep only the correct one in place: " + matches);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static void migrate(Path legacy, Path database, String id) throws IOException {
        // The original stays intact. Mark it once so a replacement world cannot import it again.
        Path claim = legacy.resolveSibling("migrated-to.id");
        if (!Files.exists(claim)) createText(claim, id);
        if (!id.equals(readId(claim))) throw new IOException("Legacy database was claimed by another world: " + legacy);
        Path staged = Files.createTempFile(database.getParent(), "migrate-", ".tmp");
        try {
            Files.copy(legacy, staged, StandardCopyOption.REPLACE_EXISTING);
            Files.move(staged, database);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void createText(Path target, String text) throws IOException {
        writeText(target,text,false);
    }

    private static void replaceText(Path target, String text) throws IOException {
        writeText(target,text,true);
    }

    private static void writeText(Path target, String text, boolean replace) throws IOException {
        Path staged = Files.createTempFile(target.getParent(), "atp-", ".tmp");
        try {
            Files.writeString(staged, text);
            if (replace) Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(staged,target);
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
