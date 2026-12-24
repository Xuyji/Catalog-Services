#!/usr/bin/env bash
# Sends each event in the failure queue to the function again, and deletes it once that works.
# Run it after fixing the cause. The original event is sent, so if a newer version of the file has
# been processed since, the function skips it.
# Usage: ./redrive-failed.sh catalog-ingest-dev [region]
set -euo pipefail

command -v jq > /dev/null || { echo "This needs jq: https://jqlang.org/download/" >&2; exit 2; }
stack=${1:?usage: $0 <stack name> [region]}
export AWS_REGION=${2:-us-east-2} AWS_DEFAULT_REGION=${2:-us-east-2} AWS_PAGER=""
output() { aws cloudformation describe-stacks --stack-name "$stack" --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text | tr -d '\r'; }
queue=$(output FailureQueueUrl)
function_name=$(output FunctionName)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work" # relative file names work for both the Windows and Linux AWS CLI
sent=0 failed=0

# A message that fails again stays hidden for 15 minutes, so this loop ends.
while true; do
  aws sqs receive-message --queue-url "$queue" --visibility-timeout 900 --wait-time-seconds 5 --output json > message.json
  if ! jq -e '.Messages[0]' message.json > /dev/null; then break; fi # an empty reply also ends it
  jq '.Messages[0].Body | fromjson | .requestPayload' message.json > event.json
  error=$(aws lambda invoke --function-name "$function_name" --cli-binary-format raw-in-base64-out \
    --cli-read-timeout 130 --payload file://event.json result.json --query FunctionError --output text | tr -d '\r')
  if [[ "$error" == None ]]; then
    aws sqs delete-message --queue-url "$queue" --receipt-handle "$(jq -r '.Messages[0].ReceiptHandle' message.json | tr -d '\r')"
    sent=$((sent + 1))
  else
    echo "Still failing: $(jq -r '.errorMessage // "no message"' result.json)" >&2
    failed=$((failed + 1))
  fi
done
echo "$sent processed, $failed still failing"
((failed == 0))
