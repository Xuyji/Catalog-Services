package com.musicdata.catalog.service;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BatchStatementBuilder;
import com.datastax.oss.driver.api.core.cql.DefaultBatchType;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.data.cassandra.core.cql.SessionCallback;
import org.springframework.stereotype.Service;

/**
 * Reads and writes the catalog.
 *
 * <p>Every track write has a time, which is also its Cassandra write timestamp: the delivery time for
 * an import, and the current time for a single {@code PUT}. Cassandra keeps the newest value
 * whatever order writes arrive in, so an old file or a late retry cannot replace newer data, and
 * repeating a write changes nothing. No locks are needed.
 *
 * <p>Writes use prepared statements of their own. Spring Data's batches send the full CQL text, which
 * Cassandra parses every time, and leave out empty values, so a correction could not remove an album.
 */
@Service
public class CatalogService {

  private final TrackRepository tracks;
  private final ArtistRepository artists;
  private final TrackByArtistRepository tracksByArtist;
  private final TrackByIsrcRepository tracksByIsrc;
  private final CqlOperations cassandra;

  private final PreparedStatement readTrack;
  private final PreparedStatement readArtistRows;
  private final PreparedStatement claimIsrc;
  private final PreparedStatement releaseIsrc;
  private final PreparedStatement insertTrack;
  private final PreparedStatement insertByArtist;
  private final PreparedStatement insertArtistRow;
  private final PreparedStatement insertArtist;
  private final PreparedStatement deleteByArtist;
  private final PreparedStatement deleteArtistRow;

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
    this.cassandra = cassandra.getCqlOperations();
    readTrack =
        prepare(
            "SELECT artist_id, release_date, isrc, WRITETIME(title) FROM tracks WHERE track_id = ?");
    readArtistRows =
        prepare("SELECT artist_id, release_date FROM artist_rows_by_track WHERE track_id = ?");
    claimIsrc = prepare("INSERT INTO tracks_by_isrc (isrc, track_id) VALUES (?, ?) IF NOT EXISTS");
    releaseIsrc = prepare("DELETE FROM tracks_by_isrc WHERE isrc = ? IF track_id = ?");
    insertTrack =
        prepare(
            "INSERT INTO tracks (track_id, isrc, title, artist_id, album_id, duration_ms,"
                + " release_date, genres, explicit) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)");
    insertByArtist =
        prepare(
            "INSERT INTO tracks_by_artist (artist_id, release_date, track_id, title, isrc,"
                + " duration_ms) VALUES (?, ?, ?, ?, ?, ?)");
    insertArtistRow =
        prepare(
            "INSERT INTO artist_rows_by_track (track_id, artist_id, release_date) VALUES (?, ?, ?)");
    // Only the name, so an existing country and genres are kept
    insertArtist = prepare("INSERT INTO artists (artist_id, name) VALUES (?, ?)");
    deleteByArtist =
        prepare(
            "DELETE FROM tracks_by_artist WHERE artist_id = ? AND release_date = ? AND track_id = ?");
    deleteArtistRow =
        prepare(
            "DELETE FROM artist_rows_by_track"
                + " WHERE track_id = ? AND artist_id = ? AND release_date = ?");
  }

  private PreparedStatement prepare(String cql) {
    return cassandra.execute((SessionCallback<PreparedStatement>) session -> session.prepare(cql));
  }

  @Cacheable("tracks")
  public Optional<Track> getTrack(String trackId) {
    return tracks.findById(trackId);
  }

  @Cacheable("artists")
  public Optional<Artist> getArtist(String artistId) {
    return artists.findById(artistId);
  }

  /** The first page of an artist's tracks, newest first. */
  public List<TrackByArtist> tracksByArtist(String artistId, int limit) {
    return tracksByArtist.findByArtistId(artistId, limit);
  }

  /**
   * The page that follows a given track. It starts from that position in the partition, so a late
   * page costs the same as an early one, and tracks added meanwhile do not shift it.
   */
  public List<TrackByArtist> tracksByArtistAfter(
      String artistId, LocalDate releaseDate, String trackId, int limit) {
    // Dates descend and ids ascend, which one CQL range cannot express: first the rest of that day.
    List<TrackByArtist> page =
        new ArrayList<>(tracksByArtist.findSameDayAfter(artistId, releaseDate, trackId, limit));
    if (page.size() < limit) {
      page.addAll(tracksByArtist.findBefore(artistId, releaseDate, limit - page.size()));
    }
    return page;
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
    Stored after = write(track, artistName, before, writtenAt);
    return after.writtenAt() > writtenAt
        ? new ImportResult(Status.STALE, "a newer version was stored at the same time")
        : new ImportResult(Status.IMPORTED, null);
  }

  /**
   * Writes the track and its copies in one <b>logged batch</b>: all of them are stored, or none.
   *
   * <p>The batch is only for that, not for speed. It holds one track, so it stays small however many
   * tracks an import has.
   *
   * <p>A batch does not stop another write to the same track from overlapping it, and then both can
   * leave a {@code tracks_by_artist} row. So after its own batch, every write reads the result and
   * deletes the rows that lost. The write that finishes last always sees all of them.
   *
   * @param artistName also written, unless null
   * @return what is stored now, which is a different write if that one was newer
   */
  private Stored write(
      Track track, String artistName, Optional<Stored> before, long writtenAt) {
    BatchStatementBuilder batch = batch(writtenAt);
    if (before.isPresent() && !before.get().row(track.trackId()).equals(rowOf(track))) {
      deleteRow(batch, before.get().row(track.trackId()));
    }
    if (artistName != null) {
      batch.addStatement(insertArtist.bind(track.artistId(), artistName));
    }
    batch
        .addStatement(
            insertTrack.bind(
                track.trackId(),
                track.isrc(),
                track.title(),
                track.artistId(),
                track.albumId(),
                track.durationMs(),
                track.releaseDate(),
                track.genres(),
                track.explicit()))
        .addStatement(
            insertByArtist.bind(
                track.artistId(),
                track.releaseDate(),
                track.trackId(),
                track.title(),
                track.isrc(),
                track.durationMs()))
        .addStatement(
            insertArtistRow.bind(track.trackId(), track.artistId(), track.releaseDate()));
    cassandra.execute(batch.build());

    // Both reads only have to come after the batch, so they are sent together.
    Result result =
        cassandra.execute(
            (SessionCallback<Result>) session -> readResult(session, track.trackId()));
    Stored after = result.stored();
    List<ArtistRowByTrack> leftovers =
        result.artistRows().stream()
            .filter(row -> !row.equals(after.row(track.trackId())))
            .toList();
    if (!leftovers.isEmpty()) {
      // With the winner's timestamp, this cannot delete a row from a write newer than the winner.
      BatchStatementBuilder cleanup = batch(after.writtenAt());
      leftovers.forEach(row -> deleteRow(cleanup, row));
      cassandra.execute(cleanup.build());
    }
    // The ISRC that this track had, and the one claimed for this write if a newer write won.
    // shortcut: writes that overlap without seeing each other can still leave a wrong claim, which
    // the consistency check repairs. If tracks often change their ISRC, store the claims per track.
    if (before.isPresent() && !before.get().isrc().equals(after.isrc())) {
      releaseIsrc(before.get().isrc(), track.trackId());
    }
    if (!track.isrc().equals(after.isrc())) {
      releaseIsrc(track.isrc(), track.trackId());
    }
    return after;
  }

  private static BatchStatementBuilder batch(long timestamp) {
    return BatchStatement.builder(DefaultBatchType.LOGGED).setQueryTimestamp(timestamp);
  }

  private void deleteRow(BatchStatementBuilder batch, ArtistRowByTrack row) {
    batch
        .addStatement(deleteByArtist.bind(row.artistId(), row.releaseDate(), row.trackId()))
        .addStatement(deleteArtistRow.bind(row.trackId(), row.artistId(), row.releaseDate()));
  }

  private record Result(Stored stored, List<ArtistRowByTrack> artistRows) {}

  private Result readResult(CqlSession session, String trackId) {
    CompletionStage<AsyncResultSet> track = session.executeAsync(readTrack.bind(trackId));
    CompletionStage<AsyncResultSet> rows = session.executeAsync(readArtistRows.bind(trackId));
    Row stored = await(track).one();
    if (stored == null) {
      throw new ConcurrencyFailureException("track vanished after a write");
    }
    // One page holds 5,000 rows. Normally there is one, or one for each write that overlapped.
    List<ArtistRowByTrack> artistRows = new ArrayList<>();
    for (Row row : await(rows).currentPage()) {
      artistRows.add(new ArtistRowByTrack(trackId, row.getString(0), row.getLocalDate(1)));
    }
    return new Result(Stored.of(stored), artistRows);
  }

  /** Throws the driver's own exception, which Spring then translates like any other. */
  private static AsyncResultSet await(CompletionStage<AsyncResultSet> result) {
    try {
      return result.toCompletableFuture().join();
    } catch (CompletionException e) {
      throw e.getCause() instanceof DriverException cause ? cause : e;
    }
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
    // If the ISRC is taken, the answer says by which track.
    Row answer =
        cassandra.queryForResultSet(claimIsrc.bind(track.isrc(), track.trackId())).one();
    return answer.getBoolean("[applied]") ? track.trackId() : answer.getString("track_id");
  }

  private Optional<String> trackIdByIsrc(String isrc) {
    return tracksByIsrc.findById(isrc).map(TrackByIsrc::trackId);
  }

  void releaseIsrc(String isrc, String trackId) {
    cassandra.execute(releaseIsrc.bind(isrc, trackId));
  }

  /** The parts of a stored track that decide what a write must do, read together. */
  record Stored(String artistId, LocalDate releaseDate, String isrc, long writtenAt) {
    static Stored of(Row row) {
      return new Stored(row.getString(0), row.getLocalDate(1), row.getString(2), row.getLong(3));
    }

    ArtistRowByTrack row(String trackId) {
      return new ArtistRowByTrack(trackId, artistId, releaseDate);
    }
  }

  Optional<Stored> stored(String trackId) {
    return Optional.ofNullable(cassandra.queryForResultSet(readTrack.bind(trackId)).one())
        .map(Stored::of);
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
