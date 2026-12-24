#!/usr/bin/env bash
# The whole pipeline on this computer: S3 file -> ingestion function -> loader -> catalog-api -> Cassandra.
# S3Mock and AWS's Lambda container stand in for AWS. Nothing here connects to AWS.
#
#   e2e/run.sh            builds and starts everything, runs every step, then removes it all
#   e2e/run.sh <step>...  runs only these steps, in this order; "start" must have run before
#
# Needs Linux (or WSL 2) with Docker, JDK 17, curl, jq and unzip. Uses ports 8080, 8081, 8090, 9042 and 9090.
set -euo pipefail

STEPS=(start deliver same_event_twice_at_once load redeliver interrupt two_versions_at_once consistency trace metrics)

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$ROOT/e2e/work   # ignored by git
SAMPLES=$ROOT/catalog-ingest-lambda/src/test/resources
LOADER=$ROOT/catalog-loader/build/install/catalog-loader/bin/catalog-loader
API=http://localhost:8090
S3=http://127.0.0.1:9090
FUNCTION=catalog-e2e-function
export COMPOSE_PROJECT_NAME=catalog-e2e COMPOSE_FILE=$ROOT/docker-compose.yml
export AWS_ACCESS_KEY_ID=local AWS_SECRET_ACCESS_KEY=local AWS_REGION=us-east-1 AWS_ENDPOINT_URL_S3=$S3

# --- Tools ------------------------------------------------------------------------------------------

put() { curl -fsS -o /dev/null -H 'Content-Type: application/x-ndjson' -T "$1" "$S3/demo/$2"; } # put <file> <key>
get() { curl -fsS "$S3/demo/$1"; }

event() { # event <key> <sequencer>: what S3 would send
  sed -e "s/%BUCKET%/demo/; s/%KEY%/${1//\//%2F}/; s/%SEQUENCER%/$2/" "$SAMPLES/s3-object-created.json"
}

invoke() { # invoke <event file> [port]
  curl -fsS --retry 10 --retry-delay 1 --retry-all-errors -d @"$1" \
    "http://127.0.0.1:${2:-8080}/2015-03-31/functions/function/invocations"
  echo
}

function_container() { # function_container <name> <port>
  # The address as a number, because the AWS SDK would put the bucket in front of a name.
  local s3
  s3=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' catalog-e2e-s3)
  docker run -d --name "$1" --network catalog-e2e_default -p "$2:8080" -v "$WORK/task:/var/task:ro" \
    -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY -e AWS_REGION -e "AWS_ENDPOINT_URL_S3=http://$s3:9090" \
    public.ecr.aws/lambda/java:17 com.musicdata.ingest.CatalogFeedHandler::handleRequest
}

healthy() { # an artist's tracks are not cached, so this needs Cassandra
  curl -fsS -o /dev/null --retry 90 --retry-delay 2 --retry-all-errors $API/v1/artists/a00001/tracks
}

cql() { docker compose exec -T cassandra cqlsh --request-timeout 60 -e "$1"; }

fail() { echo "FAILED: $1" >&2; exit 1; }

# --- Steps ------------------------------------------------------------------------------------------

start() {
  local tool
  for tool in docker java curl jq unzip; do command -v $tool > /dev/null || fail "$tool is not installed"; done
  stop
  mkdir "$WORK"
  cd "$WORK"
  (cd "$ROOT" && ./gradlew -q :catalog-api:bootJar :catalog-loader:installDist :catalog-ingest-lambda:buildZip)
  docker compose up -d --build catalog-api
  unzip -q "$ROOT/catalog-ingest-lambda/build/distributions/catalog-ingest-lambda.zip" -d task
  docker run -d --name catalog-e2e-s3 --network catalog-e2e_default -p 9090:9090 adobe/s3mock:4.12.4
  function_container $FUNCTION 8080
  curl -fsS -X PUT --retry 30 --retry-delay 2 --retry-all-errors $S3/demo
  healthy
}

