package advanced_teleport.network;

import advanced_teleport.config.AtpConfig;
import advanced_teleport.api.AtpCode;
import advanced_teleport.graph.GraphData.*;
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
            for (Object entry:entries) {
                bytes+=sizes.computeIfAbsent(entry, value->{
                    // Reject unbounded single-entry input before allocating its complete JSON.
                    int vertices=value instanceof Road r?r.points().size():value instanceof City c?c.vertices().size():0;
                    if ((long)vertices*32>expandedLimit) throw new Exceeded("ATP geometry exceeds snapshot capacity");
                    return SyncCodec.jsonBytes(value).length;
                });
                if (bytes>expandedLimit) throw new Exceeded("ATP full snapshot exceeds expanded size limit");
            }
        }
        // Small snapshots fit even with incompressible input and GZIP overhead.
        if (bytes>SnapshotAssembly.MAX_BYTES-1024*1024) {
            try { SyncCodec.encode(world,config,null,graph); }
            catch (IllegalArgumentException tooLarge) { throw new Exceeded(tooLarge.getMessage()); }
        }
    }
}
