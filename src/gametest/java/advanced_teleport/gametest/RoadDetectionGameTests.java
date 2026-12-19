package advanced_teleport.gametest;

import advanced_teleport.detection.DetectorSettings;
import advanced_teleport.detection.MinecraftBlockSource;
import advanced_teleport.detection.RoadDetector;
import advanced_teleport.graph.GraphData.Road;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.PoweredRailBlock;
import net.minecraft.block.RailBlock;
import net.minecraft.block.enums.RailShape;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;

import java.util.LinkedHashMap;
import java.util.List;

public final class RoadDetectionGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE)
    public void alternatingSideRailsDoNotProvideAContinuousSecondLane(TestContext context) {
        var world = context.getWorld();
        var start = context.getAbsolutePos(new BlockPos(3, 2, 1));
        for (int z = 0; z < 6; z++) {
            for (int x : new int[]{0, z % 2 == 0 ? 2 : -2}) {
                BlockPos pos = start.add(x, 0, z);
                world.setBlockState(pos.down(), Blocks.REDSTONE_BLOCK.getDefaultState(), 3);
                world.setBlockState(pos, Blocks.POWERED_RAIL.getDefaultState(), 3);
                context.assertTrue(world.getBlockState(pos).get(PoweredRailBlock.POWERED), "Expected powered fixture");
            }
        }
        context.assertFalse(scan(context, start, DetectorSettings.defaults()).stream()
                        .anyMatch(road -> road.points().stream().anyMatch(point -> point.x() == start.getX() + .5
                                && point.z() == start.getZ() + 2.5)),
                "Alternating side rails must not count as a second lane");
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE)
    public void glassGuardrailsAndCollisionHeadroom(TestContext context) {
        BlockPos start=context.getAbsolutePos(new BlockPos(2,1,2));
        for(int x=0;x<2;x++) {
            for(int z=0;z<3;z++) context.setBlockState(x+2,1,z+2,Blocks.BLUE_ICE);
            for(int z:new int[]{1,5}) context.setBlockState(x+2,2,z,Blocks.GLASS);
        }
        context.assertTrue(iceEdge(context,start),"Full glass blocks must work as guardrails");
        context.setBlockState(2,2,3,Blocks.GLASS);
        context.assertFalse(iceEdge(context,start),"Glass blocks at foot level must block the ice road");
        context.setBlockState(2,2,3,Blocks.AIR);
        context.setBlockState(2,3,3,Blocks.STONE_SLAB);
        context.assertFalse(iceEdge(context,start),"A slab in the headroom must block the ice road");
        context.setBlockState(2,3,3,Blocks.AIR);
        context.setBlockState(2,2,1,Blocks.STONE_SLAB);
        context.assertFalse(iceEdge(context,start),"A slab must not count as a full guardrail");
        context.setBlockState(2,2,1,Blocks.OAK_FENCE);
        context.assertFalse(iceEdge(context,start),"A fence must not count as a full guardrail");
        context.setBlockState(2,2,1,Blocks.STONE);
        context.assertTrue(iceEdge(context,start),"Replacing the wall with stone must restore the road");
        context.setBlockState(2,2,3,Blocks.OAK_FENCE);
        context.assertFalse(iceEdge(context,start),"A fence at foot level blocks the road");
        context.complete();
    }

    private static boolean iceEdge(TestContext context,BlockPos start) {
        String id="auto:ice:"+context.getWorld().getRegistryKey().getValue()+":"
                +start.getX()+":"+start.getY()+":"+start.getZ()+":x";
        return scan(context,start,DetectorSettings.defaults()).stream().anyMatch(road->road.id().equals(id));
    }

    @GameTest(templateName = EMPTY_STRUCTURE)
    public void offsetRailBendWithTwoBlockGap(TestContext context) {
        var world=context.getWorld();
        BlockPos start=context.getAbsolutePos(new BlockPos(1,2,1));
        var rails=new LinkedHashMap<BlockPos,BlockState>();
        BlockState powered=Blocks.POWERED_RAIL.getDefaultState().with(PoweredRailBlock.POWERED,true);
        for(int i=1;i<=6;i++) {
            rails.put(start.add(i,0,0),powered.with(PoweredRailBlock.SHAPE,RailShape.EAST_WEST));
            rails.put(start.add(0,0,i),powered.with(PoweredRailBlock.SHAPE,RailShape.NORTH_SOUTH));
            if(i>=4) rails.put(start.add(i,0,2),powered.with(PoweredRailBlock.SHAPE,RailShape.EAST_WEST));
            if(i>=2) rails.put(start.add(2,0,i),powered.with(PoweredRailBlock.SHAPE,RailShape.NORTH_SOUTH));
        }
        BlockState ordinary=Blocks.RAIL.getDefaultState();
        rails.put(start,ordinary.with(RailBlock.SHAPE,RailShape.SOUTH_EAST));
        rails.put(start.add(2,0,1),ordinary.with(RailBlock.SHAPE,RailShape.SOUTH_EAST));
        rails.put(start.add(3,0,1),ordinary.with(RailBlock.SHAPE,RailShape.SOUTH_WEST));
        rails.put(start.add(3,0,2),ordinary.with(RailBlock.SHAPE,RailShape.NORTH_EAST));
        for(BlockPos pos:rails.keySet()) world.setBlockState(pos.down(),Blocks.REDSTONE_BLOCK.getDefaultState(),2);
        // Place the whole fixture before fixing the exact shapes at ambiguous adjacent turns.
        rails.forEach((pos,state)->world.setBlockState(pos,state,2));
        rails.forEach((pos,state)->world.setBlockState(pos,state,2));
        var settings=new DetectorSettings(1,2,2,3,5);
        context.assertTrue(hasBend(context,start,settings),"A powered double track with an S transition should qualify");
        world.setBlockState(start.add(3,0,2),Blocks.AIR.getDefaultState(),3);
        context.assertFalse(hasBend(context,start,settings),"Removing a transition rail must invalidate the bend");
        context.complete();
    }

    private static boolean hasBend(TestContext context,BlockPos start,DetectorSettings settings) {
        return scan(context,start,settings).stream().anyMatch(road->road.points().stream().anyMatch(p->
                p.x()==start.getX()+.5 && p.y()==start.getY()+.125 && p.z()==start.getZ()+.5));
    }

    private static List<Road> scan(TestContext context,BlockPos start,DetectorSettings settings) {
        var world=context.getWorld();
        return RoadDetector.scan(new MinecraftBlockSource(world),world.getRegistryKey().getValue().toString(),
                new RoadDetector.Cell(start.getX(),start.getY(),start.getZ()),settings).roads();
    }
}