deliver() { # a file, then the same event again
  put "$SAMPLES/label-delivery.jsonl" incoming/labelA/tracks.jsonl
  event incoming/labelA/tracks.jsonl 0A > event.json
  invoke event.json | tee first.json
  invoke event.json | tee second.json
  grep -F '"files":1,"validRecords":2,"rejectedRecords":5' first.json
  grep -F '"files":0,"validRecords":0,"rejectedRecords":0' second.json
  test "$(get curated/catalog/labelA/tracks.jsonl | grep -c .)" = 2
  test "$(get quarantine/labelA/tracks.jsonl.errors.jsonl | grep -c .)" = 5
  docker logs $FUNCTION 2>&1 | grep -F '"outcome":"DUPLICATE"'
}

same_event_twice_at_once() {
  # A second function container. Lambda runs a failed event again, so this does too.
  docker rm -f ${FUNCTION}2 > /dev/null 2>&1 || true
  function_container ${FUNCTION}2 8081
  mkdir -p race
  local n
  for n in $(seq 10); do
    put "$SAMPLES/label-delivery.jsonl" "incoming/race/$n.jsonl"
    event "incoming/race/$n.jsonl" 0A > race/event.json
    invoke race/event.json 8080 > "race/$n.a" & invoke race/event.json 8081 > "race/$n.b"; wait
    invoke race/event.json > "race/$n.retry"
    echo "$n: $(cut -c1-150 "race/$n.a") | $(cut -c1-150 "race/$n.b") | retry: $(cut -c1-150 "race/$n.retry")"
    grep -qF '"files":0' "race/$n.retry"
    cat "race/$n.a" "race/$n.b" | grep -F '"files":1' > /dev/null
    test "$(get "curated/catalog/race/$n.jsonl" | grep -c .)" = 2
    curl -fsS -X DELETE "$S3/demo/curated/catalog/race/$n.jsonl"
  done
  echo "Stopped by a conditional write: $(cat race/*.a race/*.b | grep -c errorMessage || true) of 10"
}

load() { # the curated file into the catalog
  curl -fsS $API/actuator/health; echo
  # One of the two songs is already in the catalog under another id.
  curl -fsS -X PUT $API/v1/tracks/t000001 -H 'Content-Type: application/json' \
    -d '{"isrc":"GBAYE0601498","title":"Entered by hand","artistId":"a00001","durationMs":188000,"releaseDate":"2026-08-15"}'; echo
  test "$(curl -s -o /dev/null -w '%{http_code}' $API/v1/tracks/t-usrc17607839)" = 404
  $LOADER s3://demo/curated/catalog/ | tee load.txt
  grep -F 'COMPLETED: 1 imported, 1 duplicates skipped, 0 outdated, 0 rejected' load.txt
  curl -fsS $API/v1/tracks/t-usrc17607839 | tee track.json; echo
  grep -F '"title":"First Song"' track.json
  local artist
  artist=$(jq -r .artistId track.json)
  curl -fsS "$API/v1/artists/$artist" | grep -F '"name":"The Examples"'
  curl -fsS "$API/v1/artists/$artist/tracks" | grep -F t-usrc17607839
  curl -fsS $API/v1/tracks/t000001 | grep -F 'Entered by hand'
  $LOADER s3://demo/curated/catalog/ | grep -F 'already imported'
}

redeliver() { # the same file again, then a corrected one, then the old one, late
  send() { # send <file> <sequencer>
    put "$1" incoming/labelA/tracks.jsonl
    event incoming/labelA/tracks.jsonl "$2" > event.json
    invoke event.json
  }
  title() { curl -fsS $API/v1/tracks/t-usrc17607839 | jq -r .title; }
  get curated/catalog/labelA/tracks.jsonl > old.jsonl
  sleep 1; send "$SAMPLES/label-delivery.jsonl" 0B
  $LOADER s3://demo/curated/catalog/ | grep -F 'COMPLETED: 1 imported, 1 duplicates'
  test "$(title)" = "First Song"

  sed 's/First Song/Corrected Song/g' "$SAMPLES/label-delivery.jsonl" > corrected.jsonl
  sleep 1; send corrected.jsonl 0C
  $LOADER s3://demo/curated/catalog/ | grep -F 'COMPLETED: 1 imported, 1 duplicates'
  test "$(title)" = "Corrected Song"

  touch -d 2026-11-01 old.jsonl
  $LOADER old.jsonl | grep -F 'COMPLETED: 0 imported, 1 duplicates skipped, 1 outdated'
  test "$(title)" = "Corrected Song"
}

