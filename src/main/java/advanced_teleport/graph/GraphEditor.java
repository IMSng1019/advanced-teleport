package advanced_teleport.graph;

import advanced_teleport.graph.GraphData.*;
import advanced_teleport.api.AtpCode;
import advanced_teleport.api.RegistrationBatch;
import advanced_teleport.api.StationStatus;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Authoritative mutation boundary. Automatic observations can never overwrite protected API data. */
public final class GraphEditor {
    private Snapshot current;
    private static final Pattern DIMENSION = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private final Consumer<Snapshot> beforeCommit;
    private final BiConsumer<Snapshot, Snapshot> afterCommit;
    private boolean committing;

    public GraphEditor(Snapshot initial, GraphSettings settings) {
        this(initial, settings, ignored -> {}, (before, after) -> {});
    }

    public GraphEditor(Snapshot initial, GraphSettings settings, Consumer<Snapshot> beforeCommit,
                       BiConsumer<Snapshot, Snapshot> afterCommit) {
        if (initial == null || settings == null || beforeCommit == null || afterCommit == null)
            throw AtpCode.INVALID_ARGUMENT.missing("Graph editor requires a snapshot, settings and commit callbacks");
        this.current = initial;
        this.beforeCommit = beforeCommit;
        this.afterCommit = afterCommit;
    }

    public synchronized Snapshot snapshot() { return current; }

    /** Replaces precisely the automatic candidates that the detector could fully examine. */
    public synchronized boolean applyAutomatic(List<Road> observations, Set<String> examinedIds) {
        if (observations == null) throw AtpCode.INVALID_ROAD.missing("road observations");
        Set<String> examined;
        try { examined = Set.copyOf(examinedIds); }
        catch (NullPointerException missing) { throw AtpCode.INVALID_ID.missing("examined road IDs"); }
        for (String id : examined) automaticId(id);
        Map<String, Road> incoming = new LinkedHashMap<>();
        for (Road observation : observations) {
            if (observation == null) throw AtpCode.INVALID_ROAD.missing("road observation");
            automaticId(observation.id());
            if (!examined.contains(observation.id())) {
                throw AtpCode.INVALID_ROAD.invalid("Road was not examined: " + observation.id());
            }
            Road road = observation.protectedEntry()
                    ? new Road(observation.id(), observation.dimension(), observation.points(), observation.kind(), false)
                    : observation;
            if (incoming.putIfAbsent(road.id(), road) != null) {
                throw AtpCode.ID_CONFLICT.invalid("Duplicate automatic road: " + road.id());
            }
        }
        // Most chunk loads simply verify existing rails. Never copy every road for a no-op.
        var index = RoadSpatialIndex.of(current);
        boolean changed = false;
        for (String id : examined) {
            Road old = index.byId(id);
            if (old == null ? incoming.containsKey(id) : !old.protectedEntry() && !old.equals(incoming.get(id))) {
                changed = true;
                break;
            }
        }
        if (!changed) return false;
        List<Road> roads = new ArrayList<>(current.roads().size() + incoming.size());
        for (Road old : current.roads()) {
            Road replacement = incoming.remove(old.id());
            if (old.protectedEntry() || !examined.contains(old.id())) roads.add(old);
            else if (replacement != null) roads.add(old.equals(replacement) ? old : replacement);
        }
        roads.addAll(incoming.values());
        return commit(current.cities(), roads, keepStations(current.stations(), roads), current.portals());
    }

    public synchronized void registerCity(City city) {
        if (city == null) throw AtpCode.INVALID_CITY.missing("city");
        registerBatch(new RegistrationBatch(List.of(city), List.of(), List.of(), List.of()));
    }

    public synchronized void registerRoad(Road road) {
        if (road == null) throw AtpCode.INVALID_ROAD.missing("road");
        registerBatch(new RegistrationBatch(List.of(), List.of(road), List.of(), List.of()));
    }

    public synchronized void registerStation(Station station) {
        if (station == null) throw AtpCode.INVALID_STATION.missing("station");
        registerBatch(new RegistrationBatch(List.of(), List.of(), List.of(station), List.of()));
    }

