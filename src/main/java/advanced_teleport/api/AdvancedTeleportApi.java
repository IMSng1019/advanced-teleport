package advanced_teleport.api;

import advanced_teleport.graph.GraphData.*;
import advanced_teleport.modid.Advanced_teleport;
import advanced_teleport.runtime.AtpServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import static advanced_teleport.api.StationResult.Code;

/** Stable server-thread API. Registrations are protected from all automatic block scans. */
public final class AdvancedTeleportApi {
    @FunctionalInterface public interface StationValidator {
        /** Check the caller's permissions and the provider's real station block/item rules. */
        boolean mayRegister(ServerPlayerEntity player, Station proposed);
    }
    @FunctionalInterface public interface StationBindingValidator {
        boolean mayRegister(ServerPlayerEntity player, Point marker, Station proposed);
    }
    private static final Map<Identifier,StationBindingValidator> STATION_PROVIDERS=new ConcurrentHashMap<>();
    private static final Map<ServerPlayerEntity, Budget> PROPOSALS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final List<GraphListener> GRAPH_LISTENERS = new CopyOnWriteArrayList<>();
    private static final List<StationListener> STATION_LISTENERS = new CopyOnWriteArrayList<>();
    private static final class Budget { int tick, count; }

    @FunctionalInterface public interface GraphListener {
        void changed(MinecraftServer server, Snapshot before, Snapshot after);
    }

    @FunctionalInterface public interface StationListener {
        void changed(MinecraftServer server, StationChange change);
    }

    /** Observers run on the server thread. Schedule any follow-up mutations for a later tick. */
    public static AutoCloseable onGraphChanged(GraphListener listener) {
        GRAPH_LISTENERS.add(Objects.requireNonNull(listener));
        return () -> GRAPH_LISTENERS.remove(listener);
    }

    public static AutoCloseable onStationChanged(StationListener listener) {
        STATION_LISTENERS.add(Objects.requireNonNull(listener));
        return () -> STATION_LISTENERS.remove(listener);
    }

    /** Internal bridge from the authoritative editor; notification failures never undo a commit. */
    public static void notifyGraphChanged(MinecraftServer server, Snapshot before, Snapshot after) {
        for (var listener : GRAPH_LISTENERS) {
            try { listener.changed(server, before, after); }
            catch (RuntimeException e) { Advanced_teleport.LOGGER.warn("ATP graph listener failed", e); }
        }
        if (STATION_LISTENERS.isEmpty()) return;
        for (var change : StationChange.between(before, after)) {
            for (var listener : STATION_LISTENERS) {
                try { listener.changed(server, change); }
                catch (RuntimeException e) { Advanced_teleport.LOGGER.warn("ATP station listener failed", e); }
            }
        }
    }

    /** Register during the companion mod's server/common initialization. */
    public static void registerStationProvider(Identifier provider,StationValidator validator) {
        Objects.requireNonNull(validator);
        registerStationBindingProvider(provider, (player, marker, station) -> validator.mayRegister(player, station));
    }

    public static void registerStationBindingProvider(Identifier provider, StationBindingValidator validator) {
        Objects.requireNonNull(provider);
        Objects.requireNonNull(validator);
        if(STATION_PROVIDERS.putIfAbsent(provider,validator)!=null)
            throw new IllegalArgumentException("Station provider already registered: "+provider);
    }

    /** Called on the server thread by the packet receiver; never trusts a client protection flag. */
    public static void acceptStationProposal(ServerPlayerEntity player,Identifier provider,Station proposed) {
        var result = submitStationProposal(player, 0, snapshot(player.server).revision(), provider, proposed, null);
        if (!result.accepted()) throw new IllegalArgumentException(result.reason());
    }

    /** Both protocol versions require provider approval, same dimension and an authoritative binding. */
    public static StationResult submitStationProposal(ServerPlayerEntity player, long requestId, long revision,
                                                       Identifier provider, Station proposed, Point marker) {
        AtpServer service = service(player.server);
        Code code = validateAndRegister(service, player, revision, provider, proposed, marker);
        return new StationResult(requestId, code, service.snapshot().revision());
    }

