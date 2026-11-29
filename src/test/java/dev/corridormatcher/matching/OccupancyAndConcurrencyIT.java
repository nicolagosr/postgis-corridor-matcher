package dev.corridormatcher.matching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.corridormatcher.IntegrationTest;
import dev.corridormatcher.demands.Demand;
import dev.corridormatcher.shared.ConflictException;
import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.trips.Trip;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class OccupancyAndConcurrencyIT extends IntegrationTest {

    private Match accepted(Trip trip, GeoPoint from, GeoPoint to, int seats) {
        Demand demand = aDemand().from(from).to(to).passengers(seats).publish();
        return matches.transition(matches.propose(trip.id(), demand.id()).id(), MatchStatus.ACCEPTED);
    }

    private Match proposed(Trip trip, GeoPoint from, GeoPoint to, int seats) {
        Demand demand = aDemand().from(from).to(to).passengers(seats).publish();
        return matches.propose(trip.id(), demand.id());
    }

    private Match proposedParcel(Trip trip, GeoPoint from, GeoPoint to, int volumeL, double kg) {
        Demand demand = aDemand().from(from).to(to).parcel(volumeL, kg, false).publish();
        return matches.propose(trip.id(), demand.id());
    }

    private Match accept(Match match) {
        return matches.transition(match.id(), MatchStatus.ACCEPTED);
    }

    @Nested
    @DisplayName("per-segment occupancy")
    class Occupancy {

        @Test
        @DisplayName("disjoint legs share one seat; touching at a stop is not overlapping")
        void disjointLegsFit() {
            Trip oneSeat = aTrip().seats(1).publish();

            Match first = accepted(oneSeat, A, C, 1);
            Match second = accepted(oneSeat, C, E, 1);

            assertThat(first.status()).isEqualTo(MatchStatus.ACCEPTED);
            assertThat(second.status()).isEqualTo(MatchStatus.ACCEPTED);
        }

        @Test
        @DisplayName("overlapping legs that exceed the seats are rejected")
        void overlappingLegsExceed() {
            Trip oneSeat = aTrip().seats(1).publish();
            accepted(oneSeat, A, C, 1);
            Match overlapping = proposed(oneSeat, B, D, 1);

            assertThatThrownBy(() -> accept(overlapping))
                    .isInstanceOf(CapacityExceededException.class)
                    .satisfies(e -> assertThat(((CapacityExceededException) e).dimension()).isEqualTo("seat"));
            assertThat(matches.get(overlapping.id()).status()).isEqualTo(MatchStatus.PROPOSED);
        }

        @Test
        @DisplayName("the peak is found at an interior breakpoint, not only at the pickup")
        void peakInsideTheSegment() {
            Trip twoSeats = aTrip().seats(2).publish();
            accepted(twoSeats, B, D, 1);
            accepted(twoSeats, C, E, 1);
            // A -> E: load is 0 at A, 1 at B, 2 at C. Only checking the pickup would let it in.
            Match whole = proposed(twoSeats, A, E, 1);

            assertThatThrownBy(() -> accept(whole)).isInstanceOf(CapacityExceededException.class);
        }

        @Test
        @DisplayName("multi-seat bookings add up along the segment")
        void multiSeatBookings() {
            Trip threeSeats = aTrip().seats(3).publish();
            accepted(threeSeats, A, D, 2);
            accepted(threeSeats, B, C, 1);
            Match afterC = accepted(threeSeats, C, E, 1);

            assertThat(afterC.status()).isEqualTo(MatchStatus.ACCEPTED);
            assertThatThrownBy(() -> accept(proposed(threeSeats, B, E, 1)))
                    .isInstanceOf(CapacityExceededException.class);
        }

        @Test
        @DisplayName("parcel volume and weight are tracked per segment, like seats")
        void parcelsPerSegment() {
            Trip van = aTrip().seats(0).parcels(100, 50, false).publish();
            accept(proposedParcel(van, A, C, 60, 10));

            assertThatThrownBy(() -> accept(proposedParcel(van, B, D, 50, 10)))
                    .isInstanceOf(CapacityExceededException.class)
                    .satisfies(e -> assertThat(((CapacityExceededException) e).dimension()).isEqualTo("parcel volume"));
            assertThatThrownBy(() -> accept(proposedParcel(van, B, D, 10, 45)))
                    .satisfies(e -> assertThat(((CapacityExceededException) e).dimension()).isEqualTo("parcel weight"));
            assertThat(accept(proposedParcel(van, C, E, 100, 50)).status()).isEqualTo(MatchStatus.ACCEPTED);
        }

        @Test
        @DisplayName("passengers and parcels consume independent dimensions of the same trip")
        void independentDimensions() {
            Trip mixed = aTrip().seats(1).parcels(100, 50, false).publish();
            accepted(mixed, A, E, 1);

            assertThat(accept(proposedParcel(mixed, A, E, 100, 50)).status()).isEqualTo(MatchStatus.ACCEPTED);
        }

        @Test
        @DisplayName("cancelling an accepted match frees its segment")
        void cancellationFreesCapacity() {
            Trip oneSeat = aTrip().seats(1).publish();
            Match blocking = accepted(oneSeat, A, C, 1);
            Match waiting = proposed(oneSeat, B, D, 1);
            assertThatThrownBy(() -> accept(waiting)).isInstanceOf(CapacityExceededException.class);

            matches.transition(blocking.id(), MatchStatus.CANCELLED);

            assertThat(accept(waiting).status()).isEqualTo(MatchStatus.ACCEPTED);
        }
    }

    @Nested
    @DisplayName("state machine")
    class StateMachine {

        @Test
        @DisplayName("terminal states are final and illegal transitions are rejected under the lock")
        void illegalTransitions() {
            Trip trip = aTrip().publish();
            Match match = proposed(trip, B, D, 1);

            assertThatThrownBy(() -> matches.transition(match.id(), MatchStatus.COMPLETED))
                    .isInstanceOf(IllegalTransitionException.class);
            accept(match);
            matches.transition(match.id(), MatchStatus.COMPLETED);
            assertThatThrownBy(() -> matches.transition(match.id(), MatchStatus.CANCELLED))
                    .isInstanceOf(IllegalTransitionException.class);
        }

        @Test
        @DisplayName("a pair can only have one live match, but can be re-proposed after a rejection")
        void oneLiveMatchPerPair() {
            Trip trip = aTrip().publish();
            Demand demand = aDemand().publish();
            Match first = matches.propose(trip.id(), demand.id());

            assertThatThrownBy(() -> matches.propose(trip.id(), demand.id()))
                    .isInstanceOf(MatchAlreadyLiveException.class);
            matches.transition(first.id(), MatchStatus.REJECTED);
            assertThat(matches.propose(trip.id(), demand.id()).status()).isEqualTo(MatchStatus.PROPOSED);
        }

        @Test
        @DisplayName("proposals are re-validated with the engine predicate")
        void proposalMustBeACandidate() {
            Trip trip = aTrip().publish();
            Demand wrongWay = aDemand().from(D).to(B).publish();

            assertThatThrownBy(() -> matches.propose(trip.id(), wrongWay.id()))
                    .isInstanceOf(NotACandidateException.class);
        }

        @Test
        @DisplayName("a demand withdrawn after the proposal cannot be accepted")
        void withdrawnBeforeAcceptance() {
            Trip trip = aTrip().publish();
            Demand demand = aDemand().publish();
            Match match = matches.propose(trip.id(), demand.id());
            demands.withdraw(demand.id());

            assertThatThrownBy(() -> accept(match)).isInstanceOf(DemandUnavailableException.class);
        }
    }

    @Nested
    @DisplayName("concurrency")
    class Concurrency {

        private static final int TIMEOUT_S = 60;

        /** Runs every task at the same instant and classifies each outcome. */
        private Map<String, Integer> race(List<Callable<?>> tasks) throws Exception {
            CountDownLatch ready = new CountDownLatch(tasks.size());
            CountDownLatch go = new CountDownLatch(1);
            Map<String, Integer> outcomes = new ConcurrentHashMap<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
                List<Future<?>> futures = new ArrayList<>();
                for (Callable<?> task : tasks) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        String outcome;
                        try {
                            task.call();
                            outcome = "OK";
                        } catch (ConflictException e) {
                            outcome = e.code();
                        } catch (Exception e) {
                            // Deadlocks surface here as DeadlockLoserDataAccessException /
                            // CannotAcquireLockException: any of them fails the test.
                            outcome = e.getClass().getSimpleName() + ": " + e.getMessage();
                        }
                        outcomes.merge(outcome, 1, Integer::sum);
                        return null;
                    }));
                }
                assertThat(ready.await(TIMEOUT_S, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                for (Future<?> f : futures) {
                    f.get(TIMEOUT_S, TimeUnit.SECONDS);
                }
            }
            return outcomes;
        }

        @Test
        @DisplayName("N concurrent acceptances on one trip never oversell its seats")
        void concurrentAcceptsOnOneTrip() throws Exception {
            Trip threeSeats = aTrip().seats(3).publish();
            List<Callable<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                Match m = proposed(threeSeats, A, E, 1);
                tasks.add(() -> accept(m));
            }

            Map<String, Integer> outcomes = race(tasks);

            assertThat(outcomes).containsOnlyKeys("OK", "CAPACITY_EXCEEDED");
            assertThat(outcomes.get("OK")).isEqualTo(3);
            assertThat(countAccepted(threeSeats.id())).isEqualTo(3);
        }

        @Test
        @DisplayName("the same demand accepted on several trips at once is committed exactly once")
        void sameDemandOnManyTrips() throws Exception {
            Demand demand = aDemand().publish();
            List<Callable<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                Match m = matches.propose(aTrip().publish().id(), demand.id());
                tasks.add(() -> accept(m));
            }

            Map<String, Integer> outcomes = race(tasks);

            assertThat(outcomes).containsOnlyKeys("OK", "DEMAND_UNAVAILABLE");
            assertThat(outcomes.get("OK")).isEqualTo(1);
        }

        @Test
        @DisplayName("cross-trip contention: shuffled accept/cancel storms finish without deadlocks")
        void noDeadlocksUnderContention() throws Exception {
            List<Trip> tripsUnderTest = List.of(
                    aTrip().seats(3).publish(), aTrip().seats(3).publish(), aTrip().seats(3).publish());
            List<Callable<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                Demand demand = aDemand().from(i % 2 == 0 ? A : B).to(i % 3 == 0 ? D : E).publish();
                for (Trip trip : tripsUnderTest) {
                    Match m = matches.propose(trip.id(), demand.id());
                    tasks.add(() -> accept(m));
                    tasks.add(() -> matches.transition(m.id(), MatchStatus.CANCELLED));
                }
            }
            Collections.shuffle(tasks, new Random(11));

            Map<String, Integer> outcomes = race(tasks);

            // Which conflicts occur depends on the interleaving; what may NOT occur is
            // anything outside the domain vocabulary (a deadlock, a lock timeout).
            assertThat(outcomes.keySet()).isSubsetOf(
                    "OK", "CAPACITY_EXCEEDED", "DEMAND_UNAVAILABLE", "ILLEGAL_TRANSITION");
            assertThat(outcomes).containsKey("OK");
            // Invariants after the storm: no demand served twice, no trip oversold.
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM (SELECT demand_id FROM matches WHERE status = 'ACCEPTED'
                                          GROUP BY demand_id HAVING count(*) > 1) x
                    """, Integer.class)).isZero();
            for (Trip trip : tripsUnderTest) {
                assertThat(countAccepted(trip.id())).isLessThanOrEqualTo(3);
            }
        }

        @Test
        @DisplayName("withdraw racing accept leaves exactly one of them applied")
        void withdrawRacingAccept() throws Exception {
            for (int round = 0; round < 8; round++) {
                Trip trip = aTrip().publish();
                Demand demand = aDemand().publish();
                Match m = matches.propose(trip.id(), demand.id());

                Map<String, Integer> outcomes = race(List.of(
                        () -> accept(m),
                        () -> demands.withdraw(demand.id())));

                assertThat(outcomes.get("OK")).isEqualTo(1);
                boolean acceptedWon = matches.get(m.id()).status() == MatchStatus.ACCEPTED;
                boolean withdrawnWon = "WITHDRAWN".equals(demands.get(demand.id()).status().name());
                assertThat(acceptedWon).isNotEqualTo(withdrawnWon);
            }
        }
    }

    private int countAccepted(UUID tripId) {
        return jdbc.queryForObject("SELECT count(*) FROM matches WHERE trip_id = ? AND status = 'ACCEPTED'",
                Integer.class, tripId);
    }
}
