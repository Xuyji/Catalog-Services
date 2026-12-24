package com.musicdata.catalog.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.config.DriverExecutionProfile;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.datastax.oss.driver.api.core.cql.Statement;
import com.datastax.oss.driver.api.core.metadata.Node;
import com.datastax.oss.driver.api.core.session.Request;
import com.datastax.oss.driver.api.core.tracker.RequestTracker;
import com.musicdata.catalog.TestCassandra;
import com.musicdata.catalog.model.Artist;
import com.musicdata.catalog.model.ArtistRowByTrack;
import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByArtist;
import com.musicdata.catalog.model.TrackByIsrc;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.cassandra.CqlSessionBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.test.context.ContextConfiguration;

/**
 * How the catalog uses Cassandra: how many requests, and of which kind. Times differ from machine to
 * machine, but these numbers do not, so a slower access pattern fails here. <b>Empties the catalog
 * tables.</b> Run it with {@code ./gradlew integrationTest}.
 */
@SpringBootTest(properties = "spring.cassandra.request.timeout=20s")
@ContextConfiguration(initializers = TestCassandra.class)
@Tag("docker")
class DatabaseUseTest {

  private static final Instant MONDAY = Instant.parse("2026-11-02T10:00:00Z");
  private static final Instant TUESDAY = Instant.parse("2026-11-03T10:00:00Z");

  /** Every request that the driver finished. */
  private static final List<Request> REQUESTS = new CopyOnWriteArrayList<>();

  @TestConfiguration
  static class RecordRequests {
    @Bean
    CqlSessionBuilderCustomizer recorder() {
      return builder ->
          builder.addRequestTracker(
              new RequestTracker() {
                @Override
                public void onSuccess(
                    Request request, long nanos, DriverExecutionProfile p, Node node, String log) {
                  REQUESTS.add(request);
                }

                @Override
                public void close() {}
              });
    }
  }

  @Autowired CatalogService catalog;
  @Autowired CassandraOperations cassandra;
  @Autowired CqlSession session;

