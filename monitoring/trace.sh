#!/usr/bin/env bash
# Shows everything that happened to one file, from the logs of every service.
# Usage: ./trace.sh <S3 key or correlation id> <log file>...
# The logs: the function's output, .catalog-loader/events.jsonl, and `docker compose logs --no-log-prefix catalog-api`.
# On AWS, the saved Logs Insights query "trace one file" does the same for the function and the loader.
set -euo pipefail

command -v jq > /dev/null || { echo "This needs jq: https://jqlang.org/download/" >&2; exit 2; }
wanted=${1:?usage: $0 <S3 key or correlation id> <log file>...}
shift
(($# > 0)) || { echo "usage: $0 <S3 key or correlation id> <log file>..." >&2; exit 2; }

# A key can have several versions, each with its own id. Outside AWS, the function's container writes its own text
# before and after the JSON on one line, so everything outside the braces is cut off.
cat "$@" | jq -Rrn --arg wanted "$wanted" '
  [inputs | sub("^[^{]*"; "") | sub("[^}]*$"; "") | fromjson? | select(type == "object" and .correlationId != null)] as $lines
  | [$lines[] | select(.key == $wanted or .correlationId == $wanted) | .correlationId] | unique as $ids
  | if $ids == [] then "nothing found for \($wanted)\n" | halt_error(1) else . end
  | $lines | map(select(.correlationId | IN($ids[]))) | sort_by(.timestamp | rtrimstr("Z"))[]
  | [ .timestamp, .correlationId[0:8], .service, .event // .message, .outcome // "",
      (to_entries | map(select(.value != null and (.key | IN(
          "key", "deliveredAt", "ValidRecords", "RejectedRecords", "lines", "afterLine", "firstLine", "lastLine",
          "attempt", "attempts", "apiMs", "storeMs", "tracks", "imported", "duplicate", "stale", "invalid", "failed",
          "duplicates", "outdated", "rejected", "recordsPerSecond", "reason", "importId")))
        | "\(.key)=\(.value)") | join(" ")) ]
  | join("  ")'
