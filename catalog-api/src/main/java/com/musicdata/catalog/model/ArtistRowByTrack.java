package com.musicdata.catalog.model;

import java.time.LocalDate;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

/** Where a track has a {@link TrackByArtist} row: {@code music_catalog.artist_rows_by_track}. */
@Table("artist_rows_by_track")
public record ArtistRowByTrack(
    @PrimaryKeyColumn(name = "track_id", ordinal = 0, type = PrimaryKeyType.PARTITIONED)
        String trackId,
    @PrimaryKeyColumn(name = "artist_id", ordinal = 1, type = PrimaryKeyType.CLUSTERED)
        String artistId,
    @PrimaryKeyColumn(name = "release_date", ordinal = 2, type = PrimaryKeyType.CLUSTERED)
        LocalDate releaseDate) {}
