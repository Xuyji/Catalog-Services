# Security

A review of what is protected, what is trusted, and what is missing. No outside party has audited this project.

> **Do not put either API on the internet.** They have no sign-in, no TLS and no rate limit. They are meant for a
> private network, behind something that provides these.

## Who may do what

| Actor | May | Enforced by |
|---|---|---|
| Label | Put files into `incoming/` | You decide: the template gives nobody this right |
| Function | Read `incoming/`, write `curated/` and `quarantine/`, write its own log, send to its own failure queue | Its IAM role. A [test](catalog-ingest-lambda/src/test/java/com/musicdata/ingest/TemplateTest.java) fails if any right is added |
| Function | Never write to `incoming/`, so it cannot start itself | Role, trigger filter, and a check in the code |
| Loader | Read `curated/`, and write to its log group if `--log-group` is used | The rights of whoever runs it. [DEPLOY.md](catalog-ingest-lambda/DEPLOY.md) and [monitoring/](monitoring/README.md) name the few that it needs |
| Anyone who reaches `catalog-api` | Read **and change** the catalog | **Nothing** |
| GitHub Actions | Nothing on AWS | It has no credentials |

## Input from outside

Label files and API requests are not trusted.

| Risk | Protection |
|---|---|
| A huge file, or millions of bad lines | Files over 20 MB are refused before reading. More than 10,000 bad lines stop a file. The function has a time limit |
| Wrong types, sizes or dates | Every field is checked by the function, by the loader and by the API |
| Text that changes a database query | Every statement is prepared, so values are never part of the query text |
| Forged log lines | Logs are JSON, so a line break in a title stays inside its value. Ids in headers may only hold letters, digits and hyphens |
| Error messages that reveal internals | Clients get a short message. Details are only in the log. A [test](catalog-api/src/test/java/com/musicdata/catalog/CassandraOutageTest.java) checks this during an outage |

## Data

- **In S3:** encrypted with S3's own key. All public access is blocked, and plain HTTP is refused.
- **In the failure queue:** encrypted with SQS's own key. Kept for 14 days.
- **In logs:** file names, track ids and error messages. Rejected lines are written to `quarantine/`, not to the log.
- **Between the loader, the API and Cassandra:** plain HTTP and an unencrypted, unauthenticated Cassandra connection.
- **Personal data:** artist names are the only names. All data in this repository is made up.

## Secrets

- No password, key, account number or bucket name is in the repository. `.gitignore` covers environment files, keys and packaged templates.
- People sign in with `aws login`, which gives short-lived credentials. No access key is created.
- CI has read-only access to the repository. One separate workflow may write: it stores benchmark results on the `benchmark` branch.

## Dependencies

Versions are fixed in the build files, and Docker images by version tag, not by digest.

On 24 December 2026, all 222 libraries that the four programs ship were looked up in the [OSV database](https://osv.dev). After upgrading
Spring Boot, Dropwizard, the Cassandra driver, Jackson, Netty and Tomcat, **5 have known weaknesses, before it were 25**. All 5 belong to
Spring Boot 3.5 and Spring Framework 6.2, and there is no fixed version of them before the next major one:

| Weakness | Why it does not apply here |
|---|---|
| Request matchers, `GHSA-qrf8-rpgm-gx6r` | For Spring Security, which is not used |
| Data binding, `GHSA-96vf-qc2m-7q49` | For form objects. The API only reads JSON and single parameters |
| Jetty cookies, `GHSA-53cv-4frm-9p27` | The API runs on Tomcat and sets no cookies |
| Error pages, `GHSA-549f-4rpc-3rw9` | The API has no HTML pages |
| Server-sent events, `GHSA-cqhh-73qg-8434` and `GHSA-j9f9-w8pj-32f8` | Not used |
| XSLT views, `GHSA-pc63-qcmh-9cmg` | Not used |

This was one look on one day. Nothing repeats it automatically, and Docker images were not checked. The next step is Spring Boot 4.

## What is missing for real use

1. Sign-in and rights for `catalog-api`, and a rate limit.
2. TLS between the loader, the API and Cassandra, and a Cassandra login.
3. A regular scan of dependencies and images.
4. A role of its own for the loader, tested with only the rights it needs.
5. A record of who read or changed files: S3 access logging and CloudTrail data events are off.

## Reporting a problem

Please use GitHub's private vulnerability reporting if this repository offers it. Otherwise, open an issue that says only that you found a
security problem, without details.
