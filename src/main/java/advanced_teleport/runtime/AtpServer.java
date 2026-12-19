package advanced_teleport.runtime;

import advanced_teleport.api.AtpCode;
import advanced_teleport.config.AtpConfig;
import advanced_teleport.detection.*;
import advanced_teleport.graph.*;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.modid.Advanced_teleport;
import advanced_teleport.network.Protocol;
import advanced_teleport.network.SnapshotAssembly;
import advanced_teleport.network.SyncCapacity;
import advanced_teleport.storage.*;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.Blocks;
import net.minecraft.entity.Entity;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** All authoritative state and mutations live on the server thread. */
public final class AtpServer implements AutoCloseable {
    private static final Map<MinecraftServer, AtpServer> SERVERS = new IdentityHashMap<>();
    private final MinecraftServer server;
    private final String worldName;
    private final Path configFile;
    private final Path databasePath;
    private final AsyncGraphStore store;
    private final GraphEditor editor;
    private final SyncCapacity capacity=new SyncCapacity();
    private final PortalTracker portals;
    private AtpConfig config;
    private GraphEngine engine;
    private long engineRevision = -1, configEpoch, clock, nextRequest, nextTransfer, acceptedRoadProposals;
    private final Map<Change,DirtyChange> changes = new LinkedHashMap<>();
    private final Map<String, ChunkJob> chunkJobs = new LinkedHashMap<>();
    private final Set<String> priorityChunks = new LinkedHashSet<>();
    private final Map<String,net.minecraft.world.chunk.WorldChunk> loadedChunks=new HashMap<>();
    private final Map<String,Long> completenessAudits=new HashMap<>();
    private final Map<UUID, Pending> pending = new HashMap<>();
    private final Map<UUID, Transfer> outgoing = new HashMap<>();
    private final Map<UUID, Delivered> delivered = new HashMap<>();
    private final Map<UUID, PendingEncoding> encoding=new HashMap<>();
    private final Map<UUID, Stamp> failedSync=new HashMap<>();
    private final Map<UUID, long[]> proposalBudgets = new HashMap<>();
    private final Map<UUID, Long> lastRequest = new HashMap<>();
    final JourneyPlanner journeys = new JourneyPlanner(this);
    private final long[] tickNanos = new long[100];
    private long rebuildCount, lastBuildNanos;
    private final ExecutorService syncWorker=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"ATP sync encoder");t.setDaemon(true);return t;});
    private final Map<EncodingKey,CompletableFuture<byte[]>> encoded=new LinkedHashMap<>();
    private record Change(String dimension, BlockPos pos) {}
    private static final class DirtyChange {
        final long queuedAt;
        final Map<String,Road> proposals=new LinkedHashMap<>();
        boolean hasProposal, authoritativeEdit;
        DirtyChange(long tick){queuedAt=tick;}
    }
    private record Pending(long id,long revision,long configEpoch,long deadline,Point target,Point expected,Point previewLanding,
                           float yaw,float pitch,Consumer<ServerPlayerEntity> afterTeleport) {}
    private record Stamp(long revision, long configEpoch) {}
    private record Delivered(Snapshot graph, long epoch, long transfer, boolean acknowledged) {}
    private record EncodingKey(long baseRevision,long targetRevision,long epoch) {}
    private record PendingEncoding(Stamp stamp,Snapshot graph,CompletableFuture<byte[]> bytes) {}
    private static final class ChunkJob {
        final ServerWorld world; final net.minecraft.world.chunk.WorldChunk chunk;
        final Set<BlockPos> seeds = new LinkedHashSet<>();
        int section;
        ChunkJob(ServerWorld world,net.minecraft.world.chunk.WorldChunk chunk){this.world=world;this.chunk=chunk;}
    }
    private static final class Transfer {
        final long id; final byte[] data; final Stamp stamp; final Snapshot graph; int offset;
        Transfer(long id,byte[] data,Stamp stamp,Snapshot graph){this.id=id;this.data=data;this.stamp=stamp;this.graph=graph;}
    }

    public AtpServer(MinecraftServer server, Path root) throws Exception {
        this.server = server;
        Path savesDirectory=server.getRunDirectory().toPath();
        if(!server.isDedicated())savesDirectory=savesDirectory.resolve("saves");
        configFile = root.resolve("config.json");
        config = AtpConfig.load(configFile);
        var location = WorldStorage.open(root, savesDirectory, server.getSavePath(net.minecraft.util.WorldSavePath.ROOT), endpoint(server));
        worldName = location.id();
        databasePath = location.database();
        store = new AsyncGraphStore(databasePath, detectorSettings(config));
        try {
            Snapshot loaded = store.initial();
            editor = new GraphEditor(loaded, config.graphSettings(), this::checkCapacity,
                    (before,after)->advanced_teleport.api.AdvancedTeleportApi.notifyGraphChanged(server,before,after));
            checkCapacity(snapshot());
            portals=new PortalTracker(server,editor,()->config);
        } catch (RuntimeException | Error failure) {
            try { store.close(); } catch (Exception close) { failure.addSuppressed(close); }
            throw failure;
        }
        SERVERS.put(server, this);
        Advanced_teleport.LOGGER.info("ATP world data: {} (revision {})", databasePath, snapshot().revision());
    }

    private static String endpoint(MinecraftServer server) {
        if (!server.isDedicated()) return "singleplayer";
        // SERVER_STARTING precedes setupServer. At this point only --port is applied.
        if (server instanceof net.minecraft.server.dedicated.MinecraftDedicatedServer dedicated) {
            var properties = dedicated.getProperties();
            return WorldStorage.endpoint(properties.serverIp, server.getServerPort(), properties.serverPort);
        }
        return WorldStorage.endpoint(server.getServerIp(), server.getServerPort(), 0);
    }

    public static AtpServer get(MinecraftServer server) { return SERVERS.get(server); }
    public String worldName(){return worldName;}
    public Path databasePath(){return databasePath;}
    public Snapshot snapshot() { return editor.snapshot(); }
    public AtpConfig config() { return Protocol.JSON.fromJson(Protocol.JSON.toJson(config), AtpConfig.class); }
    public boolean enabled() { return !config.mode.equals("off"); }
    public boolean restricts(ServerCommandSource source) { return enabled() && source.isExecutedByPlayer() && !source.hasPermissionLevel(2); }
    public GraphEngine engine() {
        if (engine == null || engineRevision != snapshot().revision()) {
            long start = System.nanoTime();
            engine = engine == null ? new GraphEngine(snapshot(), config.graphSettings())
                    : engine.updated(snapshot(), config.graphSettings());
            engineRevision = snapshot().revision();
            lastBuildNanos = System.nanoTime() - start;
            rebuildCount++;
        }
        return engine;
    }
    public void requireThread() {
        if (!server.isOnThread()) throw AtpCode.WRONG_THREAD.state("ATP API must be called on the Minecraft server thread");
    }
    public GraphEditor editor() { requireThread(); return editor; }
    private void checkCapacity(Snapshot graph) {capacity.check(worldName,config,graph);}
    public void checkRegistration(String type,String id) {
        requireThread();Snapshot s=snapshot();
        boolean exists=switch(type){
            case "city"->s.cities().stream().anyMatch(e->e.id().equals(id));
            case "road" -> RoadSpatialIndex.of(s).byId(id) != null;
            case "station"->s.stations().stream().anyMatch(e->e.id().equals(id));
            case "portal"->s.portals().stream().anyMatch(e->e.id().equals(id));
            default->false;
        };
        if(!exists && entryCount(s)>=config.maxGraphEntries)throw AtpCode.LIMIT_REACHED.state("ATP graph has reached maxGraphEntries");
    }
    private static long entryCount(Snapshot s){return (long)s.cities().size()+s.roads().size()+s.stations().size()+s.portals().size();}
    public void reload() throws Exception {
        requireThread();var replacement=AtpConfig.load(configFile);
        if(entryCount(snapshot())>replacement.maxGraphEntries)throw AtpCode.LIMIT_REACHED.invalid("maxGraphEntries is smaller than the current graph");
        boolean detectionChanged=!detectorSettings(config).equals(detectorSettings(replacement));
        capacity.check(worldName,replacement,snapshot());
        config = replacement; engine = null;
        for (UUID id : pending.keySet()) {
            var player = server.getPlayerManager().getPlayer(id);
            if (player != null) failure(player, AtpCode.STALE_GRAPH, "传送配置已更新，本次请求已取消。请等待同步后重试。");
        }
        pending.clear(); configEpoch++;
        journeys.clear();
        if(detectionChanged){
            Set<String> automatic=new HashSet<>();
            for(Road road:snapshot().roads())if(!road.protectedEntry())automatic.add(road.id());
            editor.applyAutomatic(List.of(),automatic);
            store.submit(snapshot(), detectorSettings(config));
            changes.clear();chunkJobs.clear();priorityChunks.clear();
            for(var chunk:List.copyOf(loadedChunks.values()))
                if(chunk.getWorld() instanceof ServerWorld world)chunkLoaded(world,chunk);
        }
        for (var player : server.getPlayerManager().getPlayerList()) server.getCommandManager().sendCommandTree(player);
    }
    public void setMode(String mode) throws Exception {
        AtpConfig replacement = config(); replacement.mode = mode; replacement.save(configFile); reload();
    }
    public static Point point(Entity entity) {
        return new Point(entity.getWorld().getRegistryKey().getValue().toString(), entity.getX(), entity.getY(), entity.getZ());
    }
    ServerWorld world(String dimension) {
        return server.getWorld(RegistryKey.of(RegistryKeys.WORLD, new Identifier(dimension)));
    }
    public void enqueue(String dimension, BlockPos pos) {
        if(changes.size()<8192)changes.computeIfAbsent(new Change(dimension,pos.toImmutable()),k->new DirtyChange(clock));
        else {
            ServerWorld world=world(dimension);
            if(world!=null&&world.isChunkLoaded(pos))chunkLoaded(world,world.getChunk(pos.getX()>>4,pos.getZ()>>4));
        }
    }
    public void blockChanged(String dimension,BlockPos pos){
        enqueue(dimension,pos);
        var change=new Change(dimension,pos.toImmutable());var dirty=changes.get(change);
        if(dirty!=null)dirty.authoritativeEdit=true;
        else {
            invalidateUnverifiedRoads(change);
            ServerWorld world=world(dimension);if(world!=null)portals.changed(world,pos);
        }
    }
    private void invalidateUnverifiedRoads(Change change){
        Set<String> ids=affectedAutomaticIds(change,detectorSettings(config));
        if(!ids.isEmpty())editor.applyAutomatic(List.of(),ids);
    }
    private Set<String> affectedAutomaticIds(Change change,DetectorSettings settings){
        Set<String> ids=new HashSet<>();
        for (Road road : automaticInScan(change, settings)) ids.add(road.id());
        return ids;
    }
    private List<Road> automaticInScan(Change change, DetectorSettings settings) {
        BlockPos p = change.pos();
        // An ice junction's anchor is a corner of the square, not its centerline. Include
        // a full lane width here before applying the original exact anchor test.
        int radius = settings.scanRadius() + settings.iceMaxWidth() + 1;
        return RoadSpatialIndex.of(snapshot()).inBox(change.dimension(), p.getX() - radius, p.getZ() - radius,
                        p.getX() + radius, p.getZ() + radius).stream()
                .filter(road -> !road.protectedEntry() && RoadDetector.candidateAnchor(change.dimension(), road.id())
                        .map(cell -> withinScan(cell, p, settings)).orElse(false)).toList();
    }
    public void chunkLoaded(ServerWorld world,net.minecraft.world.chunk.WorldChunk chunk) {
        String dimension=world.getRegistryKey().getValue().toString();
        String key=dimension+":"+chunk.getPos().toLong();
        loadedChunks.put(key,chunk);
        if(chunkJobs.containsKey(key))return;
        ChunkJob job=new ChunkJob(world,chunk);
        // Old segments also seed a scan: a road removed while this chunk was unloaded must disappear.
        int margin = detectorSettings(config).scanRadius();
        var area = chunk.getPos();
        for (Road road : RoadSpatialIndex.of(snapshot()).inBox(dimension, area.getStartX() - margin,
                area.getStartZ() - margin, area.getEndX() + margin + 1, area.getEndZ() + margin + 1)) {
            if (road.protectedEntry()) continue;
            for(Point p:road.points()) {
                BlockPos pos=BlockPos.ofFloored(p.x(),p.y()-1,p.z());
                if(pos.getX()>=chunk.getPos().getStartX()-margin&&pos.getX()<=chunk.getPos().getEndX()+margin
                        &&pos.getZ()>=chunk.getPos().getStartZ()-margin&&pos.getZ()<=chunk.getPos().getEndZ()+margin)job.seeds.add(seed(pos));
            }
        }
        chunkJobs.put(key,job);
    }
    public void chunkUnloaded(ServerWorld world,net.minecraft.world.chunk.WorldChunk chunk){
        String key=world.getRegistryKey().getValue()+":"+chunk.getPos().toLong();
        loadedChunks.remove(key);chunkJobs.remove(key);priorityChunks.remove(key);completenessAudits.remove(key);
    }
    private static DetectorSettings detectorSettings(AtpConfig config){
        return new DetectorSettings(config.railStraightGap,config.railCornerMinGap,config.railCornerMaxGap,config.iceMinWidth,config.iceMaxWidth);
    }
    private static BlockPos seed(BlockPos p){return new BlockPos(Math.floorDiv(p.getX(),8)*8+4,Math.floorDiv(p.getY(),4)*4+2,Math.floorDiv(p.getZ(),8)*8+4);}
    /** Inspect at most one occupied infrastructure section or eight empty chunks per tick. */
    private void discoverLoadedRoads() {
        for (int remaining = 8; remaining > 0 && !chunkJobs.isEmpty() && changes.size() <= 4096; remaining--) {
            String key = (priorityChunks.isEmpty() ? chunkJobs.keySet() : priorityChunks).iterator().next();
            var job = chunkJobs.get(key);
            var area = job.chunk.getPos();
            boolean loaded = job.world.isChunkLoaded(area.x, area.z);
            boolean scanned = false;
            var sections = job.chunk.getSectionArray();
            while (loaded && job.section < sections.length) {
                int sectionIndex = job.section++;
                var section = sections[sectionIndex];
                if (section.isEmpty() || !section.hasAny(BlockUpdates::infrastructure)) continue;
                for (int i = 0; i < 4096; i++) {
                    int x = i & 15, z = (i >> 4) & 15, y = i >> 8;
                    var state = section.getBlockState(x, y, z);
                    if (!BlockUpdates.infrastructure(state)) continue;
                    BlockPos pos = new BlockPos(area.getStartX() + x,
                            job.world.getBottomY() + sectionIndex * 16 + y, area.getStartZ() + z);
                    if (state.isOf(Blocks.NETHER_PORTAL) || state.isOf(Blocks.END_PORTAL))
                        portals.loadedPortal(job.world, pos);
                    if (!state.isOf(Blocks.END_PORTAL)) job.seeds.add(seed(pos));
                }
                scanned = true;
                break;
            }
            if (!loaded || job.section == sections.length) {
                chunkJobs.remove(key);
                priorityChunks.remove(key);
                String dimension = job.world.getRegistryKey().getValue().toString();
                if (loaded) for (BlockPos pos : job.seeds) enqueue(dimension, pos);
            }
            if (scanned) break;
        }
    }

    public void clientProposal(ServerPlayerEntity player,Protocol.RoadProposal proposal) {
        requireThread();
        BlockPos pos=proposal.anchor();
        if(!point(player).dimension().equals(proposal.dimension())||player.squaredDistanceTo(pos.getX(),pos.getY(),pos.getZ())>128*128
                ||!player.getServerWorld().isChunkLoaded(pos)||proposal.revision()>snapshot().revision())return;
        long[] rate=proposalBudgets.computeIfAbsent(player.getUuid(),k->new long[]{clock,0});
        if(rate[0]!=clock){rate[0]=clock;rate[1]=0;}
        if(++rate[1]>4)return;
        var settings=detectorSettings(config);
        for(Road road:proposal.roads()){
            var anchor=RoadDetector.candidateAnchor(proposal.dimension(),road.id());
            if(anchor.isEmpty()||!withinScan(anchor.get(),pos,settings))return;
        }
        enqueue(proposal.dimension(),pos);
        var dirty=changes.get(new Change(proposal.dimension(),pos));
        if(dirty==null)return;
        dirty.hasProposal=true;
        for(Road road:proposal.roads())if(dirty.proposals.size()<4096)dirty.proposals.put(road.id(),road);
    }

    private static boolean withinScan(RoadDetector.Cell cell,BlockPos pos,DetectorSettings settings){
        return Math.abs((long)cell.x()-pos.getX())<=settings.scanRadius()
                &&Math.abs((long)cell.z()-pos.getZ())<=settings.scanRadius()
                &&Math.abs((long)cell.y()-pos.getY())<=settings.verticalScanRadius();
    }
    /** Publish one road snapshot for a tick's budget, including priority work triggered by TP. */
    private void processChanges(List<Map.Entry<Change, DirtyChange>> batch) {
        if (batch.isEmpty()) return;
        var accepted = new LinkedHashMap<String, Road>();
        var examined = new HashSet<String>();
        for (var entry : batch) {
            changes.remove(entry.getKey());
            processChange(entry.getKey(), entry.getValue(), accepted, examined);
        }
        if (!examined.isEmpty()) applyObservations(List.copyOf(accepted.values()), examined);
    }

    private void processChange(Change change, DirtyChange dirty, Map<String, Road> accepted, Set<String> examined) {
        ServerWorld world=world(change.dimension());
        if(world==null)return;
        if(!world.isChunkLoaded(change.pos())){
            // A witnessed server edit cannot leave old, unverified connections usable after unload.
            // Mere client observations/chunk-load hints never authorize this invalidation.
            if (dirty.authoritativeEdit) {
                var ids = affectedAutomaticIds(change, detectorSettings(config));
                examined.addAll(ids);
                ids.forEach(accepted::remove);
            }
            portals.changed(world,change.pos());return;
        }
        var settings=detectorSettings(config);var source=new MinecraftBlockSource(world);
        // Recheck just the known IDs for deletions. Discovery can then skip empty blocks
        // instead of generating thousands of nonexistent road IDs on every change.
        List<Road> existing = automaticInScan(change, settings);
        var checked=RoadDetector.validateExistingCandidates(source,change.dimension(),existing,settings);
        examined.addAll(checked.rejectedIds());
        checked.rejectedIds().forEach(accepted::remove);
        if (dirty.authoritativeEdit) {
            examined.addAll(checked.unknownIds());
            checked.unknownIds().forEach(accepted::remove);
        }
        List<Road> observations;
        if(dirty.hasProposal){
            observations = RoadDetector.validateCandidates(source, change.dimension(), List.copyOf(dirty.proposals.values()), settings);
            acceptedRoadProposals += observations.size();
            scheduleCompletenessScan(world,change.pos());
        }else{
            var p=change.pos();
            var center=new RoadDetector.Cell(p.getX(),p.getY(),p.getZ());
            observations = RoadDetector.discover(source,change.dimension(),center,settings);
        }
        for (List<Road> results : List.of(checked.accepted(), observations)) for (Road road : results) {
            accepted.put(road.id(), road);
            examined.add(road.id());
        }
        portals.changed(world,change.pos());
    }
    private void scheduleCompletenessScan(ServerWorld world,BlockPos changed){
        // Uploaded lists are candidates, not proof that no other road exists. Coalesce background
        // discovery by loaded chunk so omitted/partial batches cannot permanently hide new roads.
        String dimension=world.getRegistryKey().getValue().toString();
        for(int x=(changed.getX()>>4)-1;x<=(changed.getX()>>4)+1;x++)for(int z=(changed.getZ()>>4)-1;z<=(changed.getZ()>>4)+1;z++){
            if(!world.isChunkLoaded(x,z))continue;
            var chunk=world.getChunk(x,z);String key=dimension+":"+chunk.getPos().toLong();
            if(clock-completenessAudits.getOrDefault(key,-200L)<200)continue;
            completenessAudits.put(key,clock);chunkLoaded(world,chunk);
            if (chunkJobs.containsKey(key)) priorityChunks.add(key);
        }
    }
    private void applyObservations(List<Road> observed,Set<String> examined){
        Snapshot current=snapshot();
        RoadSpatialIndex known = RoadSpatialIndex.of(current);
        long retained = known.size() - examined.stream().map(known::byId)
                .filter(road -> road != null && !road.protectedEntry()).count();
        int room=(int)Math.max(0,config.maxGraphEntries-retained-current.cities().size()-current.stations().size()-current.portals().size());
        List<Road> accepted=new ArrayList<>();
        for(Road road:observed)if(known.byId(road.id()) != null && accepted.size()<room)accepted.add(road);
        for(Road road:observed)if(known.byId(road.id()) == null && accepted.size()<room)accepted.add(road);
        try {
            editor.applyAutomatic(accepted,examined);
        } catch (SyncCapacity.Exceeded limit) {
            // Do not retain broken roads just because their replacements cannot fit.
            Map<String,Road> verified=new HashMap<>();
            accepted.forEach(road->verified.put(road.id(),road));
            Set<String> stale=new HashSet<>();
            for(Road road:current.roads())
                if(!road.protectedEntry() && examined.contains(road.id()) && !road.equals(verified.get(road.id()))) stale.add(road.id());
            if(!stale.isEmpty())editor.applyAutomatic(List.of(),stale);
            Advanced_teleport.LOGGER.warn("Cannot add detected roads: {}",limit.getMessage());
        }
    }

    public void tick() {
        long started = System.nanoTime();
        clock++;
        discoverLoadedRoads();
        if (!changes.isEmpty()) processChanges(changes.entrySet().stream()
                .filter(e -> e.getValue().hasProposal || clock - e.getValue().queuedAt >= 3)
                .limit(config.maxPendingChangesPerTick).map(Map.Entry::copyOf).toList());
        portals.tick();
        pending.entrySet().removeIf(entry -> {
            if (entry.getValue().deadline() >= clock) return false;
            var player = server.getPlayerManager().getPlayer(entry.getKey());
            if (player != null) failure(player, AtpCode.TIMEOUT, "传送计算已超时，请等待数据同步后重试。");
            return true;
        });
        if(clock%20==0&&(!store.healthy()||store.persistedRevision()!=snapshot().revision()))store.submit(snapshot(), detectorSettings(config));
        if (clock % 10 == 0) {
            Stamp current=new Stamp(snapshot().revision(),configEpoch);
            for (var player : server.getPlayerManager().getPlayerList()) {
                Delivered previous=delivered.get(player.getUuid());
                boolean currentAtClient=previous!=null&&previous.graph().revision()==current.revision()&&previous.epoch()==current.configEpoch();
                if (!outgoing.containsKey(player.getUuid())&&!encoding.containsKey(player.getUuid())&&!currentAtClient
                        &&!current.equals(failedSync.get(player.getUuid()))
                        && ServerPlayNetworking.canSend(player,Protocol.SNAPSHOT)) {
                    queueSync(player,previous==null?null:previous.graph());
                }
            }
        }
        finishEncodings();
        pumpTransfers();
        tickNanos[(int) (clock % tickNanos.length)] = System.nanoTime() - started;
    }
    public void sync(ServerPlayerEntity player) {
        delivered.remove(player.getUuid());outgoing.remove(player.getUuid());encoding.remove(player.getUuid());failedSync.remove(player.getUuid());
        queueSync(player,null);
    }
    static boolean supportsSync(ServerPlayerEntity player) {
        return player.networkHandler != null && ServerPlayNetworking.canSend(player, Protocol.SNAPSHOT);
    }
    private void queueSync(ServerPlayerEntity player,Snapshot base) {
        if(!supportsSync(player))return;
        Snapshot target=snapshot();AtpConfig settings=config();
        var key=new EncodingKey(base==null?-1:base.revision(),target.revision(),configEpoch);
        var bytes=encoded.computeIfAbsent(key,k->CompletableFuture.supplyAsync(()->Protocol.encodeSync(worldName,settings,base,target),syncWorker));
        while(encoded.size()>8)encoded.remove(encoded.keySet().iterator().next());
        encoding.put(player.getUuid(),new PendingEncoding(new Stamp(target.revision(),configEpoch),target,bytes));
    }
    private void finishEncodings(){
        var iterator=encoding.entrySet().iterator();
        while(iterator.hasNext()){
            var entry=iterator.next();var result=entry.getValue();
            if(!result.bytes().isDone())continue;
            iterator.remove();
            var player=server.getPlayerManager().getPlayer(entry.getKey());if(player==null)continue;
            try{
                byte[] bytes=result.bytes().join();
                failedSync.remove(entry.getKey());
                outgoing.put(entry.getKey(),new Transfer(++nextTransfer,bytes,result.stamp(),result.graph()));
            }catch(CompletionException failure){
                failedSync.put(entry.getKey(),result.stamp());
                Advanced_teleport.LOGGER.error("Cannot encode ATP graph update",failure.getCause());
                failure(player, AtpCode.SYNC_ERROR, "路网同步失败，请联系管理员检查日志。");
            }
        }
    }
    private void pumpTransfers() {
        var iterator = outgoing.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next(); var player = server.getPlayerManager().getPlayer(entry.getKey());
            if (player == null) { iterator.remove(); continue; }
            Transfer transfer = entry.getValue();
            int count = (transfer.data.length + SnapshotAssembly.CHUNK_BYTES-1)/SnapshotAssembly.CHUNK_BYTES;
            for (int i=0;i<4 && transfer.offset<transfer.data.length;i++) {
                int end = Math.min(transfer.offset+SnapshotAssembly.CHUNK_BYTES,transfer.data.length);
                var buf = PacketByteBufs.create();
                buf.writeLong(transfer.id); buf.writeVarInt(transfer.offset/SnapshotAssembly.CHUNK_BYTES); buf.writeVarInt(count);
                buf.writeByteArray(Arrays.copyOfRange(transfer.data,transfer.offset,end));
                ServerPlayNetworking.send(player,Protocol.SNAPSHOT,buf); transfer.offset=end;
            }
            if (transfer.offset == transfer.data.length) {
                iterator.remove();
                delivered.put(player.getUuid(), new Delivered(transfer.graph, transfer.stamp.configEpoch(), transfer.id, false));
            }
        }
    }

    /** For operator diagnostics only. Client acknowledgements never authorize a teleport or graph update. */
    public void acknowledge(ServerPlayerEntity player, long transfer, long revision) {
        requireThread();
        Delivered sent = delivered.get(player.getUuid());
        if (sent == null || sent.acknowledged() || sent.transfer() != transfer || sent.graph().revision() != revision) return;
        delivered.put(player.getUuid(), new Delivered(sent.graph(), sent.epoch(), transfer, true));
    }

    /** Refresh only geometry relevant to this request; unrelated work keeps its normal tick budget. */
    public boolean flushRelevantChanges(Point source,Point target,boolean strict){
        requireThread();
        int remaining=config.maxTeleportUpdates;
        while(true){
            var pendingEntrances = portals.pendingEntrances();
            var pendingLinks = portals.pendingLinkIds();
            if (changes.isEmpty() && pendingEntrances.isEmpty() && pendingLinks.isEmpty()) return true;
            double radius=Math.max(detectorSettings(config).scanRadius()+config.roadConnectionDistance,
                    Math.max(config.portalConnectionDistance,config.roadAccessDistance))+2;
            var influence=new GraphInfluence(engine(),source,target,strict,radius);
            var relevant = changes.entrySet().stream().filter(e -> influence.contains(blockPoint(e.getKey())))
                    .limit(remaining + 1L).map(Map.Entry::copyOf).toList();
            var entrances=pendingEntrances.stream().filter(influence::contains).toList();
            var links=pendingLinks.stream().filter(influence::containsPortal).toList();
            if(relevant.isEmpty()&&entrances.isEmpty()&&links.isEmpty())return true;
            if(remaining<=0)return false;
            processChanges(relevant.subList(0, Math.min(remaining, relevant.size())));
            remaining -= relevant.size();
            if (remaining < 0) return false;
            for(Point entrance:entrances){if(remaining--<=0)return false;if(!portals.checkEntrance(entrance))return false;}
            for(String link:links){if(remaining--<=0)return false;portals.checkLink(link);}
        }
    }
    private static Point blockPoint(Change change){return new Point(change.dimension(),change.pos().getX()+.5,change.pos().getY(),change.pos().getZ()+.5);}

    public void request(ServerCommandSource source, Collection<? extends Entity> targets, Point target) throws CommandSyntaxException {
        ServerPlayerEntity player=source.getPlayerOrThrow();
        request(source,targets,target,player.getYaw(),player.getPitch(),null);
    }
    public void request(ServerCommandSource source,Collection<? extends Entity> targets,Point target,float yaw,float pitch,
                        Consumer<ServerPlayerEntity> afterTeleport)throws CommandSyntaxException {
        request(source, targets, target, yaw, pitch, afterTeleport, null);
    }
    void request(ServerCommandSource source, Collection<? extends Entity> targets, Point target, float yaw, float pitch,
                 Consumer<ServerPlayerEntity> afterTeleport, JourneyPlanner.Preview preview) throws CommandSyntaxException {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        if (targets.size()!=1 || targets.iterator().next()!=player) throw error(AtpCode.DENIED, "普通玩家只能传送自己。");
        if (!store.healthy()) throw error(AtpCode.STORAGE_ERROR, "ATP 数据保存失败，暂时无法传送，请联系管理员。");
        if (!supportsSync(player)||!ServerPlayNetworking.canSend(player,Protocol.TP_QUERY))
            throw error(AtpCode.UNSUPPORTED, "需要安装相同版本的客户端 Advanced Teleport 才能使用受限传送。");
        if (world(target.dimension()) == null) throw error(AtpCode.INVALID_DIMENSION, "目标维度不可用。");
        if (Math.abs(target.x())>29_999_984 || Math.abs(target.z())>29_999_984) throw error(AtpCode.INVALID_POINT, "目标坐标无效。");
        if (clock-lastRequest.getOrDefault(player.getUuid(),-100L)<10) throw error(AtpCode.RATE_LIMITED, "请稍候再发送传送请求。");
        lastRequest.put(player.getUuid(),clock);
        Point start = point(player);
        boolean strict=config.mode.equals("strict");
        if(!flushRelevantChanges(start,target,strict))throw error(AtpCode.ROUTE_BUSY, "当前路线的修改正在处理，请稍后重试。");
        Point expected = engine().resolve(start,target,strict).orElseThrow(() -> error(routeFailure(start,target,strict)));
        if (preview != null && distanceSquared(expected, preview.resolved()) > 1e-6)
            throw error(AtpCode.STALE_GRAPH, "预计落点已变化，请重新预览。");
        Pending request = new Pending(++nextRequest,snapshot().revision(),configEpoch,clock+config.clientResponseTimeoutTicks,target,expected,
                preview == null ? null : preview.landing(),
                net.minecraft.util.math.MathHelper.wrapDegrees(yaw),net.minecraft.util.math.MathHelper.wrapDegrees(pitch),afterTeleport);
        pending.put(player.getUuid(),request);
        var buf = PacketByteBufs.create(); buf.writeLong(request.id());buf.writeLong(request.revision());
        Protocol.writePoint(buf,start); Protocol.writePoint(buf,target);
        ServerPlayNetworking.send(player,Protocol.TP_QUERY,buf);
        message(player,"正在核对路网并计算传送位置……");
    }

    AtpCode routeFailure(Point source, Point target, boolean strict) {
        if (!engine().hasAccess(source, strict))
            return strict ? AtpCode.STATION_REQUIRED : AtpCode.OUTSIDE_NETWORK;
        if (strict && !engine().hasAccess(target, false)) return AtpCode.TARGET_OUTSIDE_NETWORK;
        return AtpCode.UNREACHABLE;
    }

    public void reply(ServerPlayerEntity player,long id,long revision,Point normal,Point strict) {
        Pending request = pending.get(player.getUuid());
        if (request==null || request.id()!=id) return;
        pending.remove(player.getUuid());
        if (!store.healthy()) {
            failure(player, AtpCode.STORAGE_ERROR, "ATP 数据保存失败，暂时无法传送，请联系管理员。");return;
        }
        if (request.deadline()<clock) {
            failure(player, AtpCode.TIMEOUT, "传送计算已超时，请等待数据同步后重试。");return;
        }
        if (!enabled() || request.configEpoch()!=configEpoch || revision!=request.revision()) {
            sync(player);failure(player, AtpCode.STALE_GRAPH, "路网数据已更新，请同步完成后重试。");return;
        }
        Point source=point(player);
        if(!flushRelevantChanges(source,request.target(),config.mode.equals("strict"))){failure(player, AtpCode.ROUTE_BUSY, "当前路线的修改尚未处理完成，请重试。");return;}
        Point proposal = config.mode.equals("strict") ? strict : normal;
        Point verified = engine().resolve(source,request.target(),config.mode.equals("strict")).orElse(null);
        if (verified==null) {
            failure(player, routeFailure(source, request.target(), config.mode.equals("strict")), null);
            sync(player);return;
        }
        if (proposal==null || distanceSquared(proposal,verified)>1e-6
                || distanceSquared(request.expected(),verified)>1e-6) {
            failure(player, proposal==null ? AtpCode.NOT_SYNCED : AtpCode.STALE_GRAPH,
                    "客户端计算与服务端不一致，已请求重新同步，请稍后重试。");sync(player);return;
        }
        ServerWorld destination=world(verified.dimension());
        if(destination==null){failure(player, AtpCode.INVALID_DIMENSION, "目标维度不可用，传送取消。");return;}
        Point landing = landing(player, destination, verified, source);
        if (landing==null) {failure(player, AtpCode.NO_SAFE_LANDING, "最近的可达位置没有安全落脚点，传送取消。");return;}
        if (request.previewLanding() != null && distanceSquared(landing, request.previewLanding()) > 1e-6) {
            failure(player, AtpCode.STALE_GRAPH, "安全落点已变化，请重新预览。");return;
        }
        if(!net.minecraft.world.World.isValid(BlockPos.ofFloored(landing.x(),landing.y(),landing.z()))){failure(player, AtpCode.INVALID_POINT, "图中的目标坐标超出世界允许范围。");return;}
        // Use vanilla command teleport preparation (wake up, chunk ticket and head rotation).
        // Graph-selected coordinates are absolute, even when the original command was relative.
        if(!player.teleport(destination,landing.x(),landing.y(),landing.z(),Set.of(),request.yaw(),request.pitch())){
            failure(player, AtpCode.TELEPORT_FAILED, "未能完成传送，请稍后重试。");return;
        }
        if(request.afterTeleport()!=null)request.afterTeleport().accept(player);
        if(!player.isFallFlying()) {
            player.setVelocity(player.getVelocity().multiply(1,0,1));
            player.setOnGround(true);
        }
        player.fallDistance=0;
        message(player,String.format(Locale.ROOT,"已传送至可达位置 %.2f %.2f %.2f",landing.x(),landing.y(),landing.z()));
    }
    Point landing(ServerPlayerEntity player, ServerWorld destination, Point verified, Point source) {
        return config.safeLanding ? LandingSearch.find(player, destination, verified, source,
                config.mode.equals("strict"), config.safeLandingVerticalRange, engine()) : verified;
    }
    public static double distanceSquared(Point a,Point b) {
        if(a==null||b==null||!a.dimension().equals(b.dimension()))return Double.POSITIVE_INFINITY;
        return (a.x()-b.x())*(a.x()-b.x())+(a.y()-b.y())*(a.y()-b.y())+(a.z()-b.z())*(a.z()-b.z());
    }
    public static Point findPortal(ServerWorld world,BlockPos center){return PortalTracker.findPortal(world,center);}
    public void recordPortalTravel(Point entrance,Point landing,Point exit){portals.recordTravel(entrance,landing,exit);}
    public long persistedRevision(){return store.persistedRevision();}
    long clock() { return clock; }
    DetectorSettings detection() { return detectorSettings(config); }

    CompletableFuture<AsyncGraphStore.Maintenance> maintainDatabase(boolean backup) {
        requireThread();
        return store.maintain(snapshot(), detection(), backup);
    }

    /** Revalidate loaded blocks without dropping remote roads, pending edits, or protected entries. */
    int rebuild() {
        requireThread();
        engine = null;
        chunkJobs.clear();
        priorityChunks.clear();
        completenessAudits.clear();
        for (var chunk : List.copyOf(loadedChunks.values()))
            if (chunk.getWorld() instanceof ServerWorld world) chunkLoaded(world, chunk);
        portals.scheduleLinkChecks();
        engine();
        return chunkJobs.size();
    }

    String performance() {
        var samples = Arrays.stream(tickNanos).filter(n -> n > 0).summaryStatistics();
        return String.format(Locale.ROOT, "ATP 后台任务 · 最近 %d tick 平均 %.2f ms，峰值 %.2f ms\n"
                        + "图索引更新 %d 次，最近 %.2f ms，处理 %d 段\n"
                        + "待检测 %d 处，区块 %d/%d，待复核门 %d，传送中 %d 人\n"
                        + "路网容量 %d/%d，内存 v%d，数据库 v%d（%s）",
                samples.getCount(), samples.getAverage() / 1e6, Math.max(0, samples.getMax()) / 1e6,
                rebuildCount, lastBuildNanos / 1e6, engine == null ? 0 : engine.initializedRoadCount(),
                changes.size(), chunkJobs.size(), loadedChunks.size(),
                portals.pendingEntrances().size() + portals.pendingLinkIds().size(), pending.size(),
                entryCount(snapshot()), config.maxGraphEntries, snapshot().revision(), persistedRevision(),
                store.healthy() ? "正常" : "写入异常");
    }

    String syncStatus(ServerPlayerEntity player) {
        if (player == null) {
            return "路网 v" + snapshot().revision() + "，编码中 " + encoding.size() + "，传输中 " + outgoing.size()
                    + "，已发送 " + delivered.size() + "，收到回执 " + delivered.values().stream().filter(Delivered::acknowledged).count()
                    + "，失败 " + failedSync.size()
                    + "，已核准道路提案 " + acceptedRoadProposals;
        }
        UUID id = player.getUuid();
        Transfer transfer = outgoing.get(id);
        Delivered previous = delivered.get(id);
        String state = !supportsSync(player) ? "未安装兼容客户端" :
                encoding.containsKey(id) ? "编码中" :
                transfer != null ? "传输中 " + transfer.offset + "/" + transfer.data.length + " 字节" :
                failedSync.containsKey(id) ? "编码失败" :
                previous != null && previous.graph().revision() == snapshot().revision()
                        && previous.epoch() == configEpoch ? "已发送最新数据" : "等待下发";
        return player.getName().getString() + " · " + state + "，服务端 v" + snapshot().revision()
                + "，上次发完 " + (previous == null ? "无" : "v" + previous.graph().revision()
                + (previous.acknowledged() ? "（客户端已确认应用）" : "（尚无应用回执）"));
    }
    public long acceptedRoadProposals(){return acceptedRoadProposals;}
    public void disconnected(ServerPlayerEntity player){
        UUID id=player.getUuid();pending.remove(id);outgoing.remove(id);delivered.remove(id);encoding.remove(id);failedSync.remove(id);
        proposalBudgets.remove(id);lastRequest.remove(id);AtpCommands.disconnected(id);
        journeys.disconnected(id);
    }
    static CommandSyntaxException error(AtpCode code) { return error(code, null); }
    static CommandSyntaxException error(AtpCode code, String detail) {
        return new SimpleCommandExceptionType(Text.literal(detail == null ? code.format() : code.format(detail))).create();
    }
    public static void failure(ServerPlayerEntity player, AtpCode code, String detail) {
        player.sendMessage(Text.literal(detail == null ? code.format() : code.format(detail)), false);
    }
    public static void message(ServerPlayerEntity player,String text){player.sendMessage(Text.literal("[ATP] "+text),false);}
    @Override public void close() throws Exception {
        SERVERS.remove(server);syncWorker.shutdownNow();
        try {
            var settings = detectorSettings(config);
            var recovery = new RoadRecovery(settings);
            changes.forEach((change,dirty) -> {
                if (dirty.authoritativeEdit) {
                    var pos = change.pos();
                    recovery.mark(change.dimension(),pos.getX(),pos.getY(),pos.getZ());
                }
            });
            store.submit(recovery.invalidate(snapshot()), settings);
        } finally {store.close();}
    }
}
