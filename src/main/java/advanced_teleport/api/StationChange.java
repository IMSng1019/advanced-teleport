package advanced_teleport.api;

import advanced_teleport.graph.GraphData.*;
import java.util.*;

/** Also emitted for a rebind that leaves the station active. */
public record StationChange(String stationId, StationStatus before, StationStatus after) {
    static List<StationChange> between(Snapshot before, Snapshot after) {
        if (before.stations().isEmpty() && after.stations().isEmpty()) return List.of();
        if (before.stations() == after.stations() && before.roads() == after.roads()) return List.of();
        var oldStations = new LinkedHashMap<String, Station>();
        var newStations = new LinkedHashMap<String, Station>();
        before.stations().forEach(s -> oldStations.put(s.id(), s));
        after.stations().forEach(s -> newStations.put(s.id(), s));
        var oldRoads = new HashMap<String, Road>();
        var newRoads = new HashMap<String, Road>();
        before.roads().forEach(r -> oldRoads.put(r.id(), r));
        after.roads().forEach(r -> newRoads.put(r.id(), r));
        var ids = new LinkedHashSet<>(oldStations.keySet());
        ids.addAll(newStations.keySet());
        var changes = new ArrayList<StationChange>();
        for (String id : ids) {
            Station from = oldStations.get(id), to = newStations.get(id);
            Road oldRoad = from == null ? null : oldRoads.get(from.roadId());
            Road newRoad = to == null ? null : newRoads.get(to.roadId());
            if (from == to && oldRoad == newRoad) continue;
            StationStatus a = StationStatus.of(from, oldRoad), b = StationStatus.of(to, newRoad);
            if (a != b || !Objects.equals(from, to)) changes.add(new StationChange(id, a, b));
        }
        return List.copyOf(changes);
    }
}
