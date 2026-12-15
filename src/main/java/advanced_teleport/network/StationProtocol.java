package advanced_teleport.network;

import advanced_teleport.api.AdvancedTeleportApi;
import advanced_teleport.api.StationResult;
import advanced_teleport.graph.GraphData.Point;
import advanced_teleport.graph.GraphData.Station;
import advanced_teleport.modid.Advanced_teleport;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.Identifier;

/** Revision-bound requests. The original station_proposal_v1 remains a separate wire format. */
public final class StationProtocol {
    public static final Identifier REQUEST = new Identifier("advanced_teleport", "station_proposal_v2");
    public static final Identifier RESULT = new Identifier("advanced_teleport", "station_result_v2");
    public static final Identifier DETAILED_RESULT = new Identifier("advanced_teleport", "station_result_v3");

    public static void writeRequest(PacketByteBuf buf, long requestId, long revision, Identifier provider, Station station) {
        writeRequest(buf, requestId, revision, provider, station, null);
    }

    public static void writeRequest(PacketByteBuf buf, long requestId, long revision, Identifier provider,
                                    Station station, Point marker) {
        if (requestId <= 0 || revision < 0) throw new IllegalArgumentException("Invalid station request metadata");
        buf.writeLong(requestId);
        buf.writeLong(revision);
        Protocol.writeStationProposal(buf, new Protocol.StationProposal(provider, station));
        buf.writeBoolean(marker != null);
        if (marker != null) Protocol.writePoint(buf, marker);
    }

    public static StationResult readResult(PacketByteBuf buf) {
        long id = buf.readLong();
        var code = StationResult.Code.valueOf(buf.readString(32));
        return new StationResult(id, code, buf.readLong());
    }

    public static void registerServer() {
        ServerPlayNetworking.registerGlobalReceiver(REQUEST, (server, player, handler, buf, sender) -> {
            try {
                long requestId = buf.readLong();
                long revision = buf.readLong();
                if (requestId <= 0 || revision < 0) return;
                var proposal = Protocol.readStationProposal(buf);
                Point marker = buf.readBoolean() ? Protocol.readPoint(buf) : null;
                server.execute(() -> {
                    if (player.networkHandler != handler) return;
                    boolean detailed=ServerPlayNetworking.canSend(player,DETAILED_RESULT);
                    if (!detailed && !ServerPlayNetworking.canSend(player,RESULT)) return;
                    StationResult result;
                    try {
                        result = AdvancedTeleportApi.submitStationProposal(player, requestId, revision,
                                proposal.provider(), proposal.station(), marker);
                    } catch (RuntimeException failure) {
                        Advanced_teleport.LOGGER.warn("ATP station provider {} failed", proposal.provider(), failure);
                        result = new StationResult(requestId, StationResult.Code.INTERNAL_ERROR, -1);
                    }
                    PacketByteBuf reply = PacketByteBufs.create();
                    reply.writeLong(result.requestId());
                    reply.writeString((detailed ? result.code() : result.code().legacy()).name(), 32);
                    reply.writeLong(result.revision());
                    ServerPlayNetworking.send(player, detailed ? DETAILED_RESULT : RESULT, reply);
                });
            } catch (RuntimeException malformed) {
                Advanced_teleport.LOGGER.debug("Rejected malformed ATP station request from {}", player.getUuid());
            }
        });
    }

    private StationProtocol() {}
}
