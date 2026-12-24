#!/usr/bin/env python3
"""Puts a fixed, small load on a deployed dev stack and measures it. This uses real AWS and can cost money.

    python aws-workload.py catalog-ingest-dev results.json [stage ...]

Stages, in order: sizes burst duplicates loader failures alarms dashboard usage. AWS-TEST.md says what they do and cost.
The results hold no account number, bucket name or function name, so they can be published.

The loader runs on this computer and reads the real bucket. The catalog that it sends to is a stand-in inside this
script: catalog-api and Cassandra do not run on AWS, and the end-to-end test covers them.
"""
import json, os, random, re, shutil, statistics, subprocess, sys, tempfile, threading, time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
STAGES = ["sizes", "burst", "duplicates", "loader", "failures", "alarms", "dashboard", "usage"]
SIZES, SIZE_REPEATS = (1_000, 10_000, 50_000, 100_000), 5
BURSTS, BURST_FILES, BURST_RECORDS = 3, 300, 1_000
REPEATED_EVENTS = 20
os.environ.update(AWS_REGION="us-east-2", AWS_DEFAULT_REGION="us-east-2", AWS_PAGER="")


def aws(*arguments, check=True):
    result = subprocess.run(["aws", *arguments, "--output", "json"], capture_output=True, text=True, encoding="utf8")
    if check and result.returncode:
        raise SystemExit(f"aws {arguments[0]} {arguments[1]} failed: {result.stderr.strip()}")
    return json.loads(result.stdout) if result.stdout.strip().startswith(("{", "[")) else result.stdout.strip()


