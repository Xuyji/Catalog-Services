package com.musicdata.catalog;

import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import org.springframework.boot.autoconfigure.cassandra.CqlSessionBuilderCustomizer;
import org.springframework.boot.autoconfigure.cassandra.DriverConfigLoaderBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Driver settings and measurements that have no {@code spring.cassandra} property. */
@Configuration
public class CassandraConfig {

  @Bean
  CqlSessionBuilderCustomizer cassandraMetrics() {
    return builder -> builder.addRequestTracker(new CassandraMetrics());
  }

  /**
   * Lets the driver try another node when one fails. Safe for every statement here: writes carry their
   * own timestamp, and repeating an ISRC claim answers with the track that already holds it.
   */
  @Bean
  DriverConfigLoaderBuilderCustomizer retriesAreSafe() {
    return config -> config.withBoolean(DefaultDriverOption.REQUEST_DEFAULT_IDEMPOTENCE, true);
  }
}
