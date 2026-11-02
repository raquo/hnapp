# hnapp v3 – progress

Read this first when continuing work. What the app does, the code layout, ingestion and the differences
from the old version: **`README.md`**. Why the storage and queries work the way they do in 256 MB of RAM:
**`CONSTRAINTS.md`**.

Goal: port old hnapp (`~/code/misc/hnapp`, Python/Flask) largely as-is: full-text search with the old query
semantics, 60 days of data in SQLite, items ingested from Algolia in bulk, small in-memory result cache.
Same UI, query syntax, URLs and feed formats.


## Decisions (user, Oct 31)

- SQLite file on a Fly volume, in the 256 MB app machine. Delete data older than 60 days (hourly job).
- Ingest from Algolia `search_by_date`, as efficiently as possible. No periodic full refresh; story scores are
  only refreshed for the first 48 h.
- Result cache in RAM, so bots and RSS readers don't re-run the same query every few seconds.
- `page > 10` → 400 (not 404, which would look like a bug).
- Fly auto-stop is a non-issue (constant traffic).
- Deployment details: to be discussed, not settled.


## Status

Done:
- [x] Storage: `story` / `comment` tables (rowid = HN id), contentless FTS5 indexes (`porter unicode61`), indexes
      on `author_lc` and story `domain` / `subkind`. WAL mode, times are epoch seconds. `Db` pool of 4 connections.
- [x] `ItemRepo`: upserts skip unchanged rows and re-index only changed text; retention deletes an id range
      found from the oldest row; `/status` stats avoid full scans.
