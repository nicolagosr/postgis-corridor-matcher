package dev.corridormatcher.routing;

import java.net.http.HttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/** Selects the single {@link Router} bean from {@code corridor.routing.provider}. */
@Configuration(proxyBeanMethods = false)
class RoutingConfiguration {

    private static final Logger log = LoggerFactory.getLogger(RoutingConfiguration.class);

    @Bean
    Router router(RoutingProperties properties, RestClient.Builder restClientBuilder) {
        return switch (properties.provider()) {
            case DETERMINISTIC -> {
                log.info("Routing with DeterministicCorridorRouter (no map data)");
                yield new DeterministicCorridorRouter();
            }
            case OSRM -> {
                RoutingProperties.Osrm osrm = properties.osrm();
                log.info("Routing with OSRM at {}", osrm.baseUrl());
                HttpClient client = HttpClient.newBuilder().connectTimeout(osrm.timeout()).build();
                JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
                factory.setReadTimeout(osrm.timeout());
                yield new OsrmRouter(restClientBuilder.requestFactory(factory).build(), osrm.baseUrl());
            }
        };
    }
}
