package dev.corridormatcher.demands;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * What a demand needs carried. Sealed: the compiler, the JSON contract and the
 * {@code load_matches_type} CHECK all agree that there are exactly two shapes.
 *
 * <p>Passengers and parcels are the same entity with a different payload, not two
 * modules. Adding a third load type means extending this hierarchy, the CHECK, the
 * capacity predicate in {@code MatchingSql} and the occupancy query, and the
 * compiler will point at every {@code switch} that needs a new branch.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = PassengerLoad.class, name = "PASSENGER"),
        @JsonSubTypes.Type(value = ParcelLoad.class, name = "PARCEL")
})
public sealed interface Load permits PassengerLoad, ParcelLoad {

    DemandType type();
}
