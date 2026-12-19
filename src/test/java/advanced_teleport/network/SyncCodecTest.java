package advanced_teleport.network;

import advanced_teleport.config.AtpConfig;
import advanced_teleport.graph.GraphData.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

class SyncCodecTest {
    @Test void fullGraphBudgetRejectsManyVerticesAndAllowsRecovery() {
        var budget=new SyncCapacity(4096);
        var config=new AtpConfig();
        var points=IntStream.range(0,100).mapToObj(i->new Point("minecraft:overworld",i,64,0)).toList();
        var huge=new Road("mod:huge","minecraft:overworld",points,RoadKind.API,true);
        var small=new Road("mod:small","minecraft:overworld",points.subList(0,4),RoadKind.API,true);
        var graph=new Snapshot(1,List.of(),List.of(small),List.of(),List.of());
        budget.check("world",config,graph);
        var excess=new Snapshot(2,List.of(),List.of(small,huge),List.of(),List.of());
        assertThrows(SyncCapacity.Exceeded.class,()->budget.check("world",config,excess));
        budget.check("world",config,graph);
        assertEquals(graph,SyncCodec.read(SyncCodec.encode("world",config,null,graph)).apply(null));
    }

    @Test void aggregateBudgetIncludesAllRecordsAndJsonEscapes() {
        var points=List.of(new Point("minecraft:overworld",0,64,0),new Point("minecraft:overworld",1,64,0));
        var config=new AtpConfig();
        var roads=IntStream.range(0,6).mapToObj(i->new Road("mod:"+"<".repeat(120)+i,"minecraft:overworld",points,RoadKind.API,true)).toList();
        var budget=new SyncCapacity(4096);
        for(var road:roads)budget.check("world",config,new Snapshot(1,List.of(),List.of(road),List.of(),List.of()));
        assertThrows(SyncCapacity.Exceeded.class,()->budget.check("world",config,new Snapshot(2,List.of(),roads,List.of(),List.of())));
    }

    @Test void replacingGeometryUnderTheSameIdRecomputesCapacityAfterAReorder() {
        var config = new AtpConfig();
        var budget = new SyncCapacity(4096);
        var points = IntStream.range(0, 100).mapToObj(i -> new Point("minecraft:overworld", i, 64, 0)).toList();
        var a = new Road("a", "minecraft:overworld", points.subList(0, 2), RoadKind.API, true);
        var b = new Road("b", "minecraft:overworld", points.subList(1, 3), RoadKind.API, true);
        var longB = new Road("b", "minecraft:overworld", points, RoadKind.API, true);
        budget.check("world", config, new Snapshot(1, List.of(), List.of(a, b), List.of(), List.of()));
        budget.check("world", config, new Snapshot(2, List.of(), List.of(b, a), List.of(), List.of()));
        assertThrows(SyncCapacity.Exceeded.class, () -> budget.check("world", config,
                new Snapshot(3, List.of(), List.of(longB, a), List.of(), List.of())));
    }
    @Test void fullAndDeltaRoundTripWithoutUnchangedGeometry() {
        var roads=IntStream.range(0,1000).mapToObj(i->new Road("road"+i,"minecraft:overworld",List.of(
                new Point("minecraft:overworld",i,64,0),new Point("minecraft:overworld",i+1,64,0)),RoadKind.API,true)).toList();
        var before=new Snapshot(1,List.of(),roads,List.of(),List.of());
        var after=new Snapshot(2,List.of(),roads.subList(0,999),List.of(),List.of());
        byte[] full=SyncCodec.encode("世界",new AtpConfig(),null,before);
        byte[] delta=SyncCodec.encode("世界",new AtpConfig(),before,after);
        assertEquals(before,SyncCodec.read(full).apply(null));
        assertEquals(after,SyncCodec.read(delta).apply(before));
        assertTrue(delta.length<full.length/4);
        assertThrows(IllegalArgumentException.class,()->SyncCodec.read(delta).apply(Snapshot.empty()));
    }
    @Test void rejectsMalformedAndExcessivelyExpandedCompressedData() {
        assertThrows(IllegalArgumentException.class,()->SyncCodec.read(new byte[]{1,2,3}));
        byte[] bytes=SyncCodec.encode("x".repeat(500),new AtpConfig(),null,Snapshot.empty());
        assertThrows(IllegalArgumentException.class,()->SyncCodec.unpack(bytes,64));
    }
    @Test void configOnlyDeltaKeepsRevisionAndFullSyncReplacesStaleCache() {
        var current=new Snapshot(7,List.of(),List.of(),List.of(),List.of());
        var changed=new AtpConfig();changed.mode="strict";
        var envelope=SyncCodec.read(SyncCodec.encode("world",changed,current,current));
        assertEquals("strict",envelope.config().mode);assertEquals(current,envelope.apply(current));
        var stale=new Snapshot(999,List.of(),List.of(),List.of(),List.of());
        assertEquals(current,SyncCodec.read(SyncCodec.encode("world",changed,null,current)).apply(stale));
    }
}