interrupt() { # a large import, in every way, then finish it
  seq 5000 | awk '{printf "{\"isrc\":\"QZABC%07d\",\"title\":\"Song %d\",\"artist_name\":\"Artist %d\",\"duration_ms\":1000,\"release_date\":\"2026-01-01\"}\n", $1, $1, $1 % 100}' > large.jsonl
  put large.jsonl incoming/labelB/large.jsonl
  event incoming/labelB/large.jsonl 0B > event.json
  invoke event.json
  local pid
  run_until() { # run_until <line> <file>: starts the loader and returns once it reaches that line
    $LOADER s3://demo/curated/catalog/ --batch-size 25 > "$2" 2>&1 & pid=$!
    reached "$1" "$2"
  }
  reached() { until grep -q " $1 lines done" "$2"; do kill -0 "$pid"; sleep 0.02; done; }
  interrupted() { tail -3 "$1"; if grep -q ' COMPLETED' "$1"; then fail "finished too early"; fi; }

  echo "== asked to stop (SIGTERM)"
  run_until 250 term.txt; kill -TERM "$pid"; wait "$pid" || true
  interrupted term.txt; grep -F 'asked to stop' term.txt

  echo "== killed (SIGKILL)"
  run_until 750 kill.txt; kill -KILL "$pid"; wait "$pid" || true
  interrupted kill.txt; grep -F 'continuing after line' kill.txt

  echo "== Cassandra hangs for 4 seconds: the loader recovers alone"
  run_until 1500 pause.txt; docker compose pause cassandra; sleep 4; docker compose unpause cassandra
  grep -F 'to send again' pause.txt
  reached 2500 pause.txt

  echo "== Cassandra goes down for longer: the loader stops"
  docker compose stop cassandra
  if wait "$pid"; then fail "the loader should have failed"; fi
  interrupted pause.txt; grep -F 'FAILED database error' pause.txt
  docker compose start cassandra; healthy

  echo "== the API goes down"
  docker compose stop catalog-api
  if $LOADER s3://demo/curated/catalog/ --batch-size 25 --max-attempts 2; then fail "the loader should have failed"; fi
  docker compose start catalog-api; healthy

  $LOADER s3://demo/curated/catalog/ --batch-size 25 | tail -1 | tee finished.txt
  grep -F 'COMPLETED: 5000 imported, 0 duplicates skipped, 0 outdated, 0 rejected' finished.txt
}

two_versions_at_once() { # two loaders, one with an old and one with a new version of the same tracks
  version() { seq 1000 | awk -v v="$1" '{printf "{\"trackId\":\"t-qzxyz%07d\",\"isrc\":\"QZXYZ%07d\",\"title\":\"%s\",\"artistName\":\"%s Artist %d\",\"durationMs\":1000,\"releaseDate\":\"2026-01-01\",\"genres\":[],\"explicit\":false}\n", $1, $1, v, v, $1 % 10}'; }
  version Old > v1.jsonl; touch -d 2026-11-01 v1.jsonl
  version New > v2.jsonl; touch -d 2026-11-02 v2.jsonl
  local old table rows
  $LOADER v1.jsonl --state-dir one --batch-size 50 > one.txt 2>&1 & old=$!
  $LOADER v2.jsonl --state-dir two --batch-size 50 > two.txt 2>&1; wait $old
  tail -1 one.txt; tail -1 two.txt
  grep -F 'COMPLETED: 1000 imported' two.txt
  test "$(cql "SELECT title FROM music_catalog.tracks" | grep -cE '^ +New$')" = 1000
  # 5000 tracks, 1000 more, the song loaded first, and the one entered by hand
  for table in tracks tracks_by_artist tracks_by_isrc artist_rows_by_track; do
    rows=$(cql "SELECT COUNT(*) FROM music_catalog.$table" | grep -oE '^ +[0-9]+$' | tr -d ' ')
    echo "$table: $rows"; test "$rows" = 6002
  done
}

