package dev.corridormatcher.shared;

/**
 * Base type for "the request is well-formed but the current state forbids it".
 * Mapped to HTTP 409. Subclasses carry a stable machine-readable {@link #code()}.
 */
public abstract class ConflictException extends RuntimeException {

    protected ConflictException(String message) {
        super(message);
    }

    public abstract String code();
}
