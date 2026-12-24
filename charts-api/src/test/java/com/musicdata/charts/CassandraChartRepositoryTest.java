package com.musicdata.charts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.datastax.oss.driver.api.core.CqlSession;
import com.musicdata.charts.api.DailyChartEntry;
import com.musicdata.charts.api.DailyTrackStat;
import com.musicdata.charts.db.CassandraChartRepository;
import com.musicdata.charts.db.WindowCount;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/** The three chart queries against a real Cassandra with the schema of the Streaming-Pipeline. */
@Tag("docker")
class CassandraChartRepositoryTest {

  private static final GenericContainer<?> SERVER =
      new GenericContainer<>("cassandra:4.1")
          .withEnv("MAX_HEAP_SIZE", "1G")
          .withEnv("HEAP_NEWSIZE", "256M")
          .withExposedPorts(9042)
          .withCopyFileToContainer(
              MountableFile.forHostPath("../cassandra/analytics-schema.cql"), "/schema.cql")
          .waitingFor(
              Wait.forSuccessfulCommand("cqlsh -f /schema.cql")
                  .withStartupTimeout(Duration.ofMinutes(4)));

  private static final LocalDate DAY = LocalDate.parse("2026-10-13");
  private static CqlSession session;
  private static CassandraChartRepository charts;

  @BeforeAll
  static void start() {
    SERVER.start();
    session =
        CqlSession.builder()
            .addContactPoint(new InetSocketAddress(SERVER.getHost(), SERVER.getMappedPort(9042)))
            .withLocalDatacenter("datacenter1")
            .withKeyspace("music_analytics")
            .build();
    charts = new CassandraChartRepository(session);
  }

  @AfterAll
  static void stop() {
    if (session != null) {
      session.close();
    }
    SERVER.stop();
  }

  @Test
  void windowCountsAreOfOneCountryAndOneWindow() {
    Instant window = Instant.parse("2026-10-13T11:49:00Z");
    String insert =
        "INSERT INTO track_window_counts (country, window_start, track_id, streams, listeners)"
            + " VALUES (?, ?, ?, ?, ?)";
    session.execute(insert, "US", window, "t1", 900L, 700L);
    session.execute(insert, "US", window, "t2", 50L, 40L);
    session.execute(insert, "DE", window, "t3", 1L, 1L);
    session.execute(insert, "US", window.plusSeconds(60), "t4", 1L, 1L);

    assertEquals(
        Set.of(new WindowCount("t1", 900, 700), new WindowCount("t2", 50, 40)),
        Set.copyOf(charts.trackWindowCounts("US", window)));
    assertEquals(List.of(), charts.trackWindowCounts("FR", window));
  }

  @Test
  void theDailyChartIsInOrderOfRank() {
    String insert =
        "INSERT INTO daily_top_tracks (country, event_date, rank, track_id, artist_id, streams)"
            + " VALUES (?, ?, ?, ?, ?, ?)";
    for (int rank : new int[] {3, 1, 2}) {
      session.execute(insert, "US", DAY, rank, "t" + rank, "a1", 100L - rank);
    }
    session.execute(insert, "US", DAY.minusDays(1), 1, "yesterday", "a1", 5L);

    assertEquals(
        List.of(new DailyChartEntry(1, "t1", "a1", 99), new DailyChartEntry(2, "t2", "a1", 98)),
        charts.dailyTopTracks("US", DAY, 2));
  }

  @Test
  void dailyStatsStartOnTheGivenDayNewestFirst() {
    String insert =
        "INSERT INTO daily_track_stats"
            + " (track_id, event_date, streams, unique_listeners, total_ms_played, skip_rate)"
            + " VALUES (?, ?, ?, ?, ?, ?)";
    for (int daysAgo = 0; daysAgo < 4; daysAgo++) {
      session.execute(insert, "t1", DAY.minusDays(daysAgo), 100L + daysAgo, 80L, 9_000_000L, 0.25);
    }
    assertEquals(
        List.of(
            new DailyTrackStat(DAY, 100, 80, 9_000_000, 0.25),
            new DailyTrackStat(DAY.minusDays(1), 101, 80, 9_000_000, 0.25)),
        charts.dailyTrackStats("t1", DAY.minusDays(1)));
  }
}
