# ADR 003 — One engine for passengers and parcels: a sealed `Load`

**Status:** Accepted

## Context

A driver going from A to B can carry people, parcels, or both on the same trip. Matching
asks the same question for both (does this trip pass near both ends, in order, in time,
with room?), and only the shape of "room" differs. Two modules ("rides" and
"deliveries") would mean two definitions of "fits". Sooner or later those definitions
drift, and then a parcel matches a trip that a passenger on the same corridor would not.

## Decision

* **One `demands` table** with a `type` discriminator and nullable load columns. The
  `load_matches_type` CHECK enforces that exactly one shape is populated:
  `PASSENGER ⇒ seats_needed ≥ 1, parcel columns NULL`;
  `PARCEL ⇒ volume > 0, weight > 0, fragility NOT NULL, seats NULL`.
* **One `trips` table** with independent capacity dimensions: `seats_total`, and
  `parcel_volume_l` + `parcel_weight_kg` + `accepts_fragile`. NULL parcel capacity means
  "no parcels". `parcel_capacity_all_or_nothing` stops half-specified cargo space from
  silently dropping rows through NULL logic.
* **In Java, a sealed interface** `Load permits PassengerLoad, ParcelLoad`, serialised
  with a `type` property. Pattern-matching `switch` over it is exhaustive, so adding a
  third load type fails compilation at every site that needs a new branch.
* **One predicate** (`MatchingSql.PREDICATES`) with a capacity disjunction, and **one
  occupancy query** that sums seats, volume and weight per segment. Each peaks
  independently.

## Consequences

* A mixed trip (2 seats + 200 L) is a first-class citizen. The tests show a passenger
  and a parcel both accepted on the same trip, consuming independent dimensions.
* Fragility is a vehicle property, not an additive load, so it is checked in the
  predicate and not in occupancy.
* Single-table inheritance costs some nullable columns; the CHECK makes them safe. A
  table per type would need a `UNION` in every matching query and a second set of GiST
  indexes.
* Adding a load type touches four places: the sealed hierarchy, the CHECK, the capacity
  disjunction, and the occupancy sums. That list is documented on `Load`.
