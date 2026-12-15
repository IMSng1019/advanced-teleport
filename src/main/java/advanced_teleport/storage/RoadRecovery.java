package advanced_teleport.storage;

import advanced_teleport.detection.DetectorSettings;
import advanced_teleport.detection.RoadDetector;
import advanced_teleport.graph.GraphData.Road;
import advanced_teleport.graph.GraphData.Snapshot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Invalidate stale automatic segments without loading chunks on the stopping server. */
public final class RoadRecovery {
    private record Chunk(String dimension, int x, int z) {}
    private final Map<Chunk, List<RoadDetector.Cell>> pending = new HashMap<>();
    private final DetectorSettings settings;

    public RoadRecovery(DetectorSettings settings) {
        this.settings = settings;
    }

    public void mark(String dimension, int x, int y, int z) {
        int radius = settings.scanRadius();
        var cell = new RoadDetector.Cell(x, y, z);
        for (int cx = (x - radius) >> 4; cx <= (x + radius) >> 4; cx++) {
            for (int cz = (z - radius) >> 4; cz <= (z + radius) >> 4; cz++) {
                pending.computeIfAbsent(new Chunk(dimension, cx, cz), unused -> new ArrayList<>()).add(cell);
            }
        }
    }

    public Snapshot invalidate(Snapshot snapshot) {
        return pending.isEmpty() ? snapshot : remove(snapshot, this::affected);
    }

    private boolean affected(Road road) {
        var parsed = RoadDetector.candidateAnchor(road.dimension(), road.id());
        if (parsed.isEmpty()) return true;
        var anchor = parsed.get();
        var nearby = pending.get(new Chunk(road.dimension(), anchor.x() >> 4, anchor.z() >> 4));
        if (nearby == null) return false;
        for (var edit : nearby) {
            if (Math.abs(edit.x() - anchor.x()) <= settings.scanRadius()
                    && Math.abs(edit.z() - anchor.z()) <= settings.scanRadius()
                    && Math.abs(edit.y() - anchor.y()) <= settings.verticalScanRadius()) return true;
        }
        return false;
    }

    static Snapshot remove(Snapshot snapshot, Predicate<Road> invalid) {
        var roads = snapshot.roads().stream().filter(r -> r.protectedEntry() || !invalid.test(r)).toList();
        if (roads.size() == snapshot.roads().size()) return snapshot;
        var retained = new HashSet<String>();
        roads.forEach(road -> retained.add(road.id()));
        var stations = snapshot.stations().stream()
                .filter(s -> s.protectedEntry() || retained.contains(s.roadId())).toList();
        return new Snapshot(Math.incrementExact(snapshot.revision()), snapshot.cities(), roads, stations, snapshot.portals());
    }
}
