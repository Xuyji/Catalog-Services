package com.musicdata.catalog.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.musicdata.catalog.TestCassandra;
import com.musicdata.catalog.model.Artist;
import com.musicdata.catalog.model.ArtistRowByTrack;
import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByArtist;
import com.musicdata.catalog.model.TrackByIsrc;
import com.musicdata.catalog.repository.TrackByIsrcRepository;
import com.musicdata.catalog.repository.TrackRepository;
import com.musicdata.catalog.service.ImportResult.Status;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.InsertOptions;
import org.springframework.test.context.ContextConfiguration;

/**
 * What the catalog guarantees, against a real Cassandra. Run it with {@code ./gradlew integrationTest}.
 */
@SpringBootTest(properties = "spring.cassandra.request.timeout=20s")
@ContextConfiguration(initializers = TestCassandra.class)
@Tag("docker")
class CatalogCassandraTest {

  private static final String ISRC = "USRC17607839";
  private static final String OTHER_ISRC = "GBAYE0601498";
  private static final Instant MONDAY = Instant.parse("2026-11-02T10:00:00Z");
  private static final Instant TUESDAY = Instant.parse("2026-11-03T10:00:00Z");
  private static final Instant WEDNESDAY = Instant.parse("2026-11-04T10:00:00Z");
  private static final int WRITERS = 8;

  @Autowired CatalogService catalog;
  @Autowired CassandraOperations cassandra;
  @Autowired TrackRepository tracks;
  @Autowired TrackByIsrcRepository tracksByIsrc;

  @BeforeEach
  @AfterEach
  void emptyTheCatalog() {
    for (Class<?> table :
        List.of(
            Track.class, TrackByArtist.class, TrackByIsrc.class, ArtistRowByTrack.class, Artist.class)) {
      cassandra.truncate(table);
    }
  }

  @Test
  void importingTheSameDeliveryAgainChangesNothing() throws Exception {
    Track track = track("t1", ISRC, "Song", "a1");
    assertEquals(Status.IMPORTED, deliver(track, MONDAY));
    assertEquals(Status.IMPORTED, deliver(track, MONDAY));
    assertStored(track);
  }

  @Test
  void aCorrectionReplacesTheTrackAndMovesItToTheRightArtist() throws Exception {
    deliver(track("t1", ISRC, "Sogn", "a1"), MONDAY);
    Track corrected = track("t1", ISRC, "Song", "a2");
    assertEquals(Status.IMPORTED, deliver(corrected, TUESDAY));
    assertStored(corrected);
    // And back again, which writes a row where one was deleted.
    Track back = track("t1", ISRC, "Song", "a1");
    deliver(back, WEDNESDAY);
    assertStored(back);
  }

  @Test
  void anOlderDeliveryArrivingLateChangesNothing() throws Exception {
    Track newer = track("t1", ISRC, "New", "a1");
    catalog.importTrack(newer, "New Name", TUESDAY);
    assertEquals(
        Status.STALE,
        catalog.importTrack(track("t1", ISRC, "Old", "a1"), "Old Name", MONDAY).status());
    assertStored(newer);
    assertEquals("New Name", catalog.getArtist("a1").orElseThrow().name());
  }

  @Test
  void aSavedEditOutranksEarlierDeliveriesOnly() throws Exception {
    deliver(track("t1", ISRC, "Delivered", "a1"), MONDAY);
    Track edited = track("t1", ISRC, "Edited", "a1");
    catalog.upsertTrack(edited);
    assertEquals(Status.STALE, deliver(track("t1", ISRC, "Delivered", "a1"), TUESDAY));
    assertStored(edited);
    // Up to 5 minutes ahead is accepted, because clocks differ. An edit must still work after it.
    Track ahead = track("t1", ISRC, "Ahead", "a1");
    assertEquals(Status.IMPORTED, deliver(ahead, Instant.now().plusSeconds(200)));
    catalog.upsertTrack(edited);
    assertStored(edited);
  }

  @Test
  void aWriterThatDiedBeforeCleaningUpIsRepairedByItsRetry() throws Exception {
    Track newer = track("t1", ISRC, "New", "a2");
    deliver(newer, TUESDAY);
    // What an older, overlapping write leaves if it stops straight after its batch.
    Track older = track("t1", ISRC, "Old", "a1");
    cassandra
        .batchOps()
        .withTimestamp(CatalogService.micros(MONDAY))
        .insert(older)
        .insert(TrackByArtist.of(older))
        .insert(new ArtistRowByTrack("t1", "a1", older.releaseDate()))
        .execute();
    assertEquals(1, catalog.tracksByArtist("a1", 10).size(), "the leftover row exists");

    deliver(newer, TUESDAY);
    assertStored(newer);
  }

  @Test
  void simultaneousDeliveriesOfOneTrackLeaveTheNewestOnly() throws Exception {
    int outdated = 0;
    for (int round = 0; round < 60; round++) {
      String id = "t" + round;
      String isrc = "QZABC%07d".formatted(round);
      IntFunction<Track> version = n -> track(id, isrc, "Version " + n, id + "-artist-" + n);
      List<Status> results =
          atOnce(n -> () -> deliver(version.apply(n), MONDAY.plusMillis(n)));
      outdated += (int) results.stream().filter(Status.STALE::equals).count();

      Track newest = version.apply(WRITERS - 1);
      assertEquals(newest, tracks.findById(id).orElseThrow());
      for (int n = 0; n < WRITERS; n++) {
        List<TrackByArtist> list = catalog.tracksByArtist(id + "-artist-" + n, 10);
        assertEquals(n == WRITERS - 1 ? List.of(TrackByArtist.of(newest)) : List.of(), list);
      }
    }
    System.out.println("Simultaneous deliveries: " + outdated + " of " + 60 * WRITERS + " outdated");
    assertEquals(0, check(false));
  }

