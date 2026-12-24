# Architecture and data flow

## End to end

```mermaid
flowchart TB
    Label([Record label]) -->|1. JSON Lines file| IN

    subgraph AWS [AWS: one SAM template]
        IN[S3 incoming/] -->|2. event| FN[catalog-ingest-lambda<br/>checks and cleans]
        FN -->|3. clean tracks| CUR[S3 curated/]
        FN -->|bad lines, with reasons| Q[S3 quarantine/]
        FN -.->|after 3 failed tries| DLQ[SQS failure queue]
        CW[CloudWatch<br/>logs, metrics, alarms, dashboard]
        FN -.-> CW
        DLQ -.-> CW
    end

    subgraph Own [Any computer with Java or Docker]
        LD[catalog-loader<br/>command-line tool] -->|5. batches of 100 over HTTP| CA[catalog-api<br/>Spring Boot]
        CA -->|6. one logged batch per track| CC[(Cassandra<br/>music_catalog)]
        CS[(Cassandra<br/>music_analytics)] --> CH[charts-api<br/>Dropwizard]
    end

    CUR -->|4. read| LD
    LD -.->|optional| CW
    SP[Streaming-Pipeline<br/>separate repository] --> CS
    Client([Client]) -->|tracks, artists| CA
    Client -->|charts| CH
```

**What has run where.** The AWS part ran on real AWS once, in a short test. Every automated test uses S3Mock and AWS's Lambda container
instead. The other part has only run on GitHub's test machines, with one Cassandra node. The two parts have **never run together on
AWS**. [TESTING.md](TESTING.md) lists what each test proves.

## The gap that this version closes

In version 1.0.0 the cleaned files stayed in S3. Nothing read them, so the pipeline and the catalog were two unconnected programs.
The smallest thing that connects them is one program that reads `curated/` and calls the API:

| Considered | Decision |
|---|---|
| A command-line loader that calls `catalog-api` | **Chosen.** No new server. The API stays the only program that writes the catalog |
| The Lambda function writes to Cassandra | No. The function would need a private network and database access, and a slow database would hold up cleaning |
| A queue between the function and the loader | No. The curated files already are a durable list of work that can be read again |
| Kafka, Step Functions or a new service | No. Nothing measured so far needs them |

## Following the data

| Step | Data | Decided here |
|---|---|---|
| 1. Label delivers a file | [Input format](README.md#input-format), up to 20 MB | |
| 2. S3 starts the function | Bucket, key, and a sequencer that orders versions of one file | Repeated and outdated events are skipped |
| 3. The function writes its results | [`curated-tracks.jsonl`](contracts/curated-tracks.jsonl): normalized ISRC, an id made from it, clean genres. Metadata: sequencer, delivery time, correlation id | Bad lines go to `quarantine/`. The last line for an ISRC wins |
| 4. The loader reads the file | The same lines, plus the metadata | Every record is checked again. Artist ids are made from names |
| 5. The loader sends batches | [`import-batch.json`](contracts/catalog-api/import-batch.json), up to 500 tracks, 8 at once | Failed tracks are sent again. Progress is saved after each finished batch |
| 6. The API stores each track | Rows in five tables | The delivery time is the write time, so the newest version wins. One track per ISRC |
| 7. Clients read | [API.md](API.md) | Tracks and artists are cached for 10 minutes |

Three values travel the whole way:

- **Track id**, made from the ISRC. The same song always lands in the same row.
- **Delivery time**, made by S3 and stored as Cassandra's write time. It decides which version wins.
- **Correlation id**, made from the file and its version. It [finds a file in every log](monitoring/README.md#follow-one-file).

## The parts

| Part | Job | Keeps state in |
|---|---|---|
| `catalog-ingest-lambda` | Clean one file | S3 only |
| `catalog-loader` | Import cleaned files | `.catalog-loader/`, one JSON file for each input |
| `catalog-api` | The only writer of the catalog, and its reader | Cassandra, and a cache in memory |
| `charts-api` | Read charts that another project produces | A cache in memory |

## Where the decisions are explained

| Topic | Page |
|---|---|
| Tables, batches, partitions, consistency | [cassandra/README.md](cassandra/README.md) |
| Guarantees and failure handling | [RELIABILITY.md](RELIABILITY.md) |
| Speed, and why the loader sends 8 batches at once | [benchmark/README.md](benchmark/README.md) |
| Logs, metrics and alarms | [monitoring/README.md](monitoring/README.md) |
| Permissions and trust | [SECURITY.md](SECURITY.md) |
| Requests and answers | [API.md](API.md) |
| Deploying to AWS, cost, removal | [DEPLOY.md](catalog-ingest-lambda/DEPLOY.md) |