    public synchronized void registerPortal(PortalLink portal) {
        if (portal == null) throw AtpCode.INVALID_PORTAL.missing("portal");
        registerBatch(new RegistrationBatch(List.of(), List.of(), List.of(), List.of(portal)));
    }

    public synchronized void rebindStation(String id, String roadId, Point point) {
        if (current.stations().stream().noneMatch(s -> s.id().equals(id)))
            throw AtpCode.NOT_FOUND.invalid("Unknown station: " + id);
        registerStation(new Station(id, roadId, point, true));
    }

    /** Validate new submissions only. Legacy geometry can still load and be removed or repaired. */
    public synchronized boolean registerBatch(RegistrationBatch batch) {
        if (batch == null) throw AtpCode.INVALID_ARGUMENT.missing("registration batch");
        var cities = merge(current.cities(), batch.cities(), City::id, city -> {
            dimension(city.dimension());
            return city.protectedEntry() ? city : new City(city.id(), city.dimension(), city.vertices(), true);
        });
        var roads = merge(current.roads(), batch.roads(), Road::id, road -> {
            dimension(road.dimension());
            List<Point> points = road.points();
            if (Geometry.distanceSquared(points.get(0), points.get(points.size() - 1)) <= 1e-18)
                throw AtpCode.INVALID_ROAD.invalid("Road must have distinct endpoints: " + road.id());
            for (int i = 1; i < points.size(); i++) {
                if (Geometry.distanceSquared(points.get(i - 1), points.get(i)) <= 1e-18)
                    throw AtpCode.INVALID_ROAD.invalid("Zero-length road segment: " + road.id());
            }
            return road.protectedEntry() ? road : new Road(road.id(), road.dimension(), points, road.kind(), true);
        });
        var portals = merge(current.portals(), batch.portals(), PortalLink::id, portal -> {
            dimension(portal.first().dimension());
            dimension(portal.second().dimension());
            return new PortalLink(portal.id(), portal.first(), portal.second(), true, portal.firstExtent(), portal.secondExtent());
        });
        // One lookup table per batch. A single registration only needs the referenced polyline.
        RoadSpatialIndex index = RoadSpatialIndex.copy(roads);
        var stations = merge(current.stations(), batch.stations(), Station::id, station -> {
            dimension(station.position().dimension());
            Road road = index.byId(station.roadId());
            if (road == null) throw AtpCode.ROAD_NOT_FOUND.invalid("Unknown station road: " + station.roadId());
            if (!road.dimension().equals(station.position().dimension()))
                throw AtpCode.INVALID_DIMENSION.invalid("Station and road dimensions differ: " + station.id());
            if (StationStatus.of(station, road) != StationStatus.ACTIVE)
                throw AtpCode.INVALID_STATION.invalid("Station must lie on its registered road (within 0.1 block): " + station.id());
            return new Station(station.id(), station.roadId(), station.position(), true);
        });
        return commit(cities, index, stations, portals);
    }

    private static <T> List<T> merge(List<T> previous, List<T> submitted, Function<T, String> id, Function<T, T> protect) {
        if (submitted.isEmpty()) return previous;
        Map<String, T> updates = new LinkedHashMap<>();
        for (T entry : submitted) {
            String key = id.apply(entry);
            apiId(key);
            if (updates.putIfAbsent(key, protect.apply(entry)) != null)
                throw AtpCode.ID_CONFLICT.invalid("Duplicate graph ID in batch: " + key);
        }
        List<T> merged = new ArrayList<>(previous.size() + submitted.size());
        for (T entry : previous) {
            T replacement = updates.remove(id.apply(entry));
            merged.add(replacement == null ? entry : replacement);
        }
        merged.addAll(updates.values());
        return merged;
    }

    private static void dimension(String id) {
        if (!DIMENSION.matcher(id).matches()) throw AtpCode.INVALID_DIMENSION.invalid("Invalid dimension ID: " + id);
    }

