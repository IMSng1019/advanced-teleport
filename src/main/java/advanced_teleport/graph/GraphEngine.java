package advanced_teleport.graph;

import advanced_teleport.graph.GraphData.*;
import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.util.*;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import advanced_teleport.graph.RoadSpatialIndex.Bounds;

/** A snapshot-derived graph. Overlapping cities share a component but keep their own boundaries. */
public final class GraphEngine {
    private static final double EPS = 1e-9;
    private final Snapshot snapshot;
    private final GraphSettings settings;
    private final RoadSpatialIndex roads;
    private int initializedRoadCount;
    private final List<Station> validStations;
    private final UnionFind components;
    private final Bounds[] cityBounds;
    private final Bounds[] roadBounds;
    private final Map<String,PortalAttachment> portalAttachments;
    private static final Comparator<Station> STATION_ORDER=Comparator
            .comparing((Station station)->station.position().dimension())
            .thenComparingDouble(station->station.position().x())
            .thenComparingDouble(station->station.position().y())
            .thenComparingDouble(station->station.position().z()).thenComparing(Station::id);

    public GraphEngine(Snapshot snapshot, GraphSettings settings) {
        this(snapshot, settings, null);
    }

    /** Retains proven links only when their geometry and the connection rules still match. */
    public GraphEngine updated(Snapshot snapshot, GraphSettings settings) {
        return new GraphEngine(snapshot, settings, this.settings.equals(settings) ? this : null);
    }

    private GraphEngine(Snapshot snapshot, GraphSettings settings, GraphEngine previous) {
        this.snapshot = Objects.requireNonNull(snapshot);
        this.settings = Objects.requireNonNull(settings);
        roads = RoadSpatialIndex.of(snapshot);
        roadBounds = roads.bounds();
        if (previous != null && snapshot.cities().equals(previous.snapshot.cities())
                && snapshot.portals().equals(previous.snapshot.portals())) {
            cityBounds = previous.cityBounds;
        } else {
            previous = null;
            cityBounds = snapshot.cities().stream().map(c -> Bounds.of(c.vertices())).toArray(Bounds[]::new);
        }
        if (previous != null && previous.roads == roads) {
            components = previous.components;
            portalAttachments = previous.portalAttachments;
        } else {
            components = new UnionFind(snapshot.cities().size() + roads.size());
            portalAttachments = new HashMap<>();
            BitSet check = changedRoads(previous);
            initializedRoadCount = check.cardinality();
            connectCities();
            connectRoads(check);
            connectPortals();
        }
        validStations = snapshot.stations().stream().filter(this::isStationOnRoad)
                .sorted(STATION_ORDER).toList();
    }

    /** Number of roads for which this build performed a fresh road-to-road proximity search. */
    public int initializedRoadCount() { return initializedRoadCount; }

    private BitSet changedRoads(GraphEngine previous) {
        BitSet check = new BitSet(roads.size());
        check.set(0, roads.size());
        if (previous == null) return check;

        int[] remap = new int[previous.components.parent.length];
        for (int i = 0; i < cityBounds.length; i++) remap[i] = i;
        for (int r = 0; r < previous.roads.size(); r++) {
            Road old = previous.roads.get(r);
            Integer next = roads.position(old.id());
            remap[roadNode(r)] = next != null && old.equals(roads.get(next)) ? roadNode(next) : -1;
        }
        // The previous spanning forest is a proof of connectivity for every surviving edge.
        // Losing a vertex may split a tree. Recheck all but its largest surviving piece: any
        // missing alternative edge has an endpoint in a smaller piece or on a changed road.
        UnionFind old = previous.components;
        for (int i = 0; i < old.edges; i++) {
            int a = remap[old.neighbor[2 * i + 1]], b = remap[old.neighbor[2 * i]];
            if (a >= 0 && b >= 0) components.union(a, b, old.portal[i]);
        }
        int[] largest = new int[remap.length];
        Arrays.fill(largest, -1);
        for (int i = 0; i < remap.length; i++) {
            if (remap[i] < 0) continue;
            int root = old.find(i), part = components.find(remap[i]);
            if (largest[root] < 0 || components.size[part] > components.size[largest[root]]) largest[root] = part;
        }
        for (int i = cityBounds.length; i < remap.length; i++) {
            if (remap[i] >= 0 && largest[old.find(i)] == components.find(remap[i]))
                check.clear(remap[i] - cityBounds.length);
        }
        return check;
    }