  /**
   * All requests so far. The driver answers first and records after that, on the one thread of its
   * connection. So once a marker sent now is recorded, everything before it is too.
   */
  private List<Request> requests() {
    Request marker = SimpleStatement.newInstance("SELECT key FROM system.local");
    session.execute((Statement<?>) marker);
    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () -> {
          while (REQUESTS.stream().noneMatch(r -> r == marker)) {
            Thread.sleep(1);
          }
        });
    return REQUESTS.stream().filter(r -> r != marker).toList();
  }

  @BeforeEach
  @AfterEach
  void emptyTheCatalog() {
    for (Class<?> table :
        List.of(
            Track.class, TrackByArtist.class, TrackByIsrc.class, ArtistRowByTrack.class, Artist.class)) {
      cassandra.truncate(table);
    }
    requests();
    REQUESTS.clear();
  }

  @Test
  void aNewTrackTakesFiveRequests() {
    // Read the track, claim the ISRC, write the batch, read the result and its artist rows
    deliver(track("t1", 1, "Song"), MONDAY);
    List<Request> requests = requests();
    assertEquals(5, requests.size(), requests::toString);
  }

  @Test
  void everyStatementIsPrepared() {
    deliver(track("t1", 1, "Song"), MONDAY);
    deliver(track("t1", 1, "Song 2"), TUESDAY);
    catalog.upsertTrack(track("t1", 2, "Song 3"));
    catalog.getTrack("t1");
    catalog.getArtist("a1");
    catalog.tracksByArtist("a1", 10);
    catalog.tracksByArtistAfter("a1", LocalDate.parse("2026-09-01"), "t0", 10);

    List<Statement<?>> statements = new ArrayList<>();
    for (Request request : requests()) {
      if (request instanceof BatchStatement batch) {
        batch.forEach(statements::add);
      } else {
        statements.add((Statement<?>) request);
      }
    }
    List<String> parsedEveryTime =
        statements.stream()
            .filter(s -> !(s instanceof BoundStatement))
            .map(Object::toString)
            .distinct()
            .toList();
    assertEquals(List.of(), parsedEveryTime);
  }

  @Test
  void everyRequestIsTimedByKind() {
    deliver(track("t1", 1, "Song"), MONDAY);
    requests();
    for (String kind : List.of("read", "transaction", "batch")) {
      assertTrue(
          Metrics.timer("cassandra.requests", "kind", kind, "outcome", "success").count() > 0, kind);
    }
  }

  @Test
  void aBatchHoldsOneTrackOnly() {
    for (int n = 0; n < 20; n++) {
      deliver(track("t" + n, n, "Song"), MONDAY);
    }
    List<Integer> sizes =
        requests().stream()
            .filter(BatchStatement.class::isInstance)
            .map(b -> ((BatchStatement) b).size())
            .toList();
    assertEquals(20, sizes.size());
    assertTrue(sizes.stream().allMatch(size -> size == 4), sizes::toString);
  }

  @Test
  void aCorrectionCanRemoveTheAlbumAndGenres() {
    Track before = track("t1", 1, "Song");
    deliver(before, MONDAY);
    Track after =
        new Track(
            "t1", before.isrc(), "Song", "a1", null, 1000, before.releaseDate(), Set.of(), false);
    deliver(after, TUESDAY);
    Track stored = cassandra.selectOneById("t1", Track.class);
    assertEquals(null, stored.albumId());
    assertTrue(stored.genres() == null || stored.genres().isEmpty(), stored::toString);
  }

  @Test
  void theLargestAllowedTrackFitsInABatch() {
    // Cassandra refuses batches over 50 KB. The longest texts in a 3-byte script:
    Set<String> genres = new HashSet<>();
    for (int n = 0; n < 20; n++) {
      genres.add("%02d".formatted(n) + "\u97f3".repeat(98));
    }
    LocalDate day = LocalDate.parse("2026-09-01");
    String key = "\u97f3".repeat(255);
    Track largest = new Track(key, "QZABC0000001", "\u97f3".repeat(500), key, key, 1000, day, genres, true);
    deliver(largest, MONDAY);
    assertEquals(largest, cassandra.selectOneById(key, Track.class));
  }

  @Test
  void pagesListEveryTrackOnceInOrder() {
    // Several tracks share a day, so pages end in the middle of a day, at its end and at the very end
    for (int n = 0; n < 12; n++) {
      Track t = track("t%02d".formatted(n), n, "Song");
      deliver(
          new Track(
              t.trackId(), t.isrc(), t.title(), "a1", null, 1000,
              t.releaseDate().plusDays(n / 5), Set.of(), false),
          MONDAY);
    }
    List<TrackByArtist> all = catalog.tracksByArtist("a1", 500);
    assertEquals(12, all.size());
    for (int limit = 1; limit <= 13; limit++) {
      List<TrackByArtist> walked = new ArrayList<>();
      List<TrackByArtist> page = catalog.tracksByArtist("a1", limit);
      while (!page.isEmpty()) {
        walked.addAll(page);
        TrackByArtist last = page.get(page.size() - 1);
        page = catalog.tracksByArtistAfter("a1", last.releaseDate(), last.trackId(), limit);
      }
      assertEquals(all, walked, "pages of " + limit);
    }
  }

  private void deliver(Track track, Instant deliveredAt) {
    assertEquals(
        ImportResult.Status.IMPORTED,
        catalog.importTrack(track, "Artist", deliveredAt).status());
  }

  private static Track track(String id, int number, String title) {
    return new Track(
        id,
        "QZABC%07d".formatted(number),
        title,
        "a1",
        "album",
        1000,
        LocalDate.parse("2026-09-01"),
        Set.of("pop"),
        false);
  }
}
