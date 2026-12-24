# Reliability: what is guaranteed, and what is not

The path is S3 upload, Lambda, curated file, `catalog-loader`, `catalog-api`, Cassandra. Every step can run more than
once, so every step gives the same result when repeated. Nothing here is "exactly once".

## How it works

| Step | Mechanism |
|---|---|
| Lambda | Each output stores the S3 sequencer of its event. Events that are not newer are skipped, and writes are conditional on the output not having changed |
| Delivery time | The function stores the event time on the curated file. A new version of a file always gets a later time than the one it replaces |
| Loader | Sends several batches at once, but only saves progress up to the first one that is not finished. Sends the delivery time with every batch |
| API | Uses the delivery time as the Cassandra write timestamp, so Cassandra keeps the newest version whatever order writes arrive in |
| Copies of a track | `tracks`, `tracks_by_artist` and `artist_rows_by_track` are written in one logged batch: all or none. Each write then removes rows left by an overlapping, older write |
| Duplicate songs | A track must claim its ISRC first, with a lightweight transaction. Only one track can win |

There are no locks across computers. Two loaders may repeat work, but the result is the same.

## Guarantees

They hold while Cassandra's quorum reads and writes work and computers' clocks are roughly right.

1. **Repeating is safe.** The same event, file or batch can run any number of times without adding a record.
2. **The newest delivery wins.** An older file, a late event or a slow retry never replaces a newer track.
3. **Imports store a song once.** Two track ids cannot both be imported with one ISRC.
4. **A track is stored with its copies or not at all**, although readers can briefly see one before the other.
5. **No finished batch is lost.** An interrupted import repeats at most the batches it was sending, 8 by default.
6. **One bad record or file does not stop the others.** Three failed files in a row do, because then the API or S3
   is the problem.

## Failures, and how each was tested

"Unit" tests use stand-ins. "CI" runs the packaged function, S3Mock, both programs and a real one-node Cassandra.
"AWS" was the short run on 24 December 2026, before the changes on this page.

| Failure | What happens | Tested |
|---|---|---|
| Lambda runs an event twice | The second run is skipped | Unit, CI, AWS |
| Two workers process one file at the same moment | One wins. The other fails without changing the result, and its retry is skipped | Unit, CI (two function containers, 10 files). S3Mock sometimes lets both write the same content, since it seems to check and write in two steps. S3 documents that only one write succeeds |
| Events arrive out of order | The older one is skipped | Unit |
| An event keeps failing | It goes to the failure queue after 3 tries. [`redrive-failed.sh`](catalog-ingest-lambda/redrive-failed.sh) sends it again | Queue: AWS. Script: only with a stand-in for the AWS CLI |
| Cassandra hangs briefly | The loader waits and tries again by itself | CI (4 seconds) |
| Cassandra or the API is down for longer | The loader stops with exit code 1. Run it again to continue | CI |
| The API answers 500 or 503 | Up to 5 tries per batch, with pauses that double from about 1 second and vary at random | Unit |
| Some tracks of a batch fail | Only those are sent again | Unit |
| The loader is asked to stop (Ctrl+C, `SIGTERM`) | It finishes the batches it is sending and saves its progress | Unit, CI |
| The loader is killed | The next run continues after the last saved batch | CI (5,000 tracks) |
| The same file is delivered again | Imported again, with no change | Unit, CI |
| A corrected file replaces an earlier one | Its tracks are updated. Loading the old file later changes nothing | Unit, CI |
| Two loaders import two versions at once | The newer version is stored, with no leftovers | CI (1,000 tracks) |
| 8 simultaneous writes to one track, or for one ISRC | The newest version, or a single track, remains | CI (60 and 30 rounds) |

## Checking the database

This compares `tracks` with its copies and lists every difference. Exit code 0 means none remain.

```bash
docker compose run --rm catalog-api --spring.profiles.active=check            # only reports
docker compose run --rm catalog-api --spring.profiles.active=check --repair   # also corrects
```

Repair treats `tracks` as the truth. It cannot choose between two tracks with the same ISRC, and says so. Run it when
no import is running. It reads every row, so it suits a catalog of this size and not one with millions of tracks.

## Limits

- **Reads can be old.** Each API instance caches a track or artist for up to 10 minutes. Only the instance that
  handled a write clears its cache.
- **"Newest" means the clocks say so.** Imports use S3's event time and single edits use the API server's clock. The
  API refuses delivery times more than 5 minutes ahead.
- **Equal times are not ordered.** If two different files contain one track and arrive in the same millisecond, the
  stored track can mix their fields.
- **An edit beats earlier deliveries.** After `PUT /v1/tracks/{id}`, a file delivered before the edit no longer
  changes that track, even if it is loaded later. A file delivered after the edit does.
- **`PUT` can still store a second track with the same ISRC**, as before. The check reports it.
- **A write that dies partway can leave a claimed ISRC or an extra list row** until it is retried or repaired.
- **Simultaneous writes that give one track different ISRCs** can leave an ISRC reserved that the track no longer uses, or free one that it
  does use. Only direct API calls can do this, not the loader. The check finds and repairs both.
- **A track missing from a corrected file stays in the catalog.** Nothing is ever deleted.
- **Tracks saved before this version** claim their ISRC the next time they are saved, or when the repair runs.
- **Local files use their modified time** as the delivery time, so copying or touching an old file makes it new.
- **Progress is kept on the loader's computer.** If it is lost, the import starts again, which is safe but slower.
- **An outdated quarantine file can remain** if two versions of a file are processed at the same moment.
- Only one Cassandra node was tested, so losing a node or a network split was not.

## Why there is no queue between the loader and the API

The curated file in S3 already is one: it stays there until it is imported, can be read again, and has a saved
position. Rejected records are listed with their line numbers in the loader's progress file. Trying them again cannot
help, so they need a corrected delivery, not a dead-letter queue.
