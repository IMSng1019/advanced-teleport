package advanced_teleport.gametest;

import advanced_teleport.api.*;
import advanced_teleport.network.StationProtocol;
import advanced_teleport.config.AtpConfig;
import advanced_teleport.detection.DetectorSettings;
import advanced_teleport.detection.MinecraftBlockSource;
import advanced_teleport.detection.RoadDetector;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.GraphEngine;
import advanced_teleport.modid.Advanced_teleport;
import advanced_teleport.network.Protocol;
import advanced_teleport.runtime.AtpServer;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.BedBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.enums.BedPart;
import net.minecraft.command.argument.EntityAnchorArgumentType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.NetworkState;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.network.packet.s2c.common.CustomPayloadS2CPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ConnectedClientData;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** Real Minecraft/Fabric handlers with an in-memory Netty transport; no production decision is mocked. */
public final class RuntimeRegressionGameTests implements FabricGameTest {
    private static final net.minecraft.server.world.ChunkTicketType<net.minecraft.util.math.ChunkPos> PARTIAL_CHUNK_HOLD=
            net.minecraft.server.world.ChunkTicketType.create("atp_partial_unload_regression",
                    java.util.Comparator.comparingLong(net.minecraft.util.math.ChunkPos::toLong));
    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_runtime_tp")
    public void ordinaryTpPacketRoundTripPreservesRotationAndIgnoresUnrelatedWork(TestContext context) throws Exception {
        MinecraftServer server=context.getWorld().getServer();
        AtpServer service=AtpServer.get(server);
        AtpConfig original=service.config();
        String prefix="atp-roundtrip:"+UUID.randomUUID()+":";
        String dimension=context.getWorld().getRegistryKey().getValue().toString();
        Point source=new Point(dimension,6001.5,100.75,6001.5);
        Point target=new Point(dimension,6020.25,100.75,6002.5);
        City city=rectangle(prefix+"city",dimension,6000,6000,6008,6008);
        try {
            AtpConfig active=service.config();active.mode="default";active.safeLanding=false;
            active.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
            AdvancedTeleportApi.registerCity(server,city);
            try(TestClient client=new TestClient(server,context.getWorld(),source)) {
                context.assertTrue(ServerPlayNetworking.canSend(client.player,Protocol.TP_QUERY),
                        "The real Fabric minecraft:register handshake did not advertise TP_QUERY");
                Protocol.Sync clientView=copyForClient(service);
                // Unrelated work is intentionally pending at request time, including another dimension.
                service.enqueue(dimension,new BlockPos(26000,100,26000));
                service.enqueue("minecraft:the_nether",new BlockPos(26000,100,26000));
                String command=String.format(Locale.ROOT,"tp %s %.2f %.2f %.2f 137 -23",
                        client.player.getUuidAsString(),target.x(),target.y(),target.z());
                server.getCommandManager().getDispatcher().execute(command,client.source());
                Query query=client.takeQuery();
                context.assertTrue(query.source().equals(source)&&query.target().equals(target),"TP query did not preserve requested points");
                context.assertTrue(client.player.getPos().squaredDistanceTo(source.x(),source.y(),source.z())<1e-8,
                        "Ordinary player moved before a client response");
                // A disconnected graph edit must not invalidate an otherwise identical pending result.
                AdvancedTeleportApi.registerCity(server,rectangle(prefix+"unrelated",dimension,26000,26000,26008,26008));
                context.assertTrue(service.snapshot().revision()>query.revision(),"Fixture did not change the global graph revision");
                client.answer(query,clientView);
                Point expected=new Point(dimension,6008,100.75,6002.5);
                context.assertTrue(AtpServer.distanceSquared(AtpServer.point(client.player),expected)<1e-8,
                        "Unrelated pending work/revision prevented the verified ordinary TP round trip");
                context.assertTrue(Math.abs(MathHelper.wrapDegrees(client.player.getYaw()-137))<1e-4
                                &&Math.abs(client.player.getPitch()+23)<1e-4,
                        "Ordinary TP lost the requested yaw/pitch");
            }
            try(TestClient client=new TestClient(server,context.getWorld(),source)) {
                Protocol.Sync clientView=copyForClient(service);
                // Explicit decimals avoid vanilla Vec3Argument's +0.5 block-centering for integer X/Z.
                String command=String.format(Locale.ROOT,"tp %s %.2f %.2f %.2f facing 6008.0 %.2f 6012.5",
                        client.player.getUuidAsString(),target.x(),target.y(),target.z(),target.y());
                server.getCommandManager().getDispatcher().execute(command,client.source());
                client.answer(client.takeQuery(),clientView);
                context.assertTrue(Math.abs(MathHelper.wrapDegrees(client.player.getYaw()))<1e-4
                                &&Math.abs(client.player.getPitch())<1e-4,
                        "Ordinary TP facing was not applied relative to the final redirected landing point; expected yaw=0 pitch=0, actual yaw="
                                +client.player.getYaw()+" pitch="+client.player.getPitch());
            }
        } finally {
            AdvancedTeleportApi.unregister(server,"city",prefix+"city");
            AdvancedTeleportApi.unregister(server,"city",prefix+"unrelated");
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_namespaced_city")
    public void administratorCanCreateAndRemoveNamespacedCity(TestContext context) throws Exception {
        var world=context.getWorld();
        var server=world.getServer();
        String dim=world.getRegistryKey().getValue().toString();
        String id="example:west_city_"+UUID.randomUUID();
        var dispatcher=server.getCommandManager().getDispatcher();
        try (var client=new TestClient(server,world,new Point(dim,6100,100,6100))) {
            var admin=client.source().withLevel(2);
            dispatcher.execute("atp city begin "+id,admin);
            dispatcher.execute("atp city cancel",admin);
            AdvancedTeleportApi.registerCity(server,rectangle(id,dim,6100,6100,6110,6110));
            dispatcher.execute("atp city remove "+id,admin);
            context.assertTrue(AdvancedTeleportApi.snapshot(server).cities().stream().noneMatch(c->c.id().equals(id)),
                    "Namespaced city was not removed");
        } finally {AdvancedTeleportApi.unregister(server,"city",id);}
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_strict_safe")
    public void strictSafeLandingUsesStationAccessEvenOutsideRoadRadius(TestContext context) throws Exception {
        var world=context.getWorld();
        var server=world.getServer();
        var service=AtpServer.get(server);
        var original=service.config();
        String dim=world.getRegistryKey().getValue().toString();
        String id="safe:"+UUID.randomUUID();
        Point from=new Point(dim,7200.5,200,7200.5),to=new Point(dim,7220.5,200,7200.5);
        var source=new Point(dim,7200.5,200,7203);
        var floor=BlockPos.ofFloored(to.x(),to.y()-1,to.z());
        BlockState old=world.getBlockState(floor);
        try {
            var config=service.config();
            config.mode="strict";config.safeLanding=true;
            config.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
            world.setBlockState(floor,Blocks.STONE.getDefaultState(),3);
            AdvancedTeleportApi.registerRoad(server,new Road(id,dim,List.of(from,to),RoadKind.API,false));
            AdvancedTeleportApi.registerStation(server,new Station(id+"a",id,from,false));
            AdvancedTeleportApi.registerStation(server,new Station(id+"b",id,to,false));
            try (var client=new TestClient(server,world,source)) {
                service.request(client.source(),List.of(client.player),to);
                client.answer(client.takeQuery(),copyForClient(service));
                context.assertTrue(AtpServer.distanceSquared(AtpServer.point(client.player),to)<1e-8,
                        "Station 2.5 blocks away must authorize strict safe landing");
            }
            world.setBlockState(floor,Blocks.AIR.getDefaultState(),3);
            try (var client=new TestClient(server,world,source)) {
                service.request(client.source(),List.of(client.player),to);
                client.answer(client.takeQuery(),copyForClient(service));
                context.assertTrue(AtpServer.distanceSquared(AtpServer.point(client.player),source)<1e-8,
                        "Missing platform should cancel strict safe landing");
            }
        } finally {
            world.setBlockState(floor,old,3);
            AdvancedTeleportApi.unregister(server,"station",id+"a");
            AdvancedTeleportApi.unregister(server,"station",id+"b");
            AdvancedTeleportApi.unregister(server,"road",id);
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE, tickLimit=80, batchId="atp_safe_hazards")
    public void safeLandingChecksTheWholeBodyAndUsesTheRealSupportSurface(TestContext context) throws Exception {
        var world = context.getWorld();
        var server = world.getServer();
        var service = AtpServer.get(server);
        var original = service.config();
        String dim = world.getRegistryKey().getValue().toString();
        String id = "safe-hazards:" + UUID.randomUUID();
        Point from = new Point(dim, 7300.5, 200, 7300.5);
        Point to = new Point(dim, 7320.9, 200, 7300.5);
        BlockPos floor = BlockPos.ofFloored(to.x(), to.y() - 1, to.z());
        var blocks = new LinkedHashMap<BlockPos, BlockState>();
        for (BlockPos pos : BlockPos.iterate(floor, floor.east().up(3))) {
            blocks.put(pos.toImmutable(), world.getBlockState(pos));
        }
        try {
            var active = service.config();
            active.mode = "default";
            active.safeLanding = true;
            active.safeLandingVerticalRange = 2;
            active.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
            AdvancedTeleportApi.registerCity(server, rectangle(id, dim, 7299, 7299, 7324, 7303));
            for (var pos : blocks.keySet()) world.setBlockState(pos, Blocks.AIR.getDefaultState(), 3);
            world.setBlockState(floor, Blocks.SOUL_SOIL.getDefaultState(), 3);
            world.setBlockState(floor.up(), Blocks.SOUL_FIRE.getDefaultState(), 3);
            context.assertTrue(world.getBlockState(floor.up()).isOf(Blocks.SOUL_FIRE), "Expected soul fire");
            assertLanding(context, from, to, from, "Soul fire cannot be a safe landing");
            world.setBlockState(floor.up(), Blocks.AIR.getDefaultState(), 3);
            world.setBlockState(floor.east(), Blocks.DIRT.getDefaultState(), 3);
            world.setBlockState(floor.east().up(), Blocks.SWEET_BERRY_BUSH.getDefaultState(), 3);
            assertLanding(context, from, to, from, "The player overlaps the neighboring berry bush");
            world.setBlockState(floor.east().up(), Blocks.AIR.getDefaultState(), 3);
            world.setBlockState(floor.east().up(2), Blocks.POWDER_SNOW.getDefaultState(), 3);
            assertLanding(context, from, to, from, "Powder snow touches the player's head");
            world.setBlockState(floor.east().up(2), Blocks.AIR.getDefaultState(), 3);
            world.setBlockState(floor.east(), Blocks.MAGMA_BLOCK.getDefaultState(), 3);
            assertLanding(context, from, to, from, "Magma under part of a player's footprint is dangerous");
            world.setBlockState(floor.east(), Blocks.AIR.getDefaultState(), 3);
            world.setBlockState(floor, Blocks.STONE_SLAB.getDefaultState(), 3);
            assertLanding(context, from, to, new Point(dim, to.x(), 199.5, to.z()), "Use the slab's collision top");
            world.setBlockState(floor, Blocks.STONE_STAIRS.getDefaultState(), 3);
            assertLanding(context, from, to, to, "Use the upper step when straddling both stair levels");
            var border = world.getWorldBorder();
            double oldSize = border.getSize();
            try {
                border.setSize((floor.getX() + 1 - border.getCenterX()) * 2);
                assertLanding(context, from, to, from, "The body crosses the border even when the center is inside");
            } finally {
                border.setSize(oldSize);
            }
            world.setBlockState(floor, Blocks.AIR.getDefaultState(), 3);
            assertLanding(context, from, to, from, "A column of air cannot support a player");
            active.safeLanding = false;
            active.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
            assertLanding(context, from, to, to, "Disabled safety preserves the exact target");
        } finally {
            blocks.forEach((pos, state) -> world.setBlockState(pos, state, 2));
            AdvancedTeleportApi.unregister(server, "city", id);
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
        }
        context.complete();
    }

    private static void assertLanding(TestContext context, Point from, Point target, Point expected, String reason)
            throws Exception {
        assertLanding(context, context.getWorld(), from, target, expected, reason);
    }

    private static void assertLanding(TestContext context, ServerWorld world, Point from, Point target, Point expected,
                                      String reason) throws Exception {
        var server = world.getServer();
        var service = AtpServer.get(server);
        try (var client = new TestClient(server, world, from)) {
            service.request(client.source(), List.of(client.player), target);
            client.answer(client.takeQuery(), copyForClient(service));
            var actual = AtpServer.point(client.player);
            context.assertTrue(AtpServer.distanceSquared(actual, expected) < 1e-8, reason + ". Actual " + actual);
        }
    }

    @GameTest(templateName=EMPTY_STRUCTURE, tickLimit=80, batchId="atp_safe_nether")
    public void safeLandingRejectsTheNetherCeilingEvenWithSolidSupport(TestContext context) throws Exception {
        var server = context.getWorld().getServer();
        var world = server.getWorld(net.minecraft.world.World.NETHER);
        var service = AtpServer.get(server);
        var original = service.config();
        String dim = world.getRegistryKey().getValue().toString();
        String city = "safe-nether:" + UUID.randomUUID();
        Point from = new Point(dim, 860.5, 100, 840.5);
        Point roof = new Point(dim, 868.5, world.getBottomY() + world.getDimension().logicalHeight(), 840.5);
        var floor = BlockPos.ofFloored(roof.x(), roof.y() - 1, roof.z());
        var old = world.getBlockState(floor);
        try {
            var active = service.config();
            active.mode = "default";
            active.safeLanding = true;
            active.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
            AdvancedTeleportApi.registerCity(server, rectangle(city, dim, 859, 839, 870, 842));
            world.setBlockState(floor, Blocks.BEDROCK.getDefaultState(), 3);
            assertLanding(context, world, from, roof, from, "Nether ceiling should not be a safe platform");
        } finally {
            world.setBlockState(floor, old, 2);
            AdvancedTeleportApi.unregister(server, "city", city);
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_runtime_tp_sleep")
    public void ordinaryTpWakesSleepingPlayerWithoutReturningToOldBed(TestContext context) throws Exception {
        ServerWorld world=context.getWorld();
        MinecraftServer server=world.getServer();
        AtpServer service=AtpServer.get(server);
        AtpConfig original=service.config();
        String dimension=world.getRegistryKey().getValue().toString();
        String cityId="atp-sleep:"+UUID.randomUUID();
        BlockPos foot=new BlockPos(18001,100,18001),head=foot.east();
        var previousBlocks=new LinkedHashMap<BlockPos,BlockState>();
        world.getChunk(foot);
        // Restore the original blocks even when an assertion fails.
        for(int x=-1;x<=2;x++)for(int z=-1;z<=1;z++)for(int y=-1;y<=2;y++) {
            BlockPos pos=foot.add(x,y,z);previousBlocks.put(pos,world.getBlockState(pos));
        }
        try {
            AtpConfig active=service.config();active.mode="default";active.safeLanding=false;
            active.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
            AdvancedTeleportApi.registerCity(server,rectangle(cityId,dimension,18000,18000,18014,18014));
            for(BlockPos pos:previousBlocks.keySet())
                world.setBlockState(pos,pos.getY()<foot.getY()?Blocks.STONE.getDefaultState():Blocks.AIR.getDefaultState(),2);
            BlockState bed=Blocks.RED_BED.getDefaultState().with(BedBlock.FACING,Direction.EAST);
            world.setBlockState(foot,bed.with(BedBlock.PART,BedPart.FOOT),2);
            world.setBlockState(head,bed.with(BedBlock.PART,BedPart.HEAD),2);
            Point source=new Point(dimension,foot.getX()+.5,foot.getY(),foot.getZ()+.5);
            Point expected=new Point(dimension,18014,101,18008.5);
            try(TestClient client=new TestClient(server,world,source)) {
                try {
                    client.player.sleep(head);
                    context.assertTrue(client.player.isSleeping()&&world.getBlockState(head).get(BedBlock.OCCUPIED),
                            "Fixture did not put the real server player to sleep in the real bed");
                    Protocol.Sync clientView=copyForClient(service);
                    server.getCommandManager().getDispatcher().execute(
                            "tp "+client.player.getUuidAsString()+" 18020.25 101.0 18008.5 137 -23",client.source());
                    client.answer(client.takeQuery(),clientView);
                    context.assertFalse(client.player.isSleeping(),"Ordinary TP left the player sleeping in the old bed");
                    context.assertFalse(world.getBlockState(head).get(BedBlock.OCCUPIED),"Ordinary TP left the old bed occupied");
                    context.assertTrue(AtpServer.distanceSquared(AtpServer.point(client.player),expected)<1e-8,
                            "Waking the sleeping player changed the verified TP landing point");
                    context.assertTrue(Math.abs(MathHelper.wrapDegrees(client.player.getHeadYaw()-137))<1e-4,
                            "Ordinary TP did not update the sleeping player's head yaw");
                    client.player.wakeUp(true,true);
                    context.assertTrue(AtpServer.distanceSquared(AtpServer.point(client.player),expected)<1e-8,
                            "Leaving sleep after TP returned the player to the old bed");
                } finally {
                    if(client.player.isSleeping())client.player.wakeUp(true,true);
                }
            }
        } finally {
            for(var entry:previousBlocks.entrySet())world.setBlockState(entry.getKey(),entry.getValue(),2);
            AdvancedTeleportApi.unregister(server,"city",cityId);
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_runtime_tp_falling")
    public void ordinaryTpStopsVerticalMotionForNonFlyingPlayer(TestContext context) throws Exception {
        verifyOrdinaryTpMotion(context,false);
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_runtime_tp_elytra")
    public void ordinaryTpPreservesElytraMotion(TestContext context) throws Exception {
        verifyOrdinaryTpMotion(context,true);
    }

    private static void verifyOrdinaryTpMotion(TestContext context,boolean fallFlying) throws Exception {
        ServerWorld world=context.getWorld();
        MinecraftServer server=world.getServer();
        AtpServer service=AtpServer.get(server);
        AtpConfig original=service.config();
        String dimension=world.getRegistryKey().getValue().toString();
        String cityId="atp-motion:"+UUID.randomUUID();
        Point source=new Point(dimension,19001.5,100.75,19001.5);
        Point expected=new Point(dimension,19014,100.75,19008.5);
        Vec3d initialVelocity=new Vec3d(.4,-1.5,.2);
        try {
            AtpConfig active=service.config();active.mode="default";active.safeLanding=false;
            active.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
            AdvancedTeleportApi.registerCity(server,rectangle(cityId,dimension,19000,19000,19014,19014));
            try(TestClient client=new TestClient(server,world,source)) {
                client.player.setOnGround(false);
                if(fallFlying) {
                    client.player.equipStack(EquipmentSlot.CHEST,new ItemStack(Items.ELYTRA));
                    client.player.startFallFlying();
                }
                client.player.setVelocity(initialVelocity);
                context.assertTrue(client.player.isFallFlying()==fallFlying&&!client.player.isOnGround(),
                        "Fixture did not establish the requested airborne state");
                Protocol.Sync clientView=copyForClient(service);
                server.getCommandManager().getDispatcher().execute(
                        "tp "+client.player.getUuidAsString()+" 19020.25 100.75 19008.5",client.source());
                client.answer(client.takeQuery(),clientView);
                context.assertTrue(AtpServer.distanceSquared(AtpServer.point(client.player),expected)<1e-8,
                        "Motion fixture did not complete the ordinary TP packet round trip");
                Vec3d expectedVelocity=fallFlying?initialVelocity:new Vec3d(initialVelocity.x,0,initialVelocity.z);
                context.assertTrue(client.player.getVelocity().squaredDistanceTo(expectedVelocity)<1e-8,
                        fallFlying?"Ordinary TP reset elytra velocity":"Ordinary TP did not stop vertical motion while preserving horizontal motion");
                context.assertTrue(client.player.isOnGround()==!fallFlying,
                        fallFlying?"Ordinary TP grounded an elytra-flying player":"Ordinary TP did not restore the vanilla grounded state");
                context.assertTrue(client.player.isFallFlying()==fallFlying,"Ordinary TP changed the player's elytra flight state");
            }
        } finally {
            AdvancedTeleportApi.unregister(server,"city",cityId);
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_runtime_road")
    public void uploadedRoadGeometryIsVerifiedAndReloadRechecksWidth(TestContext context) throws Exception {
        MinecraftServer server=context.getWorld().getServer();
        ServerWorld world=context.getWorld();
        AtpServer service=AtpServer.get(server);
        AtpConfig original=service.config();
        String dimension=world.getRegistryKey().getValue().toString();
        String protectedId="atp-regression:"+UUID.randomUUID();
        BlockPos anchor=new BlockPos(8000,100,8000);
        world.getChunk(anchor);
        try {
            AtpConfig config=service.config();config.iceMinWidth=3;config.iceMaxWidth=5;
            config.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
            for(int x=0;x<5;x++) {
                for(int z=0;z<3;z++)world.setBlockState(anchor.add(x,0,z),Blocks.BLUE_ICE.getDefaultState(),3);
                world.setBlockState(anchor.add(x,1,-1),Blocks.STONE.getDefaultState(),3);
                world.setBlockState(anchor.add(x,1,3),Blocks.STONE.getDefaultState(),3);
                for(int z=0;z<3;z++)for(int y=1;y<=2;y++)world.setBlockState(anchor.add(x,y,z),Blocks.AIR.getDefaultState(),3);
            }
            var detected=RoadDetector.scan(new MinecraftBlockSource(world),dimension,
                    new RoadDetector.Cell(anchor.getX(),anchor.getY(),anchor.getZ()),DetectorSettings.defaults()).roads();
            context.assertFalse(detected.isEmpty(),"Three-wide guarded ice fixture was not valid");
            for(Road road:detected)AdvancedTeleportApi.unregister(server,"road",road.id());
            Road genuine=detected.get(0);
            Road forged=new Road(genuine.id(),dimension,List.of(
                    new Point(dimension,8100,101,8100),new Point(dimension,8101,101,8100)),RoadKind.ICE,false);
            try(TestClient client=new TestClient(server,world,new Point(dimension,8001.5,101,8001.5))) {
                client.sendRoad(new Protocol.RoadProposal(dimension,anchor,service.snapshot().revision(),List.of(forged)));
                context.assertTrue(service.flushRelevantChanges(AtpServer.point(client.player),AtpServer.point(client.player),false),
                        "Forged road proposal validation did not drain its relevant queue");
                context.assertTrue(service.snapshot().roads().stream().noneMatch(r->r.equals(forged)),"Forged uploaded geometry entered the graph");
            }
            for(Road road:detected)AdvancedTeleportApi.unregister(server,"road",road.id());
            try(TestClient client=new TestClient(server,world,new Point(dimension,8001.5,101,8001.5))) {
                long acceptedBefore=service.acceptedRoadProposals();
                client.sendRoad(new Protocol.RoadProposal(dimension,anchor,service.snapshot().revision(),detected));
                context.assertTrue(service.flushRelevantChanges(AtpServer.point(client.player),AtpServer.point(client.player),false),
                        "Valid road proposal validation did not drain its relevant queue");
                context.assertTrue(service.snapshot().roads().containsAll(detected),
                        "The actual ROAD_CHANGE packet did not apply its validated geometry");
                context.assertTrue(service.acceptedRoadProposals()>acceptedBefore,
                        "Roads appeared through fallback scanning without accepting uploaded geometry");
            }
            AdvancedTeleportApi.registerRoad(server,new Road(protectedId,dimension,genuine.points(),RoadKind.API,false));
            config=service.config();config.iceMinWidth=5;
            config.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
            context.assertTrue(service.snapshot().roads().stream().noneMatch(r->detected.stream().anyMatch(old->old.id().equals(r.id()))),
                    "Reload kept three-wide automatic roads after minimum width became five");
            context.assertTrue(service.snapshot().roads().stream().anyMatch(r->r.id().equals(protectedId)&&r.protectedEntry()),
                    "Reload removed a protected API road");
        } finally {
            for(int x=0;x<5;x++)for(int z=-1;z<=3;z++)for(int y=0;y<=2;y++)
                world.setBlockState(anchor.add(x,y,z),Blocks.AIR.getDefaultState(),3);
            AdvancedTeleportApi.unregister(server,"road",protectedId);
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));service.reload();
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_runtime_station")
    public void stationPacketRequiresProviderAuthorizationAndCreatesProtectedStation(TestContext context) {
        MinecraftServer server=context.getWorld().getServer();
        AtpServer service=AtpServer.get(server);
        String token=UUID.randomUUID().toString();
        Identifier provider=new Identifier("atp_regression","station_"+token);
        String roadId="atp_regression:road_"+token,stationId="atp_regression:station_"+token;
        String dimension=context.getWorld().getRegistryKey().getValue().toString();
        Point start=new Point(dimension,9000.5,100,9000.5),end=new Point(dimension,9010.5,100,9000.5);
        try(TestClient owner=new TestClient(server,context.getWorld(),start);
            TestClient stranger=new TestClient(server,context.getWorld(),start)) {
            AdvancedTeleportApi.registerRoad(server,new Road(roadId,dimension,List.of(start,end),RoadKind.API,false));
            AdvancedTeleportApi.registerStationProvider(provider,(player,station)->player==owner.player
                    &&station.roadId().equals(roadId)&&station.position().equals(start));
            Station proposal=new Station(stationId,roadId,start,false);
            stranger.sendStation(new Protocol.StationProposal(provider,proposal));
            context.assertTrue(service.snapshot().stations().stream().noneMatch(s->s.id().equals(stationId)),
                    "An unauthorized player registered a station through the packet receiver");
            owner.sendStation(new Protocol.StationProposal(new Identifier("atp_regression","missing_"+token),proposal));
            context.assertTrue(service.snapshot().stations().stream().noneMatch(s->s.id().equals(stationId)),
                    "Unknown station provider was accepted");
            owner.sendStation(new Protocol.StationProposal(provider,proposal));
            Station accepted=service.snapshot().stations().stream().filter(s->s.id().equals(stationId)).findFirst().orElseThrow();
            context.assertTrue(accepted.protectedEntry(),"Server did not force protection on the accepted station");
            stranger.sendStation(new Protocol.StationProposal(provider,new Station(stationId,roadId,end,false)));
            context.assertTrue(service.snapshot().stations().stream().anyMatch(accepted::equals),
                    "Unauthorized replacement changed a protected station");
        } finally {
            AdvancedTeleportApi.unregister(server,"station",stationId);
            AdvancedTeleportApi.unregister(server,"road",roadId);
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_common_results")
    public void commonResultsCoverEveryGraphTypeAndPreserveRevisionOnFailure(TestContext context) {
        var server=context.getWorld().getServer();
        var dim=context.getWorld().getRegistryKey().getValue().toString();
        String id="unified:"+UUID.randomUUID();
        var a=new Point(dim,1000,101,1001);
        var b=new Point(dim,1004,101,1001);
        var city=rectangle(id,dim,1000,1000,1004,1004);
        long revision=AdvancedTeleportApi.snapshot(server).revision();
        try {
            var bad=AdvancedTeleportApi.tryRegisterCity(server,id,dim,List.of(a,b));
            context.assertTrue(bad.code()==AtpCode.INVALID_CITY && bad.revision()==revision,"Invalid polygon code/revision");
            context.assertTrue(AdvancedTeleportApi.tryRegisterCity(server,city).changed(),"City not created");
            context.assertTrue(AdvancedTeleportApi.tryRegisterCity(server,city).code()==AtpCode.UNCHANGED,"Idempotent city");
            var noRoad=AdvancedTeleportApi.tryRegisterStation(server,new Station(id,id,a,false));
            context.assertTrue(noRoad.code()==AtpCode.ROAD_NOT_FOUND && noRoad.revision()==revision+1,"Missing road");
            context.assertTrue(AdvancedTeleportApi.tryRegisterRoad(server,id,dim,List.of(a,a),RoadKind.API).code()==AtpCode.INVALID_ROAD,"Zero-length segment");
            var road=new Road(id,dim,List.of(a,b),RoadKind.API,true);
            context.assertTrue(AdvancedTeleportApi.tryRegisterRoad(server,road).changed(),"Road not created");
            var selected=AdvancedTeleportApi.findRoadCandidates(server,a,0).stream().filter(r->id.equals(r.roadId())).findFirst().orElseThrow();
            context.assertTrue(AdvancedTeleportApi.tryRegisterStation(server,id,selected).changed(),"Station not created");
            context.assertTrue(AdvancedTeleportApi.tryRebindStation(server,id,selected).code()==AtpCode.STALE_GRAPH,"Stale selection");
            var rejected=AdvancedTeleportApi.tryRegisterBatch(server,new RegistrationBatch(List.of(),List.of(road,road),List.of(),List.of()));
            context.assertTrue(rejected.code()==AtpCode.ID_CONFLICT && rejected.revision()==revision+3,"Duplicate batch not rejected");
            var invalidExtent=new Point(dim,1001,102,1002);
            context.assertTrue(AdvancedTeleportApi.tryRegisterPortal(server,id,a,b,invalidExtent,b).code()==AtpCode.INVALID_PORTAL,"Invalid portal");
            context.assertTrue(AdvancedTeleportApi.tryRegisterPortal(server,new PortalLink(id,a,b,false)).changed(),"Portal not created");
            for(EntryType type:EntryType.values()) {
                context.assertTrue(AdvancedTeleportApi.tryUnregister(server,type,id).changed(),"Removal failed for "+type);
                context.assertTrue(AdvancedTeleportApi.tryUnregister(server,type,id).code()==AtpCode.NOT_FOUND,"Missing record for "+type);
            }
            context.assertTrue(AdvancedTeleportApi.snapshot(server).revision()==revision+8,"Failed operation changed revision");
        } finally {
            for(EntryType type:EntryType.values()) AdvancedTeleportApi.unregister(server,type,id);
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=60,batchId="atp_station_bind")
    public void versionedStationRequestChecksProjectionOwnershipAndReturnsResult(TestContext context) throws Exception {
        var world=context.getWorld();
        var server=world.getServer();
        var service=AtpServer.get(server);
        var dim=world.getRegistryKey().getValue().toString();
        var token=UUID.randomUUID().toString();
        var provider=new Identifier("atp_binding","marker_"+token);
        String roadId="atp_binding:r"+token,stationId="atp_binding:s"+token;
        var start=new Point(dim,9130.5,100.125,9100.5);
        var end=new Point(dim,9138.5,100.125,9100.5);
        var marker=new Point(dim,9131.5,100,9101.5);
        var changes=new java.util.ArrayList<StationChange>();
        var revisions=new java.util.ArrayList<Long>();
        try (var client=new TestClient(server,world,marker);
             var listener=AdvancedTeleportApi.onStationChanged((s,c)->{if(s==server && c.stationId().equals(stationId))changes.add(c);});
             var graphListener=AdvancedTeleportApi.onGraphChanged((s,b,a)->{if(s==server)revisions.add(a.revision());})) {
            var road=new Road(roadId,dim,List.of(start,end),RoadKind.API,false);
            AdvancedTeleportApi.registerBatch(server,new RegistrationBatch(List.of(),List.of(road),List.of(),List.of()));
            var selected=AdvancedTeleportApi.findRoadCandidates(server,marker,2,RoadKind.API).stream()
                    .filter(c->c.roadId().equals(roadId)).findFirst().orElseThrow();
            var station=selected.bind(service.snapshot(),stationId);
            context.assertTrue(station.position().equals(new Point(dim,9131.5,100.125,9100.5)),"Wrong rail projection");
            AdvancedTeleportApi.registerStationBindingProvider(provider,(player,pos,proposal)->player==client.player && marker.equals(pos));
            var invalid=new Station(stationId,roadId,end,false);
            var orphan=new Station(stationId,roadId+"_missing",start,false);
            var precise=client.propose(10,selected.revision(),provider,orphan,marker);
            context.assertTrue(precise.commonCode()==AtpCode.ROAD_NOT_FOUND,"Missing precise station error");
            try (var legacy=new TestClient(server,world,marker,false)) {
                var compatible=legacy.propose(11,selected.revision(),provider,orphan,marker);
                context.assertTrue(compatible.code()==StationResult.Code.INVALID_STATION,"V2 cannot decode new error names");
            }
            context.assertTrue(client.propose(1,selected.revision(),provider,invalid,marker).code()==StationResult.Code.INVALID_STATION,
                    "A different point on the same road was accepted");
            var result=client.propose(2,selected.revision(),provider,station,marker);
            context.assertTrue(result.accepted() && result.requestId()==2 && result.revision()==service.snapshot().revision(),"Missing station receipt");
            context.assertTrue(client.propose(3,selected.revision(),provider,station,marker).code()==StationResult.Code.STALE_GRAPH,
                    "Stale proposal was accepted");
            context.assertTrue(client.propose(4,result.revision(),provider,station,marker).code()==StationResult.Code.UNCHANGED,
                    "Idempotent submission should report unchanged");
            context.assertTrue(revisions.size()==2 && changes.size()==1 && changes.get(0).after()==StationStatus.ACTIVE,"Unexpected callbacks");
            AdvancedTeleportApi.unregister(server,EntryType.ROAD,roadId);
            context.assertTrue(AdvancedTeleportApi.stationStatus(server,stationId)==StationStatus.MISSING_ROAD,"Lost station lifecycle");
            AdvancedTeleportApi.registerRoad(server,new Road(roadId+"2",dim,road.points(),road.kind(),true));
            AdvancedTeleportApi.rebindStation(server,stationId,roadId+"2",station.position());
            context.assertTrue(changes.size()==3 && changes.get(2).after()==StationStatus.ACTIVE,"Rebind did not restore station");
        } finally {
            AdvancedTeleportApi.unregister(server,EntryType.STATION,stationId);
            AdvancedTeleportApi.unregister(server,EntryType.ROAD,roadId);
            AdvancedTeleportApi.unregister(server,EntryType.ROAD,roadId+"2");
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=200,batchId="atp_runtime_unload")
    public void witnessedRoadBreakThenChunkUnloadInvalidatesOnlyAutomaticData(TestContext context) {
        MinecraftServer server=context.getWorld().getServer();
        ServerWorld world=context.getWorld();
        AtpServer service=AtpServer.get(server);
        String dimension=world.getRegistryKey().getValue().toString();
        BlockPos anchor=new BlockPos(14000,100,14000);
        int chunkX=anchor.getX()>>4,chunkZ=anchor.getZ()>>4;
        String protectedId="atp-unload:"+UUID.randomUUID();
        Runnable release=()->{
            world.setChunkForced(chunkX,chunkZ,false);
            world.setChunkForced(chunkX,chunkZ-1,false);
        };
        Runnable cleanup=()->{
            // Reload only after the unloaded-state assertions have succeeded.
            world.getChunk(anchor);
            for(int x=0;x<5;x++)for(int z=-1;z<=3;z++)for(int y=0;y<=2;y++)
                world.setBlockState(anchor.add(x,y,z),Blocks.AIR.getDefaultState(),3);
            AdvancedTeleportApi.unregister(server,"road",protectedId);
            release.run();
        };
        try {
            world.setChunkForced(chunkX,chunkZ,true);
            world.setChunkForced(chunkX,chunkZ-1,true);
            world.getChunk(anchor);
            for(int x=0;x<5;x++) {
                for(int z=0;z<3;z++) {
                    world.setBlockState(anchor.add(x,0,z),Blocks.BLUE_ICE.getDefaultState(),3);
                    for(int y=1;y<=2;y++)world.setBlockState(anchor.add(x,y,z),Blocks.AIR.getDefaultState(),3);
                }
                world.setBlockState(anchor.add(x,1,-1),Blocks.STONE.getDefaultState(),3);
                world.setBlockState(anchor.add(x,1,3),Blocks.STONE.getDefaultState(),3);
            }
            Point near=new Point(dimension,anchor.getX()+2.5,anchor.getY()+1,anchor.getZ()+1.5);
            context.assertTrue(service.flushRelevantChanges(near,near,false),"Initial road detection did not complete");
            List<Road> affected=service.snapshot().roads().stream().filter(r->!r.protectedEntry()&&r.kind()==RoadKind.ICE
                    &&r.dimension().equals(dimension)&&r.points().stream().anyMatch(p->Math.abs(p.x()-near.x())<1e-6
                    &&Math.abs(p.y()-near.y())<1e-6&&Math.abs(p.z()-near.z())<1e-6)).toList();
            context.assertFalse(affected.isEmpty(),"Remote ice fixture did not create the road segments to invalidate");
            Road sample=affected.get(0);
            AdvancedTeleportApi.registerRoad(server,new Road(protectedId,dimension,sample.points(),RoadKind.API,false));
            // This is a real server WorldChunk edit. Do not invoke the editor or flush its new dirty entry.
            world.setBlockState(anchor.add(2,0,1),Blocks.AIR.getDefaultState(),3);
            release.run();
            context.addInstantFinalTask(()->{
                context.assertFalse(world.isChunkLoaded(chunkX,chunkZ),"Waiting for the remote road chunk to unload");
                context.assertTrue(service.snapshot().roads().stream().noneMatch(r->affected.stream().anyMatch(old->old.id().equals(r.id()))),
                        "An automatic road survived a witnessed break after its chunk unloaded");
                context.assertTrue(service.snapshot().roads().stream().anyMatch(r->r.id().equals(protectedId)&&r.protectedEntry()),
                        "Unloaded-change handling removed the protected API road");
                cleanup.run();
                context.complete();
            });
        } catch(RuntimeException|Error failure) {
            cleanup.run();throw failure;
        }
    }

    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=200,batchId="atp_runtime_partial_unload")
    public void witnessedRailBreakInvalidatesItsUnloadedParallelLane(TestContext context) {
        MinecraftServer server=context.getWorld().getServer();
        ServerWorld world=context.getWorld();
        AtpServer service=AtpServer.get(server);
        String dimension=world.getRegistryKey().getValue().toString();
        BlockPos left=new BlockPos(16014,100,16000),right=new BlockPos(16016,100,16000);
        var leftChunk=new net.minecraft.util.math.ChunkPos(left);
        var rightChunk=new net.minecraft.util.math.ChunkPos(right);
        String protectedId="atp-partial-unload:"+UUID.randomUUID();
        Runnable releaseForced=()->{
            world.setChunkForced(leftChunk.x,leftChunk.z,false);
            world.setChunkForced(rightChunk.x,rightChunk.z,false);
        };
        Runnable cleanup=()->{
            world.getChunk(left);world.getChunk(right);
            for(BlockPos lane:List.of(left,right))for(int z=0;z<5;z++) {
                world.setBlockState(lane.add(0,0,z),Blocks.AIR.getDefaultState(),3);
                world.setBlockState(lane.add(0,-1,z),Blocks.AIR.getDefaultState(),3);
            }
            AdvancedTeleportApi.unregister(server,"road",protectedId);
            releaseForced.run();
            world.getChunkManager().removeTicket(PARTIAL_CHUNK_HOLD,leftChunk,0,leftChunk);
        };
        try {
            world.setChunkForced(leftChunk.x,leftChunk.z,true);
            world.setChunkForced(rightChunk.x,rightChunk.z,true);
            world.getChunk(left);world.getChunk(right);
            for(BlockPos lane:List.of(left,right))for(int z=0;z<5;z++)
                world.setBlockState(lane.add(0,-1,z),Blocks.REDSTONE_BLOCK.getDefaultState(),3);
            var powered=Blocks.POWERED_RAIL.getDefaultState()
                    .with(net.minecraft.block.PoweredRailBlock.SHAPE,net.minecraft.block.enums.RailShape.NORTH_SOUTH)
                    .with(net.minecraft.block.PoweredRailBlock.POWERED,true);
            for(BlockPos lane:List.of(left,right))for(int z=0;z<5;z++)world.setBlockState(lane.add(0,0,z),powered,3);
            Point near=new Point(dimension,left.getX()+.5,left.getY()+.125,left.getZ()+2.5);
            context.assertTrue(service.flushRelevantChanges(near,near,false),"Initial parallel railway detection did not complete");
            List<Road> affected=service.snapshot().roads().stream().filter(r->!r.protectedEntry()&&r.kind()==RoadKind.RAIL
                    &&r.dimension().equals(dimension)&&r.points().stream().anyMatch(p->Math.abs(p.x()-(right.getX()+.5))<1e-6
                    &&Math.abs(p.y()-near.y())<1e-6&&Math.abs(p.z()-near.z())<1e-6)).toList();
            context.assertFalse(affected.isEmpty(),"The paired right-lane segments were not detected");
            AdvancedTeleportApi.registerRoad(server,new Road(protectedId,dimension,affected.get(0).points(),RoadKind.API,false));
            // FORCED tickets also keep neighbors loaded. Replace them with a radius-zero ticket
            // so the left chunk remains FULL while the adjacent right chunk can truly unload.
            world.getChunkManager().addTicket(PARTIAL_CHUNK_HOLD,leftChunk,0,leftChunk);
            releaseForced.run();
            boolean[] broken={false};
            context.addInstantFinalTask(()->{
                context.assertTrue(world.isChunkLoaded(leftChunk.x,leftChunk.z),"The source chunk must remain loaded");
                context.assertFalse(world.isChunkLoaded(rightChunk.x,rightChunk.z),"Waiting for only the partner chunk to unload");
                if(!broken[0]) {
                    world.setBlockState(left.add(0,0,2),Blocks.AIR.getDefaultState(),3);
                    broken[0]=true;
                }
                context.assertTrue(service.flushRelevantChanges(near,near,false),"Relevant rail edit validation did not finish");
                context.assertFalse(world.isChunkLoaded(rightChunk.x,rightChunk.z),"Road validation force-loaded the unknown partner chunk");
                context.assertTrue(service.snapshot().roads().stream().noneMatch(r->affected.stream().anyMatch(old->old.id().equals(r.id()))),
                        "Witnessed left-lane break preserved stale automatic segments in the unloaded partner lane");
                context.assertTrue(service.snapshot().roads().stream().anyMatch(r->r.id().equals(protectedId)&&r.protectedEntry()),
                        "Partial-unload validation removed protected API geometry");
                cleanup.run();context.complete();
            });
        } catch(RuntimeException|Error failure) {
            cleanup.run();throw failure;
        }
    }

    static City rectangle(String id,String dimension,double minX,double minZ,double maxX,double maxZ) {
        return new City(id,dimension,List.of(new Point(dimension,minX,100,minZ),new Point(dimension,maxX,100,minZ),
                new Point(dimension,maxX,100,maxZ),new Point(dimension,minX,100,maxZ)),true);
    }

    static Protocol.Sync copyForClient(AtpServer service) {
        return Protocol.decodeSync(Protocol.encodeSync(service.worldName(),service.config(),null,service.snapshot()),null);
    }

    record Query(long id,long revision,Point source,Point target) {}

    static final class TestClient implements AutoCloseable {
        final ServerPlayerEntity player;
        final ServerPlayNetworkHandler handler;
        final EmbeddedChannel channel;
        final boolean detailed;

        TestClient(MinecraftServer server,ServerWorld world,Point position) {
            this(server,world,position,true);
        }

        TestClient(MinecraftServer server,ServerWorld world,Point position,boolean detailed) {
            this.detailed=detailed;
            GameProfile profile=new GameProfile(UUID.randomUUID(),"ATP_Wire_Test");
            player=new ServerPlayerEntity(server,world,profile,SyncedClientOptions.createDefault());
            player.refreshPositionAndAngles(position.x(),position.y(),position.z(),47,11);
            ClientConnection connection=new ClientConnection(NetworkSide.SERVERBOUND);
            channel=new EmbeddedChannel(connection);
            channel.attr(ClientConnection.SERVERBOUND_PROTOCOL_KEY).set(NetworkState.PLAY.getHandler(NetworkSide.SERVERBOUND));
            channel.attr(ClientConnection.CLIENTBOUND_PROTOCOL_KEY).set(NetworkState.PLAY.getHandler(NetworkSide.CLIENTBOUND));
            handler=new ServerPlayNetworkHandler(server,connection,player,ConnectedClientData.createDefault(profile));
            PacketByteBuf registration=PacketByteBufs.create();
            String channels=Protocol.SNAPSHOT+"\0"+Protocol.TP_QUERY+"\0"+StationProtocol.RESULT;
            if(detailed)channels+="\0advanced_teleport:station_result_v3";
            registration.writeBytes(channels.getBytes(StandardCharsets.US_ASCII));
            receive(new Identifier("minecraft","register"),registration);
            // UUID targets are resolved through the real world entity lookup, just like connected players.
            world.getChunk(player.getBlockPos());
            world.onPlayerConnected(player);
        }

        ServerCommandSource source() {
            return player.server.getCommandSource().withWorld(player.getServerWorld()).withEntity(player)
                    .withPosition(player.getPos()).withLevel(0).withEntityAnchor(EntityAnchorArgumentType.EntityAnchor.FEET);
        }

        void receive(Identifier channelId,PacketByteBuf body) {
            PacketByteBuf wire=PacketByteBufs.create();
            try {
                wire.writeIdentifier(channelId);wire.writeBytes(body);
                handler.onCustomPayload(new CustomPayloadC2SPacket(wire));
                channel.runPendingTasks();
            } finally {wire.release();body.release();}
        }

        Query takeQuery() {
            channel.runPendingTasks();
            Object packet;
            while((packet=channel.readOutbound())!=null) {
                if(!(packet instanceof CustomPayloadS2CPacket custom)||!custom.payload().id().equals(Protocol.TP_QUERY))continue;
                PacketByteBuf wire=PacketByteBufs.create();
                try {
                    custom.write(wire);
                    if(!wire.readIdentifier().equals(Protocol.TP_QUERY))throw new AssertionError("Unexpected TP channel encoding");
                    return new Query(wire.readLong(),wire.readLong(),Protocol.readPoint(wire),Protocol.readPoint(wire));
                } finally {wire.release();}
            }
            throw new AssertionError("Server did not send a TP_QUERY packet");
        }

        void answer(Query query,Protocol.Sync clientView) {
            GraphEngine clientGraph=new GraphEngine(clientView.graph(),clientView.config().graphSettings());
            Optional<Point> normal=clientGraph.resolve(query.source(),query.target(),false);
            Optional<Point> strict=clientGraph.resolve(query.source(),query.target(),true);
            PacketByteBuf response=PacketByteBufs.create();
            response.writeLong(query.id());response.writeLong(query.revision());
            response.writeBoolean(normal.isPresent());normal.ifPresent(p->Protocol.writePoint(response,p));
            response.writeBoolean(strict.isPresent());strict.ifPresent(p->Protocol.writePoint(response,p));
            receive(Protocol.TP_REPLY,response);
        }

        void sendRoad(Protocol.RoadProposal proposal) {
            PacketByteBuf body=PacketByteBufs.create();Protocol.writeRoadProposal(body,proposal);receive(Protocol.ROAD_CHANGE,body);
        }

        StationResult propose(long request,long revision,Identifier provider,Station station,Point marker) {
            PacketByteBuf body=PacketByteBufs.create();
            StationProtocol.writeRequest(body,request,revision,provider,station,marker);
            receive(StationProtocol.REQUEST,body);
            Object packet;
            while((packet=channel.readOutbound())!=null) {
                if(!(packet instanceof CustomPayloadS2CPacket custom))continue;
                String channelName=custom.payload().id().toString();
                if(!channelName.equals("advanced_teleport:station_result_v3")&&!channelName.equals(StationProtocol.RESULT.toString()))continue;
                PacketByteBuf wire=PacketByteBufs.create();
                try {
                    custom.write(wire);
                    if(!wire.readIdentifier().toString().equals(detailed?"advanced_teleport:station_result_v3":StationProtocol.RESULT.toString()))
                        throw new AssertionError("Wrong result channel");
                    return StationProtocol.readResult(wire);
                } finally {wire.release();}
            }
            throw new AssertionError("No station result received");
        }

        void sendStation(Protocol.StationProposal proposal) {
            PacketByteBuf body=PacketByteBufs.create();Protocol.writeStationProposal(body,proposal);receive(Protocol.STATION_PROPOSAL,body);
        }

        @Override public void close() {
            channel.finishAndReleaseAll();
            AtpServer service=AtpServer.get(player.server);if(service!=null)service.disconnected(player);
            player.getServerWorld().removePlayer(player,net.minecraft.entity.Entity.RemovalReason.DISCARDED);
        }
    }
}
