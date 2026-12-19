package advanced_teleport.visual;

import advanced_teleport.graph.Geometry;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.GraphEngine;
import advanced_teleport.graph.RoadSpatialIndex;

import java.util.*;

/** Builds a bounded set of world-space lines on the client tick, independent of camera movement. */
final class NetworkFrame {
    enum Kind {
        OPEN("open", 0xFF46F5A4), CLOSED("closed", 0xFFFF625E),
        CITY("city", 0xFF50ABFF), STATION("station", 0xFFFFD35A),
        GATE("gate", 0xFFCA87FF), PENDING("pending", 0xFFFFFFFF);

        final String key;
        final int color;

        Kind(String key, int color) {
            this.key = "atp.network." + key;
            this.color = color;
        }
    }

    record Line(double x, double y, double z, double x2, double y2, double z2,
                float dx, float dy, float dz, int color) {}

    /** Keep removed local segments in red for five seconds, without treating culling as deletion. */
    static final class History {
        private record Removed(Road road, long until) {}
        private List<Road> nearby = List.of();
        private final Map<String, Removed> removed = new LinkedHashMap<>();

        void clear() {
            nearby = List.of();
            removed.clear();
        }

        void update(RoadSpatialIndex index, List<Road> current, long tick) {
            removed.values().removeIf(r -> r.until() <= tick || index.byId(r.road().id()) != null);
            for (Road road : nearby) {
                if (removed.size() >= 512) break;
                if (index.byId(road.id()) == null) removed.put(road.id(), new Removed(road, tick + 100));
            }
            nearby = current;
        }
    }

    private static final int MAX_LINES = 8192;
    final List<Line> lines = new ArrayList<>();
    final Point origin;
    final boolean access;
    private final int radius;
    String city;

    NetworkFrame(Point origin, int radius, Snapshot graph, GraphEngine engine, boolean strict, History history, long tick) {
        this.origin = origin;
        this.radius = radius;
        this.access = engine.hasAccess(origin, strict);
        String dimension = origin.dimension();
        for (City area : graph.cities()) {
            if (!area.dimension().equals(dimension)) continue;
            if (city == null && Geometry.contains(area, origin)) city = area.id();
            var vertices = area.vertices();
            // City membership ignores Y. Place two boundary bands at the player's walking height.
            double y = origin.y() + .1;
            for (int i = 0; i < vertices.size() && lines.size() < MAX_LINES; i++) {
                Point a = vertices.get(i), b = vertices.get((i + 1) % vertices.size());
                line(a.x(), y, a.z(), b.x(), y, b.z(), Kind.CITY);
                line(a.x(), y + 1, a.z(), b.x(), y + 1, b.z(), Kind.CITY);
                line(a.x(), y, a.z(), a.x(), y + 1, a.z(), Kind.CITY);
            }
        }
        for (PortalLink gate : graph.portals()) {
            if (gate.first().dimension().equals(dimension)) portal(gate.first(), gate.firstExtent());
            if (gate.second().dimension().equals(dimension)) portal(gate.second(), gate.secondExtent());
        }
        for (Station station : graph.stations()) {
            var p = station.position();
            if (Geometry.distanceSquared(origin, p) > radius * radius) continue;
            Kind kind = engine.isStationOnRoad(station) ? Kind.STATION : Kind.CLOSED;
            diamond(p.x(), p.y() + 2, p.z(), .45, kind);
            line(p.x(), p.y(), p.z(), p.x(), p.y() + 1.55, p.z(), kind);
        }
        var index = RoadSpatialIndex.of(graph);
        var nearby = index.inBox(dimension, origin.x() - radius, origin.z() - radius,
                origin.x() + radius, origin.z() + radius);
        history.update(index, nearby, tick);
        for (var old : history.removed.values()) if (old.road().dimension().equals(dimension)) road(old.road(), Kind.CLOSED);
        var reachable = engine.reachableRoadFilter(origin, strict);
        for (Road road : nearby) {
            if (lines.size() >= MAX_LINES) break;
            road(road, reachable.test(road) ? Kind.OPEN : Kind.CLOSED);
        }
    }

    private void road(Road road, Kind kind) {
        for (int i = 1; i < road.points().size() && lines.size() < MAX_LINES; i++) {
            Point a = road.points().get(i - 1), b = road.points().get(i);
            line(a.x(), a.y() + .16, a.z(), b.x(), b.y() + .16, b.z(), kind);
        }
    }

    private void portal(Point a, Point b) {
        double minX = Math.min(a.x(), b.x()) - .04, minY = Math.min(a.y(), b.y()) - .04, minZ = Math.min(a.z(), b.z()) - .04;
        double maxX = Math.max(a.x(), b.x()) + .04, maxY = Math.max(a.y(), b.y()) + .04, maxZ = Math.max(a.z(), b.z()) + .04;
        if (a.equals(b)) {
            diamond(a.x(), a.y() + 1, a.z(), .65, Kind.GATE);
            return;
        }
        for (int i = 0; i < 4; i++) {
            double x = (i & 1) == 0 ? minX : maxX;
            double y = (i & 2) == 0 ? minY : maxY;
            double z = (i & 2) == 0 ? minZ : maxZ;
            line(x, minY, z, x, maxY, z, Kind.GATE);
            line(x, y, minZ, x, y, maxZ, Kind.GATE);
            double side = (i & 1) == 0 ? minZ : maxZ;
            line(minX, y, side, maxX, y, side, Kind.GATE);
        }
    }

    void pending(double x, double y, double z) {
        diamond(x, y + .25, z, .21, Kind.PENDING);
    }

    private void diamond(double x, double y, double z, double r, Kind kind) {
        for (int sign : new int[]{-1, 1}) {
            double tip = y + sign * r;
            line(x, tip, z, x + r, y, z, kind);
            line(x, tip, z, x - r, y, z, kind);
            line(x, tip, z, x, y, z + r, kind);
            line(x, tip, z, x, y, z - r, kind);
        }
    }

    /** Clip even very long city edges and API roads to the local sphere before converting to floats. */
    private void line(double x, double y, double z, double x2, double y2, double z2, Kind kind) {
        if (lines.size() >= MAX_LINES) return;
        double dx = x2 - x, dy = y2 - y, dz = z2 - z;
        double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (!Double.isFinite(length) || length < 1e-6) return;
        dx /= length;
        dy /= length;
        dz /= length;
        double px = origin.x() - x, py = origin.y() - y, pz = origin.z() - z;
        double center = px * dx + py * dy + pz * dz;
        double sx = px - center * dx, sy = py - center * dy, sz = pz - center * dz;
        double halfSquared = radius * radius - sx * sx - sy * sy - sz * sz;
        if (halfSquared <= 0) return;
        double half = Math.sqrt(halfSquared);
        double start = Math.max(0, center - half), end = Math.min(length, center + half);
        if (end - start < 1e-6) return;
        lines.add(new Line(x + start * dx, y + start * dy, z + start * dz,
                x + end * dx, y + end * dy, z + end * dz, (float)dx, (float)dy, (float)dz, kind.color));
    }
}
