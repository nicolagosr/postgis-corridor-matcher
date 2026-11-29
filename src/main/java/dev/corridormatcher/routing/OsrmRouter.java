package dev.corridormatcher.routing;

import com.fasterxml.jackson.databind.JsonNode;
import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.Polyline;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * OSRM HTTP adapter.
 *
 * <p>Requests {@code overview=full&geometries=geojson}: the full-resolution
 * polyline, not the simplified overview. A simplified line cuts corners, and on a
 * 5 km detour radius a cut corner is the difference between a match and a miss —
 * worse, it can reorder pickup and drop-off fractions on winding roads.
 *
 * <p>GeoJSON rather than encoded polyline because it is lossless and trivially
 * parsed; the payload size is irrelevant next to the routing time.
 */
final class OsrmRouter implements Router {

    private final RestClient http;
    private final String baseUrl;

    OsrmRouter(RestClient http, String baseUrl) {
        this.http = http;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    @Override
    public Route route(List<GeoPoint> waypoints) {
        if (waypoints == null || waypoints.size() < 2) {
            throw new RoutingException("at least two waypoints are required", false, null);
        }
        // Built by hand, not via a URI template: OSRM's path syntax uses ';' and ','
        // as separators and template expansion would percent-encode them.
        String coordinates = waypoints.stream()
                .map(p -> String.format(Locale.ROOT, "%.7f,%.7f", p.lon(), p.lat()))
                .collect(Collectors.joining(";"));
        URI uri = URI.create(baseUrl + "/route/v1/driving/" + coordinates
                + "?overview=full&geometries=geojson&steps=false");

        JsonNode body;
        try {
            body = http.get().uri(uri).retrieve().body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            // OSRM answers 400 with code NoRoute / InvalidQuery for unroutable input.
            throw new RoutingException("OSRM rejected the request: " + e.getResponseBodyAsString(), false, e);
        } catch (ResourceAccessException e) {
            throw new RoutingException("OSRM is unreachable", true, e);
        } catch (RestClientException e) {
            throw new RoutingException("OSRM failed", true, e);
        }
        return parse(body);
    }

    static Route parse(JsonNode body) {
        if (body == null || !"Ok".equals(body.path("code").asText())) {
            String code = body == null ? "empty response" : body.path("code").asText("unknown");
            throw new RoutingException("OSRM returned " + code, false, null);
        }
        JsonNode route = body.path("routes").path(0);
        JsonNode coordinates = route.path("geometry").path("coordinates");
        if (!coordinates.isArray() || coordinates.size() < 2) {
            throw new RoutingException("OSRM returned a degenerate geometry", false, null);
        }
        List<GeoPoint> points = new ArrayList<>(coordinates.size());
        for (JsonNode c : coordinates) {
            points.add(new GeoPoint(c.get(1).asDouble(), c.get(0).asDouble()));
        }
        return new Route(
                new Polyline(points),
                (int) Math.max(1, Math.round(route.path("distance").asDouble())),
                (int) Math.round(route.path("duration").asDouble()));
    }
}
