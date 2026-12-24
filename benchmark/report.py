"""Turns raw results into Markdown tables: python3 benchmark/report.py benchmark/results/full

Every number is the median of its repeats. With several repeats, the lowest and highest rate are shown too.
"""
import json
import sys
from collections import defaultdict
from pathlib import Path
from statistics import median


def load(path):
    return [json.loads(line) for line in path.read_text().splitlines()]


def grouped(rows, *keys):
    groups = defaultdict(list)
    for row in rows:
        groups[tuple(row.get(k) for k in keys)].append(row)
    return groups


def mid(rows, *path, digits=0):
    values = []
    for value in rows:
        for step in path:
            value = value.get(step) if value else None
        if value is not None:
            values.append(value)
    return f"{median(values):,.{digits}f}" if values else "-"


def rate(rows, key):
    values = [r[key] for r in rows]
    spread = f" ({min(values):,.0f} to {max(values):,.0f})" if len(values) > 1 else ""
    return f"{median(values):,.0f}{spread}"


def table(title, head, lines):
    print(f"\n### {title}\n\n| {' | '.join(head)} |\n|{'---|' * len(head)}")
    for line in lines:
        print(f"| {' | '.join(map(str, line))} |")


def imports(runs):
    plain = [r for r in runs if not r.get("fault")]
    groups = grouped(plain, "version", "records", "workers", "batch", "pipeline")
    order = sorted(groups, key=lambda k: (k[0] == "after", bool(k[4]), k[1], k[3], k[2]))
    name = lambda k: [k[0], f"{k[1]:,}" + (" from S3" if k[4] else ""), k[2], k[3], len(groups[k])]
    first = ["Version", "Records", "Workers", "Batch", "Runs"]
    table("Imports", first + ["Seconds", "Records per second", "p50 ms", "p95 ms", "p99 ms", "Failed", "Sent again %"],
          [name(k) + [mid(g, "seconds", digits=1), rate(g, "records_per_s"),
                      *(mid(g, "api", f"p{p}_ms") for p in (50, 95, 99)),
                      sum(r["failed_or_rejected"] for r in g), mid(g, "retry_percent", digits=1)]
           for k in order for g in [groups[k]]])
    table("Resources", first + ["Machine busy %", "Cores: API", "Cassandra", "Loader", "Peak MB: API", "Cassandra", "Loader"],
          [name(k) + [mid(g, "usage", "machine", "busy_percent"),
                      *(mid(g, "usage", p, "cpu_cores", digits=2) for p in ("api", "cassandra", "loader")),
                      *(mid(g, "usage", p, "peak_memory_mb") for p in ("api", "cassandra", "loader"))]
           for k in order for g in [groups[k]]])
    table("Cassandra", first + ["Batch write p50 / p99 us", "ISRC claim p50 / p99 us", "Read p50 / p99 us",
                                "Table writes per record", "Disk bytes per input byte"],
          [name(k) + [*(mid(g, "cassandra", "requests", kind, "p50_us") + " / " + mid(g, "cassandra", "requests", kind, "p99_us")
                        for kind in ("Write", "CASWrite", "Read")),
                      mid(g, "cassandra", "writes_per_record", digits=1),
                      mid(g, "cassandra", "disk_bytes_per_input_byte", digits=1)]
           for k in order for g in [groups[k]]])

    faults = grouped([r for r in runs if r.get("fault")], "fault", "records")
    table("Recovery", ["Fault", "Records", "Runs", "Outage s", "First batch after s", "Loader gave up", "Records per second", "Sent again %", "Failed"],
          [[k[0], f"{k[1]:,}", len(g), mid(g, "recovery", "outage_s", digits=1), mid(g, "recovery", "first_batch_after_restore_s", digits=1),
            f"{sum(r['recovery']['loader_gave_up'] for r in g)} of {len(g)}", rate(g, "records_per_s"),
            mid(g, "retry_percent", digits=1), sum(r["failed_or_rejected"] for r in g)]
           for k, g in sorted(faults.items())])


def single_requests(rows):
    table("Single requests", ["Request", "Clients", "Version", "Per second", "p50 ms", "p95 ms", "p99 ms", "Failed"],
          [[k[0], k[1], k[2], rate(g, "requests_per_s"), *(mid(g, f"p{p}_ms", digits=1) for p in (50, 95, 99)), sum(r["failed"] for r in g)]
           for k, g in sorted(grouped(rows, "kind", "clients", "version").items(), key=lambda x: (x[0][:2], x[0][2] == "after"))])


def database(rows):
    table("Database", ["Question", "Option", "Threads", "Tracks or requests per second", "p50 us", "p95 us", "p99 us", "Failed"],
          [[k[0], k[1], k[2], rate(g, "tracks_per_s"), *(mid(g, f"p{p}_us") for p in (50, 95, 99)),
            next((r["error"] for r in g if r["error"]), 0)]
           for k, g in grouped([r for r in rows if "repeat" in r], "question", "option", "threads").items()])
    table("Partitions", ["Question", "Option", "Result"],
          [[r["question"], r["option"], f"fullest part has {r['fullest_to_mean']} times the mean" if "fullest_to_mean" in r else f"{r['rows']:,} rows"]
           for r in rows if "repeat" not in r and r["question"] != "environment"])


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    for file, show in (("runs.jsonl", imports), ("single-requests.jsonl", single_requests), ("database.jsonl", database)):
        if (folder / file).exists():
            show(load(folder / file))
