# How the catalog uses Cassandra

A review of the data model and queries of `catalog-api`, what changed because of it, and the measurements behind each
choice. The [schema](catalog-schema.cql) itself did not have to change.

The numbers come from [`DatabaseBenchmark`](../catalog-api/src/test/java/com/musicdata/catalog/service/DatabaseBenchmark.java)
on one GitHub Actions machine with one Cassandra node. They compare options with each other. They do not predict a
production cluster, where copies travel over a network. [Raw results](../benchmark/results/full/database.jsonl).

[A second run](../benchmark/results/release/database.jsonl) on another machine led to the same choices. Speeds were higher and some gaps
differed: a logged batch was 3% slower than separate writes instead of 10%, and claiming an ISRC 4.2 times slower than an insert instead of 3.6.

## Tables

| Table | Partition key | Order inside it | Answers |
|---|---|---|---|
| `tracks` | `track_id` | One row | Get a track |
| `tracks_by_artist` | `artist_id` | `release_date` newest first, then `track_id` | An artist's tracks, page by page |
| `artists` | `artist_id` | One row | Get an artist |
| `tracks_by_isrc` | `isrc` | One row | Which track has this ISRC? |
| `artist_rows_by_track` | `track_id` | `artist_id`, `release_date` | Which list rows did this track write? Used to remove leftovers |