consistency() { # the tables agree, and the check notices when they do not
  check() { # prints the report, or everything if there is none
    local status=0
    docker compose run --rm -T catalog-api --spring.profiles.active=check "$@" > all.txt 2>&1 || status=$?
    grep -E '^(DIFFERENT|Checked|  repaired)' all.txt || cat all.txt
    return $status
  }
  check
  cql "INSERT INTO music_catalog.tracks_by_artist (artist_id, release_date, track_id, title, isrc, duration_ms) VALUES ('nobody', '2026-01-01', 't000001', 'x', 'GBAYE0601498', 1)"
  if check; then fail "the check missed a difference"; fi
  grep -F 'DIFFERENT artist nobody lists t000001' all.txt > /dev/null
  check --repair
  grep -F 'repaired' all.txt > /dev/null
}

trace() { # one file through the logs, from S3 to its row in Cassandra
  docker logs $FUNCTION > fn.log 2>&1
  docker compose logs --no-log-prefix catalog-api > api.log
  follow() { "$ROOT/monitoring/trace.sh" "$1" fn.log .catalog-loader/events.jsonl api.log; }
  field() { grep -oE "$1=[^ ]+" | cut -d= -f2-; }
  # Three versions of this file were delivered. The last one is the correction.
  follow incoming/labelA/tracks.jsonl > versions.txt; cat versions.txt
  test "$(awk '{print $2}' versions.txt | sort -u | wc -l)" = 3
  grep DUPLICATE versions.txt > /dev/null
  local id delivered written expected
  id=$(curl -fsSI $S3/demo/curated/catalog/labelA/tracks.jsonl | tr -d '\r' | awk 'tolower($1) == "x-amz-meta-correlation-id:" {print $2}')
  echo "== $id"; follow "$id" | tee one.txt
  test "$(awk '{print $4}' one.txt | xargs)" = "file_ingested import_started batch_stored batch_done import_finished"
  test "$(field importId < one.txt | sort -u | wc -l)" = 1
  # Its delivery time is also the write time of the row.
  delivered=$(field deliveredAt < one.txt | sort -u)
  written=$(cql "SELECT WRITETIME(title) FROM music_catalog.tracks WHERE track_id = 't-usrc17607839'" | grep -oE '[0-9]{16}')
  echo "delivered $delivered, written $written"
  expected="$(date -u -d "@${written:0:10}" +%FT%T).${written:10:3}Z"
  test "${expected/.000Z/Z} ${written:13}" = "$delivered 000"

  echo "== the interrupted import: one import, continued several times"
  follow incoming/labelB/large.jsonl > large.txt
  grep -vE 'batch_(done|stored)' large.txt
  test "$(field importId < large.txt | sort -u | wc -l)" = 1
  for expected in STOPPED FAILED COMPLETED batch_retry; do grep "$expected" large.txt > /dev/null; done
  if follow no/such/file; then fail "found a file that does not exist"; fi
}

metrics() { # every metric used by an alert exists
  curl -fsS $API/actuator/prometheus > metrics.txt
  grep -oE '(http_server|cassandra|catalog)_[a-z_]+' "$ROOT/monitoring/alerts.yml" | grep -E '_(count|bucket|total)$' | sort -u > names.txt
  test "$(wc -l < names.txt)" = 5
  local name
  while read -r name; do echo "== $name"; grep -m1 "^$name{" metrics.txt; done < names.txt
  grep -E '^cassandra_requests_seconds_count' metrics.txt
}

logs() {
  docker logs --tail 40 $FUNCTION; docker logs --tail 50 catalog-e2e-s3; docker compose logs --tail 60 catalog-api
}

stop() { # removes only what this script made
  docker rm -f $FUNCTION ${FUNCTION}2 catalog-e2e-s3 > /dev/null 2>&1 || true
  docker compose down -v --remove-orphans > /dev/null 2>&1 || true
  rm -rf "$WORK"
}

# ----------------------------------------------------------------------------------------------------

chosen=("$@")
if [ $# = 0 ]; then
  chosen=("${STEPS[@]}" stop)
fi
for step in "${chosen[@]}"; do
  case " ${STEPS[*]} logs stop " in
    *" $step "*) ;;
    *) fail "unknown step $step. Steps: ${STEPS[*]} logs stop" ;;
  esac
done
for step in "${chosen[@]}"; do
  echo "=== $step"
  if [ -d "$WORK" ]; then cd "$WORK"; fi
  if [ "$step" = stop ]; then cd "$ROOT"; fi
  "$step"
done
if [ $# = 0 ]; then echo "Everything passed."; fi