    /** A geometry-only projection with the requested departure rules. */
    public Optional<Point> closestReachable(Point source, boolean strict, Point target) {
        return closestInComponents(target, sourceComponents(source, strict));
    }

    public boolean sameNetwork(Point source, boolean strict, Point target) {
        return !Collections.disjoint(sourceComponents(source, strict), componentsAt(target));
    }

    public List<Station> activeStations() { return validStations; }

    public List<Station> reachableStations(Point source, boolean strict) {
        Set<Integer> roots = sourceComponents(source, strict);
        return validStations.stream().filter(s -> roots.contains(roadComponent(roads.position(s.roadId())))).toList();
    }

    public boolean reachableStation(Point source, boolean strict, Station station) {
        return validStations.contains(station) && reachableRoad(source, strict, roads.byId(station.roadId()));
    }

    public boolean reachableRoad(Point source, boolean strict, Road road) {
        return reachableRoadFilter(source, strict).test(road);
    }

    public Predicate<Road> reachableRoadFilter(Point source, boolean strict) {
        Set<Integer> roots = sourceComponents(source, strict);
        return road -> {
            Integer index = roads.position(road.id());
            return index != null && road.equals(roads.get(index)) && roots.contains(roadComponent(index));
        };
    }

    /** Reuses the snapshot's grid for dirty edits instead of indexing the entire reachable graph per TP. */
    public Predicate<Point> nearReachableRoads(Point source, boolean strict, double radius) {
        Set<Integer> roots = sourceComponents(source, strict);
        return p -> !roots.isEmpty() && roads.any(p.dimension(), p.x() - radius, p.z() - radius,
                p.x() + radius, p.z() + radius, i -> roots.contains(roadComponent(i))
                && Geometry.distanceToRoadSquared(p, roads.get(i)) <= radius * radius);
    }

    public Optional<Point> resolve(Point source, Point target, boolean strict) {
        Objects.requireNonNull(source);
        Objects.requireNonNull(target);
        Set<Integer> sourceComponents=strict ? stationComponentsAt(source) : componentsAt(source);
        if (sourceComponents.isEmpty()) return Optional.empty();
        if (strict) return resolveStrict(sourceComponents,target);
        return closestInComponents(target,sourceComponents);
    }

    /** API and network adapters must call this before accepting a station. */
    public boolean isStationOnRoad(Station station) {
        Integer index=roads.position(station.roadId());
        return index != null && Geometry.distanceToRoadSquared(station.position(),snapshot.roads().get(index)) <= .01+EPS;
    }

    /** Immutable geometry views for checking whether a pending local edit can affect this journey. */
    public List<Road> reachableRoads(Point source,boolean strict) {
        Set<Integer> roots=sourceComponents(source,strict);
        var result=new ArrayList<Road>();
        for(int i=0;i<snapshot.roads().size();i++)if(roots.contains(roadComponent(i)))result.add(snapshot.roads().get(i));
        return List.copyOf(result);
    }

    public List<City> reachableCities(Point source,boolean strict) {
        Set<Integer> roots=sourceComponents(source,strict);
        var result=new ArrayList<City>();
        for(int i=0;i<snapshot.cities().size();i++)if(roots.contains(components.find(i)))result.add(snapshot.cities().get(i));
        return List.copyOf(result);
    }

    public List<PortalLink> reachablePortals(Point source,boolean strict) {
        Set<Integer> roots=sourceComponents(source,strict);
        return snapshot.portals().stream().filter(portal->{
            PortalAttachment attachment=portalAttachments.get(portal.id());
            return attachment!=null && attachment.roadNodes().stream().anyMatch(node->roots.contains(components.find(node)));
        }).toList();
    }

    private Set<Integer> sourceComponents(Point source,boolean strict) {
        return strict?stationComponentsAt(source):componentsAt(source);
    }

    /** Uses the same entry rules as resolve, without searching for a destination. */
    public boolean hasAccess(Point point, boolean strict) {
        return !sourceComponents(point, strict).isEmpty();
    }

