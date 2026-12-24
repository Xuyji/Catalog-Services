# API reference

Real examples of every request and answer are in [`contracts/`](contracts/README.md). The tests of both sides use those files, so they
cannot go out of date.

There is **no authentication** and no rate limit. See [SECURITY.md](SECURITY.md).

## `catalog-api`, port 8080 (8090 with `docker compose`)

| Request | Success | Example |
|---|---|---|
| `GET /v1/tracks/{trackId}` | 200, the track | [example](contracts/catalog-api/get-track.json) |
| `PUT /v1/tracks/{trackId}` | 200, the saved track. Creates it or replaces all of it | [example](contracts/catalog-api/put-track.json) |
| `POST /v1/tracks/batch` | 200, one result for each track, in the same order | [example](contracts/catalog-api/import-batch.json) |
| `GET /v1/artists/{artistId}` | 200, the artist | [example](contracts/catalog-api/get-artist.json) |
| `GET /v1/artists/{artistId}/tracks?limit=50&after=` | 200, newest first. An unknown artist gives an empty list | [example](contracts/catalog-api/get-artist-tracks-full-page.json) |

### Track fields

| Field | Rule |
|---|---|
| `isrc` | Required. Two capital letters, three capital letters or digits, seven digits |
| `title` | Required, up to 500 characters |
| `artistId` | Required, up to 255 characters |
| `albumId` | Optional, up to 255 characters |
| `durationMs` | Required, from 1 to 7,200,000 |
| `releaseDate` | Required, `YYYY-MM-DD` |
| `genres` | Optional, up to 20, each up to 100 characters. Stored in lower case |
| `explicit` | Optional, `false` if left out |

`trackId` may have up to 255 characters.

### Batch import

The body has `deliveredAt` (required, at most 5 minutes in the future) and `tracks` (1 to 500). Each track has a `trackId`, an
`artistName` of up to 500 characters, and a `track` with the fields above.

The answer is 200 even if single tracks failed. **Read the `status` of each one:**

| Status | Meaning | Send it again? |
|---|---|---|
| `IMPORTED` | Stored. Also if it was already there | No |
| `STALE` | The catalog has a newer version | No |
| `DUPLICATE` | Another track holds this ISRC. `detail` names it | No |
| `INVALID` | A field is wrong. `detail` says which | Not before it is corrected |
| `FAILED` | The database did not answer in time | Yes. Repeating is safe |

Send each track only once per batch. Two versions with the same `deliveredAt` have no order, so their fields can mix. The loader sends only the
last one.

After three database errors in a row, the rest of the batch is answered with `FAILED` without being tried.

### Pages

A full page has a `Link` header with the address of the next one. Follow it until there is none. `limit` can be 1 to 500.

### Headers

| Header | Meaning |
|---|---|
| `X-Correlation-Id` | Optional in a request: up to 64 letters, digits and hyphens. It appears in the log, and in the answer. Without one, the API makes one |
| `X-Import-Id` | Optional, for the log |
| `Server-Timing: store;dur=…` | In answers to batches: milliseconds spent storing |

### Errors

Errors follow RFC 7807 (`application/problem+json`): 400 for a wrong request, 404 for an unknown track or artist
([example](contracts/catalog-api/get-track-missing.json)), 5xx if the database does not answer.

## `charts-api`, port 8080

| Request | Success | Example |
|---|---|---|
| `GET /v1/charts/trending/{country}?limit=50` | 200, the latest 10-minute chart. Empty if there is no data | [example](contracts/charts-api/trending.json) |
| `GET /v1/charts/daily/{country}/{date}?limit=100` | 200, the chart of one day | [example](contracts/charts-api/daily.json) |
| `GET /v1/tracks/{trackId}/daily-stats?days=30` | 200, one entry for each day with data | [example](contracts/charts-api/daily-stats.json) |

`country` has two letters, `limit` is 1 to 200, `days` is 1 to 365. Wrong values give 400 ([example](contracts/charts-api/bad-country.json)).

## Health and metrics

| | `catalog-api` | `charts-api`, port 8081 |
|---|---|---|
| Health | `/actuator/health`, also `/liveness` and `/readiness` | `/healthcheck` |
| Metrics | `/actuator/prometheus` | `/metrics` |

## Compatibility

Paths start with `/v1`. Version 1.1.0 only adds to 1.0.0: the batch request, `after`, and the headers. No field or path was removed or renamed.
One thing is stricter: track, artist and album ids over 255 characters, and genres over 100, are now refused with 400. Cassandra could not store the longest
ones as a key anyway.
