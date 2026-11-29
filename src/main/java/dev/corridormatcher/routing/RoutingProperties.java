package dev.corridormatcher.routing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("corridor.routing")
public record RoutingProperties(
        @DefaultValue("deterministic") Provider provider,
        @DefaultValue Osrm osrm) {

    public enum Provider { DETERMINISTIC, OSRM }

    public record Osrm(
            @DefaultValue("http://localhost:5000") String baseUrl,
            @DefaultValue("5s") Duration timeout) {
    }
}