    private Optional<Point> resolveStrict(Set<Integer> sourceComponents, Point target) {
        Set<Integer> targetComponents=componentsAt(target);
        if (targetComponents.isEmpty()) return Optional.empty();
        Station best=null;
        double bestRegionDistance=Double.POSITIVE_INFINITY,bestTargetDistance=Double.POSITIVE_INFINITY;
        Map<Integer,PortalDistances> routes=new HashMap<>();
        for (Station station:validStations) {
            int component=roadComponent(roads.position(station.roadId()));
            if (!sourceComponents.contains(component)) continue;
            // Euclidean distance is meaningful only within one dimension. Portal links can make
            // target-component geometry available in the station's dimension; otherwise exclude it.
            Optional<Point> nearest=targetComponents.contains(roadComponent(roads.position(station.roadId())))
                    ? Optional.of(station.position()) : closestInComponents(station.position(),targetComponents);
            if (nearest.isEmpty()) continue;
            double regionDistance=Geometry.distanceSquared(station.position(),nearest.get());
            double targetDistance=routes.computeIfAbsent(component,root->new PortalDistances(root,target)).from(station.position());
            if (best==null || regionDistance<bestRegionDistance-EPS ||
                    (sameDistance(regionDistance,bestRegionDistance) && (targetDistance<bestTargetDistance-EPS
                            || sameDistance(targetDistance,bestTargetDistance)&&STATION_ORDER.compare(station,best)<0))) {
                best=station;bestRegionDistance=regionDistance;bestTargetDistance=targetDistance;
            }
        }
        return best==null ? Optional.empty() : Optional.of(best.position());
    }

    private static boolean sameDistance(double a,double b) {
        return Double.compare(a,b)==0||Math.abs(a-b)<=EPS;
    }

    private Optional<Point> closestInComponents(Point target, Set<Integer> roots) {
        Point best=null;
        double bestDistance=Double.POSITIVE_INFINITY;
        for (int i=0;i<snapshot.cities().size();i++) {
            City city=snapshot.cities().get(i);
            if (!city.dimension().equals(target.dimension()) || !roots.contains(components.find(i))) continue;
            if (cityBounds[i].distanceSquared(target,true)>=bestDistance) continue;
            Point candidate=Geometry.closestInCity(target,city);
            double distance=Geometry.distanceSquared(target,candidate);
            if (distance==0) return Optional.of(candidate);
            if (distance<bestDistance) { best=candidate;bestDistance=distance; }
        }
        for (int i=0;i<snapshot.roads().size();i++) {
            Road road=snapshot.roads().get(i);
            if (!road.dimension().equals(target.dimension()) || !roots.contains(roadComponent(i))) continue;
            if (roadBounds[i].distanceSquared(target,false)>=bestDistance) continue;
            Point candidate=Geometry.closestOnRoad(target,road);
            double distance=Geometry.distanceSquared(target,candidate);
            if (distance==0) return Optional.of(candidate);
            if (distance<bestDistance) { best=candidate;bestDistance=distance; }
        }
        return Optional.ofNullable(best);
    }

    private Set<Integer> componentsAt(Point point) {
        Set<Integer> result=new HashSet<>();
        for (int i=0;i<snapshot.cities().size();i++)
            if (cityBounds[i].containsXZ(point) && Geometry.contains(snapshot.cities().get(i),point))
                result.add(components.find(i));
        nearbyRoads(point, settings.roadAccessDistance(), i -> result.add(roadComponent(i)));
        return result;
    }

    private void nearbyRoads(Point p, double distance, IntConsumer action) {
        roads.any(p.dimension(), p.x() - distance, p.z() - distance, p.x() + distance, p.z() + distance, i -> {
            Bounds b = roadBounds[i];
            if (p.y() >= b.minY() - distance && p.y() <= b.maxY() + distance
                    && Geometry.distanceToRoadSquared(p, roads.get(i)) <= distance * distance + EPS) action.accept(i);
            return false;
        });
    }

    private Set<Integer> stationComponentsAt(Point source) {
        Set<Integer> result=new HashSet<>();
        double distance=settings.stationAccessDistance();
        for (Station station:validStations)
            if (Geometry.distanceSquared(source,station.position())<=distance*distance+EPS)
                result.add(roadComponent(roads.position(station.roadId())));
        return result;
    }

    private void connectCities() {
        connectOverlappingCities();
        for (int c=0;c<snapshot.cities().size();c++) {
            City city=snapshot.cities().get(c);
            Bounds b = cityBounds[c];
            int node = c;
            roads.any(city.dimension(), b.minX(), b.minZ(), b.maxX(), b.maxZ(), r -> {
                if (components.find(node) != roadComponent(r) && Geometry.roadIntersectsCity(roads.get(r), city))
                    components.union(node, roadNode(r));
                return false;
            });
        }
    }