    /** Records a paired portal observed during actual travel, without granting API protection. */
    public synchronized boolean putAutoPortal(PortalLink portal) {
        if (portal == null) throw AtpCode.INVALID_PORTAL.missing("portal");
        automaticId(portal.id());
        if (current.portals().stream().anyMatch(old -> old.id().equals(portal.id()) && old.protectedEntry())) return false;
        PortalLink automatic = new PortalLink(portal.id(), portal.first(), portal.second(), false, portal.firstExtent(), portal.secondExtent());
        return commit(current.cities(), current.roads(), current.stations(), upsert(current.portals(), automatic, PortalLink::id));
    }

    public synchronized boolean removeAutoPortal(String id) {
        if (id == null) throw AtpCode.INVALID_ID.missing("portal id");
        if (!id.startsWith("auto:")) return false;
        List<PortalLink> portals = current.portals().stream()
                .filter(portal -> !portal.id().equals(id) || portal.protectedEntry()).toList();
        return commit(current.cities(), current.roads(), current.stations(), portals);
    }

    /** Explicit owner/admin removal may remove protected entries. */
    public synchronized boolean remove(String type, String id) {
        if (id == null) throw AtpCode.INVALID_ID.missing("entry id");
        if (id.isBlank() || id.length()>256) throw AtpCode.INVALID_ID.invalid("Invalid entry id");
        if (type == null) throw AtpCode.INVALID_ARGUMENT.missing("entry type");
        return switch (type) {
            case "city" -> commit(without(current.cities(), id, City::id), current.roads(), current.stations(), current.portals());
            case "road" -> {
                List<Road> roads = without(current.roads(), id, Road::id);
                yield commit(current.cities(), roads, keepStations(current.stations(), roads), current.portals());
            }
            case "station" -> commit(current.cities(), current.roads(), without(current.stations(), id, Station::id), current.portals());
            case "portal" -> commit(current.cities(), current.roads(), current.stations(), without(current.portals(), id, PortalLink::id));
            default -> throw AtpCode.INVALID_ARGUMENT.invalid("Unknown graph entry type: " + type);
        };
    }

    private boolean commit(List<City> cities, List<Road> roads, List<Station> stations, List<PortalLink> portals) {
        if (current.cities().equals(cities) && current.roads().equals(roads)
                && current.stations().equals(stations) && current.portals().equals(portals)) return false;
        if (committing) throw AtpCode.REENTRANT_WRITE.state("Do not mutate the graph inside a graph listener");
        Snapshot previous = current;
        Snapshot next = new Snapshot(Math.addExact(previous.revision(), 1), cities, roads, stations, portals);
        committing = true;
        try {
            beforeCommit.accept(next);
            current = next;
            afterCommit.accept(previous, next);
            return true;
        } finally {
            committing = false;
        }
    }

    private static List<Station> keepStations(List<Station> stations, List<Road> roads) {
        if (stations.stream().allMatch(Station::protectedEntry)) return stations;
        Set<String> roadIds = new HashSet<>();
        roads.forEach(road -> roadIds.add(road.id()));
        return stations.stream().filter(station -> station.protectedEntry() || roadIds.contains(station.roadId())).toList();
    }

    private static <T> List<T> upsert(List<T> previous, T value, Function<T, String> id) {
        List<T> result = new ArrayList<>(previous);
        String key = id.apply(value);
        for (int i = 0; i < result.size(); i++) {
            if (id.apply(result.get(i)).equals(key)) {
                result.set(i, value);
                return result;
            }
        }
        result.add(value);
        return result;
    }

    private static <T> List<T> without(List<T> values, String key, Function<T, String> id) {
        return values.stream().filter(value -> !id.apply(value).equals(key)).toList();
    }

    private static void apiId(String id) {
        if (id.startsWith("auto:")) throw AtpCode.RESERVED_ID.invalid("The auto: namespace is reserved for detected infrastructure");
    }

    private static void automaticId(String id) {
        if (!id.startsWith("auto:")) throw AtpCode.INVALID_ID.invalid("Automatic graph entries require an auto: id");
    }
}
