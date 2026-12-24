package com.musicdata.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByIsrc;
import com.musicdata.catalog.repository.ArtistRepository;
import com.musicdata.catalog.repository.TrackByArtistRepository;
import com.musicdata.catalog.repository.TrackByIsrcRepository;
import com.musicdata.catalog.repository.TrackRepository;
import com.musicdata.catalog.service.CatalogService;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.cassandra.core.CassandraBatchOperations;
import org.springframework.data.cassandra.core.CassandraOperations;

/** Who holds an ISRC. */
class CatalogServiceTest {

  private static final String OLD = "GBAYE0601498";
  private static final String NEW = "USRC17607839";

  private final TrackRepository tracks = mock();
  private final TrackByIsrcRepository byIsrc = mock();
  private final CassandraOperations cassandra = mock();
  private final CassandraBatchOperations batch =
      mock(CassandraBatchOperations.class, RETURNS_SELF);
  private final CatalogService service =
      new CatalogService(
          tracks, mock(ArtistRepository.class), mock(TrackByArtistRepository.class), byIsrc, cassandra);

  @BeforeEach
  void setUp() {
    when(cassandra.batchOps()).thenReturn(batch);
  }

  @Test
  void firstTrackHoldsTheIsrc() {
    service.upsertTrack(track("t1", NEW));
    verify(batch).insert(new TrackByIsrc(NEW, "t1"));
    verify(batch).execute();
  }

  @Test
  void laterTrackDoesNotTakeItOver() {
    when(byIsrc.findById(NEW)).thenReturn(Optional.of(new TrackByIsrc(NEW, "t1")));
    service.upsertTrack(track("t2", NEW));
    verify(batch, never()).insert(new TrackByIsrc(NEW, "t2"));
    assertEquals(Optional.of("t1"), service.trackIdByIsrc(NEW));
  }

  @Test
  void changingTheIsrcReleasesTheOldOne() {
    when(tracks.findById("t1")).thenReturn(Optional.of(track("t1", OLD)));
    when(byIsrc.findById(OLD)).thenReturn(Optional.of(new TrackByIsrc(OLD, "t1")));
    service.upsertTrack(track("t1", NEW));
    verify(batch).delete(new TrackByIsrc(OLD, "t1"));
    verify(batch).insert(new TrackByIsrc(NEW, "t1"));
  }

  @Test
  void aTrackCannotReleaseAnIsrcHeldByAnother() {
    when(tracks.findById("t2")).thenReturn(Optional.of(track("t2", OLD)));
    when(byIsrc.findById(OLD)).thenReturn(Optional.of(new TrackByIsrc(OLD, "t1")));
    service.upsertTrack(track("t2", NEW));
    verify(batch, never()).delete(new TrackByIsrc(OLD, "t2"));
  }

  private static Track track(String id, String isrc) {
    return new Track(
        id, isrc, "Song", "a1", null, 1000, LocalDate.parse("2026-09-01"), Set.of(), false);
  }
}