    private void connectOverlappingCities() {
        List<City> cities=snapshot.cities();
        if (cities.size()<2) return;
        Integer[] order=new Integer[cities.size()];
        for (int i=0;i<order.length;i++) order[i]=i;
        Arrays.sort(order,Comparator.comparing((Integer i)->cities.get(i).dimension())
                .thenComparingDouble(i->cityBounds[i].minX()));
        Area[] areas=new Area[cities.size()];
        for (int i=0;i<order.length;i++) {
            int a=order[i];
            Bounds first=cityBounds[a];
            for (int j=i+1;j<order.length;j++) {
                int b=order[j];
                Bounds second=cityBounds[b];
                if (second.minX()>=first.maxX() || !cities.get(a).dimension().equals(cities.get(b).dimension())) break;
                if (first.maxZ()<=second.minZ() || second.maxZ()<=first.minZ() || components.find(a)==components.find(b)) continue;
                // Area discards points and lines. This handles shared edges, containment and concave footprints.
                if (areas[a]==null) areas[a]=footprint(cities.get(a));
                if (areas[b]==null) areas[b]=footprint(cities.get(b));
                Area intersection=new Area(areas[a]);
                intersection.intersect(areas[b]);
                if (!intersection.isEmpty()) components.union(a,b);
            }
        }
    }

    private static Area footprint(City city) {
        Path2D.Double polygon=new Path2D.Double();
        List<Point> vertices=city.vertices();
        polygon.moveTo(vertices.get(0).x(),vertices.get(0).z());
        for (int i=1;i<vertices.size();i++) polygon.lineTo(vertices.get(i).x(),vertices.get(i).z());
        polygon.closePath();
        return new Area(polygon);
    }

    private void connectRoads(BitSet check) {
        double d = settings.roadConnectionDistance();
        Map<Integer, SegmentRange> polylines = new HashMap<>();
        for (int r = check.nextSetBit(0); r >= 0; r = check.nextSetBit(r + 1)) {
            int index = r;
            Road road = roads.get(r);
            Bounds b = roadBounds[r];
            roads.any(road.dimension(), b.minX() - d, b.minZ() - d, b.maxX() + d, b.maxZ() + d, other -> {
                if ((other >= index && check.get(other)) || roadComponent(index) == roadComponent(other)) return false;
                Bounds o = roadBounds[other];
                if (b.minY() - d <= o.maxY() && b.maxY() + d >= o.minY()
                        && roadsTouch(index, other, d, polylines))
                    components.union(roadNode(index), roadNode(other));
                return false;
            });
        }
    }

    private boolean roadsTouch(int left, int right, double distance, Map<Integer, SegmentRange> cache) {
        List<Point> a = roads.get(left).points(), b = roads.get(right).points();
        if (a.size() > 32 || b.size() > 32)
            return cache.computeIfAbsent(left, i -> new SegmentRange(a, 0, a.size() - 1))
                    .touches(cache.computeIfAbsent(right, i -> new SegmentRange(b, 0, b.size() - 1)), distance);
        double squared = distance * distance;
        for (int i = 1; i < a.size(); i++) for (int j = 1; j < b.size(); j++)
            if (Geometry.segmentDistanceSquared(a.get(i-1), a.get(i), b.get(j-1), b.get(j)) <= squared + EPS)
                return true;
        return false;
    }

    /** Long registered polylines can overlap in X/Z while their segments stay far apart.
     * Split consecutive segments for pruning; ordinary one-block roads use the direct check. */
    private static final class SegmentRange {
        private final List<Point> points;
        private final Bounds bounds;
        private final SegmentRange left, right;

        SegmentRange(List<Point> all, int from, int to) {
            points = all.subList(from, to + 1);
            bounds = Bounds.of(points);
            if (to - from <= 8) {
                left = right = null;
            } else {
                int mid = (from + to) >>> 1;
                left = new SegmentRange(all, from, mid);
                right = new SegmentRange(all, mid, to);
            }
        }

