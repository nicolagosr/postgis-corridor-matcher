package dev.corridormatcher.web;

import static org.assertj.core.api.Assertions.assertThat;

import dev.corridormatcher.IntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** End-to-end over HTTP: JSON contract, status codes and problem details. */
class ApiIT extends IntegrationTest {

    private static final ParameterizedTypeReference<Map<String, Object>> OBJECT = new ParameterizedTypeReference<>() {
    };
    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST =
            new ParameterizedTypeReference<>() {
            };

    @Autowired
    TestRestTemplate http;

    private String tripJson(int detourRadiusM) {
        return """
                {"driverId": "%s",
                 "waypoints": [{"lat": %s, "lon": %s}, {"lat": %s, "lon": %s}],
                 "departureWindow": {"from": "%s", "to": "%s"},
                 "detourRadiusM": %d,
                 "capacity": {"seats": 2, "parcels": {"volumeL": 120, "weightKg": 30, "acceptsFragile": false}}}
                """.formatted(UUID.randomUUID(), A.lat(), A.lon(), E.lat(), E.lon(),
                T0, T0.plusHours(2), detourRadiusM);
    }

    private String demandJson(String load) {
        return """
                {"requesterId": "%s",
                 "origin": {"lat": %s, "lon": %s},
                 "destination": {"lat": %s, "lon": %s},
                 "window": {"from": "%s", "to": "%s"},
                 "load": %s}
                """.formatted(UUID.randomUUID(), B.lat(), B.lon(), D.lat(), D.lon(),
                T0, T0.plusHours(2), load);
    }

    private ResponseEntity<Map<String, Object>> post(String path, String json) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(json, headers), OBJECT);
    }

    @Test
    void fullLifecycleOverHttp() {
        ResponseEntity<Map<String, Object>> trip = post("/api/v1/trips", tripJson(5000));
        assertThat(trip.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(trip.getHeaders().getLocation()).hasToString("/api/v1/trips/" + trip.getBody().get("id"));
        String tripId = (String) trip.getBody().get("id");

        ResponseEntity<Map<String, Object>> passenger = post("/api/v1/demands", demandJson("""
                {"type": "PASSENGER", "seats": 2}"""));
        ResponseEntity<Map<String, Object>> parcel = post("/api/v1/demands", demandJson("""
                {"type": "PARCEL", "volumeL": 40, "weightKg": 12.5, "fragile": false}"""));
        assertThat(passenger.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(parcel.getBody()).extracting(b -> ((Map<?, ?>) b.get("load")).get("type")).isEqualTo("PARCEL");

        List<Map<String, Object>> candidates = http.exchange("/api/v1/trips/" + tripId + "/matches",
                HttpMethod.GET, null, LIST).getBody();
        assertThat(candidates).extracting(c -> c.get("demandId"))
                .containsExactlyInAnyOrder(passenger.getBody().get("id"), parcel.getBody().get("id"));

        List<Map<String, Object>> reverse = http.exchange(
                "/api/v1/demands/" + passenger.getBody().get("id") + "/matches", HttpMethod.GET, null, LIST).getBody();
        assertThat(reverse).extracting(c -> c.get("tripId")).containsExactly(tripId);

        ResponseEntity<Map<String, Object>> match = post("/api/v1/matches", """
                {"tripId": "%s", "demandId": "%s"}""".formatted(tripId, passenger.getBody().get("id")));
        assertThat(match.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(match.getBody()).containsEntry("status", "PROPOSED");
        String matchId = (String) match.getBody().get("id");

        assertThat(post("/api/v1/matches/" + matchId + "/transitions", "{\"to\": \"ACCEPTED\"}").getBody())
                .containsEntry("status", "ACCEPTED");
        assertThat(post("/api/v1/matches/" + matchId + "/transitions", "{\"to\": \"COMPLETED\"}").getBody())
                .containsEntry("status", "COMPLETED");

        ResponseEntity<Map<String, Object>> illegal =
                post("/api/v1/matches/" + matchId + "/transitions", "{\"to\": \"ACCEPTED\"}");
        assertThat(illegal.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(illegal.getBody()).containsEntry("code", "ILLEGAL_TRANSITION");
    }

    @Test
    void inverseDemandForAProspectiveRoute() {
        post("/api/v1/demands", demandJson("{\"type\": \"PASSENGER\", \"seats\": 1}"));
        post("/api/v1/demands", demandJson("{\"type\": \"PARCEL\", \"volumeL\": 10, \"weightKg\": 1, \"fragile\": false}"));

        ResponseEntity<Map<String, Object>> response = post("/api/v1/prospective-trips/demand?sample=1", tripJson(5000));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("passengers", 1).containsEntry("parcels", 1);
        assertThat((List<?>) response.getBody().get("sample")).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trips", Integer.class)).isZero();
    }

    @Test
    void errorsAreProblemDetails() {
        ResponseEntity<Map<String, Object>> tooWide = post("/api/v1/trips", tripJson(20_001));
        assertThat(tooWide.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) tooWide.getBody().get("detail")).contains("detourRadiusM");

        ResponseEntity<Map<String, Object>> missing =
                http.exchange("/api/v1/trips/" + UUID.randomUUID(), HttpMethod.GET, null, OBJECT);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        String tripId = (String) post("/api/v1/trips", tripJson(5000)).getBody().get("id");
        String wrongWay = (String) post("/api/v1/demands", """
                {"requesterId": "%s", "origin": {"lat": %s, "lon": %s}, "destination": {"lat": %s, "lon": %s},
                 "window": {"from": "%s", "to": "%s"}, "load": {"type": "PASSENGER", "seats": 1}}
                """.formatted(UUID.randomUUID(), D.lat(), D.lon(), B.lat(), B.lon(), T0, T0.plusHours(2)))
                .getBody().get("id");
        ResponseEntity<Map<String, Object>> notCandidate = post("/api/v1/matches", """
                {"tripId": "%s", "demandId": "%s"}""".formatted(tripId, wrongWay));
        assertThat(notCandidate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(notCandidate.getBody()).containsEntry("code", "NOT_A_CANDIDATE");
    }
}
