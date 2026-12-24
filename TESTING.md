# Tests

Everything here runs from a clean clone, without an AWS account. S3 is always a stand-in (S3Mock).

| Command | Needs | Runs |
|---|---|---|
| `./gradlew build` | JDK 17 | 132 unit and contract tests |
| `./gradlew integrationTest` | JDK 17, Docker | 22 tests against a real Cassandra, which they start and remove themselves |
| `e2e/run.sh` | Linux or WSL 2 with JDK 17, Docker, `curl`, `jq`, `unzip` | The whole pipeline, from a file in S3 to rows in Cassandra |

`e2e/run.sh` removes its containers and files when everything passed. After a failure it leaves them for you to look at:
`e2e/run.sh logs` shows the logs, `e2e/run.sh stop` cleans up. To repeat single steps, name them, for example
`e2e/run.sh start deliver load`.

## Results

All tests pass. These are the results of [CI run 51515861595](https://github.com/Xuyji/Catalog-Services/actions/runs/51515861595) on 24 December 2026,
from a clean clone on a GitHub machine:

| Test | Result | Time |
|---|---|---|
| Unit and contract tests, with the build | 131 of 131 passed. One more was added since | 49 s |
| Tests with a real Cassandra | 22 of 22 passed | 3 min 26 s |
| The whole pipeline | 10 of 10 steps passed | 5 min |
| An import of 5,000 tracks that is stopped, killed, and loses Cassandra and the API | Finished, with every track stored | 87 s |
| Ten files, each given to two workers at the same moment | Always one correct result. In 6 of 10, S3Mock refused the second write. In the other 4, both wrote the same content | 3 s |
| AWS template, scripts and alert rules | All passed | 25 s |

**On real AWS,** only the ingestion function was tested, once, for version 1.0.0. The results are [in the README](README.md#aws-execution-evidence).
[A larger test](catalog-ingest-lambda/AWS-TEST.md) is planned but has not been run.

## Which test covers what

| Workflow | Alone | With real parts |
|---|---|---|
| Clean a label's file | `CatalogFeedProcessorTest`, `CatalogFeedHandlerTest`, `LambdaEventTest` | `S3IntegrationTest` (AWS SDK and S3Mock); `deliver` (the real zip in AWS's Lambda container) |
| The same event twice, or late | `CatalogFeedHandlerTest` | `S3IntegrationTest`; `same_event_twice_at_once` |
| Import into the catalog | `CatalogLoaderTest`, `CuratedTrackTest`, `S3SourceTest` | `load`, `redeliver` |
| Store a track in five tables | `TrackImportControllerTest` | `CatalogCassandraTest`; `consistency` |
| Read tracks and artists | `CatalogControllerTest` | `DatabaseUseTest`; `load` |
| Read charts | `ChartsResourceTest` | `CassandraChartRepositoryTest` |
| Follow a file through the logs | `EventLogTest`, `LogTest` | `trace` |
| AWS resources and alarms | `TemplateTest`, `sam validate`, `promtool` | `metrics`. Once, by hand, [on AWS](README.md#aws-execution-evidence) |

Lower-case names are steps of [`e2e/run.sh`](e2e/run.sh).

**Contracts.** The files in [`contracts/`](contracts/README.md) are what the programs send each other. Both sides are tested with the
same files, so neither can change a format alone.

**Simultaneous work.** Eight writers on one track or one ISRC (`CatalogCassandraTest`), several workers in one import
(`CatalogLoaderTest`), two function containers with one event, and two loaders with two versions of one file (`e2e/run.sh`).

## Failures that are caused on purpose

| Failure | Test |
|---|---|
| Cassandra stops answering | `CassandraOutageTest` pauses it: tracks are reported as failed within 20 seconds, no track is half written, and sending again works. `interrupt` does it during a real import |
| Cassandra or the API goes down | `interrupt` |
| The loader is stopped or killed | `interrupt` |
| The API answers with errors, nonsense, or not at all, or its answer gets lost | `CatalogLoaderTest` |
| S3 refuses a read or a write, or another worker was faster | `CatalogFeedHandlerTest`, `S3IntegrationTest` |
| The tables disagree | `CatalogCassandraTest`, `consistency` |
| CloudWatch cannot be reached | `EventLogTest` |

## Speed

Two checks look for changes that make the pipeline slower:

- **Requests per track.** `DatabaseUseTest` counts the database requests for one new track. The number is exact, so one extra request fails it.
- **Records per second.** The [Performance workflow](.github/workflows/performance.yml) runs on pull requests that change the code or the
  schema. It builds the pull request and its base branch, and imports the same tracks with both, in turn, five times on one
  machine. It fails if the median is over 25% slower, if a track is lost, or if Cassandra writes over 5% more per track.

Speeds are never compared with stored numbers, because GitHub's machines differ too much. Slowdowns under 25% pass
unnoticed. [benchmark/](benchmark/README.md) has the detailed measurements.

Why 25%: in [the first full run](https://github.com/Xuyji/Catalog-Services/actions/runs/51515861803), both versions had the same pipeline
code, and still differed by 9% with one worker and 1% with eight. A real slowdown is caught: given the
[benchmark results](benchmark/README.md) the wrong way round, with the old version as the new one, the check fails with "34% slower".

## Continuous integration

[CI](.github/workflows/ci.yml) runs four jobs on every pull request, with the commands above:

| Job | Runs |
|---|---|
| Build and unit tests | `./gradlew build` |
| SAM template and scripts | `sam validate --lint`, ShellCheck, the script that resends failed events with a stand-in for the AWS CLI, and the Prometheus alert tests |
| S3 file to Cassandra, end to end | `e2e/run.sh`, one step at a time |
| Both APIs with Cassandra | `./gradlew integrationTest`, then `docker compose up` and a call to each API |

## Not covered

- **Real AWS.** The trigger, permissions, retries, the failure queue and the first alarms were checked once on a real
  deployment, not on every change. The dashboard and the newer alarms have never been deployed.
- **Several Cassandra nodes.** All tests use one node.
- **The Kubernetes files.** Nothing runs them.
- **Long runs.** The longest test takes minutes.
