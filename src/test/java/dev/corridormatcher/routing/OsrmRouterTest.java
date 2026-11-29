package dev.corridormatcher.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import dev.corridormatcher.shared.GeoPoint;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class OsrmRouterTest {

    private static final String BASE = "http://osrm.test";

    private MockRestServiceServer server;
    private OsrmRouter router;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        router = new OsrmRouter(builder.build(), BASE + "/");
    }

    @Test
    void requestsFullGeoJsonGeometryAndParsesIt() {
        server.expect(requestTo(BASE + "/route/v1/driving/151.0036000,-33.8150000;151.2093000,-33.8688000"
                        + "?overview=full&geometries=geojson&steps=false"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"code":"Ok","routes":[{"distance":23456.7,"duration":1800.4,
                          "geometry":{"type":"LineString","coordinates":
                            [[151.0036,-33.815],[151.1,-33.85],[151.2093,-33.8688]]}}]}
                        """, MediaType.APPLICATION_JSON));

        Route route = router.route(List.of(new GeoPoint(-33.8150, 151.0036), new GeoPoint(-33.8688, 151.2093)));

        assertThat(route.distanceM()).isEqualTo(23457);
        assertThat(route.durationS()).isEqualTo(1800);
        assertThat(route.geometry().points())
                .containsExactly(new GeoPoint(-33.815, 151.0036), new GeoPoint(-33.85, 151.1),
                        new GeoPoint(-33.8688, 151.2093));
        server.verify();
    }

    @Test
    void noRouteIsAClientError() {
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(BASE)))
                .andRespond(withBadRequest().body("{\"code\":\"NoRoute\"}").contentType(MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> router.route(List.of(new GeoPoint(0, 0), new GeoPoint(1, 1))))
                .isInstanceOf(RoutingException.class)
                .satisfies(e -> assertThat(((RoutingException) e).backendUnavailable()).isFalse());
    }

    @Test
    void nonOkCodeIsRejected() {
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(BASE)))
                .andRespond(withSuccess("{\"code\":\"NoSegment\",\"routes\":[]}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> router.route(List.of(new GeoPoint(0, 0), new GeoPoint(1, 1))))
                .isInstanceOf(RoutingException.class)
                .hasMessageContaining("NoSegment");
    }
}
