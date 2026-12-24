# Music Catalog Services

[![CI](https://github.com/Xuyji/Catalog-Services/actions/workflows/ci.yml/badge.svg)](https://github.com/Xuyji/Catalog-Services/actions/workflows/ci.yml)

Record labels send catalog files with mistakes in them: wrong formats, missing fields, the same track twice.
This project takes those files in through a serverless AWS pipeline that cleans them and sets the bad lines aside with
a reason. Two Java APIs serve track metadata and the music charts produced by the
[Streaming-Pipeline](https://github.com/Xuyji/Streaming-Pipeline).

| Part | What it does | Status |
|---|---|---|
| `catalog-ingest-lambda` | Validates and cleans label files when they land in S3 | Deployed to a test stack on AWS, [checked there](#aws-execution-evidence), then deleted |
| `catalog-loader` | Imports the cleaned files into `catalog-api` | Command-line tool, checked in CI. Not run against AWS |
| `charts-api` | Serves trending and daily charts | Runs in Docker, checked in CI |
| `catalog-api` | Serves and updates track metadata | Runs in Docker, checked in CI |

This is a portfolio project with sample data and no production users.

## Architecture

```mermaid
flowchart LR
    Label([Label]) -->|file| S3I[S3<br/>incoming/]
    subgraph AWS
        S3I --> FN[Lambda<br/>checks and cleans]
        FN --> S3C[S3<br/>curated/]
        FN -->|bad lines| S3Q[S3<br/>quarantine/]
    end
    S3C --> LD[catalog-loader]
    LD -->|batches| CA[catalog-api<br/>Spring Boot]
    CA --> C1[(Cassandra)]
    SP[Streaming-Pipeline] --> C2[(Cassandra)] --> CH[charts-api<br/>Dropwizard]
```

Only the part marked AWS has run on AWS. The rest runs in Docker. The two have not been run together on AWS.

| Read about | Page |
|---|---|
| The full diagram, the data flow, and why it is built this way | [ARCHITECTURE.md](ARCHITECTURE.md) |
| Requests, answers and errors | [API.md](API.md), with [examples that the tests use](contracts/README.md) |
| Database design | [cassandra/](cassandra/README.md) |
| Guarantees, and what happens when something fails | [RELIABILITY.md](RELIABILITY.md) |
| Speed | [benchmark/](benchmark/README.md) |
| Logs, metrics and alarms | [monitoring/](monitoring/README.md) |
| Security | [SECURITY.md](SECURITY.md) |
| Tests, their results, and how to repeat them | [TESTING.md](TESTING.md) |
| Deploying to AWS, cost, removal | [DEPLOY.md](catalog-ingest-lambda/DEPLOY.md), and [the plan for a larger AWS test](catalog-ingest-lambda/AWS-TEST.md) that has not been run |
| Changes | [CHANGELOG.md](CHANGELOG.md) |

**Stack:** Java 17 · AWS Lambda, S3, SQS, CloudWatch, IAM, SAM · Spring Boot · Dropwizard · Cassandra · Docker ·
Gradle · GitHub Actions. Kubernetes manifests are included but have never been run.

## How a file is processed

1. A file lands under `incoming/`, and S3 sends an event to the function.
2. The function checks whether it has already handled this event or a newer one for the same file. If so, it stops.
3. It reads the file, refuses it if it is over 20 MB, and checks every line.
4. ISRCs (track codes) are normalized, and each track gets an id derived from its ISRC. If a track appears twice, the last one wins.
5. Bad lines go to `quarantine/`, then clean tracks go to `curated/`. Writing `curated/` last marks the event as done.
6. One log line records the outcome, counts, size and duration.

Output names depend only on the input name, so delivering a file again replaces its result instead of adding a copy.

### Input format

JSON Lines in UTF-8, one track per line, at most 20 MB per file.

| Field | Rule |
|---|---|
| `isrc` | Required text. Hyphens and lower case are accepted |
| `title` | Required text, up to 500 characters |
| `artist_name` | Required text |
| `duration_ms` | Required whole number, from 1 to 7,200,000 |
| `release_date` | Required, `YYYY-MM-DD` |
| `genres` | Optional list of text, up to 20 |
| `explicit` | Optional `true` or `false` |

### When something goes wrong

| Case | Result |
|---|---|
| A bad line | Goes to `quarantine/` with its line number and reason. The rest of the file is processed |
| A file over 20 MB, or with more than 10,000 bad lines | The whole file is refused, with the reason in `quarantine/` as line 0. An earlier good result is kept |
| A corrected file | Replaces the curated output and empties the old quarantine file |
| The same event twice, or an old event arriving late | Skipped. Each output stores the S3 sequencer of the event that produced it |
| Two runs on one file at the same moment | Conditional writes let one win. Lambda retries the other |
| S3 or permission errors | Retried twice by Lambda, then the event goes to an SQS queue for 14 days |

## Monitoring

Every delivered file gets an id that follows it through the function, the loader and the API, whose logs are all JSON.
One command, or one saved CloudWatch query, then lists all that happened to that file, from the upload to its rows in
Cassandra. The stack also has a dashboard and seven alarms that each say what to do, and the API has Prometheus
metrics with five tested alerts. **[monitoring/](monitoring/README.md) has the details, an example and the limits.**

## Loading cleaned files into the catalog

`catalog-loader` reads curated files and sends them to `catalog-api` in batches. You run it when there is something
to import; nothing starts it automatically.

```bash
./gradlew :catalog-loader:installDist
cd catalog-loader/build/install/catalog-loader/bin
./catalog-loader s3://<bucket>/curated/catalog/ --api http://localhost:8090   # needs s3:ListBucket and s3:GetObject
./catalog-loader path/to/curated.jsonl --batch-size 200 --workers 4            # a local file or folder
```

The two sides do not have the same fields, so each one is mapped:

| Curated file | `catalog-api` | Rule |
|---|---|---|
| `trackId`, `isrc` | `trackId`, `isrc` | Unchanged. The id must match the ISRC |
| `artistName` | `artistId`, and the artist's `name` | The id is made from the name, ignoring case and spacing |
| `title`, `durationMs`, `releaseDate`, `genres`, `explicit` | Same names | Checked again before sending |
| `sourceFile` | None | Not sent |
| None | `albumId` | Not sent, so a value already in the catalog is kept |

| Case | Result |
|---|---|
| A bad record | Skipped, and listed with its line number and reason |
| The song is already in the catalog under another id | Skipped as a duplicate. The existing entry is not changed |
| Some tracks in a batch fail | Only those are sent again, up to 5 times with growing pauses |
| The API stays down, or the loader is killed | Run it again. It continues after the last saved batch |
| A file already imported | Skipped, unless it has been delivered again |
| Two files contain the same track | The one delivered later wins, whatever order they load in |
| One file cannot be loaded | The others still load. After three failures in a row, the loader stops |

Progress is one readable JSON file per input in `.catalog-loader/`. If you empty the database, delete that folder too.

**[RELIABILITY.md](RELIABILITY.md) lists the exact guarantees, how each failure was tested, and the limits.**

The loader uses a new endpoint, `POST /v1/tracks/batch`, which takes up to 500 tracks and returns one result for each:
`IMPORTED`, `STALE`, `DUPLICATE`, `INVALID` or `FAILED`. The existing endpoints are unchanged. Two new tables find
duplicates and leftovers, so run `cassandra/catalog-schema.cql` again before upgrading an existing database.

## Performance

On one GitHub machine with 4 processors, shared by the loader, the API and a single Cassandra node:

| | Result |
|---|---|
| 10,000 new tracks | 2,271 per second. Sending one batch at a time, as before: 426 |
| 1,000,000 new tracks | 7 minutes |
| Records lost in 57 imports, 9 of them with a crash or an outage | 0 of 2,019,000 |

**This is not AWS and not production.** [benchmark/](benchmark/README.md) has all results, including reads that became slower, the method and the raw data.

## Security decisions

| Decision | Why |
|---|---|
| The function's role lists its exact folders, log group and queue | SAM's default role could write to any log group in the account |
| The function cannot write to `incoming/` | It can never trigger itself, even with a bug |
| The bucket blocks public access and refuses plain HTTP | Label files are private |
| Encryption with S3's own key | Encrypted at rest without a paid KMS key |
| Every field is checked, with size and line limits | Files come from outside. One bad file must not exhaust the function's memory |
| No AWS access from GitHub Actions | One person deploys by hand, so a stored key or a powerful role is needless risk |
| Sign-in with `aws login` | Short-lived credentials, so no access key exists to leak |

A [test](catalog-ingest-lambda/src/test/java/com/musicdata/ingest/TemplateTest.java) fails if anyone widens the role,
opens the bucket or changes the trigger folder.

## Deploy to AWS, and remove it

[`DEPLOY.md`](catalog-ingest-lambda/DEPLOY.md) has the full steps: set-up, `dev` and `prod` settings, a script that
checks the result, how to retry a failed file, and complete cleanup. In short:

```bash
./gradlew build
cd catalog-ingest-lambda
sam deploy --config-env dev --parameter-overrides Environment=dev BucketName=<a globally unique name>
./verify-deployment.sh catalog-ingest-dev

# Remove it. This permanently deletes the stack and every file in the bucket.
aws s3 rm s3://<bucket> --recursive
sam delete --stack-name catalog-ingest-dev --region us-east-2
```

## AWS execution evidence

Deployed to the `dev` stack in **us-east-2** on **24 December 2026 (UTC)**, on an AWS free-plan account. It was a
short test, not a production service. These numbers come from the function's CloudWatch logs.

| Test on AWS | Result |
|---|---|
| Upload a sample file to S3 | S3 started the function, which wrote 2 tracks to `curated/` and 5 bad lines to `quarantine/` |
| 12 sample deliveries in total | All processed: 24 tracks written, 60 bad lines quarantined |
| Send the same event again, twice | Skipped both times and logged as `DUPLICATE` |
| Upload a 22 MB file | Refused, with the reason in `quarantine/` |
| An event for a file that does not exist | Failed 3 times in about 3 minutes, then reached the failure queue with the original event |
| Alarms | Both went off after that failure. The queue alarm came within 5 minutes of the message arriving |
| Request over plain HTTP, or without signing in | Refused (403) |
| Cleanup | The stack and both buckets were deleted the same day with the steps in `DEPLOY.md`. A check found nothing left |

| Duration of a processed file (900 bytes) | Runs | Range |
|---|---|---|
| New instance, restored from SnapStart | 8 | 1.6 to 1.7 s, plus 0.4 to 0.7 s to restore |
| Instance already running | 4 | 0.11 to 0.20 s |

18 invocations used 15.7 seconds of billed time and at most 161 MB of memory, about $0.0003 of Lambda time at list
price. AWS had not reported a cost for the run when this was written.

[Output of the check script](catalog-ingest-lambda/aws-check-2026-12-24.txt) from one more run later that day, with
resource names removed.

## Cost

Estimated from AWS's price list for us-east-2 (December 2026), ignoring the free tier:

| | 10 files | 1,000 files |
|---|---|---|
| Usage | under $0.01 | about $0.08 |

Metrics, alarms and the dashboard add up to $6.80 a month at list price if data arrives every hour, and all fit AWS's
free allowances.
[Assumptions, recurring charges and a bad case](catalog-ingest-lambda/DEPLOY.md#cost-estimate).

## Tests

<<<<<<< HEAD
| Command | Runs |
|---|---|
| `./gradlew build` | 132 unit and contract tests. Needs only JDK 17 |
| `./gradlew integrationTest` | 22 tests against a real Cassandra. Needs Docker |
| `e2e/run.sh` | The whole pipeline, from a file in S3Mock to rows in Cassandra, with failures caused on purpose |

[CI](.github/workflows/ci.yml) runs all of them on every pull request. A separate check fails if a change makes imports more than
25% slower. **[TESTING.md](TESTING.md) shows which test covers what, and what is not covered.**
=======
`./gradlew build` runs 114 tests: 53 for the function, 39 for the loader, 15 for `catalog-api` and 7 for
`charts-api`. It needs only a JDK, version 17 or later. 17 more tests need a real Cassandra, so they run in CI.

| `catalog-ingest-lambda` tests | What is real | What is simulated |
|---|---|---|
| `CatalogFeedProcessorTest` | Validation and normalization | Nothing: no AWS involved |
| `CatalogFeedHandlerTest` | The handler: duplicates, late events, races, failures, limits, logs | S3 is an in-memory map |
| `LambdaEventTest` | AWS's own library for reading events and writing results | Lambda itself |
| `S3IntegrationTest` | The AWS SDK client over HTTP | The server is S3Mock on this machine, not AWS |
| `TemplateTest` | `template.yaml`: private bucket, exact permissions, trigger, retries, environments, and that the dashboard and alarms only use metrics that exist | Not deployed. CI also runs `sam validate --lint` |

[CI](.github/workflows/ci.yml) runs four jobs on every pull request:

| Job | What it proves |
|---|---|
| Build and unit tests | All 114 tests pass on Java 17 |
| SAM template and scripts | The template passes `sam validate --lint`, the shell scripts pass ShellCheck, and the script that resends failed events works with a stand-in for the AWS CLI. Each Prometheus alert goes off when it should |
| S3 file to Cassandra, end to end | The real zip runs in AWS's own container image and cleans a file, the loader imports it, and the API returns it from Cassandra. A 5,000-track import survives stopping and killing the loader, and outages of Cassandra and the API. Simultaneous writes, workers and loaders leave no duplicates. One file can be followed through all logs to its row in Cassandra. S3 is S3Mock |
| Both APIs with Cassandra | `docker compose` starts from a clean clone, and both APIs answer |
>>>>>>> benchmark

None of these use AWS. The S3 trigger, permissions, retries, failure queue, SnapStart, logs and metrics were checked
once on a [real deployment](#aws-execution-evidence).

## The two APIs

### `charts-api` (Dropwizard)

| Endpoint | Description |
|---|---|
| `GET /v1/charts/trending/{country}?limit=50` | "Trending now" from the latest 10-minute sliding window |
| `GET /v1/charts/daily/{country}/{date}` | Daily top chart, pre-ranked by the batch job |
| `GET /v1/tracks/{trackId}/daily-stats?days=30` | Streams, unique listeners and skip rate per day |

* **Fast reads.** Each endpoint is one single-partition Cassandra read on a prepared statement.
  The driver uses token-aware routing and speculative execution to cut tail latency.
* **Caching.** Charts are identical for every user in a country, so a Caffeine cache with a short
  TTL limits Cassandra to about one read per country per TTL, whatever the request rate.
* **Operations.** `@Timed` metrics on every endpoint, a Cassandra health check that drives the
  Kubernetes readiness probe, JSON logging, and config overrides through environment variables.

### `catalog-api` (Spring Boot)

| Endpoint | Description |
|---|---|
| `GET /v1/tracks/{trackId}` | Track metadata (cached) |
| `PUT /v1/tracks/{trackId}` | Upsert with Bean Validation (ISRC format, duration bounds) |
| `POST /v1/tracks/batch` | Import up to 500 tracks, with a result for each |
| `GET /v1/artists/{artistId}` | Artist metadata |
| `GET /v1/artists/{artistId}/tracks?limit=50` | Artist's tracks, newest first. A full page has a `Link` header to the next |

* **Query-driven data model.** `tracks` and `tracks_by_artist` are written together in a
  **logged batch**, one per track. [The review of the data model](cassandra/README.md) has the measurements and tradeoffs. If an update changes a track's partition or clustering key, the stale row is
  deleted in the same batch.
* **Ordered writes.** The delivery time is the Cassandra write timestamp, so old data never replaces new data.
* **Error responses.** RFC 7807 `ProblemDetail` errors.
* **Observability.** JSON logs with correlation ids, liveness/readiness probes, and Prometheus metrics for requests, Cassandra and imports.

### Run the two APIs

Prerequisites: JDK 17+ and Docker. Gradle comes with the wrapper.

```bash
./gradlew build                 # compile, test, build fat jars + Lambda zip
docker compose up -d --build    # Cassandra + both APIs

curl localhost:8080/v1/charts/trending/US?limit=10
curl -X PUT localhost:8090/v1/tracks/t000001 -H 'Content-Type: application/json' \
  -d '{"isrc":"USRC17607839","title":"Song","artistId":"a00001","durationMs":210000,"releaseDate":"2026-09-01","genres":["pop"]}'
curl localhost:8090/v1/artists/a00001/tracks
```

## Limitations

- The function has run on AWS only in a short test with small sample files. It has not run under load, and `prod` was never deployed.
- **The whole pipeline has never run on AWS at once.** The function has. The loader, the APIs and Cassandra have only run in Docker.
- **A larger AWS test is [planned](catalog-ingest-lambda/AWS-TEST.md) but has not been run.**
- The Kubernetes manifests have not been run anywhere.
- The loader has not been run against a real AWS bucket, only against S3Mock.
- Artist ids come from names, so two artists with the same name share one, and two spellings of one artist get two.
- A track dropped from a corrected file stays in the catalog.
- The CloudWatch dashboard, five of the seven alarms and their emails have never been deployed. The other two went off as expected on AWS.
- [RELIABILITY.md](RELIABILITY.md#limits) lists the limits on consistency.
- Each file is held in memory, which is why the limit is 20 MB.
- The APIs have no authentication or TLS ([SECURITY.md](SECURITY.md)), and Cassandra runs as a single node.

## License

[MIT](LICENSE)
