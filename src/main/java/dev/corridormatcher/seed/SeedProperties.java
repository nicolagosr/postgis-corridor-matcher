package dev.corridormatcher.seed;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("corridor.seed")
public record SeedProperties(
        @DefaultValue("false") boolean endpointEnabled,
        @DefaultValue("false") boolean onStartup,
        @DefaultValue("50000") int trips,
        @DefaultValue("50000") int demands,
        @DefaultValue("42") long randomSeed) {
}
