package advanced_teleport.api;

import advanced_teleport.graph.Geometry;
import advanced_teleport.graph.GraphData.*;

/** Geometric availability. A protected station remains recorded while its road is missing. */
public enum StationStatus {
    UNKNOWN, MISSING_ROAD, OFF_ROAD, ACTIVE;

    public static StationStatus of(Station station, Road road) {
        if (station == null) return UNKNOWN;
        if (road == null || !road.id().equals(station.roadId())) return MISSING_ROAD;
        return Geometry.distanceToRoadSquared(station.position(), road) <= .01 + 1e-9 ? ACTIVE : OFF_ROAD;
    }

    public static StationStatus find(Snapshot graph, String id) {
        for (Station station : graph.stations()) {
            if (station.id().equals(id)) {
                for (Road road : graph.roads()) {
                    if (road.id().equals(station.roadId())) return of(station, road);
                }
                return MISSING_ROAD;
            }
        }
        return UNKNOWN;
    }
}
