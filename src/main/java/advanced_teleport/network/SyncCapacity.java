package advanced_teleport.network;

import advanced_teleport.config.AtpConfig;
import advanced_teleport.api.AtpCode;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.RoadSpatialIndex;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Per-server preflight. Deltas must never grow an authoritative graph beyond the join packet budget. */
public final class SyncCapacity {
    public static final class Exceeded extends IllegalStateException implements AtpCode.Coded {
        @Override public AtpCode code() { return AtpCode.LIMIT_REACHED; }
        public Exceeded(String message) { super(message); }
    }

    private final int expandedLimit;
    // Immutable records are reused between snapshots. Don't retain removed geometry.
    private final Map<Object,Integer> sizes = new WeakHashMap<>();
    private RoadSpatialIndex lastRoads;
    private int[] roadSizes;
    private long roadBytes;

    public SyncCapacity() { this(SyncCodec.MAX_EXPANDED_BYTES); }
    SyncCapacity(int expandedLimit) { this.expandedLimit = expandedLimit; }

    public void check(String world, AtpConfig config, Snapshot graph) {
        var lists=List.of(graph.cities(),graph.roads(),graph.stations(),graph.portals());
        if (lists.stream().mapToLong(List::size).sum()>config.maxGraphEntries)
            throw new Exceeded("ATP graph has reached maxGraphEntries");
        var empty=new Snapshot(graph.revision(),List.of(),List.of(),List.of(),List.of());
        long bytes=SyncCodec.jsonBytes(new SyncCodec.Envelope(world,config,empty,null)).length;
        for (List<?> entries:lists) {
            bytes+=Math.max(0,entries.size()-1);
            if (entries instanceof RoadSpatialIndex roads) {
                bytes += roadSize(roads);
                if (bytes > expandedLimit) throw new Exceeded("ATP full snapshot exceeds expanded size limit");
                continue;
            }
            for (Object entry:entries) {
                bytes += sizes.computeIfAbsent(entry, this::entrySize);
                if (bytes>expandedLimit) throw new Exceeded("ATP full snapshot exceeds expanded size limit");
            }
        }
        // Small snapshots fit even with incompressible input and GZIP overhead.
        if (bytes>SnapshotAssembly.MAX_BYTES-1024*1024) {
            try { SyncCodec.encode(world,config,null,graph); }
            catch (IllegalArgumentException tooLarge) { throw new Exceeded(tooLarge.getMessage()); }
        }
    }

    // Reuse byte counts by identity. Hashing every polyline and vertex for a single edit
    // used to cost more than serializing the changed entries themselves.
    private long roadSize(RoadSpatialIndex roads) {
        if (lastRoads == roads) return roadBytes;
        int[] lengths = new int[roads.size()];
        long total = 0;
        for (int i = 0; i < roads.size(); i++) {
            Road road = roads.get(i);
            if (lastRoads != null && i < lastRoads.size() && road == lastRoads.get(i)) {
                lengths[i] = roadSizes[i];
            } else {
                Integer old = lastRoads == null ? null : lastRoads.position(road.id());
                lengths[i] = old != null && road == lastRoads.get(old) ? roadSizes[old] : entrySize(road);
            }
            total += lengths[i];
            if (total > expandedLimit) throw new Exceeded("ATP full snapshot exceeds expanded size limit");
        }
        lastRoads = roads;
        roadSizes = lengths;
        roadBytes = total;
        return total;
    }

    private int entrySize(Object entry) {
        int vertices = entry instanceof Road r ? r.points().size() : entry instanceof City c ? c.vertices().size() : 0;
        if ((long) vertices * 32 > expandedLimit) throw new Exceeded("ATP geometry exceeds snapshot capacity");
        return SyncCodec.jsonBytes(entry).length;
    }
}