  @Test
  void onlyOneOfSeveralSimultaneousTracksGetsAnIsrc() throws Exception {
    for (int round = 0; round < 30; round++) {
      String prefix = "t" + round + "-";
      String isrc = "QZABC%07d".formatted(round);
      List<Status> results =
          atOnce(n -> () -> deliver(track(prefix + n, isrc, "Song", "a" + n), MONDAY));
      assertEquals(1, results.stream().filter(Status.IMPORTED::equals).count(), results::toString);
      assertEquals(WRITERS - 1, results.stream().filter(Status.DUPLICATE::equals).count());
    }
    assertEquals(30, tracks.count());
    assertEquals(0, check(false));
  }

  @Test
  void savingWithAnotherIsrcFreesTheOldOne() throws Exception {
    catalog.upsertTrack(track("t1", OTHER_ISRC, "Song", "a1"));
    catalog.upsertTrack(track("t1", ISRC, "Song", "a1"));
    assertEquals(Status.IMPORTED, deliver(track("t2", OTHER_ISRC, "Song", "a1"), MONDAY));
    assertEquals(Status.DUPLICATE, deliver(track("t3", ISRC, "Song", "a1"), MONDAY));
    assertEquals(0, check(false));
  }

  @Test
  void aWriteThatLosesDoesNotKeepTheIsrcItClaimed() throws Exception {
    Track newer = track("t1", ISRC, "New", "a1");
    deliver(newer, TUESDAY);
    // The rest of an older write that had read the track before the newer one was stored.
    catalog.rewrite(
        track("t1", OTHER_ISRC, "Old", "a1"),
        new CatalogService.Stored("a1", newer.releaseDate(), ISRC, CatalogService.micros(MONDAY)));
    assertStored(newer);
    assertEquals(Status.IMPORTED, deliver(track("t2", OTHER_ISRC, "Song", "a1"), MONDAY));
  }

  @Test
  void anImportKeepsTheArtistsCountryAndGenres() {
    cassandra.insert(
        new Artist("a1", "Name", "SE", Set.of("pop")),
        InsertOptions.builder().timestamp(CatalogService.micros(MONDAY)).build());
    catalog.importTrack(track("t1", ISRC, "Song", "a1"), "New Name", TUESDAY);
    assertEquals(
        new Artist("a1", "New Name", "SE", Set.of("pop")), catalog.getArtist("a1").orElseThrow());
  }

  @Test
  void theCheckFindsAndRepairsEveryKindOfDamage() throws Exception {
    deliver(track("good", "QZABC0000001", "Song", "a1"), MONDAY);
    // No copies at all, and its ISRC held by a track that does not exist
    cassandra.insert(track("no-copies", ISRC, "Song", "a2"));
    cassandra.insert(new TrackByIsrc(ISRC, "ghost"));
    // Listed under an artist it does not belong to
    cassandra.insert(TrackByArtist.of(track("good", "QZABC0000001", "Song", "wrong-artist")));

    // The missing row, the wrong holder (seen from both sides, but one line per row) and the extra row
    assertEquals(3, check(false));
    assertEquals(0, check(true));
    assertEquals(0, check(false));
    assertEquals(List.of(), catalog.tracksByArtist("wrong-artist", 10));
    assertEquals(1, catalog.tracksByArtist("a2", 10).size());
  }

  private Status deliver(Track track, Instant deliveredAt) {
    for (int attempt = 1; ; attempt++) {
      try {
        return catalog.importTrack(track, "Artist " + track.artistId(), deliveredAt).status();
      } catch (DataAccessException e) { // the loader's retry
        if (attempt == 5) {
          throw e;
        }
      }
    }
  }

  private static <T> List<T> atOnce(IntFunction<Callable<T>> task) throws Exception {
    ExecutorService threads = Executors.newFixedThreadPool(WRITERS);
    try {
      CyclicBarrier start = new CyclicBarrier(WRITERS);
      List<Future<T>> running = new ArrayList<>();
      for (int n = 0; n < WRITERS; n++) {
        Callable<T> call = task.apply(n);
        running.add(
            threads.submit(
                () -> {
                  start.await();
                  return call.call();
                }));
      }
      List<T> results = new ArrayList<>();
      for (Future<T> result : running) {
        results.add(result.get());
      }
      return results;
    } finally {
      threads.shutdownNow();
    }
  }

  /** The track is stored, listed once under its own artist, and nothing else is in the catalog. */
  private void assertStored(Track expected) throws Exception {
    assertEquals(expected, tracks.findById(expected.trackId()).orElseThrow());
    assertEquals(1, cassandra.count(TrackByArtist.class));
    assertEquals(
        List.of(TrackByArtist.of(expected)), catalog.tracksByArtist(expected.artistId(), 10));
    assertEquals(0, check(false));
  }

  private int check(boolean repair) throws InterruptedException {
    return new ConsistencyCheck(catalog, tracks, tracksByIsrc, cassandra).check(repair);
  }

  private static Track track(String id, String isrc, String title, String artistId) {
    return new Track(
        id, isrc, title, artistId, null, 1000, LocalDate.parse("2026-09-01"), Set.of("pop"), false);
  }
}
