package com.hurricache.recipes;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Boot runner for all 28 HurriCache recipes.
 * <p>
 * Usage: {@code mvn spring-boot:run -Dspring-boot.run.arguments="<recipe-id | all>"}
 * or {@code java -jar target/hurricache-recipes-java-examples-1.0-SNAPSHOT.jar <recipe-id | all>}.
 * Configuration via hurricache.* properties (env relaxed binding):
 * HURRICACHE_MODE=standalone|smart, HURRICACHE_ENDPOINT=host:port,
 * HURRICACHE_COORDINATORS=h1:p1,h2:p2, HURRICACHE_TLS_* for TLS.
 */
@SpringBootApplication
public class RecipesApplication {

    public static void main(String[] args) {
        SpringApplication.run(RecipesApplication.class, args);
    }
}
