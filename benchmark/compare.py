#!/usr/bin/env python3
"""Fails if one version is clearly slower than another in the results of run.py.

    python3 benchmark/compare.py results/regression base new

Both versions must come from one run: machines differ too much to compare with stored numbers.
"""
import json, statistics, sys
from collections import defaultdict
from pathlib import Path

# shortcut: smaller slowdowns pass, because shared machines vary by several percent.
# Use a machine of our own to find those.
SLOWER = 0.75
# Writes to Cassandra are counted, not timed, so they hardly vary.
MORE_WRITES = 1.05


def compare(runs, base, new):
    """Returns a line per setting, and what is wrong."""
    groups = defaultdict(lambda: defaultdict(list))
    for run in runs:
        if not run.get("fault"):
            groups[run["records"], run["batch"], run["workers"]][run["version"]].append(run)
    lines, problems = [], []
    for (records, batch, workers), versions in sorted(groups.items()):
        if not (versions[base] and versions[new]):
            continue
        name = f"{records} records, batch {batch}, workers {workers}"
        failed = sum(r["failed_or_rejected"] for r in versions[new])
        if failed:
            problems.append(f"{name}: {failed} tracks were not imported")
        speed = [statistics.median(r["records_per_s"] for r in versions[v]) for v in (base, new)]
        writes = [statistics.median(r["cassandra"]["writes_per_record"] for r in versions[v]) for v in (base, new)]
        lines.append(f"{name}: {speed[0]:.0f} -> {speed[1]:.0f} records/s ({speed[1] / speed[0] - 1:+.0%}),"
                     f" {writes[0]} -> {writes[1]} Cassandra writes per record")
        if speed[1] < speed[0] * SLOWER:
            problems.append(f"{name}: {1 - speed[1] / speed[0]:.0%} slower")
        if writes[1] > writes[0] * MORE_WRITES:
            problems.append(f"{name}: more writes per record")
    if not lines:
        problems.append(f"no setting was measured with both {base} and {new}")
    return lines, problems


def self_test():
    def run(version, speed, writes=4.0, failed=0):
        return {"version": version, "records": 1, "batch": 1, "workers": 1, "records_per_s": speed,
                "failed_or_rejected": failed, "cassandra": {"writes_per_record": writes}}
    base = [run("a", s) for s in (100, 104, 30)]  # one slow outlier must not hide a slowdown
    assert compare(base + [run("b", 80)], "a", "b")[1] == []
    assert "slower" in compare(base + [run("b", 70)], "a", "b")[1][0]
    assert "more writes" in compare(base + [run("b", 100, writes=5.0)], "a", "b")[1][0]
    assert "not imported" in compare(base + [run("b", 100, failed=1)], "a", "b")[1][0]
    assert "no setting" in compare(base, "a", "b")[1][0]


if __name__ == "__main__":
    self_test()
    results = [json.loads(line) for line in (Path(sys.argv[1]) / "runs.jsonl").open()]
    table, wrong = compare(results, sys.argv[2], sys.argv[3])
    print("\n".join(table))
    if wrong:
        sys.exit("\n".join(["", "WORSE:"] + wrong))
    print("Not clearly slower.")
