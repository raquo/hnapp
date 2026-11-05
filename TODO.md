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
  refreshed for the first 48 h, then daily until 10 days, and while on the front page (Nov 4).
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
- [x] Ingestion: new items (also the backfill), 48 h scores, front page scores, 2–10 day sweep, settle, retention.
      Algolia hits without a numeric `objectID` are skipped and logged.
- [x] Web: same routes and pages as old, Atom and JSON feeds with ETag / 304, page cap, query length and term
      limits (`Query.maxLength`, `Query.maxTerms`), CSP header, `/status` → 503 if ingestion is 15 min behind.
      The item list is a CSS grid (items are subgrids) instead of a `<table>`, and long words and URLs wrap.
- [x] Code: `Item` is a sealed trait (`Story` / `Comment`), packages `model` / `db` / `ingest` / `search` / `web`.
- [x] Tests (57): query parsing, SQL building, `ItemRepo` against a real SQLite file, Algolia decoding,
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
- Nov 3: live comparison with the old app (`tools/compare_live.py`): page 1 of the 300 top log queries (1,559 subs)
  on hnapp.com and new.hnapp.com, within the id window both cover. 17 queries: old app 500 after 20 s (its own
  timeouts). Of the other 283, 142 give the same items; overall 5,477 items in both, 75 only old, 338 only new.
  The differences, checked against the HN API: the old app's stale scores (most `score>N` differences, and its
  local comment counts for `comments>N`), the new app matching words inside punctuated tokens (see README),
  dead / deleted items (each side keeps some that the other never got), and a few items the old scraper missed.
  Found in the new app: the 48 h score refresh misses stories that HN puts back on the front page later
  (second chance pool), e.g. "Postgres 19 is late…" 206 points here, 844 on HN, so it's missing from `score>500`;
  and a 945-point story (49879645, Sep 28) is missing, presumably dead when ingested and restored later.
