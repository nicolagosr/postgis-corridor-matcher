package dev.corridormatcher;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class CorridorMatcherApplication {

    public static void main(String[] args) {
        SpringApplication.run(CorridorMatcherApplication.class, args);
    }
}
