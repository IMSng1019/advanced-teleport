package advanced_teleport.api;

import advanced_teleport.graph.Geometry;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.RoadSpatialIndex;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Closest point on one polyline. No automatic choice is made at junctions. */
public record RoadCandidate(String roadId, Point position, double distance, RoadKind kind, long revision, Point marker) {
    public static List<RoadCandidate> find(Snapshot graph, Point point, double radius) {
        return find(graph, point, radius, null);
    }

    public static List<RoadCandidate> find(Snapshot graph, Point point, double radius, RoadKind kind) {
        if (point == null) throw AtpCode.INVALID_POINT.missing("query point");
        if (graph == null) throw AtpCode.INVALID_ARGUMENT.missing("graph");
        if (!Double.isFinite(radius) || radius < 0)
            throw AtpCode.INVALID_ARGUMENT.invalid("Radius must be finite and nonnegative");
        var matches = new ArrayList<RoadCandidate>();
        for (Road road : RoadSpatialIndex.of(graph).inBox(point.dimension(), point.x() - radius,
                point.z() - radius, point.x() + radius, point.z() + radius)) {
            if ((kind != null && kind != road.kind()) || !road.dimension().equals(point.dimension())) continue;
            Point projected = Geometry.closestOnRoad(point, road);
            double distance = Math.sqrt(Geometry.distanceSquared(point, projected));
            if (distance <= radius) matches.add(new RoadCandidate(road.id(), projected, distance, road.kind(), graph.revision(), point));
        }
        matches.sort(Comparator.comparingDouble(RoadCandidate::distance).thenComparing(RoadCandidate::roadId));
        return List.copyOf(matches);
    }

    static Station project(Snapshot graph, String id, String roadId, Point marker, Point claimed) {
        if (graph == null) throw AtpCode.INVALID_ARGUMENT.missing("graph");
        if (marker == null || claimed == null) throw AtpCode.INVALID_POINT.missing("marker or claimed projection");
        Road road = RoadSpatialIndex.of(graph).byId(roadId);
        if (road != null) {
            Point projected = Geometry.closestOnRoad(marker, road);
            if (Geometry.distanceSquared(projected, claimed) > 1e-12)
                throw AtpCode.INVALID_STATION.invalid("Selected road projection differs from the current graph");
            return new Station(id, roadId, projected, false);
        }
        throw AtpCode.ROAD_NOT_FOUND.invalid("Selected road no longer exists");
    }

    public Station bind(Snapshot graph, String id) {
        if (graph == null) throw AtpCode.INVALID_ARGUMENT.missing("graph");
        if (graph.revision() != revision) throw AtpCode.STALE_GRAPH.state("Road selection is stale");
        return project(graph, id, roadId, marker, position);
    }
}
