package com.musicdata.catalog.model;

import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKey;
import org.springframework.data.cassandra.core.mapping.Table;

/** The track that holds an ISRC: {@code music_catalog.tracks_by_isrc}. */
@Table("tracks_by_isrc")
public record TrackByIsrc(@PrimaryKey("isrc") String isrc, @Column("track_id") String trackId) {}
