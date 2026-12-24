#!/usr/bin/env bash
# Tests redrive-failed.sh against a stand-in for the AWS CLI: one event works now, one still fails.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
export FAKE; FAKE=$(mktemp -d)
echo '{"Messages":[{"ReceiptHandle":"r1","Body":"{\"requestPayload\":{\"Records\":[\"good\"]}}"}]}' > "$FAKE/1.json"
echo '{"Messages":[{"ReceiptHandle":"r2","Body":"{\"requestPayload\":{\"Records\":[\"bad\"]}}"}]}' > "$FAKE/2.json"
cat > "$FAKE/aws" <<'AWS'
#!/usr/bin/env bash
case "$1 $2" in
  "cloudformation describe-stacks") echo value ;;
  "sqs receive-message") for n in 1 2; do [[ -f "$FAKE/$n.json" ]] && { cat "$FAKE/$n.json"; mv "$FAKE/$n.json" "$FAKE/$n.received"; exit; }; done ;;
  "lambda invoke") cat event.json >> "$FAKE/invoked"; echo '{"errorMessage":"boom"}' > result.json
    if grep -q bad event.json; then echo Unhandled; else echo None; fi ;;
  "sqs delete-message") echo "$@" >> "$FAKE/deleted" ;;
esac
exit 0
AWS
chmod +x "$FAKE/aws"
status=0; PATH="$FAKE:$PATH" "$here/../../../redrive-failed.sh" stack > "$FAKE/out" 2>&1 || status=$?
cat "$FAKE/out"
[[ $status == 1 ]]
grep -qF '1 processed, 1 still failing' "$FAKE/out"
grep -qF 'boom' "$FAKE/out"
[[ $(jq -c . "$FAKE/invoked" | head -1) == '{"Records":["good"]}' ]]
[[ $(grep -c . "$FAKE/deleted") == 1 ]] && grep -qF r1 "$FAKE/deleted"   # the failing one stays queued
echo passed
