# Test on real AWS: plan

**Status: not run yet.** Nothing on this page has been deployed. An earlier, smaller test is
[in the README](../README.md#aws-execution-evidence).

## What it should answer

The first AWS test used 12 tiny files. Everything since then has only been tested with stand-ins. This test covers the parts
that a stand-in cannot prove:

| Question | Measured by |
|---|---|
| How fast is a file cleaned, and how does that grow with its size? | 1,000 to 100,000 records per file |
| What happens when 300 files arrive together? | Throughput, waiting time, throttling, how many run at once |
| Is anything lost or doubled under load? | Records in = records out; 20 events repeated together |
| Does the loader work with a real bucket and real CloudWatch? | 800,000 records read from S3, with the log sent |
| Do the new alarms, dashboard and trace query work? | Five alarms must go off, every chart must have data, one file must be traceable |
| Does the script that resends failed events work with a real queue? | One failed event, resent by hand |

## No new AWS services

Lambda, S3, SQS and CloudWatch are enough. `catalog-api` and Cassandra stay off AWS: a server or a managed database would add the largest cost
to answer a question that the [end-to-end test](../e2e/run.sh) already answers on every change. So in this test the loader sends
its records to a stand-in on the tester's computer. **It will not prove that the whole pipeline runs on AWS.**

The email option (`AlarmEmail`, which adds SNS) stays off.

## Workload

[`aws-workload.py`](aws-workload.py) runs it, always with the same made-up records. It only accepts a stack whose name ends in `-dev`.

| Stage | Files | Records | Size |
|---|---|---|---|
| `verify-deployment.sh` | 1, and its event repeated | 7 | 1 KB |
| `sizes` | 5 each of 1,000, 10,000, 50,000 and 100,000 records | 805,000 | 130 MB |
| `burst` | 300 files of 1,000 records at once, 3 times | 900,000 | 150 MB |
| `duplicates` | 20 repeated events at once | none | none |
| `loader` | Reads one burst and the five largest files | 800,000 | 185 MB downloaded |
| `failures` | A half-bad file, a file over the size limit, an event without a file, an import without a catalog | 1,000 | 22 MB |
| `alarms`, `dashboard`, `usage` | Reads the results | | |

About 950 invocations and, with the waits for the alarms, about an hour.

**It stops** at the first stage that loses a record or takes too long, and starts nothing else. Lambda itself stops each file after
2 minutes and 3 attempts, and the function cannot start itself: it only reacts to `incoming/` and may not write there.

## Cost

List prices for us-east-2 from AWS's public price list (December 2026), in US dollars before tax, ignoring free allowances.

| | Basis | Expected |
|---|---|---|
| Lambda | 3,100 GB-seconds, assuming 3 s per small and 20 s per large file | $0.05 |
| S3 requests | 3,300 writes and lists, 6,000 reads | $0.02 |
| S3 storage | 0.7 GB for a day | under $0.01 |
| Download to this computer | 0.2 GB | $0.02 |
| CloudWatch logs | 5 MB, and the queries on them | under $0.01 |
| 10 metrics and 8 alarm metrics | One day of $3.80 a month | $0.13 |
| Dashboard | $3.00 a month | $0.10 for one day, $3.00 if AWS charges the full month |
| **Total** | | **$0.35 to $3.25** |

- **With the free allowances** that AWS lists, only S3 remains: a few cents.
- **Worst case, about $13:** every file runs into the time limit on all three attempts ($6), and the stack is forgotten for a month ($7).
- That is well under the $25 to $50 set aside. More load would cost more without answering another question.

**What keeps costing money if the stack stays:** the dashboard ($3.00 a month), the alarms ($0.80), stored files ($0.02 per GB; test files now
expire after 7 days) and SAM's copy of the code (under $0.01). Metrics cost nothing once no data arrives. An idle function and queue are free.

The invoice is the only real figure. It can be a day late, so the test reports usage, and the bill is checked the day after.

## Permissions reviewed

| Who | May | Judgement |
|---|---|---|
| Function | Read `incoming/`; read and write `curated/` and `quarantine/`; write to its own log group; send to its own failure queue | Nothing to remove. A [test](src/test/java/com/musicdata/ingest/TemplateTest.java) fails if anything is added |
| Function | List the names in its own bucket | Wider than ideal, but needed: without it S3 answers "forbidden" instead of "not found", and the function could not tell a new file from a refused one |
| S3 | Start the function | Limited by SAM to this account |
| Anyone else | Nothing: public access is blocked, and plain HTTP is refused | Checked by `verify-deployment.sh` |
| The person testing | Whatever their sign-in allows | Short-lived credentials from `aws login`. No access key is created or stored. The script passes them to the loader only, and never prints them |

The loader needs only `s3:ListBucket` on the bucket, `s3:GetObject` on `curated/*`, and `logs:CreateLogStream` and
`logs:PutLogEvents` on its log group. In this test it runs with the tester's own, wider sign-in, so **that shorter list is not tested**.

## Storage cleanup reviewed

The bucket had no cleanup rules. Two were added:

- **Unfinished uploads are removed after 1 day.** Files over 8 MB are uploaded in parts. If an upload breaks off, the parts cost money
  but are not listed as files.
- **In `dev`, files expire after 7 days**, in case nobody deletes the stack. `prod` keeps its files: how long to keep a label's
  original is a business decision.

Versioning is off, so a deleted file is really gone and no old versions add up. Logs expire after 7 days in `dev`.

## Steps

```bash
aws login                                          # opens the browser
aws sts get-caller-identity                        # the right account?
aws lambda get-account-settings                    # how many files can run at once
./gradlew build :catalog-loader:installDist
cd catalog-ingest-lambda
sam deploy --config-env dev --parameter-overrides Environment=dev BucketName=<a globally unique name>   # shows the changes first
./verify-deployment.sh catalog-ingest-dev
python aws-workload.py catalog-ingest-dev results.json
./redrive-failed.sh catalog-ingest-dev             # after uploading the missing file; needs jq
python aws-workload.py catalog-ingest-dev results.json usage
```

## Teardown

On the same day, also if the test fails. This permanently deletes the test files.

```bash
bucket=$(aws cloudformation describe-stacks --stack-name catalog-ingest-dev --region us-east-2 \
  --query "Stacks[0].Outputs[?OutputKey=='Bucket'].OutputValue" --output text | tr -d '\r')
aws s3 rm "s3://$bucket" --recursive --only-show-errors    # a bucket must be empty before it can be deleted
sam delete --stack-name catalog-ingest-dev --region us-east-2
```

Then remove SAM's shared code bucket with the commands in [DEPLOY.md](DEPLOY.md#remove-everything), if SAM is used for nothing else.

Check that nothing is left. Each command should print nothing, or say that the stack does not exist:

```bash
export AWS_DEFAULT_REGION=us-east-2
aws cloudformation describe-stacks --stack-name catalog-ingest-dev
aws cloudformation describe-stacks --stack-name aws-sam-cli-managed-default
aws s3 ls | grep -E 'catalog|sam-cli'
aws lambda list-functions --query "Functions[?contains(FunctionName, 'catalog-ingest')].FunctionName" --output text
aws sqs list-queues --queue-name-prefix catalog-ingest --output text
aws logs describe-log-groups --query "logGroups[?contains(logGroupName, 'catalog-ingest')].logGroupName" --output text
aws logs describe-query-definitions --query-definition-name-prefix catalog-ingest --query 'queryDefinitions[].name' --output text
aws cloudwatch describe-alarms --alarm-name-prefix catalog-ingest --query 'MetricAlarms[].AlarmName' --output text
aws cloudwatch list-dashboards --dashboard-name-prefix catalog-ingest --query 'DashboardEntries[].DashboardName' --output text
aws iam list-roles --query "Roles[?contains(RoleName, 'catalog-ingest')].RoleName" --output text
```

If `sam delete` fails, `aws cloudformation describe-stack-events --stack-name catalog-ingest-dev` names the resource that is in the way. It is usually a
bucket that is not empty.

Last: `aws logout`, and look at the bill a day later. Recorded metrics cannot be deleted. AWS drops them after 15 months, at no charge.
