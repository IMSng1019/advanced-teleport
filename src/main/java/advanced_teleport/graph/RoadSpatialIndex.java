package advanced_teleport.graph;

import advanced_teleport.api.AtpCode;
import advanced_teleport.graph.GraphData.Point;
import advanced_teleport.graph.GraphData.Road;
import advanced_teleport.graph.GraphData.Snapshot;

import java.util.*;
import java.util.function.IntPredicate;

/**
 * The immutable road list owns its lookup tables. Sharing the list between snapshots (for
 * example on a station edit) shares both indexes. No cache keys or references outlive the list.
 */
public final class RoadSpatialIndex extends AbstractList<Road> implements RandomAccess {
    private static final int CELL = 16, MAX_CELLS = 2048;
    private final List<Road> roads;
    private final Map<String, Integer> ids;
    private volatile Grid spatial;

    static RoadSpatialIndex copy(List<Road> roads) {
        if (roads instanceof RoadSpatialIndex index) return index;
        return new RoadSpatialIndex(roads);
    }

    public static RoadSpatialIndex of(Snapshot snapshot) {
        return (RoadSpatialIndex) snapshot.roads();
    }

    private RoadSpatialIndex(List<Road> source) {
        try { roads = List.copyOf(source); }
        catch (NullPointerException missing) { throw AtpCode.INVALID_ARGUMENT.missing("graph entries"); }
        ids = new HashMap<>((int) (roads.size() / .75) + 1);
        for (int i = 0; i < roads.size(); i++) {
            String id = roads.get(i).id();
            if (ids.put(id, i) != null) throw AtpCode.ID_CONFLICT.invalid("Duplicate graph id: " + id);
        }
    }

    @Override public Road get(int index) { return roads.get(index); }
    @Override public int size() { return roads.size(); }
    @Override public Iterator<Road> iterator() { return roads.iterator(); }

    public Integer position(String id) { return ids.get(id); }

    /** Returns null for an unknown ID. */
    public Road byId(String id) {
        Integer index = position(id);
        return index == null ? null : roads.get(index);
    }

    /** Inclusive X/Z broad phase. Results are unique, with exact geometry left to the caller. */
    public List<Road> inBox(String dimension, double minX, double minZ, double maxX, double maxZ) {
        List<Road> result = new ArrayList<>();
        any(dimension, minX, minZ, maxX, maxZ, index -> {
            result.add(roads.get(index));
            return false;
        });
        return List.copyOf(result);
    }

    Bounds[] bounds() { return grid().bounds; }

    private Grid grid() {
        Grid result = spatial;
        if (result != null) return result;
        synchronized (this) {
            if (spatial == null) spatial = new Grid(roads);
            return spatial;
        }
    }

    private record Cell(String dimension, long x, long z) {}
    private static long cell(double coordinate) { return (long) Math.floor(coordinate / CELL); }

    // A long API line or an unusually large query stays bounded even at extreme coordinates.
    private static boolean large(long x0, long z0, long x1, long z1) {
        return x1 - x0 < 0 || z1 - z0 < 0 || x1 - x0 >= MAX_CELLS || z1 - z0 >= MAX_CELLS
                || (x1 - x0 + 1) * (z1 - z0 + 1) > MAX_CELLS;
    }

    private static final class Grid {
        final Bounds[] bounds;
        final Map<Cell, List<Integer>> cells = new HashMap<>();
        final List<Integer> overflow = new ArrayList<>();

        Grid(List<Road> roads) {
            bounds = new Bounds[roads.size()];
            for (int i = 0; i < roads.size(); i++) {
                Road road = roads.get(i);
                Bounds b = bounds[i] = Bounds.of(road.points());
                long x0 = cell(b.minX), z0 = cell(b.minZ), x1 = cell(b.maxX), z1 = cell(b.maxZ);
                if (large(x0, z0, x1, z1)) {
                    overflow.add(i);
                    continue;
                }
                for (int x = 0; x <= x1 - x0; x++) for (int z = 0; z <= z1 - z0; z++) {
                    Cell key = new Cell(road.dimension(), x0 + x, z0 + z);
                    cells.computeIfAbsent(key, ignored -> new ArrayList<>()).add(i);
                }
            }
        }
    }

    boolean any(String dimension, double minX, double minZ, double maxX, double maxZ, IntPredicate test) {
        if (minX > maxX || minZ > maxZ) return false;
        Grid grid = grid();
        long x0 = cell(minX), z0 = cell(minZ), x1 = cell(maxX), z1 = cell(maxZ);
        if (large(x0, z0, x1, z1)) {
            for (int i = 0; i < roads.size(); i++) {
                if (roads.get(i).dimension().equals(dimension)
                        && grid.bounds[i].intersectsXZ(minX, minZ, maxX, maxZ) && test.test(i)) return true;
            }
            return false;
        }
        for (int id : grid.overflow) {
            if (roads.get(id).dimension().equals(dimension)
                    && grid.bounds[id].intersectsXZ(minX, minZ, maxX, maxZ) && test.test(id)) return true;
        }
        for (int x = 0; x <= x1 - x0; x++) for (int z = 0; z <= z1 - z0; z++) {
            List<Integer> bucket = grid.cells.get(new Cell(dimension, x0 + x, z0 + z));
            if (bucket == null) continue;
            for (int id : bucket) {
                Bounds b = grid.bounds[id];
                // Touch multi-cell entries once, at the lower corner of the intersection.
                if (b.intersectsXZ(minX, minZ, maxX, maxZ)
                        && (x == 0 || cell(b.minX) == x0 + x)
                        && (z == 0 || cell(b.minZ) == z0 + z) && test.test(id)) return true;
            }
        }
        return false;
    }

    record Bounds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        static Bounds of(List<Point> points) {
            double ax = Double.POSITIVE_INFINITY, ay = ax, az = ax, bx = -ax, by = bx, bz = bx;
            for (Point point : points) {
                ax = Math.min(ax, point.x()); ay = Math.min(ay, point.y()); az = Math.min(az, point.z());
                bx = Math.max(bx, point.x()); by = Math.max(by, point.y()); bz = Math.max(bz, point.z());
            }
            return new Bounds(ax, ay, az, bx, by, bz);
        }

        boolean intersectsXZ(double x0, double z0, double x1, double z1) {
            return minX <= x1 && maxX >= x0 && minZ <= z1 && maxZ >= z0;
        }

        boolean containsXZ(Point p) {
            return p.x() >= minX - 1e-9 && p.x() <= maxX + 1e-9 && p.z() >= minZ - 1e-9 && p.z() <= maxZ + 1e-9;
        }

        double distanceSquared(Point p, boolean ignoreY) {
            double dx = Math.max(Math.max(minX - p.x(), 0), p.x() - maxX);
            double dy = ignoreY ? 0 : Math.max(Math.max(minY - p.y(), 0), p.y() - maxY);
            double dz = Math.max(Math.max(minZ - p.z(), 0), p.z() - maxZ);
            return dx * dx + dy * dy + dz * dz;
        }
    }
}
