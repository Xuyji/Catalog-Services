package com.musicdata.charts;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.dropwizard.configuration.EnvironmentVariableSubstitutor;
import io.dropwizard.configuration.FileConfigurationSourceProvider;
import io.dropwizard.configuration.SubstitutingSourceProvider;
import io.dropwizard.configuration.YamlConfigurationFactory;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.jersey.validation.Validators;
import org.junit.jupiter.api.Test;

class ChartsConfigurationTest {

  @Test
  void shippedConfigFileLoads() throws Exception {
    ChartsConfiguration config =
        new YamlConfigurationFactory<>(
                ChartsConfiguration.class, Validators.newValidator(), Jackson.newObjectMapper(), "dw")
            .build(
                new SubstitutingSourceProvider(
                    new FileConfigurationSourceProvider(),
                    new EnvironmentVariableSubstitutor(false)),
                "config.yml");

    assertNotNull(config.getCassandra());
  }
}
