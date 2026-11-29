package dev.corridormatcher.shared;

/**
 * Constants shared between Java and the database schema.
 */
public final class SpatialLimits {

    /**
     * Hard ceiling for a trip's detour radius, in metres.
     *
     * <p>This is an indexing decision, not a product one. A GiST index can only
     * prune with a distance known before the scan starts, but the real radius lives
     * in {@code trips.detour_radius_m}. The engine therefore pre-filters with this
     * constant (index-assisted) and refines with the per-row radius. The shortcut is
     * only lossless while no row exceeds the constant, which the
     * {@code detour_radius_within_ceiling} CHECK guarantees.
     *
     * <p>Change it here and in a new migration together. {@code QueryPlanIT} fails
     * the build if the two numbers diverge.
     */
    public static final int MAX_DETOUR_RADIUS_M = 20_000;

    private SpatialLimits() {
    }
}
