# Music Catalog Services

Java microservices that **serve** music data at low latency. A charts API exposes the real-time
and daily charts produced by the
[Streaming-Pipeline](https://github.com/Xuyji/Streaming-Pipeline). A catalog API manages track and artist
metadata. A serverless function ingests label catalog deliveries from S3.

**Stack:** Java 17 · Dropwizard · Spring Boot · AWS Lambda (SAM, SnapStart) · Amazon S3 ·
Apache Cassandra (DataStax Java driver, Spring Data Cassandra) · Caffeine · Micrometer/Prometheus
· Docker · Kubernetes (HPA, probes, zone spreading) · Gradle · GitHub Actions

```mermaid
flowchart LR
    L[Label delivery<br/>JSON Lines] -->|S3 incoming/| S3[(S3)]
    S3 -->|ObjectCreated| LM[catalog-ingest-lambda<br/>validate, normalize, dedupe]
    LM -->|curated/| S3
    LM -->|quarantine/| S3
    Client -->|GET /v1/charts/...| CH[charts-api<br/>Dropwizard + Caffeine]
    Client -->|GET/PUT /v1/tracks/...| CA[catalog-api<br/>Spring Boot]
    CH --> CS[(Cassandra<br/>music_analytics)]
    CA --> CC[(Cassandra<br/>music_catalog)]
    P[music-streaming-pipeline<br/>Spark / Flink] --> CS
```

> **Status:** a portfolio project. Unit tests run in CI, and CI also starts the two APIs with Cassandra and
> calls them. The Lambda is tested locally only, against simulated S3. Nothing is deployed to AWS or Kubernetes.

## Services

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
| `GET /v1/artists/{artistId}` | Artist metadata |
| `GET /v1/artists/{artistId}/tracks?limit=50` | Artist's tracks, newest first |

* **Query-driven data model.** `tracks` and `tracks_by_artist` are written together in a
  **logged batch**. If an update changes a track's partition or clustering key, the stale row is
  deleted in the same batch.
* **Error responses.** RFC 7807 `ProblemDetail` errors.
* **Observability.** Actuator liveness/readiness probes and Prometheus metrics.

### `catalog-ingest-lambda` (AWS Lambda)

Triggered when a file lands under `s3://<bucket>/incoming/`. It:

* normalizes ISRCs
* derives deterministic track ids, so re-delivering a file is idempotent
* deduplicates within the file
* writes clean records to `curated/` and rejected lines (with line number and reason) to
  `quarantine/`

Output keys keep the full path under `incoming/`, so a file delivered twice overwrites its own output
and two labels can use the same file name.

**Input:** JSON Lines in UTF-8, one track per line, at most 20 MB per file.

| Field | Rule |
|---|---|
| `isrc` | Required text. Hyphens and lower case are accepted |
| `title` | Required text, up to 500 characters |
| `artist_name` | Required text |
| `duration_ms` | Required whole number, from 1 to 7,200,000 |
| `release_date` | Required, `YYYY-MM-DD` |
| `genres` | Optional list of text, up to 20 |
| `explicit` | Optional `true` or `false` |

**What happens when something goes wrong**

| Case | Result |
|---|---|
| A bad line | Goes to `quarantine/` with its line number and reason. The rest of the file is processed |
| A file over 20 MB, or with more than 10,000 bad lines | The whole file is refused, with the reason in `quarantine/` as line 0. An earlier good result is kept |
| A corrected file | Replaces the curated output and empties the old quarantine file |
| The same event twice, or an old event arriving late | Skipped. Each output stores the S3 sequencer of the event that produced it |
| Two runs on one file at the same moment | Conditional writes let one win. Lambda retries the other |
| S3 or permission errors | Retried twice by Lambda, then the event goes to an SQS queue for 14 days |

**Infrastructure** ([`template.yaml`](catalog-ingest-lambda/template.yaml), AWS SAM): a private, encrypted bucket that
refuses plain HTTP; a function whose role can read `incoming/`, read and write `curated/` and `quarantine/`,
list the bucket, and write to its own log group and failure queue; and two alarms, which show in the console and
notify nobody. There are `dev` and `prod` settings, with tags on every resource that supports them and logs that expire.
It cannot trigger itself: the trigger covers only `incoming/`, where the function has no write permission.

**Logs and metrics:** one JSON line per file with the outcome, counts, size, duration and any error. CloudWatch
reads seven metrics from the same line (namespace `CatalogIngest`).

Curated files have an artist name but no artist id, which `catalog-api` needs, so nothing loads them into it yet.

## Run locally

Prerequisites: JDK 17+ and Docker. Gradle comes with the wrapper.

```bash
./gradlew build                 # compile, test, build fat jars + Lambda zip
docker compose up -d --build    # Cassandra + both APIs

curl localhost:8080/v1/charts/trending/US?limit=10
curl -X PUT localhost:8090/v1/tracks/t000001 -H 'Content-Type: application/json' \
  -d '{"isrc":"USRC17607839","title":"Song","artistId":"a00001","durationMs":210000,"releaseDate":"2026-09-01","genres":["pop"]}'
curl localhost:8090/v1/artists/a00001/tracks
```

## Deploy

Neither path has been run yet. Replace `YOUR_GITHUB_USER` in the Kubernetes manifests with your registry
before use.

```bash
kubectl apply -k k8s/                                   # APIs: Deployment + Service + HPA
```

For the ingestion function, [`DEPLOY.md`](catalog-ingest-lambda/DEPLOY.md) covers deploying to AWS, checking the
result and removing everything.

## Tests

```
charts-api             7 tests  ranking + tie-breaks, cache hit behaviour, input validation (400s), date math, config file loads
catalog-api            5 tests  MockMvc: 200/404 ProblemDetail, validation rejects bad ISRC, bounded limits
catalog-ingest-lambda  49 tests  see below
```

| `catalog-ingest-lambda` tests | What is real | What is simulated |
|---|---|---|
| `CatalogFeedProcessorTest` | Validation and normalization | Nothing: no AWS involved |
| `CatalogFeedHandlerTest` | The handler: duplicates, late events, races, failures, limits, logs | S3 is an in-memory map |
| `LambdaEventTest` | AWS's own library for reading events and writing results | Lambda itself |
| `S3IntegrationTest` | The AWS SDK client over HTTP | The server is S3Mock on this machine, not AWS |
| `TemplateTest` | `template.yaml`: private bucket, exact permissions, trigger, retries, environments | Not deployed. CI also runs `sam validate --lint` |

**Only a real deployment can check** the S3 trigger, IAM permissions, Lambda's retries and failure queue, SnapStart, and
whether CloudWatch receives the logs, metrics and alarms. None of that has been done yet.
