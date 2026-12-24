package com.musicdata.catalog.service;

import com.musicdata.catalog.model.ArtistRowByTrack;
import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByArtist;
import com.musicdata.catalog.model.TrackByIsrc;
import com.musicdata.catalog.repository.TrackByIsrcRepository;
import com.musicdata.catalog.repository.TrackRepository;
import com.musicdata.catalog.service.CatalogService.Stored;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.context.annotation.Profile;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.query.Criteria;
import org.springframework.data.cassandra.core.query.Query;
import org.springframework.stereotype.Component;

/**
 * Compares {@code tracks} with its two copies and prints every difference. With {@code --repair} it
 * also corrects them: {@code tracks} is the truth. Runs instead of the web server:
 *
 * <pre>java -jar catalog-api-1.0.0.jar --spring.profiles.active=check [--repair]</pre>
 *
 * <p>shortcut: it reads every row, several queries for each. Split it by token range if the catalog
 * grows to millions of tracks.
 */
@Component
@Profile("check")
public class ConsistencyCheck implements ApplicationRunner, ExitCodeGenerator {

  /** Longer than the 500 ms request timeout, so a write that was in progress has finished. */
  private static final long SETTLE_MS = 1000;

  private final CatalogService catalog;
  private final TrackRepository tracks;
  private final TrackByIsrcRepository tracksByIsrc;
  private final CassandraOperations cassandra;
  private int remaining;

  public ConsistencyCheck(
      CatalogService catalog,
      TrackRepository tracks,
      TrackByIsrcRepository tracksByIsrc,
      CassandraOperations cassandra) {
    this.catalog = catalog;
    this.tracks = tracks;
    this.tracksByIsrc = tracksByIsrc;
    this.cassandra = cassandra;
  }

  @Override
  public void run(ApplicationArguments args) throws InterruptedException {
    check(args.containsOption("repair"));
  }

  /** 0 if the tables agree, 1 if differences remain. */
  @Override
  public int getExitCode() {
    return remaining == 0 ? 0 : 1;
  }

  /** Returns how many differences remain. */
  public int check(boolean repair) throws InterruptedException {
    remaining = 0;
    long checked =
        // ISRCs first: a repair frees them for the tracks that use them.
        scan(
                TrackByIsrc.class,
                this::problemWith,
                c -> catalog.releaseIsrc(c.isrc(), c.trackId()),
                repair)
            + scan(Track.class, t -> problemWith(t.trackId()), t -> restore(t.trackId()), repair)
            + scan(TrackByArtist.class, this::problemWith, this::deleteLeftover, repair);
    System.out.printf("Checked %d rows. Differences remaining: %d%n", checked, remaining);
    return remaining;
  }

  private interface Repair<T> {
    void apply(T row);
  }

  private <T> long scan(
      Class<T> table, Function<T, Optional<String>> check, Repair<T> repair, boolean repairing)
      throws InterruptedException {
    long rows = 0;
    try (Stream<T> stream = cassandra.stream(Query.empty(), table)) {
      for (T row : (Iterable<T>) stream::iterator) {
        rows++;
        if (check.apply(row).isEmpty()) {
          continue;
        }
        Thread.sleep(SETTLE_MS); // it may only be a write in progress
        Optional<String> problem = check.apply(row);
        if (problem.isEmpty()) {
          continue;
        }
        System.out.println("DIFFERENT " + problem.get());
        if (repairing) {
          repair.apply(row);
          if (check.apply(row).isEmpty()) {
            System.out.println("  repaired");
            continue;
          }
        }
        remaining++;
      }
    }
    return rows;
  }

  private Optional<String> problemWith(String trackId) {
    Track track = tracks.findById(trackId).orElse(null);
    if (track == null) {
      return Optional.empty();
    }
    if (!Optional.of(TrackByArtist.of(track)).equals(copy(track))) {
      return Optional.of("track " + trackId + ": its tracks_by_artist row is missing or different");
    }
    Optional<String> holder = tracksByIsrc.findById(track.isrc()).map(TrackByIsrc::trackId);
    if (holder.isEmpty()) {
      return Optional.of("track " + trackId + ": no track holds its ISRC " + track.isrc());
    }
    return holder.get().equals(trackId)
        ? Optional.empty()
        : Optional.of(
            "track " + trackId + ": " + holder.get() + " has the same ISRC (choose one by hand)");
  }

  private Optional<TrackByArtist> copy(Track track) {
    return Optional.ofNullable(
        cassandra.selectOne(
            Query.query(
                Criteria.where("artistId").is(track.artistId()),
                Criteria.where("releaseDate").is(track.releaseDate()),
                Criteria.where("trackId").is(track.trackId())),
            TrackByArtist.class));
  }

  private void restore(String trackId) {
    // Read the time first. If a newer write lands in between, this one loses to it.
    Stored stored = catalog.stored(trackId).orElseThrow();
    tracks.findById(trackId).ifPresent(track -> catalog.rewrite(track, stored));
  }

  private Optional<String> problemWith(TrackByArtist row) {
    return catalog.stored(row.trackId()).map(s -> s.row(row.trackId())).equals(Optional.of(key(row)))
            || writtenAt(row).isEmpty()
        ? Optional.empty()
        : Optional.of(
            "artist " + row.artistId() + " lists " + row.trackId() + ", which is not theirs");
  }

  private static ArtistRowByTrack key(TrackByArtist row) {
    return new ArtistRowByTrack(row.trackId(), row.artistId(), row.releaseDate());
  }

  private void deleteLeftover(TrackByArtist row) {
    // With the row's own timestamp, this cannot delete a newer write to the same place.
    writtenAt(row)
        .ifPresent(
            time ->
                cassandra.batchOps().withTimestamp(time).delete(row).delete(key(row)).execute());
  }

  private Optional<Long> writtenAt(TrackByArtist row) {
    List<Long> times =
        cassandra
            .getCqlOperations()
            .query(
                "SELECT WRITETIME(title) FROM tracks_by_artist"
                    + " WHERE artist_id = ? AND release_date = ? AND track_id = ?",
                (r, n) -> r.getLong(0),
                row.artistId(),
                row.releaseDate(),
                row.trackId());
    return times.stream().findFirst();
  }

  private Optional<String> problemWith(TrackByIsrc claim) {
    boolean current = tracksByIsrc.findById(claim.isrc()).equals(Optional.of(claim));
    boolean right =
        catalog.stored(claim.trackId()).filter(s -> s.isrc().equals(claim.isrc())).isPresent();
    return !current || right
        ? Optional.empty()
        : Optional.of("ISRC " + claim.isrc() + " is held by " + claim.trackId() + ", which does not use it");
  }
}
