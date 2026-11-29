package dev.corridormatcher.web;

import dev.corridormatcher.matching.CorridorDemand;
import dev.corridormatcher.matching.MatchingEngine;
import dev.corridormatcher.matching.ProspectiveTrip;
import dev.corridormatcher.routing.Router;
import dev.corridormatcher.trips.TripDraft;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Inverse demand: "if I drove this route, who would I serve?". Takes the same body
 * as publishing a trip and persists nothing.
 */
@RestController
@RequestMapping("/api/v1/prospective-trips")
class ProspectiveTripController {

    private static final int MAX_SAMPLE = 200;

    private final Router router;
    private final MatchingEngine engine;

    ProspectiveTripController(Router router, MatchingEngine engine) {
        this.router = router;
        this.engine = engine;
    }

    @PostMapping("/demand")
    CorridorDemand demand(@RequestBody TripDraft draft,
                          @RequestParam(defaultValue = "20") int sample) {
        ProspectiveTrip trip = ProspectiveTrip.of(draft, router.route(draft.waypoints()));
        return engine.findDemandAlongRoute(trip, Math.min(sample, MAX_SAMPLE));
    }
}
