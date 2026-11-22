# hnapp – decisions and open tasks

hnapp v3 is a Scala 3 port of the old hnapp (`~/code/misc/hnapp`, Python/Flask) with the same UI, query syntax, URLs and feed formats. Live on hnapp.com since Nov 5, 2026, on Fly.io.


## Decisions

- SQLite file on a Fly volume, in one 256 MB machine. Keep 60 days of data (hourly retention job).
- Ingest from Algolia in bulk, no periodic full refresh: see [ingestion.md](ingestion.md).
- Result cache in RAM (60 s), so bots and RSS readers don't re-run the same query every few seconds.
- Raw `<`, `>`, `"` in old feed URLs stay broken (Fly's proxy rejects them; a dedicated IPv4 to work around it isn't worth it). Only a handful of users had feeds with these unescaped characters. 301 redirect prior to the migration didn't work (except possibly for Inoreader)
- Deploys run from the user's computer, no CI. No data volume snapshots: all data can be refetched from Algolia.
- No HSTS (not worth it for a free service without personal data).


## Open

- [ ] Health monitoring: nothing tells us when something breaks. Possibly from the home server, e.g. polling `/status` and looking for `ERROR` in the logs.
- [ ] Measure on the real Fly volume (16 MiB/s): cold start working set, worst queries. The worst known now: `score>2000` and `ai score>500`, ~17–23 MB (see [constraints.md](constraints.md)).
- [ ] DNS: raise the TTL of the hnapp.com and www.hnapp.com `A` / `AAAA` records and the `CAA` record from 60 to 3600 s.
- [ ] Remove new.hnapp.com (DNS record and `fly certs`), and the commented-out `/crash/*` routes in `Server.scala`.
- [ ] Later: keep 90 days instead of 60 (`HNAPP_RETENTION_DAYS`). Raising it on an existing DB doesn't backfill the older days (the new items cursor is already at "now"): also backfill when the oldest item is much newer than the retention start, or rebuild the DB.
- [ ] Stories that were dead when ingested and restored later, and never make the front page, are never fetched (e.g. 49879645).
- [ ] Merged threads: when dang moves comments to another story, Algolia keeps the old `story_id` / `story_title` on replies that didn't change themselves, so they show the old story (seen 50335602 → 50335615). Maybe: when a story's comment count drops a lot, re-read its top-level comments and move their subthreads by `parent_id`.
- [ ] Dead and deleted items: maybe delete our stories missing from a fully read window (fewer than 1000 hits per request) during the 48 h score refresh.
- [ ] Stop words: the old stop-word list is still applied to whole query words, but FTS5 has none, so `the-end` is the phrase "the end" (old: just `end`). Probably fine.
- [ ] `favicon.ico`.


## Running

```
cd ~/code/scala/hnapp
sbt --server testFull
HNAPP_DB_PATH=data/hnapp.db PORT=8088 HNAPP_HOST_NAME=http://localhost:8088 sbt run
HNAPP_DB_PATH=data/hnapp.db sbt "Test/runMain hnapp.search.QueryBench top300.tsv [page] [showPlansSlowerThanMs] [idsOut]"
```

`HNAPP_RETENTION_DAYS=2` for a quick local start, `HNAPP_INGEST_ENABLED=false` to fetch nothing. Tests use their own temp DBs and need no Algolia data. Configuration: env vars, see `Config.scala`.

`QueryBench` input comes from `top_queries.py --tabs` in `~/code/misc/hnapp/tools/` (see `LOG-ANALYSIS.md` there). Its `idsOut` file can be diffed between two runs, to check that a change to `SqlBuilder` keeps the results.
