package dev.corridormatcher.web;

import dev.corridormatcher.matching.MatchCandidate;
import dev.corridormatcher.matching.MatchingEngine;
import dev.corridormatcher.trips.Trip;
import dev.corridormatcher.trips.TripDraft;
import dev.corridormatcher.trips.TripService;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/trips")
class TripController {

    private final TripService trips;
    private final MatchingEngine engine;

    TripController(TripService trips, MatchingEngine engine) {
        this.trips = trips;
        this.engine = engine;
    }

    @PostMapping
    ResponseEntity<Trip> publish(@RequestBody TripDraft draft) {
        Trip trip = trips.publish(draft);
        return ResponseEntity.created(URI.create("/api/v1/trips/" + trip.id())).body(trip);
    }

    @GetMapping("/{id}")
    Trip get(@PathVariable UUID id) {
        return trips.get(id);
    }

    /** Demand this trip can serve, in pickup order. */
    @GetMapping("/{id}/matches")
    List<MatchCandidate> matches(@PathVariable UUID id) {
        trips.get(id);
        return engine.findCandidatesForTrip(id);
    }
}
