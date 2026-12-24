package com.musicdata.catalog.service;

import com.musicdata.catalog.model.Artist;
import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByArtist;
import com.musicdata.catalog.model.TrackByIsrc;
import com.musicdata.catalog.repository.ArtistRepository;
import com.musicdata.catalog.repository.TrackByArtistRepository;
import com.musicdata.catalog.repository.TrackByIsrcRepository;
import com.musicdata.catalog.repository.TrackRepository;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.cassandra.core.CassandraBatchOperations;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.stereotype.Service;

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

  /** The track that holds this ISRC, if any. */
  public Optional<String> trackIdByIsrc(String isrc) {
    return tracksByIsrc.findById(isrc).map(TrackByIsrc::trackId);
  }

  /** Creates the artist or updates its name. Null columns are not written, so the rest is kept. */
  @CacheEvict(value = "artists", key = "#artistId")
  public void saveArtistName(String artistId, String name) {
    cassandra.insert(new Artist(artistId, name, null, null));
  }

  /**
   * Writes the track to its query tables in one <b>logged batch</b>, so the denormalized copies
   * never diverge. If the artist or release date changed, the old {@code tracks_by_artist} row
   * (which lives under a different primary key) is deleted in the same batch.
   *
   * <p>The first track to use an ISRC holds it until its own ISRC changes.
   *
   * <p>shortcut: the holder is read, then written, so two new tracks saved with one ISRC at the
   * same moment can both be stored. A lightweight transaction would close that gap.
   */
  @CacheEvict(value = "tracks", key = "#track.trackId()")
  public Track upsertTrack(Track track) {
    CassandraBatchOperations batch = cassandra.batchOps();
    Optional<Track> existing = tracks.findById(track.trackId());
    if (existing.isPresent() && movedPartitionOrClustering(existing.get(), track)) {
      batch = batch.delete(TrackByArtist.of(existing.get()));
    }
    String oldIsrc = existing.map(Track::isrc).orElse(track.isrc());
    if (!oldIsrc.equals(track.isrc()) && holds(track.trackId(), oldIsrc)) {
      batch = batch.delete(new TrackByIsrc(oldIsrc, track.trackId()));
    }
    if (trackIdByIsrc(track.isrc()).isEmpty()) {
      batch = batch.insert(new TrackByIsrc(track.isrc(), track.trackId()));
    }
    batch.insert(track).insert(TrackByArtist.of(track)).execute();
    return track;
  }

  private boolean holds(String trackId, String isrc) {
    return trackIdByIsrc(isrc).filter(trackId::equals).isPresent();
  }

  static boolean movedPartitionOrClustering(Track before, Track after) {
    return !Objects.equals(before.artistId(), after.artistId())
        || !Objects.equals(before.releaseDate(), after.releaseDate());
  }
}
