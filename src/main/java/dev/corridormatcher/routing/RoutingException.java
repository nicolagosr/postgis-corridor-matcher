package dev.corridormatcher.routing;

/** No route could be produced. Mapped to HTTP 422 (bad waypoints) or 503 (backend down). */
public class RoutingException extends RuntimeException {

    private final boolean backendUnavailable;

    public RoutingException(String message, boolean backendUnavailable, Throwable cause) {
        super(message, cause);
        this.backendUnavailable = backendUnavailable;
    }

    public boolean backendUnavailable() {
        return backendUnavailable;
    }
}
