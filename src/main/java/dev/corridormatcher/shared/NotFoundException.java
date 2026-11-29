package dev.corridormatcher.shared;

/** Base type for "the resource does not exist". Mapped to HTTP 404. */
public abstract class NotFoundException extends RuntimeException {

    protected NotFoundException(String message) {
        super(message);
    }
}
