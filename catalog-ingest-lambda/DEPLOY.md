# Deploy the ingestion function to AWS

**Status:** this stack has not been deployed yet. The template passes `sam validate --lint`, and
`verify-deployment.sh` has been tried only against a local AWS simulator, with a stand-in for the Lambda.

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

## Before the first deployment

1. Install JDK 17 or later, the [AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html)
   (2.32 or later) and the
   [SAM CLI](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/install-sam-cli.html).
2. In the AWS console, create a budget that emails you. It warns you; it does not stop spending.
3. Sign in with `aws login`. It opens the browser and gives short-lived credentials, so no access key is
   created. Check the account with `aws sts get-caller-identity`.

If SAM does not pick up that sign-in, pass the credentials on for the current terminal only:
`eval "$(aws configure export-credentials --format env)"`, or in PowerShell
`aws configure export-credentials --format powershell | Out-String | Invoke-Expression`.

## Deploy

```bash
./gradlew build
cd catalog-ingest-lambda
sam validate --lint --region us-east-1
sam deploy --config-env dev --parameter-overrides Environment=dev BucketName=<a globally unique name>
```

SAM lists the changes and waits for your yes before making any. It also creates one shared bucket for
uploaded code, in a stack named `aws-sam-cli-managed-default`.

## Check it

```bash
./verify-deployment.sh catalog-ingest-dev      # in Git Bash on Windows
```

It checks that the bucket is private and encrypted and that logs expire. Then it uploads a sample delivery
and waits for the curated file, the quarantine file and the log line, and checks that the failure queue is
empty. It leaves its files under `verify/`, and exits with an error if any check fails.

It does not test duplicate events, retries or alarms.

## If a delivery fails

The failure queue holds the original event and the error for 14 days. After fixing the cause, copy the file
onto itself to send a new event:

```bash
aws s3 cp s3://<bucket>/incoming/<file> s3://<bucket>/incoming/<file> --metadata-directive REPLACE
```

## Remove everything

This permanently deletes the stack and every file in its bucket.

```bash
aws s3 rm s3://<bucket> --recursive            # a bucket must be empty before it can be deleted
sam delete --stack-name catalog-ingest-dev --region us-east-1
```

Then check that nothing is left:

```bash
aws cloudformation describe-stacks --stack-name catalog-ingest-dev --region us-east-1     # "does not exist"
aws resourcegroupstaggingapi get-resources --region us-east-1 --tag-filters Key=Project,Values=catalog-services
```

The second command can list deleted resources for a while. If you use SAM for nothing else, also empty the
bucket of the `aws-sam-cli-managed-default` stack in the S3 console and delete that stack. Finish with
`aws logout`.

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
