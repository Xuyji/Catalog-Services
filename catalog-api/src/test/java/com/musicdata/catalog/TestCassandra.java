package com.musicdata.catalog;

import java.time.Duration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/** One Cassandra in Docker, with the real schema, for all tests of a run. It is removed at the end. */
public final class TestCassandra
    implements ApplicationContextInitializer<ConfigurableApplicationContext> {

  private static final GenericContainer<?> SERVER =
      new GenericContainer<>("cassandra:4.1")
          .withEnv("MAX_HEAP_SIZE", "1G")
          .withEnv("HEAP_NEWSIZE", "256M")
          .withExposedPorts(9042)
          .withCopyFileToContainer(
              MountableFile.forHostPath("../cassandra/catalog-schema.cql"), "/schema.cql")
          // Works as soon as Cassandra does, and repeating it changes nothing
          .waitingFor(
              Wait.forSuccessfulCommand("cqlsh -f /schema.cql")
                  .withStartupTimeout(Duration.ofMinutes(4)));

  @Override
  public void initialize(ConfigurableApplicationContext context) {
    SERVER.start(); // does nothing if it is running
    TestPropertyValues.of(
            "spring.cassandra.contact-points=" + SERVER.getHost() + ":" + SERVER.getMappedPort(9042))
        .applyTo(context);
  }

  /** Cassandra stops answering, but connections stay open: what an overloaded node looks like. */
  public static void pause() {
    DockerClientFactory.instance().client().pauseContainerCmd(SERVER.getContainerId()).exec();
  }

  public static void unpause() {
    DockerClientFactory.instance().client().unpauseContainerCmd(SERVER.getContainerId()).exec();
  }
}
