package dev.corridormatcher.web;

import dev.corridormatcher.matching.Match;
import dev.corridormatcher.matching.MatchService;
import dev.corridormatcher.matching.MatchStatus;
import java.net.URI;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/matches")
class MatchController {

    record ProposeRequest(UUID tripId, UUID demandId) {
        ProposeRequest {
            Objects.requireNonNull(tripId, "tripId is required");
            Objects.requireNonNull(demandId, "demandId is required");
        }
    }

    record TransitionRequest(MatchStatus to) {
        TransitionRequest {
            Objects.requireNonNull(to, "to is required");
        }
    }

    private final MatchService matches;

    MatchController(MatchService matches) {
        this.matches = matches;
    }

    @PostMapping
    ResponseEntity<Match> propose(@RequestBody ProposeRequest request) {
        Match match = matches.propose(request.tripId(), request.demandId());
        return ResponseEntity.created(URI.create("/api/v1/matches/" + match.id())).body(match);
    }

    @GetMapping("/{id}")
    Match get(@PathVariable UUID id) {
        return matches.get(id);
    }

    /** {@code {"to": "ACCEPTED"}}. The state machine lives in {@link MatchStatus}. */
    @PostMapping("/{id}/transitions")
    Match transition(@PathVariable UUID id, @RequestBody TransitionRequest request) {
        return matches.transition(id, request.to());
    }
}
