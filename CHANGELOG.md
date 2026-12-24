# Changes

## 1.1.0

Version 1.0.0 cleaned label files, but nothing brought the result into the catalog. This version connects the two.

**New**

- `catalog-loader` imports cleaned files into `catalog-api`. It continues where it stopped, and sends several batches at once.
- `POST /v1/tracks/batch` stores up to 500 tracks and answers for each one.
- Pages for an artist's tracks (`Link` header, `after`).
- One id follows a file through every log, from S3 to Cassandra.
- A CloudWatch dashboard, seven alarms instead of two, and five Prometheus alerts.
- A check that compares the catalog's tables, and can repair them.
- Tests with a real Cassandra, an end-to-end script, contract files, and a check for slower imports.
- Cleanup rules for the bucket: unfinished uploads after a day, and in `dev` all files after a week.

**Fixed**

- Saving a track without an album or genres kept the old ones.
- Two simultaneous writes to one track could leave an outdated row in the artist's list.
- Statements were sent to Cassandra as full text every time. They are now prepared.

**Libraries**

- Spring Boot 3.3 to 3.5, Dropwizard 4 to 5, and newer versions of the Cassandra driver, Jackson, Netty and Tomcat. This leaves
  [5 libraries with known weaknesses](SECURITY.md#dependencies) instead of 25.

**Upgrade from 1.0.0**

1. Run `cassandra/catalog-schema.cql` again. It adds two tables and changes no existing one.
2. Start the new `catalog-api`.
3. Optional: run the [consistency check with `--repair`](RELIABILITY.md#checking-the-database), so that tracks saved earlier also claim their ISRC.

Some CloudWatch metrics of the function are gone, such as `FilesFailed`. Check your own alarms and dashboards.

Existing requests and answers stay the same, except for the [length limits](API.md#compatibility). To go back, start the old version: it ignores the
new tables. After returning to 1.1.0, run the check with `--repair`, because the old version does not fill them.

**Not tested:** the new AWS parts (dashboard, five alarms, cleanup rules) and the loader have never run against real AWS.

## 1.0.0

The ingestion function, deployed and checked on AWS, and the two APIs. See the
[release](https://github.com/Xuyji/Catalog-Services/releases/tag/v1.0.0).
