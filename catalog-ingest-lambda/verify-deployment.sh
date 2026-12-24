#!/usr/bin/env bash
# Checks a deployed stack: its settings, then one real delivery from upload to log line.
# Usage: ./verify-deployment.sh catalog-ingest-dev [region]
set -euo pipefail
cd "$(dirname "$0")"

stack=${1:?usage: $0 <stack name> [region]}
export AWS_REGION=${2:-us-east-1} AWS_DEFAULT_REGION=${2:-us-east-1} AWS_PAGER=""
wait_seconds=${WAIT_SECONDS:-120}
name="verify-$(date -u +%Y%m%dT%H%M%SZ)-$$.jsonl"
failures=0

aws() { command aws "$@" | tr -d '\r'; } # the Windows CLI ends lines with CR
check() { # check <what> <expected> <actual>
  if [[ "$2" == "$3" ]]; then echo "PASS  $1"; else echo "FAIL  $1: expected '$2', got '$3'"; failures=$((failures + 1)); fi
}
output() { aws cloudformation describe-stacks --stack-name "$stack" --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text; }
lines() { aws s3 cp "s3://$bucket/$1" - 2>/dev/null | grep -c . || true; }
poll() { # poll <command...>: until it prints something other than nothing or 0, or time runs out
  local deadline=$((SECONDS + wait_seconds)) out=""
  while ((SECONDS < deadline)); do
    out=$("$@" || true)
    [[ -n "$out" && "$out" != 0 && "$out" != None ]] && break
    sleep 3
  done
  echo "$out"
}

status=$(aws cloudformation describe-stacks --stack-name "$stack" --query 'Stacks[0].StackStatus' --output text)
check "stack is deployed" "yes" "$([[ "$status" =~ ^(CREATE|UPDATE)_COMPLETE$ ]] && echo yes || echo "$status")"
bucket=$(output Bucket)
logs=$(output LogGroup)
queue=$(output FailureQueueUrl)

check "public access is blocked" "True True True True" "$(aws s3api get-public-access-block --bucket "$bucket" \
  --query 'PublicAccessBlockConfiguration.[BlockPublicAcls,BlockPublicPolicy,IgnorePublicAcls,RestrictPublicBuckets]' --output text | tr '\t' ' ')"
check "bucket is encrypted" "AES256" "$(aws s3api get-bucket-encryption --bucket "$bucket" \
  --query 'ServerSideEncryptionConfiguration.Rules[0].ApplyServerSideEncryptionByDefault.SSEAlgorithm' --output text)"
check "logs expire" "yes" "$([[ "$(aws logs describe-log-groups --log-group-name-prefix "$logs" \
  --query 'logGroups[0].retentionInDays' --output text)" =~ ^[0-9]+$ ]] && echo yes || echo no)"

# The sample has 2 valid tracks (one is delivered twice in the file) and 5 bad lines.
aws s3 cp --only-show-errors src/test/resources/label-delivery.jsonl "s3://$bucket/incoming/verify/$name"
echo "      uploaded incoming/verify/$name; waiting up to ${wait_seconds}s"
check "curated tracks" 2 "$(poll lines "curated/catalog/verify/$name")"
check "quarantined lines" 5 "$(lines "quarantine/verify/$name.errors.jsonl")"

find_log() { aws logs filter-log-events --log-group-name "$logs" --filter-pattern "\"$name\"" --query 'events[0].message' --output text; }
line=$(poll find_log)
check "log line says PROCESSED" "yes" "$([[ "$line" == *'"outcome":"PROCESSED"'* ]] && echo yes || echo "${line:-no log line}")"
echo "      $line"
check "failure queue is empty" 0 "$(aws sqs get-queue-attributes --queue-url "$queue" \
  --attribute-names ApproximateNumberOfMessages --query 'Attributes.ApproximateNumberOfMessages' --output text)"

if ((failures > 0)); then
  echo "$failures check(s) failed."
  exit 1
fi
echo "All checks passed."
