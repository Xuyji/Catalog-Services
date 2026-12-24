# Performance: how it is measured, and what was found

"Before" is the version that sent one batch at a time (commit `0bc19d1`). "After" sends several at once, prepares its
database statements and makes fewer requests per track.

| 10,000 new tracks, median of 3 runs | Before | After | |
|---|---|---|---|
| Records per second | 426 | 2,271 | 5.3 times as many |
| One batch at a time, to see the other changes alone | 426 | 650 | 1.5 times as many |
| Machine busy | 32% | 89% | The time was spent waiting |

- **The largest import**, 1,000,000 tracks, took 7 minutes (2,376 per second).
- **No record failed** in 57 imports with 2,019,000 records, 9 of them with a crash or an outage. This counts the tracks that the API
  confirmed as stored. The benchmark does not read them back. The [pipeline test](../e2e/run.sh) does, with 5,000 tracks.
- **Single reads became slower:** `GET /v1/tracks/{id}` by 6% to 31%. [Details](#single-requests).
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

**The machine** ([all details](results/full/environment.json)): 4 virtual processors of an Intel Xeon 6975P-C, 16 GB of memory, Java 17.0.21, Cassandra
4.1.12 with a 1 GB heap, and an API heap of 768 MB. [Run 51515777278](https://github.com/Xuyji/Catalog-Services/actions/runs/51515777278)
on 24 December 2026 at commit `f88ea10`. All raw results are in [`results/full/`](results/full).

## Results

Every number is the median of its runs, with the lowest and highest in brackets. All tracks were new, which is the slowest case. No
record failed in any run.

### Workload size

8 workers and batches of 100, unless noted.

| Records | Runs | Seconds | Records per second | API p50 / p95 / p99 (ms per batch) |
|---|---|---|---|---|
| Before: 1,000 | 3 | 3.2 | 312 (304 to 329) | 222 / - / - |
| Before: 10,000 | 3 | 23.5 | 426 (411 to 430) | 215 / 247 / 261 |
| Before: 100,000 | 1 | 216.8 | 461 | 211 / 227 / 249 |
| 1,000 | 3 | 1.3 | 764 (760 to 770) | 227 / - / - |
| 10,000 | 3 | 4.4 | 2,271 (1,925 to 2,274) | 249 / 314 / 330 |
| 100,000 | 3 | 44.4 | 2,253 (2,223 to 2,298) | 335 / 407 / 456 |
| 1,000,000 | 1 | 420.9 | 2,376 | 312 / 436 / 489 |
| 100,000, cleaned by the function and read from S3Mock | 1 | 43.3 | 2,307 | 328 / 396 / 453 |

"Before" sent one batch at a time. With 1,000 records, starting Java takes most of the time. A dash means too few requests to say. The
last row counts only the loader's time.

### Processors and memory

| Records | Machine busy | Processors used: API / Cassandra / loader | Peak memory in MB: API / Cassandra / loader |
|---|---|---|---|
| Before: 100,000 | 27% | 0.30 / 0.81 / 0.03 | 915 / 1,553 / 577 |
| 100,000 | 91% | 0.68 / 2.68 / 0.19 | 856 / 1,625 / 545 |
| 1,000,000 | 93% | 0.64 / 2.90 / 0.07 | 863 / 1,662 / 1,381 |

The loader keeps the whole file in memory. A label's file is limited to 20 MB, about 100,000 records, so 1,000,000 in one file is
more than the pipeline accepts.

### Cassandra

| Records | Batch write p50 / p99 | ISRC claim p50 / p99 | Read p50 / p99 | Table writes per record | Bytes written to disk per byte of input |
|---|---|---|---|---|---|
| Before: 100,000 | 0.12 / 0.26 ms | 0.37 / 0.54 ms | 0.07 / 0.15 ms | 10 | 17 |
| 100,000 | 0.22 / 1.11 ms | 0.64 / 2.30 ms | 0.05 / 0.64 ms | 10 | 29 |
| 1,000,000 | 0.22 / 1.33 ms | 0.64 / 2.30 ms | 0.05 / 0.64 ms | 10 | 32 |

**Why 10 writes for one track:** 5 are the catalog's own tables, 2 are the log that makes a batch all-or-nothing, and 3 belong to the
transaction that claims the ISRC. The 1,000,000 tracks wrote 7.5 GB to disk, almost half of it to merge files later (compaction).

### Failures and recovery

20,000 records, 3 runs each. The loader continued every time, and every record was confirmed as stored.

| During the import | Outage | First batch stored after it ended | Records per second, outage included | Sent again |
|---|---|---|---|---|
| Cassandra stops answering | 5.1 s | 1.7 s (1.3 to 4.1) | 1,377 | 5.8% |
| The API is killed and restarted | 4.3 s | 1.5 s (1.5 to 1.8) | 1,120 | 12% |
| The loader is killed and restarted | none | 1.3 s (1.2 to 1.5) | 2,174 | 0% |

Without a failure, no batch had to be sent again. After its own restart, the loader repeats the batches it was sending. It does not count those as "sent again".

### Single requests

One run of 8 seconds each, so small differences mean little.

| Request | Clients | Before, per second | After, per second | p99 before / after |
|---|---|---|---|---|
| `GET` a track | 1 | 1,365 | 1,225 (-10%) | 2.2 / 2.7 ms |
| `GET` a track | 8 | 12,188 | 11,497 (-6%) | 3.5 / 3.1 ms |
| `GET` a track | 32 | 19,004 | 13,167 (-31%) | 5.5 / 9.1 ms |
| `GET` an artist's tracks | 32 | 6,009 | 5,515 (-8%) | 10.8 / 12.1 ms |
| `PUT` a track | 32 | 2,838 | 3,416 (+20%) | 21.5 / 20.9 ms |

**Reads became slower in all six comparisons.** The cause was not measured. The new correlation ids and latency histograms add work to every
request, so they are the first suspects.

## What the profiler showed

- **Before: waiting.** The API waited for Cassandra through 7 requests per track, one after another, while the machine was 27% to 36% busy. So
  the first fix was to send several batches at once, and the second to need fewer requests.
- **Before: reading statements.** Cassandra's parser (`org.antlr`) was among its busiest methods, because batches arrived as full text.
  It is gone from the list since the statements are prepared.
- **After: Cassandra's processor time.** It uses 2.7 of the 4 processors, spread over writing, reading and handling requests, with no single slow method. The API uses 0.7.
- **The most expensive request is the ISRC claim:** 35% of the API's waiting time. It is what keeps a song from being stored twice, so it stays.

To go faster now, Cassandra needs more processors or more nodes. The lists are in the
[`profile-*.txt`](results/full) files. The profiled runs are slower, and are not used in any table above.

## Which settings to use

10,000 records, 3 runs each.

| Workers, with batches of 100 | Records per second | p99 (ms per batch) |
|---|---|---|
| 1 | 650 (624 to 656) | 159 |
| 2 | 1,169 (1,162 to 1,181) | 189 |
| 4 | 1,547 (1,492 to 1,836) | 342 |
| **8** (default) | 2,271 (1,925 to 2,274) | 330 |
| 16 | 2,053 (2,046 to 2,332) | 647 |
| 32 | 2,459 (2,392 to 2,534) | 976 |

| Batch size, with 8 workers | Records per second | p95 (ms per batch) |
|---|---|---|
| 10 | 1,612 (1,540 to 1,694) | 52 |
| 25 | 1,980 (1,961 to 2,022) | 105 |
| **100** (default) | 2,271 (1,925 to 2,274) | 314 |
| 500 | 2,304 (2,040 to 2,393) | 1,178 |

- **8 workers:** 32 were only 8% faster, but each batch took three times as long, and the database had no room left for other users.
- **Batches of 100:** 500 were no faster. A batch then takes over a second, and more is repeated after a failure.
- With a larger Cassandra, try more workers first.

## What these numbers do not show

- **A real cluster.** With three nodes, each write travels over a network to other copies. Latency would be higher, and more
  machines would share the work.
- **A machine of its own.** The same settings gave quite different speeds on different days. Compare only numbers from the same run.
- **Real AWS.** The function ran in AWS's container image on this machine, with S3Mock. Lambda's own speed and S3's latency are not included.
- **Hours of load.** The longest import took minutes, so large Cassandra compactions and slow leaks would not show.
- **Real catalogs.** The records are made up: 1 artist for every 10 tracks, and no errors.
