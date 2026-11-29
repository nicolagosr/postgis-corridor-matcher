package dev.corridormatcher;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A real PostgreSQL 16 + PostGIS 3.4. Never H2: the engine is PostGIS functions,
 * GiST indexes and planner behaviour, none of which an in-memory database has.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    static final DockerImageName POSTGIS = DockerImageName
            .parse("postgis/postgis:16-3.4-alpine")
            .asCompatibleSubstituteFor("postgres");

    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgis() {
        return new PostgreSQLContainer<>(POSTGIS)
                .withDatabaseName("corridor")
                .withUsername("corridor")
                .withPassword("corridor");
    }
}