        boolean touches(SegmentRange other, double d) {
            Bounds b = other.bounds;
            if (!bounds.intersectsXZ(b.minX() - d, b.minZ() - d, b.maxX() + d, b.maxZ() + d)
                    || bounds.minY() > b.maxY() + d || bounds.maxY() < b.minY() - d) return false;
            if (points.size() < other.points.size()) return other.touches(this, d);
            if (left != null) return left.touches(other, d) || right.touches(other, d);
            for (int i = 1; i < points.size(); i++) for (int j = 1; j < other.points.size(); j++)
                if (Geometry.segmentDistanceSquared(points.get(i - 1), points.get(i),
                        other.points.get(j - 1), other.points.get(j)) <= d * d + EPS) return true;
            return false;
        }
    }

    private void connectPortals() {
        double d = settings.portalConnectionDistance();
        for (PortalLink portal : snapshot.portals()) {
            var firstRoads = new LinkedHashSet<Integer>();
            var secondRoads = new LinkedHashSet<Integer>();
            attach(portal.first(), portal.firstExtent(), d, firstRoads);
            attach(portal.second(), portal.secondExtent(), d, secondRoads);
            PortalAttachment attachment = new PortalAttachment(firstRoads, secondRoads);
            int first = -1;
            for (int node : attachment.roadNodes()) {
                if (first < 0) first = node;
                else components.union(first, node, portal.id());
            }
            portalAttachments.put(portal.id(), attachment);
        }
    }

    private void attach(Point a, Point b, double d, Set<Integer> result) {
        roads.any(a.dimension(), Math.min(a.x(), b.x()) - d, Math.min(a.z(), b.z()) - d,
                Math.max(a.x(), b.x()) + d, Math.max(a.z(), b.z()) + d, index -> {
            List<Point> points = roads.get(index).points();
            for (int i = 1; i < points.size(); i++)
                if (Geometry.segmentRectangleDistanceSquared(points.get(i - 1), points.get(i), a, b) <= d * d + EPS) {
                    result.add(roadNode(index));
                    break;
                }
            return false;
        });
    }

    private record PortalAttachment(Set<Integer> first,Set<Integer> second) {
        Set<Integer> roadNodes() {var nodes=new HashSet<>(first);nodes.addAll(second);return nodes;}
        boolean spansComponent(int root,UnionFind components) {
            return first.stream().anyMatch(node->components.find(node)==root)
                    &&second.stream().anyMatch(node->components.find(node)==root);
        }
    }

    private record Surface(Point anchor,Point extent) {
        double distance(Point point) {
            if(!point.dimension().equals(anchor.dimension()))return Double.POSITIVE_INFINITY;
            return Math.sqrt(Geometry.distanceSquared(point,Geometry.closestOnRectangle(point,anchor,extent)));
        }
        double distance(Surface other) {
            return Math.sqrt(Geometry.rectangleDistanceSquared(anchor,extent,other.anchor,other.extent));
        }
    }

    /**
     * A geometric cross-dimension tie metric: straight-line distances within each dimension,
     * portal surfaces as transit zones, and zero cost for crossing a registered paired portal.
     * It is deliberately not rail travel time; primary strict-mode ordering remains distance
     * to the destination component. Only portal pairs served by this component may be used.
     */
    private final class PortalDistances {
        private final Point target;
        private final List<Surface> surfaces=new ArrayList<>();
        private final double[] distance;

        PortalDistances(int component,Point target) {
            this.target=target;
            for(PortalLink portal:snapshot.portals()) {
                PortalAttachment attachment=portalAttachments.get(portal.id());
                if(attachment==null||!attachment.spansComponent(component,components))continue;
                surfaces.add(new Surface(portal.first(),portal.firstExtent()));
                surfaces.add(new Surface(portal.second(),portal.secondExtent()));
            }
            distance=new double[surfaces.size()];
            boolean[] settled=new boolean[surfaces.size()];
            for(int i=0;i<distance.length;i++)distance[i]=surfaces.get(i).distance(target);
            for(int step=0;step<distance.length;step++) {
                int nearest=-1;
                for(int i=0;i<distance.length;i++)
                    if(!settled[i]&&(nearest<0||distance[i]<distance[nearest]))nearest=i;
                if(nearest<0||!Double.isFinite(distance[nearest]))break;
                settled[nearest]=true;
                for(int i=0;i<distance.length;i++)if(!settled[i]) {
                    double cost=i==(nearest^1)?0:surfaces.get(nearest).distance(surfaces.get(i));
                    distance[i]=Math.min(distance[i],distance[nearest]+cost);
                }
            }
        }

