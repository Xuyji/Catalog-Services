package com.musicdata.catalog.service;

import com.musicdata.catalog.model.Artist;
import com.musicdata.catalog.model.ArtistRowByTrack;
import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByArtist;
import com.musicdata.catalog.model.TrackByIsrc;
import com.musicdata.catalog.repository.ArtistRepository;
import com.musicdata.catalog.repository.TrackByArtistRepository;
import com.musicdata.catalog.repository.TrackByIsrcRepository;
import com.musicdata.catalog.repository.TrackRepository;
import com.musicdata.catalog.service.ImportResult.Status;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.cassandra.core.CassandraBatchOperations;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.InsertOptions;
import org.springframework.data.cassandra.core.query.Criteria;
import org.springframework.data.cassandra.core.query.Query;
import org.springframework.stereotype.Service;

/**
 * Reads and writes the catalog.
 *
 * <p>Every track write has a time, which is also its Cassandra write timestamp: the delivery time for
 * an import, and the current time for a single {@code PUT}. Cassandra keeps the newest value
 * whatever order writes arrive in, so an old file or a late retry cannot replace newer data, and
 * repeating a write changes nothing. No locks are needed.
 */
@Service
public class CatalogService {

  private final TrackRepository tracks;
  private final ArtistRepository artists;
  private final TrackByArtistRepository tracksByArtist;
  private final TrackByIsrcRepository tracksByIsrc;
  private final CassandraOperations cassandra;

  public CatalogService(
      TrackRepository tracks,
      ArtistRepository artists,
      TrackByArtistRepository tracksByArtist,
      TrackByIsrcRepository tracksByIsrc,
      CassandraOperations cassandra) {
    this.tracks = tracks;
    this.artists = artists;
    this.tracksByArtist = tracksByArtist;
    this.tracksByIsrc = tracksByIsrc;
    this.cassandra = cassandra;
  }

  @Cacheable("tracks")
  public Optional<Track> getTrack(String trackId) {
    return tracks.findById(trackId);
  }

  @Cacheable("artists")
  public Optional<Artist> getArtist(String artistId) {
    return artists.findById(artistId);
  }

  public List<TrackByArtist> tracksByArtist(String artistId, int limit) {
    return tracksByArtist.findByArtistId(artistId, limit);
  }

  /** Saves a track as of now. It replaces whatever is stored, even if that was dated ahead of now. */
  @CacheEvict(value = "tracks", key = "#track.trackId()")
  public Track upsertTrack(Track track) {
    Optional<Stored> before = stored(track.trackId());
    long now = micros(Instant.now());
    // Another track may hold the ISRC. A single save is still allowed, but does not take it over.
    claimIsrc(track, before);
    write(track, null, before, before.map(b -> Math.max(now, b.writtenAt() + 1)).orElse(now));
    return track;
  }

  /** Saves a delivered track, unless the catalog has a newer version or another track has its ISRC. */
  @Caching(
      evict = {
        @CacheEvict(value = "tracks", key = "#track.trackId()"),
        @CacheEvict(value = "artists", key = "#track.artistId()")
      })
  public ImportResult importTrack(Track track, String artistName, Instant deliveredAt) {
    long writtenAt = micros(deliveredAt);
    Optional<Stored> before = stored(track.trackId());
    if (before.isPresent() && before.get().writtenAt() > writtenAt) {
      return new ImportResult(Status.STALE, "a newer version is stored");
    }
    String holder = claimIsrc(track, before);
    if (!holder.equals(track.trackId())) {
      return new ImportResult(Status.DUPLICATE, "ISRC is already held by " + holder);
    }
    // Null columns are not written, so an existing country and genres are kept.
    Artist artist = new Artist(track.artistId(), artistName, null, null);
    Stored after = write(track, artist, before, writtenAt);
    return after.writtenAt() > writtenAt
        ? new ImportResult(Status.STALE, "a newer version was stored at the same time")
        : new ImportResult(Status.IMPORTED, null);
  }

