package com.musicdata.catalog;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

/** Catalog API (Spring Boot): tracks and artists metadata backed by Cassandra. */
@SpringBootApplication
public class CatalogApplication {

  public static void main(String[] args) {
    ConfigurableApplicationContext app = SpringApplication.run(CatalogApplication.class, args);
    if (app.getEnvironment().matchesProfiles("check")) {
      System.exit(SpringApplication.exit(app)); // the exit code comes from ConsistencyCheck
    }
  }
}
