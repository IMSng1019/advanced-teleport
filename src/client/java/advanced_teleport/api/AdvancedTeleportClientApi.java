package advanced_teleport.api;

import advanced_teleport.graph.GraphData.*;
import advanced_teleport.modid.Advanced_teleport;
import advanced_teleport.network.Protocol;
import advanced_teleport.network.StationProtocol;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.Identifier;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Client extension entry point. The named server-side provider decides whether registration is allowed. */
public final class AdvancedTeleportClientApi {
    private record Pending(long deadline, Consumer<StationResult> callback) {}
    private static final Map<Long, Pending> PENDING = new HashMap<>();
    private static Supplier<Snapshot> graph = () -> null;
    private static long clock, nextRequest;
    private static boolean disconnected=true;

    /** Internal initialization. The supplier exposes only a current, server-synchronized graph. */
    public static void initialize(Supplier<Snapshot> activeSnapshot) {
        graph = Objects.requireNonNull(activeSnapshot);
        ClientPlayConnectionEvents.INIT.register((handler,client)->disconnected=false);
        for (Identifier resultChannel:List.of(StationProtocol.RESULT,StationProtocol.DETAILED_RESULT))
            ClientPlayNetworking.registerGlobalReceiver(resultChannel, (client, handler, buf, sender) -> {
            try {
                StationResult result = StationProtocol.readResult(buf);
                client.execute(() -> {
                    if (client.getNetworkHandler() == handler) complete(result);
                });
            } catch (RuntimeException invalid) {
                Advanced_teleport.LOGGER.debug("Invalid ATP station result", invalid);
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            disconnected=true;
            for (long id : List.copyOf(PENDING.keySet()))
                complete(new StationResult(id, StationResult.Code.DISCONNECTED, -1));
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            clock++;
            if (PENDING.isEmpty()) return;
            var expired = PENDING.entrySet().stream().filter(e -> clock >= e.getValue().deadline())
                    .map(Map.Entry::getKey).toList();
            for (long id : expired) complete(new StationResult(id, StationResult.Code.TIMEOUT, -1));
        });
    }

    private static void complete(StationResult result) {
        Pending pending = PENDING.remove(result.requestId());
        if (pending != null) deliver(pending.callback(), result);
    }

    private static void deliver(Consumer<StationResult> callback, StationResult result) {
        try { callback.accept(result); }
        catch (RuntimeException failure) { Advanced_teleport.LOGGER.warn("ATP station result callback failed", failure); }
    }

    private static MinecraftClient client() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (!client.isOnThread()) throw AtpCode.WRONG_THREAD.state("Call ATP client API on the client thread");
        return client;
    }

    public static Optional<Snapshot> snapshot() {
        client();
        return Optional.ofNullable(graph.get());
    }

    public static List<RoadCandidate> findRoadCandidates(Point point, double radius) {
        return snapshot().map(s -> RoadCandidate.find(s, point, radius)).orElse(List.of());
    }

    public static List<RoadCandidate> findRoadCandidates(Point point, double radius, RoadKind kind) {
        return snapshot().map(s -> RoadCandidate.find(s, point, radius, kind)).orElse(List.of());
    }

    public static StationStatus stationStatus(String id) {
        return snapshot().map(s -> StationStatus.find(s, id)).orElse(StationStatus.UNKNOWN);
    }

    /** Keep the revision associated with the player's road choice, including time spent in a UI. */
    public static long requestStationRegistration(Identifier provider, Station station, long revision,
                                                  Consumer<StationResult> callback) {
        return submit(provider, station, revision, null, callback);
    }

    public static long requestStationRegistration(Identifier provider, String id, RoadCandidate selected,
                                                  Consumer<StationResult> callback) {
        var station = new Station(id, selected.roadId(), selected.position(), false);
        return submit(provider, station, selected.revision(), selected.marker(), callback);
    }

    private static long submit(Identifier provider, Station station, long revision, Point marker,
                               Consumer<StationResult> callback) {
        MinecraftClient client = client();
        Objects.requireNonNull(callback);
        long id = ++nextRequest;
        Snapshot current = graph.get();
        StationResult.Code local = null;
        if (disconnected || client.getNetworkHandler() == null) local = StationResult.Code.DISCONNECTED;
        else if (!ClientPlayNetworking.canSend(StationProtocol.REQUEST)) local = StationResult.Code.UNSUPPORTED;
        else if (current == null) local = StationResult.Code.NOT_SYNCED;
        else if (revision != current.revision()) local = StationResult.Code.STALE_GRAPH;
        else if (PENDING.size() >= 32) local = StationResult.Code.RATE_LIMITED;
        if (local != null) {
            deliver(callback, new StationResult(id, local, -1));
            return id;
        }
        var buffer = PacketByteBufs.create();
        try {
            StationProtocol.writeRequest(buffer, id, revision, provider, station, marker);
        } catch (RuntimeException invalid) {
            buffer.release();
            deliver(callback,new StationResult(id,StationResult.Code.INVALID_STATION,-1));
            return id;
        }
        PENDING.put(id, new Pending(clock + 200, callback));
        try { ClientPlayNetworking.send(StationProtocol.REQUEST, buffer); }
        catch (RuntimeException failure) {
            Advanced_teleport.LOGGER.debug("Could not send station request",failure);
            complete(new StationResult(id,client.getNetworkHandler()==null
                    ? StationResult.Code.DISCONNECTED : StationResult.Code.INTERNAL_ERROR,-1));
        }
        return id;
    }

    public static boolean requestStationRegistration(Identifier provider,Station station) {
        if(client().getNetworkHandler()==null||disconnected)return false;
        if(!ClientPlayNetworking.canSend(Protocol.STATION_PROPOSAL))return false;
        var buffer=PacketByteBufs.create();
        try {Protocol.writeStationProposal(buffer,new Protocol.StationProposal(provider,station));}
        catch(RuntimeException invalid){buffer.release();return false;}
        try {ClientPlayNetworking.send(Protocol.STATION_PROPOSAL,buffer);return true;}
        catch(RuntimeException failed){Advanced_teleport.LOGGER.debug("Could not send station proposal",failed);return false;}
    }
    private AdvancedTeleportClientApi(){}
}