  /**
   * Writes the track and its copies in one <b>logged batch</b>: all of them are stored, or none.
   *
   * <p>A batch does not stop another write to the same track from overlapping it, and then both can
   * leave a {@code tracks_by_artist} row. So after its own batch, every write reads the result and
   * deletes the rows that lost. The write that finishes last always sees all of them.
   *
   * @param artist also written, unless null
   * @return what is stored now, which is a different write if that one was newer
   */
  private Stored write(Track track, Artist artist, Optional<Stored> before, long writtenAt) {
    CassandraBatchOperations batch = cassandra.batchOps().withTimestamp(writtenAt);
    if (before.isPresent() && !before.get().row(track.trackId()).equals(rowOf(track))) {
      batch = deleteRow(batch, before.get().row(track.trackId()));
    }
    if (artist != null) {
      batch = batch.insert(artist);
    }
    batch.insert(track).insert(TrackByArtist.of(track)).insert(rowOf(track)).execute();

    Stored after =
        stored(track.trackId())
            .orElseThrow(() -> new ConcurrencyFailureException("track vanished after a write"));
    List<ArtistRowByTrack> leftovers =
        cassandra
            .select(
                Query.query(Criteria.where("trackId").is(track.trackId())), ArtistRowByTrack.class)
            .stream()
            .filter(row -> !row.equals(after.row(track.trackId())))
            .toList();
    if (!leftovers.isEmpty()) {
      // With the winner's timestamp, this cannot delete a row from a write newer than the winner.
      CassandraBatchOperations cleanup = cassandra.batchOps().withTimestamp(after.writtenAt());
      for (ArtistRowByTrack row : leftovers) {
        cleanup = deleteRow(cleanup, row);
      }
      cleanup.execute();
    }
    if (before.isPresent() && !before.get().isrc().equals(after.isrc())) {
      releaseIsrc(before.get().isrc(), track.trackId());
    }
    return after;
  }

  private static CassandraBatchOperations deleteRow(
      CassandraBatchOperations batch, ArtistRowByTrack row) {
    return batch
        .delete(
            new TrackByArtist(row.artistId(), row.releaseDate(), row.trackId(), null, null, 0))
        .delete(row);
  }

  private static ArtistRowByTrack rowOf(Track track) {
    return new ArtistRowByTrack(track.trackId(), track.artistId(), track.releaseDate());
  }

  /**
   * Gives the ISRC to this track if it is free. Cassandra decides (a lightweight transaction), so two
   * tracks can never both get it.
   *
   * @return the id of the track that holds it
   */
  private String claimIsrc(Track track, Optional<Stored> before) {
    // A stored track normally holds its ISRC already, and reading that is cheaper than a
    // transaction. A new track normally does not, so it goes straight to the transaction.
    if (before.isPresent()) {
      Optional<String> holder = trackIdByIsrc(track.isrc());
      if (holder.isPresent()) {
        return holder.get();
      }
    }
    boolean claimed =
        cassandra
            .insert(
                new TrackByIsrc(track.isrc(), track.trackId()),
                InsertOptions.builder().withIfNotExists().build())
            .wasApplied();
    return claimed
        ? track.trackId()
        : trackIdByIsrc(track.isrc())
            .orElseThrow(() -> new ConcurrencyFailureException("ISRC was released just now"));
  }

  private Optional<String> trackIdByIsrc(String isrc) {
    return tracksByIsrc.findById(isrc).map(TrackByIsrc::trackId);
  }

  void releaseIsrc(String isrc, String trackId) {
    cassandra
        .getCqlOperations()
        .execute("DELETE FROM tracks_by_isrc WHERE isrc = ? IF track_id = ?", isrc, trackId);
  }

  /** The parts of a stored track that decide what a write must do, read together. */
  record Stored(String artistId, LocalDate releaseDate, String isrc, long writtenAt) {
    ArtistRowByTrack row(String trackId) {
      return new ArtistRowByTrack(trackId, artistId, releaseDate);
    }
  }

  Optional<Stored> stored(String trackId) {
    return cassandra
        .getCqlOperations()
        .query(
            "SELECT artist_id, release_date, isrc, WRITETIME(title) FROM tracks WHERE track_id = ?",
            (row, n) ->
                new Stored(
                    row.getString(0), row.getLocalDate(1), row.getString(2), row.getLong(3)),
            trackId)
        .stream()
        .findFirst();
  }

  /** Writes a stored track again with its own timestamp, which restores any missing copy. */
  void rewrite(Track track, Stored stored) {
    claimIsrc(track, Optional.of(stored));
    write(track, null, Optional.of(stored), stored.writtenAt());
  }

  static long micros(Instant time) {
    return ChronoUnit.MICROS.between(Instant.EPOCH, time);
  }
}
