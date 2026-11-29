package dev.corridormatcher.demands;

/**
 * Lifecycle of a demand. Note there is no MATCHED status: whether a demand is
 * served is derived from {@code matches}, so there is a single source of truth and
 * nothing to keep in sync. See the {@code available_demands} view.
 */
public enum DemandStatus {
    OPEN,
    WITHDRAWN,
    EXPIRED
}