Every query names a full partition key, so none scans the table or uses `ALLOW FILTERING`. The one exception is the
[consistency check](../RELIABILITY.md#checking-the-database), which reads everything and is run by hand.

## What the review changed

| Found | Fix |
|---|---|
| Batches sent the full text of every statement, which Cassandra parsed each time | Every statement is prepared once |
| The same batches left out empty values, so a corrected file could not remove an album or genres | The full row is always written. This was a bug: a new test failed on the old code |
| 7 requests, one after another, for each new track | 5 requests in 4 steps. The answer to the ISRC claim already names the holder, and the two reads after a write go out together |
| The driver did not know that repeating a request is safe, so it gave up when a connection broke | Requests are marked idempotent. They are, because each write carries its own time |
| Only the first page of an artist's tracks could be read | A `Link` header leads to the next page |
| Ids and names had no maximum length | Limits that keep the largest possible track within one batch |

[`DatabaseUseTest`](../catalog-api/src/test/java/com/musicdata/catalog/service/DatabaseUseTest.java) checks all of these against
a real Cassandra in CI, except trying another node, which needs a second node.

## Batches: one track each, never the whole import

A logged batch makes a track and its copies appear together or not at all. That is its only purpose here: it is not a
way to load faster.

| Writing one track with its copies, 16 threads | Tracks per second | p99 |
|---|---|---|
| Separate writes, no batch | 17,609 | 2.1 ms |
| **Logged batch, prepared** (used) | 15,913 | 2.5 ms |
| Logged batch, full text (before) | 12,587 | 3.4 ms |
| Unlogged batch | 19,037 | 2.0 ms |

| Tracks in one logged batch, 8 threads | Tracks per second | p50 | p99 |
|---|---|---|---|
| **1** (used) | 12,091 | 0.5 ms | 1.4 ms |
| 5 | 24,210 | 1.2 ms | 5.8 ms |
| 20 | 24,296 | 4.7 ms | 35 ms |
| 50 | 27,660 | 10.7 ms | 71 ms |
| 100 or 500 | Refused: "Batch too large" | | |

- The logged batch is 10% slower than separate writes. In return, a crash cannot leave a track without its copies.
- As full text it was 29% slower, so preparing the statements won back two thirds of the cost.
- **Several tracks in one batch store about twice as many tracks per second here.** That speed is given up on purpose: each batch takes much
  longer, and one bad track would fail the others. On a cluster, one node would also have to coordinate all of their partitions, which one
  node cannot show. Five per batch would be worth testing on a real cluster.
- From 100 tracks, Cassandra refuses the batch. Its limit is 50 KB, and it starts to warn at 5 KB.

So `--batch-size` is the number of tracks in one HTTP request. Each of them is still its own Cassandra batch.

## Are the partitions even?

| 100,000 rows, ring cut into 12 parts | Fullest part, compared with the average |
|---|---|
| `tracks` by `track_id` | 1.03 times |
| `tracks_by_artist`, all artists of equal size | 1.05 times |
| `tracks_by_artist`, artist sizes follow Zipf's law | 2.00 times |

Track ids and ISRCs spread evenly. Artists do not: a few have most of the tracks. In a made-up catalog of
100,000 tracks where artist sizes follow Zipf's law, one artist has about 10,000, and the fullest twelfth of the ring holds
twice the average.

**Does that hurt?** Not at these sizes:

| 32 threads write to | Tracks per second | p99 |
|---|---|---|
| 1 artist | 19,319 | 5.3 ms |
| 1,000 artists | 18,879 | 5.1 ms |

| Tracks of the artist | First page | Middle page | Middle page by skipping rows |
|---|---|---|---|
| 100 | 12,078 per second | 11,659 | 7,830 |
| 1,000 | 12,155 | 9,580 | 1,990 |
| 10,000 | 12,115 | 10,317 | 215 |
| 100,000 | 11,043 | 9,410 | Not measured |
| 500,000 | 11,148 | 9,737 | Not measured |

- Writing everything to one artist is about as fast as spreading it over 1,000, on one node. On a cluster, all of
  those writes would go to the same nodes, which this cannot show.
- With 500,000 tracks for one artist, a page is read 8% to 16% slower than with 100. Cassandra's usual advice of under
  100 MB per partition would be reached at roughly a million tracks (at about 100 bytes a row, an estimate).

**Tradeoff:** splitting each artist into yearly partitions would remove this limit, but every request for an
artist's newest tracks would then read several partitions. No real artist has a million tracks, so one partition stays.
A catch-all such as "Various Artists" is the one to watch. `nodetool tablehistograms` shows the largest partition.

## Pages

The next page starts after the last row seen (`release_date`, `track_id`), instead of skipping rows. The table above shows
why: skipping reads everything before the page, so it gets slower the further you go.

- Tracks added in the meantime do not shift the pages.
- Dates go down and ids go up, which one CQL condition cannot express. So a page can take two queries: the rest of
  that day, then older days.

## Claiming an ISRC

| 16 threads | Per second | p99 |
|---|---|---|
| Plain insert | 40,883 | 0.9 ms |
| Claim, each a different ISRC | 11,482 | 3.5 ms |
| Claim, all the same ISRC | 2,684 | 145 ms |

`IF NOT EXISTS` is a lightweight transaction. It is 3.6 times slower than a plain insert, and it is the only way
to be sure that two simultaneous imports cannot store one song twice. Only new tracks and changed ISRCs pay for it.
Many clients claiming **one** ISRC at the same moment slow each other down badly, but that needs the same song many times
at once. Each file already keeps only the last copy of a track.

## Connections

| Connections | 8 threads | 32 threads | 128 threads |
|---|---|---|---|
| **1** (default) | 25,032 reads per second | 52,899 | 73,341 |
| 2 | 22,342 | 51,586 | 80,616 |
| 4 | 21,594 | 45,338 | 77,128 |
| 8 | 21,497 | 37,169 | 64,934 |

The driver opens one connection to each node and sends up to 1,024 requests through it at the same time. More
connections were slower, except with 128 threads, where two were 10% faster. The default stays.

## Consistency

| Choice | Why |
|---|---|
| `LOCAL_QUORUM` for reads and writes | With 3 copies, a read always sees the last finished write, and one node may be down |
| `LOCAL_SERIAL` for ISRC claims | The same, for transactions within one data center |
| Delivery time as the write time | Repeating a write changes nothing, and an older file never replaces a newer one, without locks |
| One copy of the data locally | There is only one node. A real cluster needs 3: change `datacenter1: 1` in the schema |

Saving a track again without an album or genres writes a delete marker for those two values, even if they were already
empty. That is the price of being able to remove them, and Cassandra cleans the markers up after ten days.

## The charts tables

`charts-api` reads tables that belong to the [Streaming-Pipeline](https://github.com/Xuyji/Streaming-Pipeline), so they were reviewed but not
changed. It already uses prepared statements, reads one partition for each request, and caches charts for a few seconds.
