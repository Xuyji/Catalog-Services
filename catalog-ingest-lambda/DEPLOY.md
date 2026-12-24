# Deploy the ingestion function to AWS

**Status:** the `dev` stack was deployed, checked and deleted on AWS on 24 December 2026.
[The results are in the README](../README.md#aws-execution-evidence). `prod` has never been deployed.

Commands run from the repository root unless they say otherwise, and use the `dev` environment. For `prod`,
change `dev` everywhere.

## Environments

| | `dev` | `prod` |
|---|---|---|
| Stack | `catalog-ingest-dev` | `catalog-ingest-prod` |
| Logs kept for | 7 days | 30 days |
| Tags | `Project`, `Environment=dev`, `ManagedBy` | `Project`, `Environment=prod`, `ManagedBy` |

Settings are in [`samconfig.toml`](samconfig.toml), and log retention is in [`template.yaml`](template.yaml).
Each environment needs its own bucket name. You pass it on the command line, so it stays out of the repository.

## Cost estimate

An estimate, not a bill. Prices are from AWS's public price list for **us-east-2**
(December 2026), in US dollars before tax. "List price" ignores the free tier.

| | 10 files | 1,000 files |
|---|---|---|
| Lambda | $0.0005 | $0.05 |
| S3 requests and storage | $0.0005 | $0.03 |
| CloudWatch logs | under $0.0001 | $0.003 |
| **Usage at list price** | **under $0.01** | **about $0.08** |
| With the free tier | under $0.01 | about $0.03, all of it S3 |

Assumptions per file: one small file, 3 seconds at 1 GB of memory, 3 S3 writes, 25 S3 reads (mostly the check
script waiting), 5 KB of logs, no retries. 1,000 files use 0.75% of Lambda's monthly free allowance.

**While the stack exists, at list price per month**

| | List price | Free allowance | Stops when |
|---|---|---|---|
| 10 custom metrics, 5 of them from the loader | $3.00 if data arrives every hour, less otherwise | 10 metrics | No new data arrives |
| 7 alarms, reading 8 metrics | $0.80 | 10 alarm metrics | The stack is deleted |
| 1 dashboard | $3.00 | 3 dashboards | The stack is deleted |
| Stored files, and SAM's copy of the code (11 MB per upload) | $0.023 per GB | On AWS's newer free plan, expect it to use credit | Both buckets are emptied |
| Stored logs | $0.03 per GB | 5 GB | They expire, or the stack is deleted |

These allowances are for the whole account, so other metrics, alarms and dashboards in it count too. Opening the
dashboard also scans the logs, which counts towards the 5 GB. The first version, with 7 metrics, 2 alarms and no
dashboard, is the only one that has been deployed.

The failure queue costs nothing while idle. AWS documents no SnapStart charge for Java. Encryption uses S3's own
key, which is free.

**A bad case:** 1,000 files that each time out after 2 minutes on all three attempts cost $6.00 at list price.
Files of 20 MB add storage: 1,000 of them and their results are about 60 GB, or $1.40 a month.

A budget alert is not a spending cap, and billing data can be hours late. Deleting the stack is what stops the cost.

## Before the first deployment

1. Install JDK 17 or later, the [AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html)
   (2.32 or later) and the
   [SAM CLI](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/install-sam-cli.html).
2. In the AWS console, create a budget that emails you. It warns you; it does not stop spending.
3. Sign in with `aws login`. It opens the browser and gives short-lived credentials, so no access key is
   created. Check the account with `aws sts get-caller-identity`.

SAM CLI 1.176 used that sign-in directly. If yours does not, pass the credentials on for the current terminal only:
`eval "$(aws configure export-credentials --format env)"`, or in PowerShell
`aws configure export-credentials --format powershell | Out-String | Invoke-Expression`.

## Deploy

```bash
./gradlew build
cd catalog-ingest-lambda
sam validate --lint --region us-east-2
sam deploy --config-env dev --parameter-overrides Environment=dev BucketName=<a globally unique name>
```

SAM lists the changes and waits for your yes before making any. It also creates one shared bucket for
uploaded code, in a stack named `aws-sam-cli-managed-default`.

To get an email when an alarm goes off, add `AlarmEmail=<your address>` to the parameters and confirm the link that AWS
sends. What each alarm means is in [`monitoring/`](../monitoring/README.md#alarms).

## Check it

```bash
./verify-deployment.sh catalog-ingest-dev      # in Git Bash on Windows
```

It checks that the bucket is private and encrypted and that logs expire. Then it uploads a sample delivery
and waits for the curated file, the quarantine file, the log line and Lambda's billed duration. It sends the same
event again, expects it to be skipped, and checks that the failure queue is empty. It leaves its files under
`verify/`, and exits with an error if any check fails.

It does not test retries or alarms.

## If a delivery fails

The failure queue holds the original event and the error for 14 days. After fixing the cause, send the events
again (needs `jq`):

```bash
./redrive-failed.sh catalog-ingest-dev
```

Each event is deleted from the queue once it works. One that fails again stays in the queue. If a newer version of
the file has been processed in the meantime, the old event is skipped.

This script has been tested against a stand-in for the AWS CLI, not against a real queue.

Do not copy the file onto itself instead. That counts as a new delivery, so its tracks would replace newer ones.

## Remove everything

This permanently deletes the stack and every file in its bucket.

```bash
aws s3 rm s3://<bucket> --recursive            # a bucket must be empty before it can be deleted
sam delete --stack-name catalog-ingest-dev --region us-east-2
```

Then check that nothing is left:

```bash
aws cloudformation describe-stacks --stack-name catalog-ingest-dev --region us-east-2     # "does not exist"
aws resourcegroupstaggingapi get-resources --region us-east-2 --tag-filters Key=Project,Values=catalog-services
```

The second command can list deleted resources for a while.

SAM's shared code bucket is separate and stays. Remove it only if you use SAM for nothing else, in Bash or Git Bash:

```bash
sam_bucket=$(aws cloudformation describe-stacks --stack-name aws-sam-cli-managed-default --region us-east-2 \
  --query "Stacks[0].Outputs[?OutputKey=='SourceBucket'].OutputValue" --output text | tr -d '\r')
aws s3api delete-objects --bucket "$sam_bucket" --delete "$(aws s3api list-object-versions --bucket "$sam_bucket" \
  --output json --query '{Objects: [Versions, DeleteMarkers][][].{Key: Key, VersionId: VersionId}}')"
aws cloudformation delete-stack --stack-name aws-sam-cli-managed-default --region us-east-2
```

Finish with `aws logout`, and look at the Billing console a day later.

## Deploying from GitHub Actions

**Not set up, on purpose.** One person deploys one stack by hand and reviews the changes first. An automatic
deployment would add a role that can create IAM roles, which is a bigger risk than the work it saves.
CI needs no AWS access: it builds, tests and checks the template.

If that changes, use GitHub's OIDC sign-in and never a stored access key:

- Create the identity provider `token.actions.githubusercontent.com` and a role for this repository only.
- In the role's trust policy, require the audience `sts.amazonaws.com` and the exact subject for one protected
  GitHub environment, with no wildcards. GitHub changed the default subject format in 2026 for new, renamed and
  transferred repositories, so read this repository's real value first. See
  [GitHub's OIDC reference](https://docs.github.com/en/actions/reference/security/oidc).
- Give the job only `id-token: write` and `contents: read`, and require approval on the environment.
- Limit the role to this stack's resources, and add a permissions boundary to the roles it may create.
