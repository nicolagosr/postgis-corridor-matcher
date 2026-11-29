package dev.corridormatcher.matching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.corridormatcher.IntegrationTest;
import dev.corridormatcher.demands.Demand;
import dev.corridormatcher.demands.DemandType;
import dev.corridormatcher.routing.Router;
import dev.corridormatcher.shared.GeoPoint;
import dev.corridormatcher.shared.TimeWindow;
import dev.corridormatcher.trips.Trip;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class MatchingEngineIT extends IntegrationTest {

    @Autowired
    Router router;

    private Set<UUID> candidateIds(Trip trip) {
        return engine.findCandidatesForTrip(trip.id()).stream()
                .map(MatchCandidate::demandId)
                .collect(Collectors.toSet());
    }

    @Nested
    @DisplayName("geometry")
    class Geometry {

        @Test
        @DisplayName("a demand on the corridor, in the direction of travel, matches with exact fractions")
        void sameDirectionOnTheRoute() {
            Trip trip = aTrip().publish();
            Demand demand = aDemand().from(B).to(D).publish();

            List<MatchCandidate> candidates = engine.findCandidatesForTrip(trip.id());

            assertThat(candidates).singleElement().satisfies(c -> {
                assertThat(c.demandId()).isEqualTo(demand.id());
                assertThat(c.demandType()).isEqualTo(DemandType.PASSENGER);
                assertThat(c.pickupFraction()).isCloseTo(0.25, within(1e-6));
                assertThat(c.dropoffFraction()).isCloseTo(0.75, within(1e-6));
                assertThat(c.pickupDetourM()).isLessThanOrEqualTo(1);
                assertThat(c.dropoffDetourM()).isLessThanOrEqualTo(1);
            });
        }

        @Test
        @DisplayName("the opposite direction on the same road is discarded")
        void oppositeDirectionIsDiscarded() {
            Trip trip = aTrip().publish();
            aDemand().from(D).to(B).publish();

            assertThat(engine.findCandidatesForTrip(trip.id())).isEmpty();
        }

        @Test
        @DisplayName("the detour radius is measured in metres on geography, per trip")
        void radiusIsGeodesicMetres() {
            Trip trip = aTrip().radius(5_000).publish();
            Demand inside = aDemand().from(north(B, 4_000)).to(D).publish();
            aDemand().from(north(B, 6_000)).to(D).publish();
            aDemand().from(B).to(north(D, 6_000)).publish();

            assertThat(candidateIds(trip)).containsExactly(inside.id());
            assertThat(engine.findCandidatesForTrip(trip.id()).getFirst().pickupDetourM())
                    .isBetween(3_990, 4_010);
        }

        @Test
        @DisplayName("a wider radius on another trip picks up what a narrow one does not")
        void radiusIsPerTripNotGlobal() {
            Trip narrow = aTrip().radius(2_000).publish();
            Trip wide = aTrip().radius(15_000).publish();
            Demand far = aDemand().from(north(B, 12_000)).to(D).publish();

            assertThat(candidateIds(narrow)).isEmpty();
            assertThat(candidateIds(wide)).containsExactly(far.id());
        }

        @Test
        @DisplayName("direction is evaluated along the polyline, not as the crow flies")
        void directionFollowsTheBentPolyline() {
            // A -> C (east), then north 11 km: an L-shaped route.
            GeoPoint corner = C;
            GeoPoint top = new GeoPoint(LAT + 0.10, C.lon());
            Trip trip = aTrip().via(A, corner, top).radius(2_000).publish();
            GeoPoint onSecondLeg = new GeoPoint(LAT + 0.05, C.lon());

            Demand forward = aDemand().from(B).to(onSecondLeg).publish();
            aDemand().from(onSecondLeg).to(B).publish();

            List<MatchCandidate> candidates = engine.findCandidatesForTrip(trip.id());
            assertThat(candidates).extracting(MatchCandidate::demandId).containsExactly(forward.id());
            assertThat(candidates.getFirst().pickupFraction())
                    .isLessThan(candidates.getFirst().dropoffFraction());
        }

        @Test
        @DisplayName("candidates come back in pickup order along the route")
        void orderedByPickupFraction() {
            Trip trip = aTrip().publish();
            Demand third = aDemand().from(D).to(E).publish();
            Demand first = aDemand().from(A).to(C).publish();
            Demand second = aDemand().from(B).to(E).publish();

            assertThat(engine.findCandidatesForTrip(trip.id()))
                    .extracting(MatchCandidate::demandId)
                    .containsExactly(first.id(), second.id(), third.id());
        }
    }

    @Nested
    @DisplayName("time")
    class Time {

        @Test
        @DisplayName("disjoint windows never match; any overlap does")
        void windowsMustOverlap() {
            Trip trip = aTrip().window(windowOf(T0, 2)).publish();
            aDemand().window(windowOf(T0.plusHours(2), 2)).publish();   // [T0+2, T0+4): touches, half-open
            aDemand().window(windowOf(T0.minusHours(5), 3)).publish();  // ends before
            Demand overlapping = aDemand().window(windowOf(T0.plusHours(1), 3)).publish();

            assertThat(candidateIds(trip)).containsExactly(overlapping.id());
        }

        @Test
        @DisplayName("an expired demand is not available even if the windows overlap")
        void expiredDemandIsNotAvailable() {
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            Trip trip = aTrip().window(windowOf(now.minusHours(1), 4)).publish();
            // [now-3h, now-30m) overlaps the trip window but ended well before now(),
            // with margin for clock skew between the JVM and the database container.
            aDemand().window(new TimeWindow(now.minusHours(3), now.minusMinutes(30))).publish();

            assertThat(engine.findCandidatesForTrip(trip.id())).isEmpty();
        }
    }

    @Nested
    @DisplayName("capacity")
    class Capacity {

        @Test
        @DisplayName("passengers: seats needed must fit in the empty vehicle")
        void seats() {
            Trip twoSeats = aTrip().seats(2).publish();
            Trip threeSeats = aTrip().seats(3).publish();
            Demand group = aDemand().passengers(3).publish();

            assertThat(candidateIds(twoSeats)).isEmpty();
            assertThat(candidateIds(threeSeats)).containsExactly(group.id());
        }

        @Test
        @DisplayName("parcels: volume, weight and fragility are all enforced")
        void parcels() {
            Trip van = aTrip().seats(0).parcels(100, 40, false).publish();
            Demand fits = aDemand().parcel(100, 40, false).publish();
            aDemand().parcel(101, 10, false).publish();   // too big
            aDemand().parcel(10, 40.01, false).publish();  // too heavy
            aDemand().parcel(10, 1, true).publish();       // fragile, van does not accept

            assertThat(candidateIds(van)).containsExactly(fits.id());
        }

        @Test
        @DisplayName("parcels: a trip that accepts fragile cargo takes fragile parcels")
        void fragileAccepted() {
            Trip careful = aTrip().seats(0).parcels(100, 40, true).publish();
            Demand fragile = aDemand().parcel(10, 1, true).publish();

            assertThat(candidateIds(careful)).containsExactly(fragile.id());
        }

        @Test
        @DisplayName("a passenger-only trip never receives parcels, and vice versa")
        void loadTypeMustBeCarried() {
            Trip car = aTrip().seats(4).publish();
            Trip van = aTrip().seats(0).parcels(500, 200, true).publish();
            Demand passenger = aDemand().passengers(1).publish();
            Demand parcel = aDemand().parcel(10, 1, false).publish();

            assertThat(candidateIds(car)).containsExactly(passenger.id());
            assertThat(candidateIds(van)).containsExactly(parcel.id());
        }

        @Test
        @DisplayName("one trip can carry passengers and parcels: one engine, two loads")
        void mixedTrip() {
            Trip mixed = aTrip().seats(2).parcels(200, 50, false).publish();
            Demand passenger = aDemand().passengers(2).publish();
            Demand parcel = aDemand().parcel(150, 20, false).publish();

            assertThat(candidateIds(mixed)).containsExactlyInAnyOrder(passenger.id(), parcel.id());
        }
    }

    @Nested
    @DisplayName("availability")
    class Availability {

        @Test
        @DisplayName("a driver never matches their own demand")
        void ownDemandExcluded() {
            UUID person = UUID.randomUUID();
            Trip trip = aTrip().driver(person).publish();
            aDemand().requester(person).publish();

            assertThat(engine.findCandidatesForTrip(trip.id())).isEmpty();
        }

        @Test
        @DisplayName("a demand committed to one trip disappears from every other trip")
        void committedDemandDisappears() {
            Trip first = aTrip().publish();
            Trip second = aTrip().publish();
            Demand demand = aDemand().publish();

            Match match = matches.propose(first.id(), demand.id());
            assertThat(candidateIds(second)).containsExactly(demand.id()); // a proposal holds nothing
            matches.transition(match.id(), MatchStatus.ACCEPTED);

            assertThat(candidateIds(second)).isEmpty();
            assertThat(engine.findTripsForDemand(demand.id())).isEmpty();
        }

        @Test
        @DisplayName("a withdrawn demand is no longer a candidate")
        void withdrawnDemandDisappears() {
            Trip trip = aTrip().publish();
            Demand demand = aDemand().publish();

            demands.withdraw(demand.id());

            assertThat(engine.findCandidatesForTrip(trip.id())).isEmpty();
        }
    }

    @Nested
    @DisplayName("symmetry")
    class Symmetry {

        @Test
        @DisplayName("searching by trip and by demand yields exactly the same pairs and metrics")
        void byTripEqualsByDemand() {
            Random random = new Random(7);
            List<Trip> published = List.of(
                    aTrip().publish(),                                             // east-bound
                    aTrip().via(E, A).radius(3_000).publish(),                     // west-bound
                    aTrip().via(A, C, new GeoPoint(LAT + 0.10, C.lon())).publish(), // L-shaped
                    aTrip().via(B, D).seats(1).parcels(50, 10, true).radius(8_000).publish(),
                    aTrip().via(A, E).window(windowOf(T0.plusHours(6), 2)).publish());
            List<Demand> published2 = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                GeoPoint from = new GeoPoint(LAT + (random.nextDouble() - 0.5) * 0.12,
                        151.0 + random.nextDouble() * 0.2);
                GeoPoint to = new GeoPoint(LAT + (random.nextDouble() - 0.5) * 0.12,
                        151.0 + random.nextDouble() * 0.2);
                DemandBuilder builder = aDemand().from(from).to(to)
                        .window(windowOf(T0.plusHours(random.nextInt(8)), 1 + random.nextInt(2)));
                if (random.nextBoolean()) {
                    builder.passengers(1 + random.nextInt(4));
                } else {
                    builder.parcel(5 + random.nextInt(80), 1 + random.nextInt(20), random.nextBoolean());
                }
                published2.add(builder.publish());
            }

            Set<MatchCandidate> byTrip = new HashSet<>();
            published.forEach(t -> byTrip.addAll(engine.findCandidatesForTrip(t.id())));
            Set<MatchCandidate> byDemand = new HashSet<>();
            published2.forEach(d -> byDemand.addAll(engine.findTripsForDemand(d.id())));

            // Non-trivial: the dataset must exercise both inclusion and exclusion.
            assertThat(byTrip).hasSizeGreaterThan(5);
            assertThat(byTrip.size()).isLessThan(published.size() * published2.size() / 2);
            assertThat(byDemand).isEqualTo(byTrip);
            byTrip.forEach(c -> assertThat(engine.evaluate(c.tripId(), c.demandId())).contains(c));
        }
    }

    @Nested
    @DisplayName("inverse demand")
    class InverseDemand {

        @Test
        @DisplayName("a prospective trip sees exactly what the same trip sees once published")
        void prospectiveEqualsPublished() {
            UUID driver = UUID.randomUUID();
            aDemand().from(A).to(C).passengers(1).publish();
            aDemand().from(B).to(E).passengers(2).publish();
            aDemand().from(C).to(D).parcel(20, 5, false).publish();
            aDemand().from(D).to(B).passengers(1).publish();           // wrong way
            aDemand().from(north(B, 9_000)).to(D).publish();           // too far
            aDemand().requester(driver).from(A).to(E).publish();       // the driver's own

            TripBuilder prospective = aTrip().driver(driver).seats(3).parcels(100, 30, false);
            CorridorDemand corridor = engine.findDemandAlongRoute(
                    ProspectiveTrip.of(prospective.draft(), router.route(prospective.draft().waypoints())), 10);

            assertThat(corridor.passengers()).isEqualTo(2);
            assertThat(corridor.parcels()).isEqualTo(1);
            assertThat(corridor.total()).isEqualTo(3);
            assertThat(corridor.sample()).allSatisfy(c -> assertThat(c.tripId()).isNull());

            Trip published = prospective.publish();
            List<MatchCandidate> real = engine.findCandidatesForTrip(published.id());
            assertThat(corridor.sample())
                    .extracting(c -> new MatchCandidate(published.id(), c.demandId(), c.demandType(),
                            c.pickupDetourM(), c.dropoffDetourM(), c.pickupFraction(), c.dropoffFraction()))
                    .containsExactlyElementsOf(real);
        }

        @Test
        @DisplayName("the sample is capped but the counts are not")
        void sampleIsCapped() {
            for (int i = 0; i < 5; i++) {
                aDemand().publish();
            }
            TripBuilder prospective = aTrip();
            CorridorDemand corridor = engine.findDemandAlongRoute(
                    ProspectiveTrip.of(prospective.draft(), router.route(prospective.draft().waypoints())), 2);

            assertThat(corridor.total()).isEqualTo(5);
            assertThat(corridor.sample()).hasSize(2);
        }
    }
}