    private static Code validateAndRegister(AtpServer service, ServerPlayerEntity player, long revision,
                                            Identifier provider, Station proposed, Point marker) {
        Budget budget = PROPOSALS.computeIfAbsent(player, p -> new Budget());
        int tick = player.server.getTicks();
        if (tick != budget.tick) { budget.tick = tick; budget.count = 0; }
        if (++budget.count > 8) return Code.RATE_LIMITED;
        StationBindingValidator validator = STATION_PROVIDERS.get(provider);
        if (validator == null) return Code.UNKNOWN_PROVIDER;
        if (!proposed.id().startsWith(provider.getNamespace() + ":")
                || proposed.id().length() == provider.getNamespace().length() + 1
                || proposed.id().startsWith("auto:")) return Code.DENIED;
        var world = player.getServerWorld();
        if (player.server.getWorld(world.getRegistryKey()) != world
                || !world.getRegistryKey().getValue().toString().equals(proposed.position().dimension()))
            return Code.INVALID_STATION;
        if (revision != service.snapshot().revision()) return Code.STALE_GRAPH;
        Station candidate;
        try {
            candidate = marker == null ? new Station(proposed.id(), proposed.roadId(), proposed.position(), false)
                    : RoadCandidate.project(service.snapshot(), proposed.id(), proposed.roadId(), marker, proposed.position());
        } catch (IllegalArgumentException invalid) {
            return Code.INVALID_STATION;
        }
        if (!validator.mayRegister(player, marker == null ? candidate.position() : marker, candidate)) return Code.DENIED;
        Snapshot graph = service.snapshot();
        if (revision != graph.revision()) return Code.STALE_GRAPH;
        for (Station existing : graph.stations()) {
            if (existing.id().equals(candidate.id()) && (!existing.roadId().equals(candidate.roadId())
                    || !existing.position().equals(candidate.position()))) return Code.ID_CONFLICT;
        }
        try {
            service.checkRegistration("station", candidate.id());
            service.editor().registerStation(candidate);
            return service.snapshot().revision() == revision ? Code.UNCHANGED : Code.ACCEPTED;
        } catch (IllegalArgumentException invalid) {
            return Code.INVALID_STATION;
        } catch (IllegalStateException full) {
            return Code.LIMIT_REACHED;
        }
    }
    private static AtpServer service(MinecraftServer server) {
        var service=AtpServer.get(server);
        if(service==null)throw new IllegalStateException("ATP world has not started");
        service.requireThread();return service;
    }
    public static Snapshot snapshot(MinecraftServer server){return service(server).snapshot();}
    public static boolean registerBatch(MinecraftServer server, RegistrationBatch batch) {
        return service(server).editor().registerBatch(batch);
    }
    public static List<RoadCandidate> findRoadCandidates(MinecraftServer server, Point point, double radius) {
        return RoadCandidate.find(snapshot(server), point, radius);
    }
    public static List<RoadCandidate> findRoadCandidates(MinecraftServer server, Point point, double radius, RoadKind kind) {
        return RoadCandidate.find(snapshot(server), point, radius, kind);
    }
    public static void registerStation(MinecraftServer server, String id, RoadCandidate selected) {
        registerStation(server, selected.bind(snapshot(server), id));
    }
    public static void rebindStation(MinecraftServer server, String id, RoadCandidate selected) {
        Station station = selected.bind(snapshot(server), id);
        rebindStation(server, id, station.roadId(), station.position());
    }
    public static StationStatus stationStatus(MinecraftServer server, String id) {
        return StationStatus.find(snapshot(server), id);
    }
    public static void rebindStation(MinecraftServer server, String id, String roadId, Point point) {
        service(server).editor().rebindStation(id, roadId, point);
    }
    public static boolean unregister(MinecraftServer server, EntryType type, String id) {
        return unregister(server, type.name().toLowerCase(Locale.ROOT), id);
    }
    public static void registerCity(MinecraftServer server,City city){var s=service(server);s.checkRegistration("city",city.id());s.editor().registerCity(city);}
    public static void registerRoad(MinecraftServer server,Road road){var s=service(server);s.checkRegistration("road",road.id());s.editor().registerRoad(road);}
    public static void registerStation(MinecraftServer server,Station station){var s=service(server);s.checkRegistration("station",station.id());s.editor().registerStation(station);}
    public static void registerPortal(MinecraftServer server,PortalLink portal){var s=service(server);s.checkRegistration("portal",portal.id());s.editor().registerPortal(portal);}
    public static boolean unregister(MinecraftServer server,String type,String id){return service(server).editor().remove(type,id);}
    private AdvancedTeleportApi() {}
}
