package advanced_teleport.graph;

import advanced_teleport.api.AtpCode;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;

/** Immutable, dimension-aware graph values shared by the server, client and API. */
public final class GraphData {
    private GraphData() {}

    public enum RoadKind { RAIL, ICE, API }

    public record Point(String dimension, double x, double y, double z) {
        public Point {
            dimension = requireText(dimension, "dimension", AtpCode.INVALID_DIMENSION);
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z))
                throw AtpCode.INVALID_POINT.invalid("Point coordinates must be finite");
        }
    }

    public record City(String id, String dimension, List<Point> vertices, boolean protectedEntry) {
        public City {
            id = requireText(id, "city id", AtpCode.INVALID_ID);
            dimension = requireText(dimension, "dimension", AtpCode.INVALID_DIMENSION);
            vertices = checkedPoints(vertices, dimension, 3, AtpCode.INVALID_CITY);
            Point first=vertices.get(0),last=vertices.get(vertices.size()-1);
            if (first.x()==last.x() && first.z()==last.z())
                vertices=List.copyOf(vertices.subList(0,vertices.size()-1));
            if (vertices.size()<3 || !Geometry.isSimplePolygon(vertices))
                throw AtpCode.INVALID_CITY.invalid("A city must have a nondegenerate, non-self-intersecting X/Z polygon");
        }
    }

    public record Road(String id, String dimension, List<Point> points, RoadKind kind, boolean protectedEntry) {
        public Road {
            id = requireText(id, "road id", AtpCode.INVALID_ID);
            dimension = requireText(dimension, "dimension", AtpCode.INVALID_DIMENSION);
            points = checkedPoints(points, dimension, 2, AtpCode.INVALID_ROAD);
            if (kind == null) throw AtpCode.INVALID_ROAD.missing("road kind");
        }
    }

    public record Station(String id, String roadId, Point position, boolean protectedEntry) {
        public Station {
            id = requireText(id, "station id", AtpCode.INVALID_ID);
            roadId = requireText(roadId, "station road id", AtpCode.INVALID_ID);
            if (position == null) throw AtpCode.INVALID_STATION.missing("station position");
        }
    }

    /** Each endpoint is an axis-aligned portal rectangle; legacy point endpoints remain valid. */
    public record PortalLink(String id, Point first, Point second, boolean protectedEntry,
                             Point firstExtent, Point secondExtent) {
        public PortalLink(String id, Point first, Point second, boolean protectedEntry) {
            this(id, first, second, protectedEntry, first, second);
        }

        public PortalLink {
            id = requireText(id, "portal id", AtpCode.INVALID_ID);
            if (first == null) throw AtpCode.INVALID_PORTAL.missing("first portal endpoint");
            if (second == null) throw AtpCode.INVALID_PORTAL.missing("second portal endpoint");
            // Older cache JSON omits extents. Preserve its point geometry during migration.
            firstExtent = firstExtent == null ? first : firstExtent;
            secondExtent = secondExtent == null ? second : secondExtent;
            requirePortalRectangle(first, firstExtent);
            requirePortalRectangle(second, secondExtent);
        }
    }

    public record Snapshot(long revision, List<City> cities, List<Road> roads,
                           List<Station> stations, List<PortalLink> portals) {
        public Snapshot {
            if (revision < 0) throw AtpCode.INVALID_ARGUMENT.invalid("Graph revision must be nonnegative");
            cities = checkedEntries(cities, City::id);
            roads = checkedEntries(roads, Road::id);
            stations = checkedEntries(stations, Station::id);
            portals = checkedEntries(portals, PortalLink::id);
        }

        public static Snapshot empty() { return new Snapshot(0, List.of(), List.of(), List.of(), List.of()); }
    }

    private static String requireText(String value, String description, AtpCode code) {
        if (value == null || value.isBlank() || value.length() > 256)
            throw code.invalid(description + " must contain 1-256 characters");
        return value;
    }

    private static void requirePortalRectangle(Point start, Point extent) {
        if (!start.dimension().equals(extent.dimension()))
            throw AtpCode.INVALID_DIMENSION.invalid("A portal surface must stay within one dimension");
        if (start.x() != extent.x() && start.y() != extent.y() && start.z() != extent.z())
            throw AtpCode.INVALID_PORTAL.invalid("A portal surface must be an axis-aligned rectangle");
    }

    private static List<Point> checkedPoints(List<Point> values, String dimension, int minimum, AtpCode code) {
        if (values == null) throw code.missing("vertices");
        if (values.size() < minimum)
            throw code.invalid("At least " + minimum + " vertices are required");
        var result = immutable(values, AtpCode.INVALID_POINT, "vertex");
        for (var point : result) {
            if (!dimension.equals(point.dimension()))
                throw AtpCode.INVALID_DIMENSION.invalid("All vertices must have the declared dimension");
        }
        return result;
    }

    private static <T> List<T> checkedEntries(List<T> values, Function<T, String> id) {
        var result = immutable(values, AtpCode.INVALID_ARGUMENT, "graph entries");
        var ids = new HashSet<String>();
        for (var entry : result) {
            if (!ids.add(id.apply(entry))) throw AtpCode.ID_CONFLICT.invalid("Duplicate graph id: " + id.apply(entry));
        }
        return result;
    }

    private static <T> List<T> immutable(List<T> values, AtpCode code, String name) {
        try { return List.copyOf(values); }
        catch (NullPointerException missing) { throw code.missing(name); }
    }
}
