# Contracts

Real examples of what the programs send each other. The tests on **both** sides read these same files, so one side
cannot change a format while the other still expects the old one.

| File | Written by | Read by |
|---|---|---|
| `curated-tracks.jsonl` | The ingestion function, from its sample delivery | `catalog-loader` |
| `catalog-api/import-batch.json` | `catalog-loader` sends the request, `catalog-api` the answer | The other one |
| Other files in `catalog-api/` and `charts-api/` | The API | Any client |

The tests compare whole answers, so a new field fails them too. If a change is intended, update the file in the same
commit. Removing or renaming a field breaks clients, and needs a new version of the endpoint.