- [x] `SqlBuilder`: per-table 3-valued conditions (skip a table that can't match) and 3 query plans
      (FTS only / index lookups via `CROSS JOIN` / scan), see CONSTRAINTS.md.
- [x] Ingestion: new items (also the backfill), 48 h scores, settle sweep, retention. Algolia hits without a
      numeric `objectID` are skipped and logged.
- [x] Web: same routes and pages as old, Atom and JSON feeds with ETag / 304, page cap, query length and term
      limits (`Query.maxLength`, `Query.maxTerms`), CSP header, `/status` → 503 if ingestion is 15 min behind.
      The item list is a CSS grid (items are subgrids) instead of a `<table>`, and long words and URLs wrap.
- [x] Code: `Item` is a sealed trait (`Story` / `Comment`), packages `model` / `db` / `ingest` / `search` / `web`.
- [x] Tests (49): query parsing, SQL building, `ItemRepo` against a real SQLite file, Algolia decoding,
      sanitizer, views, feeds, static assets, and `ServerSpec` (all routes against a temp DB with hand-made items).
      None need Algolia data.

Verified:
- Oct 31: 30-day backfill into a fresh DB: 348,738 items in 4.8 min, DB 256 MB + WAL. All 12,254 distinct
  queries from the old logs give the same results as the prototype that the design was measured with.
  Warm queries: p50 0.0 ms, p99 3.5 ms; the slowest were cold, e.g. `score>100` 298 ms.
- Oct 31: native image (Docker): build 53 s, image 137 MB. In a `--memory 256m` container on the 30-day DB:
  resumed from the cursor, all 4 jobs ran, all 12,254 log queries over HTTP → 200, container memory 20 → 44 MiB.
  Needs `Multi-Release: true` in the fat jar manifest (sqlite-jdbc's GraalVM feature class is in
  `META-INF/versions/9/`).
- Nov 1: after the code cleanup, a 1-day ingest run (9K items, all 4 jobs) and the assembly jar work.
  **Not re-verified with the native image since.**
- Nov 1: deployed to Fly (`hnapp`, region `yyz`, 2 GB volume), for testing on new.hnapp.com. Then switched the
  web server from the JDK's `HttpServer` to Jetty 12 core, because the JDK one rejects URLs with a raw `|`
  (Firefox sends them). Tests pass and the assembly jar works.
- Nov 1: Jetty native image deployed to Fly: starts in 43 ms, raw `|`, `{`, `}`, `^` work (Fly's proxy itself
  rejects a raw `<`, `>`, `"`, which browsers always encode). 60-day DB: 516 MB, 59,852 stories.
  RSS 76 MB after a few queries (peak 87 MB during the backfill, JDK server build), page cache ~125 MB, swap 512 MB
  unused, 20 OS threads. Cold queries on the volume: `hiring | type:job | author:whoishiring` 1.3 s,
  `llm -author:x` 5.2 s: plan 2, which read all 26,810 `llm` comments (92 MB).
- Nov 2: query plans reworked (SqlBuilder: words only / lookup / stream / SQLite, no more plan 2), measured on a
  copy of the 60-day Fly DB with all log queries and 148 synthetic shapes: half the pages overall, no query worse,
  same ids, see CONSTRAINTS.md. Search time limit of 7 s (503, cached). `llm -author:x` now reads 276 KB.
  Deployed Nov 2: the time limit works in the native image (`ai author:dang | zstd` on a cold machine: 503 after
  7.0 s, then served from the cache), and the app now shuts down cleanly on deploys.
- Nov 2: queries with a group that mixes words with indexed terms or negated words are split into two queries
  (`ai author:dang | zstd` → `ai zstd` + `ai author:dang`): 108 MB → 0.4 MB, see CONSTRAINTS.md. Swap 512 → 128 MB.
  Error pages (400, 404, 500, 503, and Jetty's own 400s) are hnapp pages with the query in the search box.
  The search box shows the page's query after going back or forward (it showed what was typed, from bfcache).
  Deployed Nov 2: `ai author:dang | zstd` on a just-restarted machine 0.6 s (was a 503 after 7 s); swap 128 MB,
  52 MB RSS after start.

Open:
- [ ] Measure on a real Fly volume (16 MiB/s): cold start working set, worst queries. The worst known now:
      `score>2000` and `ai score>500`, ~17–23 MB (see CONSTRAINTS.md).
- [ ] Run a 60-day backfill with the Scala app (expect ~450–550 MB and ~1000 Algolia requests, ~10 min).
      So far 60+ days was only measured with the prototype (at 90 days).
- [ ] Raising `HNAPP_RETENTION_DAYS` on an existing DB doesn't backfill the older days (the new items cursor is
      already at "now"). Fix if needed: also backfill when the oldest item is much newer than the retention start.
- [ ] Score refresh for stories older than 48 h, with the cheap `points,num_comments`-only requests.
- [ ] Dead and deleted items: Algolia drops them, we keep our copy until retention. Maybe: during the 48 h score
      refresh, delete our stories missing from a fully read window (fewer than 1000 hits per request).
- [ ] Stop words: the old version's stop-word list is still applied to whole query words, but FTS5 has none,
      so e.g. `the-end` is the phrase "the end" (old: just `end`). Probably fine.
- [ ] Stale-while-revalidate for hot cache keys.
- [ ] Deployment (below).
- [ ] Analytics (old GA is dead), `favicon.ico`.


## Deployment – to be discussed, not settled

- `Dockerfile`: multi-stage, sbt assembly → GraalVM native image → debian-slim. A native build needs 2 GB+ of
  RAM and is slow under emulation on the arm Mac, so build on an amd64 GitHub runner: a workflow like the one in
  `~/code/scala/demo` (on push to `publish`: `sbt test`, then `flyctl deploy --local-only`). The fat jar on a
  JRE is the fallback if the native image ever breaks.
- `fly.toml` (draft): `[mounts]` for the `/data` volume (1–2 GB), health check on `/status`, 256 MB VM,
  `min_machines_running = 1`. Maybe `swap_size_mb = 512` as insurance.
- Backups: Fly keeps 5 daily volume snapshots, and the DB can be rebuilt from Algolia in ~10 minutes.
- First deploy: the backfill runs automatically. Watch `/status`.


## Going live on hnapp.com (prepared Nov 2)

DNS is at DigitalOcean, TTL already 60 s.
No CAA records yet.

Already works: http → https is a 301 from Fly's proxy (`force_https`), with the path and query kept, so old
bookmarks and feed URLs keep working. `www.` + the host of `HNAPP_HOST_NAME` is a 301 to `HNAPP_HOST_NAME`
(in the app: Fly's proxy can't redirect by host), so `http://www.hnapp.com/rss?q=x` → `https://www.hnapp.com/…`
→ `https://hnapp.com/rss?q=x`.

Before (nothing changes for users):
1. CAA on hnapp.com: `0 issue "letsencrypt.org"`. It also covers all subdomains (new., www.), so first check
   that no other subdomain has a cert from another CA.
2. `fly certs add hnapp.com` and `fly certs add www.hnapp.com`. To get the certs before traffic moves, add the
   `_acme-challenge` CNAMEs that `fly certs setup <host>` shows (DNS-01), and wait for `fly certs show` → Ready.

Cutover:
3. fly.toml: `HNAPP_HOST_NAME = "https://hnapp.com"` (feed links, page URLs, the www redirect), then deploy.
5. Check: `curl -sI http://hnapp.com/rss?q=rust`, `http://www.hnapp.com/?q=rust`, `https://hnapp.com/status`,
   and `fly logs` for traffic.

After:
- Keep the old server up for a day or so (clients with stale DNS), then stop it.
- Maybe: also redirect new.hnapp.com to hnapp.com (it had alpha users, see `legacy=1`); HSTS once https is
  settled.
- `/bare` (the old SPA's HTML fragment) is a 404 now. Check the old nginx logs for it before stopping the server.


## Running

```
cd ~/code/scala/hnapp
sbt --server testFull
HNAPP_DB_PATH=data/hnapp.db PORT=8088 HNAPP_HOST_NAME=http://localhost:8088 sbt run
HNAPP_DB_PATH=data/hnapp.db sbt "Test/runMain hnapp.search.QueryBench top300.tsv [page] [showPlansSlowerThanMs] [idsOut]"
```

`QueryBench` input comes from `top_queries.py --tabs` in `~/code/misc/hnapp/tools/` (see `LOG-ANALYSIS.md` there).
Its `idsOut` file can be diffed between two runs, to check that a change to `SqlBuilder` keeps the results.
