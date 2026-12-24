-- Catalog metadata. One table per query; tracks_by_artist is a denormalized copy of tracks,
-- kept consistent by logged batches in CatalogService.upsertTrack.
CREATE KEYSPACE IF NOT EXISTS music_catalog
  WITH replication = {'class': 'NetworkTopologyStrategy', 'datacenter1': 1};

CREATE TABLE IF NOT EXISTS music_catalog.tracks (
  track_id      text PRIMARY KEY,
  isrc          text,
  title         text,
  artist_id     text,
  album_id      text,
  duration_ms   bigint,
  release_date  date,
  genres        set<text>,
  explicit      boolean
);

CREATE TABLE IF NOT EXISTS music_catalog.tracks_by_artist (
  artist_id     text,
  release_date  date,
  track_id      text,
  title         text,
  isrc          text,
  duration_ms   bigint,
  PRIMARY KEY ((artist_id), release_date, track_id)
) WITH CLUSTERING ORDER BY (release_date DESC, track_id ASC);

CREATE TABLE IF NOT EXISTS music_catalog.artists (
  artist_id  text PRIMARY KEY,
  name       text,
  country    text,
  genres     set<text>
);

-- Which track holds an ISRC, so an import does not store the same recording under a second id.
-- Rows written before this table existed are added the next time they are saved.
CREATE TABLE IF NOT EXISTS music_catalog.tracks_by_isrc (
  isrc      text PRIMARY KEY,
  track_id  text
);

-- Every tracks_by_artist row a track has been written to. When two writes to one track overlap, this
-- is how the leftover row is found and deleted. Normally it holds one row per track.
CREATE TABLE IF NOT EXISTS music_catalog.artist_rows_by_track (
  track_id      text,
  artist_id     text,
  release_date  date,
  PRIMARY KEY ((track_id), artist_id, release_date)
);