def percentiles(values):
    """Nearest rank. p95 and p99 are left out if there are too few values for them to mean anything."""
    ordered = sorted(values)
    out = {"count": len(ordered)}
    if ordered:
        out.update(min=ordered[0], median=statistics.median(ordered), max=ordered[-1])
        for p in (95, 99):
            if len(ordered) >= 100 / (100 - p):
                out[f"p{p}"] = ordered[-(-len(ordered) * p // 100) - 1]
    return out


def label_file(path, records, first, bad_share=0.0):
    rnd = random.Random(first)
    with path.open("w", encoding="utf8", newline="\n") as out:
        for n in range(first, first + records):
            out.write(json.dumps({
                "isrc": "BAD" if rnd.random() < bad_share else f"QZ{n // 10_000_000:03d}{n % 10_000_000:07d}",
                "title": f"Song {n}", "artist_name": f"Artist {n % 5000}", "duration_ms": rnd.randint(60_000, 400_000),
                "release_date": f"2026-{rnd.randint(1, 12):02d}-{rnd.randint(1, 28):02d}",
                "genres": rnd.sample(["pop", "rock", "jazz"], rnd.randint(0, 2)), "explicit": False}) + "\n")


def hide(text, stack):
    """Removes everything that names a resource or the account."""
    for name in sorted(filter(None, stack.values()), key=len, reverse=True):
        text = text.replace(name, "<hidden>")
    text = re.sub(r"catalog-ingest-dev-[A-Za-z0-9-]+", "<hidden>", text)
    return re.sub(r"(?<![\d.])\d{12}(?!\d)", "<account>", text)


class Workload:
    def __init__(self, stack_name, folder, results):
        found = aws("cloudformation", "describe-stacks", "--stack-name", stack_name)["Stacks"][0]
        self.stack = {o["OutputKey"]: o["OutputValue"] for o in found["Outputs"]}
        self.name, self.folder, self.results = stack_name, folder, results
        self.run = results.setdefault("run", datetime.now(timezone.utc).strftime("load-%Y%m%dT%H%M%SZ"))
        results.setdefault("started", int(time.time()))

    def objects(self, prefix):
        listed = aws("s3api", "list-objects-v2", "--bucket", self.stack["Bucket"], "--prefix", prefix)
        return {o["Key"]: o for o in (listed or {}).get("Contents", [])}

    def query(self, text, group="LogGroup"):
        """Runs a Logs Insights query over everything since the first stage."""
        started = aws("logs", "start-query", "--log-group-name", self.stack[group], "--start-time", str(self.results["started"]),
                      "--end-time", str(int(time.time()) + 60), "--query-string", text)["queryId"]
        while True:
            answer = aws("logs", "get-query-results", "--query-id", started)
            if answer["status"] not in ("Scheduled", "Running"):
                return [{f["field"]: f["value"] for f in row} for row in answer["results"]]
            time.sleep(1)

    def wait(self, what, seconds, done):
        deadline = time.time() + seconds
        while not (value := done()):
            if time.time() > deadline:
                raise SystemExit(f"gave up waiting for {what}. Nothing else was started.")
            time.sleep(3)
        return value

    def deliver(self, stage, files, records, first):
        """Uploads files together, waits for every result, and measures them from S3 and the function's log."""
        local = self.folder / stage
        local.mkdir()
        for n in range(files):
            label_file(local / f"{n:04d}.jsonl", records, first + n * records)
        size = sum(f.stat().st_size for f in local.iterdir())
        began = time.time()
        aws("s3", "cp", "--recursive", "--only-show-errors", str(local), f"s3://{self.stack['Bucket']}/incoming/{self.run}/{stage}/")
        uploaded = time.time()
        shutil.rmtree(local)
        curated = f"curated/catalog/{self.run}/{stage}/"
        done = self.wait(f"{files} results of {stage}", 900, lambda: len(o := self.objects(curated)) == files and o)
        arrived = self.objects(f"incoming/{self.run}/{stage}/")
        waits = [(datetime.fromisoformat(o["LastModified"]) - datetime.fromisoformat(
            arrived[k.replace("curated/catalog/", "incoming/", 1)]["LastModified"])).total_seconds() for k, o in done.items()]
        first_in = min(datetime.fromisoformat(o["LastModified"]) for o in arrived.values())
        last_out = max(datetime.fromisoformat(o["LastModified"]) for o in done.values())
        log = self.wait("the function's log", 300, lambda: len(rows := self.query(
            f"filter key like '{self.run}/{stage}/' and outcome = 'PROCESSED' | fields durationMs, ValidRecords, RejectedRecords"
            " | limit 10000")) >= files and rows)
        valid = sum(int(r["ValidRecords"]) for r in log)
        if valid != files * records:
            raise SystemExit(f"{stage}: {valid} of {files * records} records were accepted")
        seconds = max((last_out - first_in).total_seconds(), 1)
        self.results[stage] = {
            "files": files, "records_per_file": records, "megabytes": round(size / 1e6, 1),
            "upload_seconds_from_this_computer": round(uploaded - began, 1),
            "first_arrival_to_last_result_s": seconds, "records_per_s": round(valid / seconds),
            "file_arrival_to_result_s": percentiles(waits), "function_ms": percentiles([int(r["durationMs"]) for r in log])}
        print(stage, json.dumps(self.results[stage]), flush=True)

    # --- Stages -------------------------------------------------------------------------------------

    def sizes(self):
        for number, records in enumerate(SIZES):
            self.deliver(f"size-{records}", SIZE_REPEATS, records, 10_000_000 * (number + 1))

    def burst(self):
        for number in range(BURSTS):
            self.deliver(f"burst-{number + 1}", BURST_FILES, BURST_RECORDS, 100_000_000 + 10_000_000 * number)

    def event(self, key, sequencer):
        text = (HERE / "src/test/resources/s3-object-created.json").read_text(encoding="utf8")
        return text.replace("%BUCKET%", self.stack["Bucket"]).replace("%KEY%", key.replace("/", "%2F")).replace("%SEQUENCER%", sequencer)

    def invoke(self, event, *options):
        with tempfile.TemporaryDirectory(dir=self.folder) as folder:
            payload = Path(folder) / "event.json"
            payload.write_text(event, encoding="utf8")
            return aws("lambda", "invoke", "--function-name", self.stack["FunctionName"], "--qualifier", "live",
                       "--cli-binary-format", "raw-in-base64-out", "--payload", f"file://{payload}", *options, str(Path(folder) / "answer.json"))

    def duplicates(self):
        """Events of files that are done, all at the same time. S3 rarely repeats one by itself."""
        def repeat(n):
            key = f"{self.run}/burst-1/{n:04d}.jsonl"
            head = aws("s3api", "head-object", "--bucket", self.stack["Bucket"], "--key", "curated/catalog/" + key)
            return head["LastModified"], self.event("incoming/" + key, head["Metadata"]["sequencer"])
        before = self.objects(f"curated/catalog/{self.run}/burst-1/")
        with ThreadPoolExecutor(REPEATED_EVENTS) as pool:
            events = [e for _, e in pool.map(repeat, range(REPEATED_EVENTS))]
            list(pool.map(lambda e: self.invoke(e, "--invocation-type", "Event"), events))
        self.wait("the repeated events", 300, lambda: len(self.query(
            f"filter key like '{self.run}/' and outcome = 'DUPLICATE' | fields key | limit 1000")) >= REPEATED_EVENTS)
        unchanged = before == self.objects(f"curated/catalog/{self.run}/burst-1/")
        self.results["duplicates"] = {"sent": REPEATED_EVENTS, "skipped": REPEATED_EVENTS, "files_unchanged": unchanged}
        print("duplicates", self.results["duplicates"], flush=True)

    def load(self, stage, api, state):
        loader = HERE.parent / "catalog-loader/build/install/catalog-loader/bin" / ("catalog-loader.bat" if os.name == "nt" else "catalog-loader")
        keys = aws("configure", "export-credentials", "--format", "process")  # short-lived, and only for this one process
        environment = {**os.environ, "AWS_ACCESS_KEY_ID": keys["AccessKeyId"], "AWS_SECRET_ACCESS_KEY": keys["SecretAccessKey"],
                       "AWS_SESSION_TOKEN": keys["SessionToken"]}
        return subprocess.run([str(loader), f"s3://{self.stack['Bucket']}/curated/catalog/{self.run}/{stage}/", "--api", api,
                               "--state-dir", str(state), "--max-attempts", "2", "--log-group", self.stack["LoaderLogGroup"]],
                              env=environment, capture_output=True, text=True).returncode

    def loader(self):
        api = StandInCatalog()
        self.results["loader"] = {"catalog": "a stand-in on this computer, not Cassandra"}
        for stage, records in (("burst-1", BURST_FILES * BURST_RECORDS), (f"size-{SIZES[-1]}", SIZE_REPEATS * SIZES[-1])):
            api.stored.clear()
            began = time.time()
            code = self.load(stage, api.url, self.folder / "state")
            seconds = time.time() - began
            if code or len(api.stored) != records:
                raise SystemExit(f"loader: exit code {code}, {len(api.stored)} of {records} records arrived")
            self.results["loader"][stage] = {"records": records, "seconds": round(seconds, 1), "records_per_s": round(records / seconds)}
            print("loader", stage, self.results["loader"][stage], flush=True)
        api.close()

    def failures(self):
        # Alarms look at 5 minutes at a time. Start in a new period, so that the load before does not dilute the share.
        time.sleep(300 - time.time() % 300 + 10)
        bucket, folder = self.stack["Bucket"], self.folder / "failures"
        folder.mkdir()
        self.results["failures_started"] = int(time.time())
        label_file(folder / "half-bad.jsonl", 1000, 900_000_000, bad_share=0.5)
        (folder / "too-large.jsonl").write_bytes(b"x" * 22_000_000)
        aws("s3", "cp", "--recursive", "--only-show-errors", str(folder), f"s3://{bucket}/incoming/{self.run}/failures/")
        self.invoke(self.event(f"incoming/{self.run}/failures/missing.jsonl", "0A"), "--invocation-type", "Event")
        code = self.load("size-1000", "http://127.0.0.1:9", self.folder / "state-failing")  # nothing listens there
        rejected = self.wait("both rejections", 300, lambda: len(rows := self.query(
            f"filter key like '{self.run}/failures/' and outcome != 'FAILED' | fields key, outcome, ValidRecords, RejectedRecords")) >= 2 and rows)
        waiting = self.wait("the failure queue", 900, lambda: int(aws(
            "sqs", "get-queue-attributes", "--queue-url", self.stack["FailureQueueUrl"], "--attribute-names",
            "ApproximateNumberOfMessages")["Attributes"]["ApproximateNumberOfMessages"]))
        self.results["failures"] = {
            "loader_exit_code_without_a_catalog": code, "messages_in_the_failure_queue": waiting,
            "seconds_until_the_failure_queue": int(time.time()) - self.results["failures_started"],
            "files": [{k: v for k, v in r.items() if k != "@ptr"} for r in rejected]}
        print("failures", self.results["failures"], flush=True)

    def alarms(self):
        """Five of the seven alarms should go off. The other two need a slow file and a long wait, which this load does not cause."""
        expected = {"FailedDeliveriesAlarm", "FunctionErrorsAlarm", "FilesRejectedAlarm", "ManyRejectedRecordsAlarm", "ImportFailuresAlarm"}
        since = datetime.fromtimestamp(self.results["failures_started"], timezone.utc).isoformat()

        def fired():
            history = aws("cloudwatch", "describe-alarm-history", "--history-item-type", "StateUpdate", "--start-date", since)
            found = {}
            for item in history["AlarmHistoryItems"]:
                if item["AlarmName"].startswith(self.name) and item["HistorySummary"].endswith("to ALARM"):
                    name = item["AlarmName"][len(self.name) + 1:].rsplit("-", 1)[0]
                    after = datetime.fromisoformat(item["Timestamp"]).timestamp() - self.results["failures_started"]
                    found[name] = min(round(after), found.get(name, 10**9))
            return found
        deadline = time.time() + 900
        while not expected <= set(found := fired()) and time.time() < deadline:
            time.sleep(15)
        self.results["alarms"] = {"seconds_until_alarm": found, "missing": sorted(expected - set(found)), "unexpected": sorted(set(found) - expected)}
        print("alarms", self.results["alarms"], flush=True)

    def dashboard(self):
        """Runs what each chart runs, and the saved query for one file."""
        body = json.loads(aws("cloudwatch", "get-dashboard", "--dashboard-name", self.name)["DashboardBody"])
        charts = {}
        for widget in body["widgets"]:
            p = widget["properties"]
            if widget["type"] == "metric":
                for namespace, metric, dimension, value, *_ in p["metrics"]:
                    points = aws("cloudwatch", "get-metric-statistics", "--namespace", namespace, "--metric-name", metric, "--dimensions",
                                 f"Name={dimension},Value={value}", "--period", "300", "--statistics", p["stat"], "--start-time",
                                 str(self.results["started"] - 300), "--end-time", str(int(time.time())))["Datapoints"]
                    charts[f"{p['title']}: {metric}"] = {"points": len(points), "highest": max((d[p["stat"]] for d in points), default=None)}
            elif widget["type"] == "log":
                source, text = p["query"].split("|", 1)
                group = next(k for k in ("LogGroup", "LoaderLogGroup") if f"'{self.stack[k]}'" in source)
                charts[p["title"]] = {"rows": len(self.query(text.strip(), group))}
        found = self.query(f"filter key like '{self.run}/burst-1/' and outcome = 'PROCESSED' | fields correlationId | limit 1")[0]["correlationId"]
        steps = [(r["service"], r["event"]) for group in ("LogGroup", "LoaderLogGroup") for r in self.query(
            f"filter correlationId = '{found}' | sort @timestamp asc | display service, event | limit 1000", group) if "event" in r]
        self.results["dashboard"] = charts
        self.results["trace_one_file"] = {" ".join(s): steps.count(s) for s in dict.fromkeys(steps)}
        print("dashboard", json.dumps(charts, indent=1), "\ntrace", self.results["trace_one_file"], flush=True)

    def usage(self):
        """What the whole test used, at list price. The invoice is the only real figure, and comes a day later."""
        reports = self.query("filter @type = 'REPORT' | stats count(*) as invocations, sum(@billedDuration) as billed, max(@maxMemoryUsed) as memory,"
                             " max(@duration) as longest")[0]
        metric = lambda name, stat: [d[stat] for d in aws(
            "cloudwatch", "get-metric-statistics", "--namespace", "AWS/Lambda", "--metric-name", name, "--dimensions",
            f"Name=FunctionName,Value={self.stack['FunctionName']}", "--period", "60", "--statistics", stat, "--start-time",
            str(self.results["started"]), "--end-time", str(int(time.time())))["Datapoints"]]
        stored = self.objects("")
        gb_seconds = float(reports["billed"]) / 1000  # 1024 MB of memory
        self.results["usage"] = {
            "invocations": int(reports["invocations"]), "gb_seconds": round(gb_seconds, 1),
            "lambda_usd_at_list_price": round(gb_seconds * 0.0000166667 + int(reports["invocations"]) * 0.0000002, 4),
            "most_memory_mb": round(float(reports["memory"]) / 1e6), "longest_invocation_ms": round(float(reports["longest"])),
            "most_at_the_same_time": max(metric("ConcurrentExecutions", "Maximum"), default=None),
            "throttled": sum(metric("Throttles", "Sum")), "errors": sum(metric("Errors", "Sum")),
            "objects": len(stored), "stored_mb": round(sum(o["Size"] for o in stored.values()) / 1e6)}
        print("usage", self.results["usage"], flush=True)


class StandInCatalog:
    """Answers like POST /v1/tracks/batch in contracts/catalog-api/import-batch.json, and stores nothing but ids."""

    def __init__(self):
        self.stored = stored = set()

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_POST(self):
                tracks = json.loads(self.rfile.read(int(self.headers["Content-Length"])))["tracks"]
                stored.update(t["trackId"] for t in tracks)
                answer = json.dumps({"results": [{"trackId": t["trackId"], "status": "IMPORTED", "detail": None} for t in tracks]}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(answer)))
                self.end_headers()
                self.wfile.write(answer)

            def log_message(self, *_):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.handle_error = lambda *_: None  # the loader closes its connections when it is done
        self.url = f"http://127.0.0.1:{self.server.server_port}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()


def main():
    if len(sys.argv) < 3 or not sys.argv[1].endswith("-dev"):
        raise SystemExit("usage: aws-workload.py <a stack that ends in -dev> <results.json> [stage ...]")
    stages = sys.argv[3:] or STAGES
    if unknown := set(stages) - set(STAGES):
        raise SystemExit(f"unknown stage {unknown}. Stages: {' '.join(STAGES)}")
    out = Path(sys.argv[2])
    results = json.loads(out.read_text(encoding="utf8")) if out.exists() else {}  # continues an earlier run
    with tempfile.TemporaryDirectory() as folder:
        workload = Workload(sys.argv[1], Path(folder), results)
        for stage in stages:
            print("==", stage, flush=True)
            try:
                getattr(workload, stage)()
            finally:
                out.write_text(hide(json.dumps(results, indent=1), workload.stack) + "\n", encoding="utf8")


if __name__ == "__main__":
    main()