- Nov 4: scores of older stories: a front page job (every 5 min: HN API `topstories`, then the
  first 200 ids older than 48 h from Algolia by `story_<id>` tags, and stories we don't have) and a daily sweep of
  stories 2–10 days old. Also less often: scores every 20 min instead of 5, new items every 90 s instead of 60.
  Request costs in README.md (~1,800 requests and ~70 MB a day, down from ~3,200 and ~160 MB). Locally on the Nov 2 DB copy: the first front page run changed
  211 of 242 older stories (e.g. "Postgres 19 is late…" 206 → 844 points).
- Nov 4: concurrency review. Jetty now runs on platform threads (up to 64): a virtual thread
  holds its carrier while SQLite runs, and Fly's 1 CPU means one carrier, so one slow search (up to 7 s) held up
  every request, cached ones and `/status` included (reproduced locally with parallelism 1). A search's queries
  now share one connection and one read transaction (one consistent snapshot, one wait for the pool). The search
  time limit starts once the search has a connection, so a burst of requests can't get a normal query cached as
  "too slow"; if no connection is free within 10 s, it's a 503 that isn't cached.
  A rollback after a timeout is no longer interrupted by the time limit, and a connection that fails to roll
  back is closed instead of leaked. API requests time out after 30 s including the body (`HttpRequest.timeout`
  only covers the headers, so a stalled body could hang all ingest jobs).
- Nov 4: error handling review. The settle job now keeps a cursor: it used a fixed 2–3 h
  window, but its runs are more than an hour apart (fixed delay, plus waiting for other jobs on the ingester
  thread), so items in the gaps were never re-read, nor were the ones of a failed run. The new items cursor no
  longer moves past now (one item with a future timestamp would have stopped the job until then). A score update
  for the same story twice in one call is applied once (it gave the story two full-text index rows).
  Algolia hits are decoded one by one (via borer's Dom), and broken ones are skipped and logged: a hit without
  `created_at_i`, or with a field of the wrong type, used to fail the whole page, and the job on every retry.
  A page with no valid hits at all fails the job, rather than skipping the rest of the window.
  Fly's health check is now on `/health` (always 200, no database or ingestion, not in the access log), not `/status`,
  which stays for people. A failing check takes the machine out of routing without restarting it, so an Algolia
  outage of 15+ minutes would have taken down search too.
  Running out of memory now ends the process (`-XX:+ExitOnOutOfMemoryError`), so that Fly restarts it. Without that, the
  executor and Jetty both keep going, and it would hit threads we don't control, like `HttpClient`'s selector. Paging continues after a full page, since `nbHits` can be a rough estimate (36.8M for
  60 days of comments, `exhaustiveNbHits: false`); a low one would have lost the rest of the window. Empty scores,
  sweep and `topstories` results, and a last page with only broken hits, now fail the job. Settle keeps its cursor when it
  reads nothing, without failing (HN may be down). `/status` goes by the age of the newest item read, not the last job success.
  Hits without a kind in `_tags` are skipped and logged, instead of being stored as stories (none in a sample of 1000
  of each kind). Null `points` and `num_comments` are only normal on comments and jobs, which the score jobs don't read.
- Nov 5: deployed the Nov 4 changes (commit 10038f2, release v5). Clean shutdown and restart, all 6 jobs ran (first front page
  run changed 169 of 200 older stories; sweep 442 of 8,083 in 3.6 s). 23 read-only checks against new.hnapp.com pass: `/health`, `/status`,
  pages, static assets, Atom and JSON feeds, ETag / 304, filters, paging, page cap, error pages, raw `|{}^`, http → https, www redirect, 22 query
  shapes, 8 parallel searches. Top 30 on HN: scores within 2 points. RSS 93 MB (peak so far), swap barely used. Warm cache only:
  not a cold query or memory-pressure test.
- Nov 5: `ERROR` and `INGEST` log markers, see README.md (not deployed yet).

Open:
- [ ] Confirm that `-XX:+ExitOnOutOfMemoryError` works in the native image: tested on HotSpot only (exit code 3), GraalVM
  documents it since 22.2. The deployed native image starts with the flag and logs no rejection (Nov 5), but the exit
  code needs to be non-zero for Fly to restart the app. To test it for real, run the image with a low `-Xmx`.
- [ ] Confirm that a request auto-starts the machine after it crash-loops: `max_retries` (10 within 5 minutes) leaves
      it stopped, and Fly's docs don't say if `auto_start_machines` covers a machine stopped this way.
- [ ] Health monitoring in general: nothing tells us when something breaks. Possibly from the home server, e.g.
      polling `/status`, and looking for errors in the logs (`fly logs` only keeps the last ~100 lines, Log Search 7 days).
- [ ] Measure on a real Fly volume (16 MiB/s): cold start working set, worst queries. The worst known now:
      `score>2000` and `ai score>500`, ~17–23 MB (see CONSTRAINTS.md).
- [ ] Run a 60-day backfill with the Scala app (expect ~450–550 MB and ~1000 Algolia requests, ~10 min).
      So far 60+ days was only measured with the prototype (at 90 days).
- [ ] Raising `HNAPP_RETENTION_DAYS` on an existing DB doesn't backfill the older days (the new items cursor is
      already at "now"). Fix if needed: also backfill when the oldest item is much newer than the retention start.
- [ ] Stories that were dead when ingested and restored later, and never make the front page, are never fetched
      (e.g. 49879645). The front page job adds the ones that do.
- [ ] Merged threads: when dang moves comments to another story, Algolia keeps the old `story_id` / `story_title`
      on replies that didn't change themselves (top-level comments get the new one), so they show the old story.
      Seen Nov 2 (50335602 → 50335615). Maybe: when a story's comment count drops a lot, re-read the top-level
      comments under it, and move their subthreads by `parent_id`. Doesn't affect search.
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
- `fly.toml` (draft): `[mounts]` for the `/data` volume (1–2 GB), health check on `/health`, 256 MB VM,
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

**Blocker: raw `>`, `<`, `"` in old feed URLs.** The old nginx logs have 118,411 requests with a raw `>` in `q`
(e.g. `/rss?q=score>100`; browsers encode it, so these are feed readers and scripts). Fly's HTTP proxy rejects
a raw `>`, `<` or `"` before the request reaches the app: plain http → `>`/`<` connection closed with no
response, `"` an empty 400; https → an empty 400 from Fly. Other raw characters (`|{}^\` and backtick) are fine.
Jetty itself accepts all of them (checked locally). In the compact export (Jun 2025 – Apr 2026, 10.65M
requests, decoded, so raw and encoded look the same), 49% of requests have a `>` in `q` (608 distinct queries,
top: `score>100` 549K), 1.2% a `<` (44 queries, all feed readers), 16% a `"`.
Raw only, from the old server's current nginx logs (Nov 2): 118,420 of 16.26M search requests (0.73%), all
raw `>`. 99.9% of them are 8 feed URLs: `/rss?q=score>100` 50K, `score>300` 35K, `score>350` 14K,
`type:story%20%20score>200` 9.4K, `score>200` 4.1K, `score>50` 2.6K, `webrtc%20comments>1` 1.7K, `score>40` 0.7K.
By client: Slackbot 72K (1.9% of its requests), Vercel Edge Functions 28K (82% of its requests: someone's app),
Inoreader 10K, Feedly 5.7K, Gofeed 2.6K. Raw `<` and `"` only in attack probes, which can stay rejected.
Per feed (`~/code/misc/hnapp/tools/raw_requests.py`; the logs span Jun 2025 – Nov 2026, so ~230 raw requests/day):
still active are 6 subscriptions: Slack's RSS app `/rss score>100` and `/rss score>300` (every ~20 min),
Inoreader `type:story  score>200` and `score>40`, Feedly `score>200`, a self-hosted Gofeed `score>50` (1 subscriber
each). Vercel Edge Functions (24% of the raw requests) stopped on 2025-12-29. Last 30 days: 3,679 raw requests (~120/day), the
same 6 feeds (Inoreader `score>40` last seen Oct 31).
Nov 2, 10:41 UTC: the old server (Flask `before_request` in `hnapp.py`) now answers a raw `<`, `>` or `"` with a
301 to the encoded URL, so that feed readers that save permanent redirects move to URLs that Fly accepts. In a few
days, export the raw lines again and run `raw_requests.py --from 2026-11-03` (a full day after the change) to see who still uses the raw URLs;
only those would need the dedicated IPv4.
Nov 2 after the change: Inoreader got one 301 (10:54) and then stopped requesting `type:story%20%20score>200` raw,
so it most likely moved to the encoded URL (`score>40` hadn't been fetched since Oct 31). Slack (both feeds) and Feedly
(`score>200`) kept requesting the raw URLs after their 301s; Gofeed got its first 301 at 23:03. On shared IPv4, Fly has to parse HTTP
to route, so the fix needs a dedicated IPv4 (~$2/month): port 80 as raw TCP to a second port in the app that
answers everything with a 301 to `HNAPP_HOST_NAME` + the path, percent-encoded. Not done yet.

Readiness check, Nov 5: **the old server's 301 for raw URLs is no longer active**: raw `>`, `<` and `"` all get a 200 there, and
`hnapp.py` in `~/code/misc/hnapp` has no such code. To decide: raw `>` (dedicated IPv4 and a port 80 handler, or accept losing those feeds).
`robots.txt` here no longer has the old `Disallow: /rss`. `/bare` is a 200 on the old server, its use is not checked (needs the raw nginx logs).
Checked OK: feed entry ids match the old app's (rust 30 of 30, `score>300` 28 of 30), same JSON keys, 400 sampled log queries replayed at 5 per
second (14x the logged rate), warm: p99 0.31 s, 102 MB peak RSS, no new swap, 9 400s, all sampled `host:` or empty queries at page > 10, as designed.
After the cutover, rolling back has a catch: clients that saved the http → https 301 would hit the old server, which has no https.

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
- Remove new.hnapp.com (only used for testing). No HSTS (not worth it for a free service without personal data).
- CAA can be added any time: it only limits issuing new certs, and Fly's renewals are Let's Encrypt too.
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
