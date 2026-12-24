# Monitoring: what is measured, and how to follow one file

**Status:** the logs, the trace and the alert rules are checked in [CI](../.github/workflows/ci.yml), with S3Mock instead
of AWS. The CloudWatch dashboard and most alarms are new since the [AWS run of 24 December 2026](../README.md#aws-execution-evidence):
they pass `sam validate` and tests, but **have never been deployed**.

## Follow one file

Every version of a delivered file gets a `correlationId`, made from its bucket, key and S3 sequencer. A repeated event
gets the same id. A corrected file gets a new one.

```mermaid
flowchart LR
    U[S3 upload] --> F[Function<br/>makes the id]
    F -->|metadata on the<br/>curated file| L[catalog-loader<br/>adds an importId]
    L -->|request headers| A[catalog-api]
    A -->|write time =<br/>delivery time| C[(Cassandra)]
```

| Step | Log line (`event`) | Says |
|---|---|---|
| File cleaned | `file_ingested` | Key, outcome, valid and rejected records, delivery time, duration |
| Import starts or continues | `import_started` | Which line it continues after |
| Batch sent again | `batch_retry` | Reason, attempt, pause |
| Batch stored, by the API | `batch_stored` | Tracks per result, time spent storing |
| Batch done, by the loader | `batch_done` | Lines, attempts, time for the API's answer and for storing |
| Import ends | `import_finished` | Outcome, totals, reason |

The `importId` stays the same when an interrupted import continues. The last link is in the database: a row's write time
is the file's delivery time, so `SELECT WRITETIME(title) FROM tracks WHERE track_id = …` leads back to the file. CI checks
this for one track.

**With log files**, by S3 key or by id (needs `jq`):

```bash
docker compose logs --no-log-prefix catalog-api > api.log
monitoring/trace.sh incoming/labelA/tracks.jsonl function.log .catalog-loader/events.jsonl api.log
```

This is what [CI run 51514003984](https://github.com/Xuyji/Catalog-Services/actions/runs/51514003984) printed for a file with
two good and five bad lines (ids shortened, some fields left out):

```text
05:05:32.982  catalog-ingest  file_ingested    PROCESSED  key=incoming/labelA/tracks.jsonl ValidRecords=2 RejectedRecords=5
05:05:33.717  catalog-loader  import_started              importId=eaf66055 lines=2 afterLine=0
05:05:33.763  catalog-api     batch_stored                importId=eaf66055 tracks=2 storeMs=11 imported=1 duplicate=1
05:05:33.774  catalog-loader  batch_done                  importId=eaf66055 firstLine=1 lastLine=2 attempts=1 apiMs=52 storeMs=11.5
05:05:33.781  catalog-loader  import_finished  COMPLETED  importId=eaf66055 imported=1 duplicates=1 recordsPerSecond=15
```

All five lines have the correlation id `cb8197dd`. The stored row's write time was the file's delivery time. That run is marked as failed because
the test compared the two times wrongly. The corrected test passes in
[run 51515861595](https://github.com/Xuyji/Catalog-Services/actions/runs/51515861595).

**On AWS**, run the saved Logs Insights query "trace one file" with the id. It covers the function and the loader.
The API does not run on AWS, so its lines are only in its own log.

## Where each number is

| Number | Where |
|---|---|
| Files received | Lambda's own `AsyncEventsReceived` |
| Records validated, records rejected | `ValidRecords`, `RejectedRecords` in `CatalogIngest` |
| Records imported | `RecordsImported` in `CatalogImport`. Also `catalog_import_tracks_total` by result, in Prometheus |
| Import duration | `ImportDuration` |
| API latency | `apiMs` per batch in the loader's log. For all requests, `http_server_requests_seconds` in Prometheus |
| Cassandra latency | `storeMs` per batch in the loader's log. For each kind of request, `cassandra_requests_seconds` in Prometheus |
| Retry counts | `BatchRetries`, and one `batch_retry` line for each |
| Duplicate events | `DuplicateEvents` |
| Worker failures | Lambda's `Errors`, and `ImportFailures` |
| Queue depth | SQS `ApproximateNumberOfMessagesVisible`: files waiting for a person |
| Processing throughput | `recordsPerSecond` in `file_ingested` and `import_finished` |

`storeMs` is the time the API spent storing a batch. Nearly all of it is Cassandra, but it is not a pure database figure.

The loader always writes its log to `.catalog-loader/events.jsonl`. To send it to CloudWatch as well:

```bash
./catalog-loader s3://<bucket>/curated/catalog/ --log-group <LoaderLogGroup from the stack's outputs>
```

It needs `logs:CreateLogStream` and `logs:PutLogEvents` on that group. If CloudWatch cannot be reached, the import goes
on, and the next run sends the missing lines.

## Alarms

The stack's dashboard shows all of them. They email someone only if you deploy with `AlarmEmail=<address>`.

| CloudWatch alarm | Goes off when | Do this |
|---|---|---|
| `FailedDeliveriesAlarm` | A file is in the failure queue | Fix the cause, then run `redrive-failed.sh` |
| `FunctionErrorsAlarm` | The function failed on a file | Wait: Lambda tries twice more. Act if the alarm above follows |
| `FilesRejectedAlarm` | A whole file was refused | Ask the label for a new file |
| `ManyRejectedRecordsAlarm` | Over 20% of records were rejected in 5 minutes | Look for a changed format in `quarantine/` |
| `SlowFilesAlarm` | A file took over 90 of its 120 seconds | Raise the time or memory limit |
| `EventsWaitingAlarm` | A file waited over 15 minutes | Look for throttling |
| `ImportFailuresAlarm` | The loader gave up on a file | Run it again once the API and Cassandra are healthy |

[`alerts.yml`](alerts.yml) has five Prometheus alerts for the API: failing or slow requests, failing or slow Cassandra
requests, and tracks that could not be stored. [`alerts-test.yml`](alerts-test.yml) checks that each goes off when it
should, and that normal traffic sets off none.

## Limits

- **Nothing runs Prometheus for you.** The API offers the metrics, and the rules are ready to load. They expect
  `job="catalog-api"`. There is no Grafana dashboard.
- **No alarm says that a file was never imported.** The loader is started by hand, so nothing knows when it should have run.
- **The thresholds are first guesses.** There is no production traffic to base them on.
- **`batch_stored` counts tracks for each batch, not which ones.** To find a file from a track, use the write time.
- **The loader's log only grows**, by about 300 bytes a batch.
- **Only imports are traced.** A single `GET` or `PUT` gets a correlation id in its answer, but no log line of its own.

## Why ten custom metrics

CloudWatch gives ten custom metrics free and charges $0.30 a month for each one more. The function and the loader have
five each. Anything AWS already measures, such as errors, durations and queue depth, is not sent again, and
latency per batch stays in the logs, where Logs Insights works out percentiles.
