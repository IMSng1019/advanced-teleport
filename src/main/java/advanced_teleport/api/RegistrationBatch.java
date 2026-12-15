package advanced_teleport.api;

import advanced_teleport.graph.GraphData.*;
import java.util.List;

/** A single atomic upsert. Stations can reference roads supplied in the same batch. */
public record RegistrationBatch(List<City> cities, List<Road> roads,
                                List<Station> stations, List<PortalLink> portals) {
    public RegistrationBatch {
        cities = copy(cities, AtpCode.INVALID_CITY, "cities");
        roads = copy(roads, AtpCode.INVALID_ROAD, "roads");
        stations = copy(stations, AtpCode.INVALID_STATION, "stations");
        portals = copy(portals, AtpCode.INVALID_PORTAL, "portals");
    }

    private static <T> List<T> copy(List<T> entries, AtpCode code, String type) {
        try { return List.copyOf(entries); }
        catch (NullPointerException missing) { throw code.missing("Missing batch list or entry: " + type); }
    }
}
