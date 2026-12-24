# Performance: how it is measured, and what was found

"Before" is the version that sent one batch at a time (commit `0bc19d1`). "After" is release 1.1.0 (commit `39b99e7`). It sends several at once, prepares its
database statements and makes fewer requests per track.

| 10,000 new tracks, median of 3 runs | Before | After | |
|---|---|---|---|
| Records per second | 480 | 2,520 | 5.2 times as many |
| One batch at a time, to see the other changes alone | 480 | 814 | 1.7 times as many |
| Machine busy | 33% | 84% | The time was spent waiting |

- **The largest import**, 1,000,000 tracks, took under 6 minutes (2,892 per second).
- **No record failed** in 57 imports with 2,019,000 records, 9 of them with a crash or an outage. This counts the tracks that the API
  confirmed as stored. The benchmark does not read them back. The [pipeline test](../e2e/run.sh) does, with 5,000 tracks.
- **Single reads are as fast as before,** within the noise. Single writes are 20% to 32% faster. [Details](#single-requests).
- **The limit is now Cassandra**, which uses most of the machine's processors.

**These numbers describe one shared GitHub Actions machine, not production.** The loader, the API, Cassandra and the
measuring tool share its 4 processors. There is one Cassandra node, and S3 is S3Mock. Nothing here was measured on AWS.

## How it is measured

[`run.py`](run.py) builds both versions, starts Cassandra, and empties the tables before every run. Within a round the settings
run in random order, after a warm-up. It records:

| Number | From |
|---|---|
| Total time and records per second | Start to exit of the loader, start-up included |
| API latency and throughput | The API's own access log, every request |
| Cassandra latency, writes and disk use | Cassandra's own counters, over JMX, before and after each run |
| Processor and memory | `/proc`, twice a second |
| Retries, failures, recovery time | The loader's output and progress files |
| Where time goes | Java Flight Recorder, in separate runs, because recording slows the programs down |

```bash
python3 benchmark/run.py benchmark/plans/quick.json out/quick     # Linux with Docker and JDK 17
python3 benchmark/report.py out/quick                             # the tables on this page
./gradlew :catalog-api:databaseBenchmark --args="out/database.jsonl"
```

The [Benchmark workflow](../.github/workflows/benchmark.yml) does the same on GitHub. It runs only when asked. Pull requests get
a [smaller check](../TESTING.md#speed) that compares them with their base branch on the same machine.

**The machine** ([all details](results/release/environment.json)): 4 virtual processors of an AMD EPYC 9V45, 16 GB of memory, Java 17.0.21, Cassandra
4.1.12 with a 1 GB heap, and an API heap of 768 MB. [Run 51622742393](https://github.com/Xuyji/Catalog-Services/actions/runs/51622742393)
on 24 December 2026. All raw results are in [`results/release/`](results/release).

**An earlier run** ([raw results](results/full)) measured the version before the library upgrades, on an Intel machine. Imports were slower there,
before and after, but the gain was about the same: 5.3 times.

## Results

Every number is the median of its runs, with the lowest and highest in brackets. All tracks were new, which is the slowest case. No
record failed in any run.

### Workload size

8 workers and batches of 100, unless noted.

| Records | Runs | Seconds | Records per second | API p50 / p95 / p99 (ms per batch) |
|---|---|---|---|---|
| Before: 1,000 | 3 | 2.8 | 361 (338 to 365) | 179 / - / - |
| Before: 10,000 | 3 | 20.8 | 480 (479 to 494) | 181 / 234 / 286 |
| Before: 100,000 | 1 | 176.2 | 568 | 168 / 196 / 240 |
| 1,000 | 3 | 1.2 | 807 (799 to 841) | 173 / - / - |
| 10,000 | 3 | 4.0 | 2,520 (2,036 to 2,645) | 209 / 265 / 295 |
| 100,000 | 3 | 37.3 | 2,683 (2,640 to 2,792) | 265 / 347 / 404 |
| 1,000,000 | 1 | 345.7 | 2,892 | 245 / 356 / 413 |
| 100,000, cleaned by the function and read from S3Mock | 1 | 35.3 | 2,837 | 247 / 322 / 364 |

"Before" sent one batch at a time. With 1,000 records, starting Java takes most of the time. A dash means too few requests to say. The
last row counts only the loader's time.

### Processors and memory

| Records | Machine busy | Processors used: API / Cassandra / loader | Peak memory in MB: API / Cassandra / loader |
|---|---|---|---|
| Before: 100,000 | 26% | 0.30 / 0.72 / 0.04 | 876 / 1,490 / 593 |
| 100,000 | 86% | 0.63 / 2.44 / 0.23 | 877 / 1,617 / 461 |
| 1,000,000 | 87% | 0.55 / 2.70 / 0.09 | 909 / 1,616 / 1,081 |

The loader keeps the whole file in memory. A label's file is limited to 20 MB, about 100,000 records, so 1,000,000 in one file is
more than the pipeline accepts.

### Cassandra

| Records | Batch write p50 / p99 | ISRC claim p50 / p99 | Read p50 / p99 | Table writes per record | Bytes written to disk per byte of input |
|---|---|---|---|---|---|
| Before: 100,000 | 0.10 / 0.22 ms | 0.31 / 0.45 ms | 0.05 / 0.12 ms | 10 | 15 |
| 100,000 | 0.15 / 0.92 ms | 0.45 / 1.92 ms | 0.03 / 0.54 ms | 10 | 27 |
| 1,000,000 | 0.15 / 0.92 ms | 0.45 / 1.60 ms | 0.03 / 0.45 ms | 10 | 30 |

**Why 10 writes for one track:** 5 are the catalog's own tables, 2 are the log that makes a batch all-or-nothing, and 3 belong to the
transaction that claims the ISRC. The 1,000,000 tracks wrote 7.1 GB to disk, almost half of it to merge files later (compaction).

### Failures and recovery

20,000 records, 3 runs each. The loader continued every time, and every record was confirmed as stored.

| During the import | Outage | First batch stored after it ended | Records per second, outage included | Sent again |
|---|---|---|---|---|
| Cassandra stops answering | 5.1 s | 1.4 s (0.1 to 4.4) | 1,238 | 6.8% |
| The API is killed and restarted | 4.1 s | 2.4 s (1.2 to 2.5) | 1,258 | 12% |
| The loader is killed and restarted | none | 1.2 s (1.2 to 1.7) | 2,410 | 0% |

Without a failure, no batch had to be sent again. After its own restart, the loader repeats the batches it was sending. It does not count those as "sent again".

### Single requests

3 runs of 8 seconds each.

| Request | Clients | Before, per second | After, per second | p99 before / after |
|---|---|---|---|---|
| `GET` a track | 1 | 1,352 (1,208 to 1,506) | 1,481 (1,457 to 1,657) | 3.4 / 3.2 ms |
| `GET` a track | 8 | 11,792 (10,715 to 12,168) | 11,452 (11,406 to 13,399) | 3.4 / 3.3 ms |
| `GET` a track | 32 | 15,664 (15,424 to 16,819) | 15,187 (14,370 to 15,636) | 6.3 / 7.1 ms |
| `GET` an artist's tracks | 1 | 1,682 (1,672 to 1,752) | 1,697 (1,672 to 1,770) | 1.6 / 1.5 ms |
| `GET` an artist's tracks | 8 | 6,317 (6,246 to 6,859) | 6,294 (6,166 to 6,487) | 2.9 / 2.8 ms |
| `GET` an artist's tracks | 32 | 6,945 (6,868 to 6,984) | 6,723 (6,575 to 6,853) | 9.8 / 10.5 ms |
| `PUT` a track | 1 | 487 (468 to 522) | 643 (596 to 664) | 4.6 / 3.1 ms |
| `PUT` a track | 8 | 2,097 (2,023 to 2,453) | 2,516 (2,468 to 2,521) | 10.3 / 7.7 ms |
| `PUT` a track | 32 | 3,355 (3,203 to 3,657) | 4,339 (4,144 to 4,382) | 22.3 / 18.7 ms |

**Reads:** no clear change, except about 3% slower with 32 clients. In the earlier run, all six read comparisons were slower, one of them by 31%.
Each was measured only once there, and that large drop did not repeat here.

**Writes** are faster because a write now needs fewer requests to Cassandra, and its statements are prepared.

## What the profiler showed

- **Before: waiting.** The API waited for Cassandra through 7 requests per track, one after another, while the machine was 26% to 33% busy. So
  the first fix was to send several batches at once, and the second to need fewer requests.
- **Before: reading statements.** Cassandra's parser (`org.antlr`) was among its busiest methods, because batches arrived as full text.
  It is gone from the list since the statements are prepared.
- **After: Cassandra's processor time.** With 100,000 records it uses 2.4 of the 4 processors, spread over writing, reading and handling requests, with no single slow method. The API uses 0.6.
- **The most expensive request is the ISRC claim:** 34% of the API's waiting time. It is what keeps a song from being stored twice, so it stays.

To go faster now, Cassandra needs more processors or more nodes. The lists are in the
[`profile-*.txt`](results/release) files. The profiled runs are slower, and are not used in any table above.

## Which settings to use

10,000 records, 3 runs each.

| Workers, with batches of 100 | Records per second | p99 (ms per batch) |
|---|---|---|
| 1 | 814 (739 to 815) | 150 |
| 2 | 1,348 (1,342 to 1,372) | 184 |
| 4 | 1,800 (1,731 to 2,067) | 239 |
| **8** (default) | 2,520 (2,036 to 2,645) | 295 |
| 16 | 2,502 (2,487 to 2,926) | 497 |
| 32 | 2,952 (2,584 to 3,008) | 786 |

| Batch size, with 8 workers | Records per second | p95 (ms per batch) |
|---|---|---|
| 10 | 1,721 (1,540 to 1,792) | 48 |
| 25 | 2,237 (2,179 to 2,246) | 86 |
| **100** (default) | 2,520 (2,036 to 2,645) | 265 |
| 500 | 2,629 (2,509 to 2,784) | 1,032 |

- **8 workers:** 32 were 17% faster, but each batch took about three times as long, and the database had no room left for other users.
- **Batches of 100:** 500 were only 4% faster, which is within the noise. A batch then takes over a second, and more is repeated after a failure.
- With a larger Cassandra, try more workers first.

## What these numbers do not show

- **A real cluster.** With three nodes, each write travels over a network to other copies. Latency would be higher, and more
  machines would share the work.
- **A machine of its own.** The same settings gave quite different speeds on different days. Compare only numbers from the same run.
- **Real AWS.** The function ran in AWS's container image on this machine, with S3Mock. Lambda's own speed and S3's latency are not included.
- **Hours of load.** The longest import took minutes, so large Cassandra compactions and slow leaks would not show.
- **Real catalogs.** The records are made up: 1 artist for every 10 tracks, and no errors.
