#!/usr/bin/env python3
"""Measures catalog-loader, catalog-api and Cassandra together. Linux with Docker and JDK 17 only.

    python3 benchmark/run.py benchmark/plans/quick.json results/quick

A plan names the versions to compare and the runs to make. Every run starts with empty tables, imports
generated tracks and writes one line to runs.jsonl. requests.csv.gz has every API request.
"""
import csv, gzip, json, os, platform, random, re, shutil, signal, subprocess, sys, threading, time
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
API = "http://127.0.0.1:8090"
TABLES = ["tracks", "tracks_by_artist", "tracks_by_isrc", "artist_rows_by_track", "artists"]
TICKS = os.sysconf("SC_CLK_TCK")
CASSANDRA = "benchmark-cassandra"


def sh(*command, **options):
    return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE, **options).stdout.strip()


def percentile(ordered, p):
    """Nearest rank. None if there are too few values for this percentile to mean anything."""
    if len(ordered) < 100 / (100 - p):
        return None
    return ordered[min(len(ordered) - 1, max(0, -(-len(ordered) * p // 100) - 1))]


# --- Test data: the same for every run of one size -----------------------------------------------

FILE_RECORDS = 100_000  # what a label could deliver in one file: the function takes up to 20 MB


def curated_files(work, records):
    """A folder with one file per 100,000 records, as catalog-loader would find them."""
    folder = work / f"curated-{records}"
    if not folder.exists():
        folder.mkdir()
        rnd = random.Random(records)
        words = [w.title() for w in "blue river night city golden fire dream slow dance heart stone light".split()]
        for first in range(0, records, FILE_RECORDS):
            lines = []
            for n in range(first, min(first + FILE_RECORDS, records)):
                isrc = f"QZ{n // 10_000_000:03d}{n % 10_000_000:07d}"
                lines.append(json.dumps({
                    "trackId": "t-" + isrc.lower(), "isrc": isrc,
                    "title": " ".join(rnd.choices(words, k=rnd.randint(1, 6))),
                    "artistName": f"Artist {rnd.randrange(records // 10)}",
                    "durationMs": rnd.randint(60_000, 400_000),
                    "releaseDate": f"{rnd.randint(1990, 2026)}-{rnd.randint(1, 12):02d}-{rnd.randint(1, 28):02d}",
                    "genres": sorted(rnd.sample(["pop", "rock", "jazz", "indie", "folk"], rnd.randint(0, 3))),
                    "explicit": rnd.random() < 0.2, "sourceFile": "incoming/benchmark.jsonl",
                }, separators=(",", ":")) + "\n")
            path = folder / f"{first // FILE_RECORDS:03d}.jsonl"
            path.write_text("".join(lines))
            os.utime(path, (1_790_000_000, 1_790_000_000))  # the delivery time; it must be in the past
    return folder


def label_file(work, records):
    """The same tracks as a label would deliver them, before the ingestion function."""
    path = work / f"label-{records}.jsonl"
    with path.open("w") as out:
        for line in (curated_files(work, records) / "000.jsonl").open():
            t = json.loads(line)
            out.write(json.dumps({"isrc": t["isrc"], "title": t["title"], "artist_name": t["artistName"],
                                  "duration_ms": t["durationMs"], "release_date": t["releaseDate"],
                                  "genres": t["genres"], "explicit": t["explicit"]}, separators=(",", ":")) + "\n")
    return path


# --- S3Mock and the ingestion function in AWS's Lambda container. Neither is AWS. -----------------

AWS = {"AWS_ACCESS_KEY_ID": "local", "AWS_SECRET_ACCESS_KEY": "local", "AWS_REGION": "us-east-1",
       "AWS_ENDPOINT_URL_S3": "http://127.0.0.1:9090"}
AWS_ENV = {**os.environ, **AWS}


def start_function(work, function_zip):
    task = work / "task"
    sh("unzip", "-q", function_zip, "-d", str(task))
    sh("docker", "run", "-d", "--name", "benchmark-s3", "--network", "host", "adobe/s3mock:4.12.4")
    sh("docker", "run", "-d", "--name", "benchmark-function", "--network", "host", "-v", f"{task}:/var/task:ro",
       *[x for k, v in AWS.items() for x in ("-e", f"{k}={v}")],
       "public.ecr.aws/lambda/java:17", "com.musicdata.ingest.CatalogFeedHandler::handleRequest")
    deadline = time.time() + 60
    while subprocess.run(["aws", "s3", "mb", "s3://demo"], capture_output=True, env=AWS_ENV).returncode:
        if time.time() > deadline:
            raise SystemExit("S3Mock did not start")
        time.sleep(1)


def ingest(work, records, number):
    """Delivers a file and runs the function. Returns the curated folder in S3 and the seconds it took."""
    key = f"run{number}/tracks.jsonl"
    sh("aws", "s3", "cp", "--quiet", str(label_file(work, records)), f"s3://demo/incoming/{key}", env=AWS_ENV)
    event = (HERE.parent / "catalog-ingest-lambda/src/test/resources/s3-object-created.json").read_text()
    event = event.replace("%BUCKET%", "demo").replace("%KEY%", "incoming/" + key).replace("%SEQUENCER%", "0A")
    began = time.time()
    url = "http://127.0.0.1:8080/2015-03-31/functions/function/invocations"
    answer = json.load(urllib.request.urlopen(url, event.encode(), timeout=300))
    seconds = time.time() - began
    if answer.get("validRecords") != records:
        raise SystemExit(f"the function answered {answer}")
    return f"s3://demo/curated/catalog/run{number}/", seconds


# --- Cassandra -----------------------------------------------------------------------------------

def start_cassandra(profile_dir=None):
    subprocess.run(["docker", "rm", "-f", CASSANDRA], capture_output=True)
    options = []
    if profile_dir:
        profile_dir.mkdir(parents=True, exist_ok=True)
        profile_dir.chmod(0o777)
        options = ["-v", f"{profile_dir}:/profile", "-e",
                   "JVM_EXTRA_OPTS=-XX:StartFlightRecording=settings=profile,filename=/profile/cassandra.jfr,dumponexit=true"]
    # The host network makes its local-only JMX port reachable. Heap as in docker-compose.yml.
    sh("docker", "run", "-d", "--name", CASSANDRA, "--network", "host", "-e", "MAX_HEAP_SIZE=1G",
       "-e", "HEAP_NEWSIZE=256M", *options, "cassandra:4.1")
    deadline = time.time() + 180
    while subprocess.run(["docker", "exec", CASSANDRA, "cqlsh", "-e", "DESCRIBE KEYSPACES"], capture_output=True).returncode:
        if time.time() > deadline:
            raise SystemExit("Cassandra did not start")
        time.sleep(3)
    with (HERE.parent / "cassandra/catalog-schema.cql").open() as schema:
        subprocess.run(["docker", "exec", "-i", CASSANDRA, "cqlsh"], stdin=schema, check=True)


def cql(statement):
    return sh("docker", "exec", CASSANDRA, "cqlsh", "--request-timeout", "120", "-e", statement)


def nodetool(*arguments):
    return sh("docker", "exec", CASSANDRA, "nodetool", *arguments)


def empty_tables():
    for table in TABLES:
        cql(f"TRUNCATE music_catalog.{table}")
    nodetool("clearsnapshot", "--all")  # a truncate keeps a copy of the data
    nodetool("flush")
    time.sleep(2)


def cassandra_pid():
    return int(sh("docker", "inspect", "-f", "{{.State.Pid}}", CASSANDRA))


def cassandra_stats():
    stats = json.loads(sh("java", str(HERE / "CassandraStats.java")))
    io = sh("sudo", "cat", f"/proc/{cassandra_pid()}/io")
    stats["diskBytes"] = int(re.search(r"^write_bytes: (\d+)", io, re.M)[1])
    return stats


def bucket_percentile(counts, p):
    """Upper edge, in microseconds, of the Cassandra histogram bucket that holds the percentile."""
    edges = [1]
    while len(edges) < len(counts):
        edges.append(max(round(edges[-1] * 1.2), edges[-1] + 1))
    seen, total = 0, sum(counts)
    for edge, count in zip(edges, counts):
        seen += count
        if total and seen >= total * p / 100:
            return edge
    return None


def cassandra_summary(before, after, records, input_bytes):
    delta = {k: after[k] - before[k] for k in after if isinstance(after[k], int)}
    out = {"gc_ms": delta["gcMillis"], "requests": {}}
    for scope in ("Read", "Write", "CASRead", "CASWrite"):
        count = delta[scope + ".count"]
        if count:
            out["requests"][scope] = {
                "count": count, "mean_us": round(delta[scope + ".totalMicros"] / count),
                "timeouts": delta[scope + ".timeouts"],
                **{f"p{p}_us": bucket_percentile(after[scope + ".recent"], p) for p in (50, 95, 99)}}
    writes = {k[:-7]: v for k, v in delta.items() if k.endswith(".writes")}
    out["table_writes"] = writes
    out["writes_per_record"] = round(sum(writes.values()) / records, 2)
    out["flushed_bytes"] = sum(v for k, v in delta.items() if k.endswith(".flushedBytes"))
    out["compacted_bytes"] = sum(v for k, v in delta.items() if k.endswith(".compactedBytes"))
    out["disk_bytes"] = delta["diskBytes"]
    out["disk_bytes_per_input_byte"] = round(delta["diskBytes"] / input_bytes, 2)
    return out


# --- catalog-api ---------------------------------------------------------------------------------

class Api:
    def __init__(self, version, work, profile=None):
        self.logs = work / "access"
        shutil.rmtree(self.logs, ignore_errors=True)
        options = ["-Xms768m", "-Xmx768m"]  # 75% of the 1 GiB limit in k8s/catalog-api.yaml
        if profile:
            options += ["-XX:FlightRecorderOptions=stackdepth=200",
                        f"-XX:StartFlightRecording=settings=profile,filename={profile},dumponexit=true,jdk.ThreadPark#threshold=0ms"]
        self.command = ["java", *options, "-jar", version["api"], "--server.port=8090",
                        "--server.tomcat.accesslog.enabled=true", "--server.tomcat.accesslog.buffered=false",
                        f"--server.tomcat.accesslog.directory={self.logs}",
                        "--server.tomcat.accesslog.pattern=%{begin:msec}t %m %U %s %D"]
        self.output = (work / "api.log").open("a")
        self.start()

    def start(self):
        self.process = subprocess.Popen(self.command, stdout=self.output, stderr=self.output)
        deadline = time.time() + 90
        while True:
            try:
                urllib.request.urlopen(API + "/actuator/health/readiness", timeout=2).read()
                return
            except OSError:
                if time.time() > deadline or self.process.poll() is not None:
                    raise SystemExit("catalog-api did not start; see api.log")
                time.sleep(0.1)

    def stop(self, how=signal.SIGTERM):
        self.process.send_signal(how)
        self.process.wait(60)

    def requests(self, since_ms):
        """(start in ms, status, duration in microseconds) of each batch request."""
        found = []
        for log in self.logs.glob("*"):
            for line in log.read_text().splitlines():
                start, method, path, status, micros = line.split()
                if path == "/v1/tracks/batch" and int(start) >= since_ms:
                    found.append((int(start), int(status), int(micros)))
        return sorted(found)


# --- Measuring -----------------------------------------------------------------------------------

class Sampler(threading.Thread):
    """Memory and CPU of each process, and of the whole machine, twice a second."""

    def __init__(self, processes):
        super().__init__(daemon=True)
        self.processes, self.done, self.samples = processes, threading.Event(), []

    def sample(self):
        now = {"t": time.time()}
        for name, pid in self.processes.items():
            try:
                fields = Path(f"/proc/{pid()}/stat").read_text().rsplit(")", 1)[1].split()
                now[name] = ((int(fields[11]) + int(fields[12])) / TICKS, int(fields[21]) * 4096)
            except (OSError, IndexError):
                pass  # not running at this moment
        now["machine"] = [int(v) for v in Path("/proc/stat").read_text().split("\n", 1)[0].split()[1:9]]
        self.samples.append(now)

    def run(self):
        while not self.done.wait(0.5):
            self.sample()

    def summary(self):
        first, last = self.samples[0], self.samples[-1]
        out = {}
        for name in self.processes:
            seen = [s for s in self.samples if name in s]
            if len(seen) > 1:
                seconds = seen[-1]["t"] - seen[0]["t"]
                cpu = [s[name][0] for s in seen]  # starts again from 0 if the process was restarted
                spent = sum(b - a if b >= a else b for a, b in zip(cpu, cpu[1:]))
                out[name] = {"cpu_cores": round(spent / seconds, 2), "cpu_seconds": round(spent, 1),
                             "peak_memory_mb": round(max(s[name][1] for s in seen) / 1e6)}
        used = [b - a for a, b in zip(first["machine"], last["machine"])]
        total = sum(used) or 1  # user nice system idle iowait irq softirq steal
        out["machine"] = {"busy_percent": round(100 * (total - used[3] - used[4]) / total, 1),
                          "iowait_percent": round(100 * used[4] / total, 1), "steal_percent": round(100 * used[7] / total, 1)}
        return out


class Loader:
    def __init__(self, version, source, run, state):
        command = [version["loader"], str(source), "--api", API, "--state-dir", str(state), "--batch-size", str(run["batch"])]
        if version.get("has_workers"):
            command += ["--workers", str(run["workers"])]
        self.lines = []
        self.process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=AWS_ENV)
        self.reader = threading.Thread(target=self.read, daemon=True)
        self.reader.start()

    def read(self):
        for line in self.process.stdout:
            self.lines.append((time.time(), line.rstrip()))

    def wait(self):
        code = self.process.wait()
        self.ended = time.time()
        self.reader.join()
        return code

    def wait_for_lines(self, target):
        while not any(int(m[1]) >= target for _, l in self.lines if (m := re.match(r"\s+(\d+) lines done", l))):
            if self.process.poll() is not None:
                raise SystemExit("the loader ended early: " + str(self.lines[-3:]))
            time.sleep(0.01)

    def first_success_after(self, moment):
        return next(t for t, l in self.lines if t >= moment and "lines done" in l)


def fault(run, api, loader, version, source, state):
    """Breaks something halfway. Returns the loader that finishes the import, and what was measured."""
    kind = run["fault"]
    loader.wait_for_lines(run["records"] // 2)
    broken = time.time()
    if kind == "cassandra-pause":
        sh("docker", "pause", CASSANDRA)
        time.sleep(5)
        sh("docker", "unpause", CASSANDRA)
        restored = time.time()
    elif kind == "api-kill":
        api.stop(signal.SIGKILL)
        api.start()
        restored = time.time()
    elif kind == "loader-kill":
        loader.process.kill()
        loader.wait()
        restored = time.time()
        loader = Loader(version, source, run, state)
    code = loader.wait()
    if code:  # it gave up during the outage: run it again, as a person would
        loader = Loader(version, source, run, state)
        loader.wait()
    return loader, {"kind": kind, "outage_s": round(restored - broken, 2), "loader_gave_up": bool(code),
                    "first_batch_after_restore_s": round(loader.first_success_after(restored) - restored, 2)}


def measure(run, version, api, work, requests_out):
    source = curated_files(work, run["records"])
    input_bytes = sum(f.stat().st_size for f in source.iterdir())
    empty_tables()
    function_seconds = None
    if run.get("pipeline"):
        source, function_seconds = ingest(work, run["records"], run["id"])
    state = work / "state"
    shutil.rmtree(state, ignore_errors=True)
    before = cassandra_stats()
    began = time.time()
    loader = Loader(version, source, run, state)
    current = [loader]
    sampler = Sampler({"api": lambda: api.process.pid, "cassandra": cassandra_pid_cached, "loader": lambda: current[0].process.pid})
    sampler.start()
    recovery = None
    if run.get("fault"):
        loader, recovery = fault(run, api, loader, version, source, state)
    code = loader.process.poll() if run.get("fault") else loader.wait()
    seconds = loader.ended - began
    sampler.done.set()
    sampler.join()
    nodetool("flush")  # so that the disk figures include all of this run's data
    after = cassandra_stats()

    imported = sum(json.loads(p.read_text())["imported"] for p in state.glob("*.json"))
    requests = api.requests(int(began * 1000) - 1)
    micros = sorted(r[2] for r in requests)
    window = max(r[0] + r[2] / 1000 for r in requests) / 1000 - requests[0][0] / 1000
    for start, status, duration in requests:
        requests_out.writerow([run["id"], start, status, duration])
    retried = sum(int(m[1]) for _, l in loader.lines if (m := re.match(r"\s+(\d+) track\(s\) to send again", l)))
    return {
        **run, "exit_code": code, "seconds": round(seconds, 3), "records_per_s": round(run["records"] / seconds, 1),
        "api": {"requests": len(requests), "requests_per_s": round(len(requests) / window, 2),
                "tracks_per_s": round(run["records"] / window, 1),
                "p50_ms": micros and percentile(micros, 50) / 1000,
                **{f"p{p}_ms": (v := percentile(micros, p)) and v / 1000 for p in (95, 99)},
                "not_200": sum(r[1] != 200 for r in requests)},
        "function_seconds": function_seconds and round(function_seconds, 3),
        "imported": imported, "failed_or_rejected": run["records"] - imported,
        "retried_tracks": retried, "retry_percent": round(100 * retried / run["records"], 3),
        "recovery": recovery, "usage": sampler.summary(),
        "cassandra": cassandra_summary(before, after, run["records"], input_bytes)}


_pid = [None]
def cassandra_pid_cached():
    return _pid[0]


def environment(plan):
    cpu = re.search(r"model name\s*: (.*)", Path("/proc/cpuinfo").read_text())
    memory = re.search(r"MemTotal:\s+(\d+)", Path("/proc/meminfo").read_text())
    return {
        "date": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "cpu": cpu and cpu[1], "logical_cpus": os.cpu_count(),
        "memory_gb": round(int(memory[1]) / 1e6, 1), "os": platform.platform(),
        "disk": sh("df", "-h", "--output=source,fstype,size", "/").splitlines()[-1],
        "java": subprocess.run(["java", "-version"], capture_output=True, text=True).stderr.splitlines(),
        "docker": sh("docker", "--version"), "cassandra": nodetool("version"),
        "cassandra_image": sh("docker", "inspect", "-f", "{{.Image}}", CASSANDRA),
        "cassandra_heap": "1G (new 256M)", "api_heap": "768M",
        "github_run": os.environ.get("GITHUB_RUN_ID"), "commit": os.environ.get("GITHUB_SHA"), "plan": plan}


def build(name, version):
    """Builds the version in this checkout, or the one at version["ref"]."""
    source = HERE.parent
    if version.get("ref"):
        source = Path("/tmp/benchmark-source-" + name)
        if not source.exists():
            ref = os.path.expandvars(version["ref"])
            sh("git", "fetch", "-q", "--depth", "1", "origin", ref)
            sh("git", "worktree", "add", "-f", "--detach", str(source), ref)
    gradle = ["./gradlew", "-q", ":catalog-api:bootJar", ":catalog-loader:installDist", ":catalog-ingest-lambda:build", "-x", "test"]
    for _ in range(3):  # Maven Central sometimes refuses a download because of too many requests
        if subprocess.run(gradle, cwd=source).returncode == 0:
            break
        time.sleep(60)
    else:
        raise SystemExit(f"could not build {name}")
    version["api"] = str(next((source / "catalog-api/build/libs").glob("catalog-api-*[0-9].jar")))  # versions differ in number
    version["function"] = str(source / "catalog-ingest-lambda/build/distributions/catalog-ingest-lambda.zip")
    version["loader"] = str(source / "catalog-loader/build/install/catalog-loader/bin/catalog-loader")


def measure_single_requests(name, version, repeat, work, out):
    """Reads and writes of one track at a time, on a catalog of 10,000 tracks."""
    empty_tables()
    state = work / f"state-single-{name}-{repeat}"
    if Loader(version, curated_files(work, 10_000), {"batch": 100, "workers": 4}, state).wait():
        raise SystemExit("could not load the tracks for the single requests")
    with (out / "single-requests.jsonl").open("a") as results:
        for clients in (1, 8, 32):
            for line in sh("java", str(HERE / "RequestLoad.java"), API, "10000", str(clients), "8").splitlines():
                results.write(json.dumps({"version": name, "repeat": repeat, **json.loads(line)}) + "\n")
                print(name, line, flush=True)


def main():
    plan = json.loads(Path(sys.argv[1]).read_text())
    out = Path(sys.argv[2])
    out.mkdir(parents=True, exist_ok=True)
    work = Path("/tmp/benchmark")
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir()
    for name, version in plan["versions"].items():
        build(name, version)
    if any(r.get("pipeline") for r in plan["runs"]):
        start_function(work, version["function"])  # of the last version, which is the newest
    start_cassandra()
    _pid[0] = cassandra_pid()
    (out / "environment.json").write_text(json.dumps(environment(plan), indent=1) + "\n")
    rnd = random.Random(1)
    number = 0
    with (out / "runs.jsonl").open("w") as runs, gzip.open(out / "requests.csv.gz", "wt", newline="") as raw:
        requests_out = csv.writer(raw)
        requests_out.writerow(["run", "start_ms", "status", "duration_us"])
        for repeat in range(1, plan["repeats"] + 1):
            # Each version goes first as often as the other, in case the machine changes over time.
            for name, version in list(plan["versions"].items())[::1 if repeat % 2 else -1]:
                api = Api(version, work)
                todo = [r for r in plan["runs"] if name in r.get("versions", plan["versions"]) and repeat <= r.get("repeats", 99)]
                rnd.shuffle(todo)  # so that a slow moment does not always hit the same setting
                measure({"id": "warm-up", "records": 5000, "batch": 100, "workers": 4}, version, api, work, csv.writer(open(os.devnull, "w")))
                for settings in todo:
                    number += 1
                    run = {"id": number, "version": name, "repeat": repeat, "workers": 1, "batch": 100,
                           **{k: v for k, v in settings.items() if k not in ("versions", "repeats")}}
                    if not version.get("has_workers"):
                        run["workers"] = 1
                    result = measure(run, version, api, work, requests_out)
                    runs.write(json.dumps(result) + "\n")
                    runs.flush()
                    print(f"{number:3} {name} {run['records']:7} records, batch {run['batch']}, {run['workers']} workers"
                          f"{' ' + run['fault'] if run.get('fault') else ''}: {result['seconds']:.1f} s,"
                          f" {result['records_per_s']:.0f}/s, p50 {result['api']['p50_ms']} ms, p99 {result['api']['p99_ms']} ms,"
                          f" cpu {result['usage']['machine']['busy_percent']}%, failed {result['failed_or_rejected']}", flush=True)
                if repeat <= plan.get("single_request_repeats", 0):
                    measure_single_requests(name, version, repeat, work, out)
                api.stop()
        # Profiled runs come last and are not timed: profiling slows the programs down.
        for settings in plan.get("profiles", []):
            name = f"{settings['version']}-batch{settings['batch']}-workers{settings.get('workers', 1)}"
            folder = work / ("profile-" + name)
            start_cassandra(folder)
            _pid[0] = cassandra_pid()
            version = plan["versions"][settings["version"]]
            api = Api(version, work, folder / "api.jfr")
            result = measure({"id": "profile", "workers": 1, **settings}, version, api, work, csv.writer(open(os.devnull, "w")))
            api.stop()
            sh("docker", "stop", "-t", "60", CASSANDRA)
            for part in ("api", "cassandra"):
                recording = folder / f"{part}.jfr"
                if recording.exists():
                    text = sh("java", str(HERE / "ProfileSummary.java"), str(recording))
                    (out / f"profile-{name}-{part}.txt").write_text(json.dumps(result) + "\n" + text + "\n")
                    print(f"\n== {part}, {name}\n{text}", flush=True)
                else:
                    print(f"no {part} recording", flush=True)


if __name__ == "__main__":
    main()
