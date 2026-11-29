package dev.corridormatcher.web;

import dev.corridormatcher.demands.Demand;
import dev.corridormatcher.demands.DemandDraft;
import dev.corridormatcher.demands.DemandService;
import dev.corridormatcher.matching.MatchCandidate;
import dev.corridormatcher.matching.MatchingEngine;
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
@RequestMapping("/api/v1/demands")
class DemandController {

    private final DemandService demands;
    private final MatchingEngine engine;

    DemandController(DemandService demands, MatchingEngine engine) {
        this.demands = demands;
        this.engine = engine;
    }

    @PostMapping
    ResponseEntity<Demand> publish(@RequestBody DemandDraft draft) {
        Demand demand = demands.publish(draft);
        return ResponseEntity.created(URI.create("/api/v1/demands/" + demand.id())).body(demand);
    }

    @GetMapping("/{id}")
    Demand get(@PathVariable UUID id) {
        return demands.get(id);
    }

    /** Trips that can serve this demand, least detour first. */
    @GetMapping("/{id}/matches")
    List<MatchCandidate> matches(@PathVariable UUID id) {
        demands.get(id);
        return engine.findTripsForDemand(id);
    }

    @PostMapping("/{id}/withdraw")
    Demand withdraw(@PathVariable UUID id) {
        return demands.withdraw(id);
    }
}