        double from(Point station) {
            double best=Math.sqrt(Geometry.distanceSquared(station,target));
            for(int i=0;i<surfaces.size();i++)best=Math.min(best,surfaces.get(i).distance(station)+distance[i]);
            return best;
        }
    }

    private int roadNode(int index) { return snapshot.cities().size()+index; }
    private int roadComponent(int index) { return components.find(roadNode(index)); }

    /** A witness in the spanning forest, not a shortest-path or mileage estimate. */
    public record RouteStep(String cityId, RoadKind roadKind, String portalId, int count) {}

    public List<RouteStep> route(Point source, boolean strict, Point landing) {
        List<Integer> starts = entryNodes(source, strict, false);
        List<Integer> ends = entryNodes(landing, strict, true);
        for (int end : ends) for (int start : starts) {
            if (components.find(start) != components.find(end)) continue;
            List<RouteStep> result = new ArrayList<>();
            for (int edge : components.path(start, end)) {
                append(result, components.neighbor[edge ^ 1]);
                String portal = components.portal[edge >> 1];
                if (portal != null) result.add(new RouteStep(null, null, portal, 1));
            }
            append(result, end);
            return List.copyOf(result);
        }
        return List.of();
    }

    private List<Integer> entryNodes(Point point, boolean strict, boolean landing) {
        List<Integer> result = new ArrayList<>();
        if (strict) {
            double d = landing ? 0 : settings.stationAccessDistance();
            for (Station station : validStations)
                if (Geometry.distanceSquared(point, station.position()) <= d * d + EPS)
                    result.add(roadNode(roads.position(station.roadId())));
        } else {
            for (int i = 0; i < cityBounds.length; i++) {
                if (cityBounds[i].containsXZ(point) && Geometry.contains(snapshot.cities().get(i), point)) result.add(i);
            }
            double d = landing ? Math.sqrt(EPS) : settings.roadAccessDistance();
            nearbyRoads(point, d, i -> result.add(roadNode(i)));
        }
        return result;
    }

    private void append(List<RouteStep> result, int node) {
        if (node < cityBounds.length) {
            result.add(new RouteStep(snapshot.cities().get(node).id(), null, null, 1));
        } else {
            RoadKind kind = roads.get(node - cityBounds.length).kind();
            int count = 1;
            if (!result.isEmpty() && result.get(result.size() - 1).roadKind() == kind)
                count += result.remove(result.size() - 1).count();
            result.add(new RouteStep(null, kind, null, count));
        }
    }

    private static final class UnionFind {
        private final int[] parent, size, neighbor, head, next;
        private final String[] portal;
        private int edges;

        UnionFind(int count) {
            parent = new int[count];
            size = new int[count];
            head = new int[count];
            neighbor = new int[2 * count];
            next = new int[2 * count];
            portal = new String[count];
            Arrays.fill(head, -1);
            Arrays.fill(size, 1);
            for (int i = 0; i < count; i++) parent[i] = i;
        }

        // Read-only after construction. A worker can derive a new graph while this one is in use.
        int find(int node) {
            while (node != parent[node]) node = parent[node];
            return node;
        }

        void union(int a, int b) { union(a, b, null); }

        void union(int first, int second, String portalId) {
            int a = find(first), b = find(second);
            if (a == b) return;
            if (size[a] < size[b]) { int swap = a; a = b; b = swap; }
            parent[b] = a;
            size[a] += size[b];
            link(first, second, edges * 2);
            link(second, first, edges * 2 + 1);
            portal[edges++] = portalId;
        }

        private void link(int start, int end, int edge) {
            neighbor[edge] = end;
            next[edge] = head[start];
            head[start] = edge;
        }

        List<Integer> path(int start, int end) {
            if (start == end) return List.of();
            int[] inbound = new int[parent.length];
            Arrays.fill(inbound, -1);
            int[] queue = new int[parent.length];
            int cursor = 0, limit = 0;
            queue[limit++] = start;
            inbound[start] = -2;
            while (cursor < limit && inbound[end] == -1) {
                for (int edge = head[queue[cursor++]]; edge >= 0; edge = next[edge]) {
                    int node = neighbor[edge];
                    if (inbound[node] != -1) continue;
                    inbound[node] = edge;
                    queue[limit++] = node;
                }
            }
            List<Integer> path = new ArrayList<>();
            for (int node = end; node != start; node = neighbor[inbound[node] ^ 1]) path.add(inbound[node]);
            Collections.reverse(path);
            return path;
        }
    }
}
