package advanced_teleport.api;

import advanced_teleport.graph.GraphData.*;
import java.util.List;

/** A single atomic upsert. Stations can reference roads supplied in the same batch. */
public record RegistrationBatch(List<City> cities, List<Road> roads,
                                List<Station> stations, List<PortalLink> portals) {
    public RegistrationBatch {
        cities = List.copyOf(cities);
        roads = List.copyOf(roads);
        stations = List.copyOf(stations);
        portals = List.copyOf(portals);
    }
}
