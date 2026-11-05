# Memory and disk constraints

hnapp is meant to run on the smallest Fly.io machine: **shared-cpu-1x with 256 MB of RAM** ($2.19/month),
with its data in an SQLite file on a Fly volume. The database is bigger than the RAM, and the disk is slow, so
much of the design is about which parts of the file a request has to read. This file explains the constraints
and the decisions that follow from them. Measurements are from Oct 31, 2026.


## The constraints

**RAM: 256 MB**, shared by:

| What | Size |
|---|---|
| The app (GraalVM native image, `-Xmx128m`) | 17 MB idle, ~45–60 MB under load |
| Search result cache (`HNAPP_CACHE_MAX_MB`) | at most 32 MB, included above |
| SQLite's own page cache | 4 MB per connection × 4 connections |
| Linux page cache: recently read parts of the DB file | **whatever is left, ~150 MB** |

The page cache is what makes queries fast: a page of the file that is in it costs nothing to read again.
A JVM instead of the native image would need ~100 MB more, and a separate database server would need RAM of its
own (or cost more as a managed service), which is why the app is a native binary and the database is SQLite in
the same process.

**Disk: 16 MiB/s, 4000 IOPS.** Fly's limit for volumes on shared-cpu-1x. Every megabyte that isn't in the
page cache costs ~60 ms. A query that reads a whole table would take seconds to tens of seconds.

**Data size.** About 11–12K items per day, mostly comments:

| Retention | DB file |
|---|---|
| 30 days | 227–256 MB (comments ~150 MB, comment index ~55 MB, stories ~8 MB) |
| 60 days (the default) | ~450–550 MB, estimated |
| 90 days (tested for headroom) | 672 MB (comments 457, comment index 149, stories 24) |

So the file is 2–3× the RAM that is left for caching it. That's fine as long as the queries people actually run
keep touching the same small part of it. Measured at 90 days with RAM capped at 128 MB: the 300 most requested
queries read 87 MB once, then **nothing** on repeat. Running every one of the 12,254 distinct queries from the
old logs read 170–200 MB, the worst single query 26 MB (~1.6 s on Fly's disk).

**Volume.** The root filesystem is wiped on every deploy, so the DB lives on a volume (1–2 GB is plenty for
60 days; $0.15/GB/month). If it's lost, the app refetches everything from Algolia (~10 minutes for 60 days).


## What we do about it

### Retention: 60 days (`HNAPP_RETENTION_DAYS`)
Nobody subscribes to old results; the feeds are about new items. 60 days keeps the file at roughly 2× the
page cache, with the 90-day test as headroom for HN getting busier. Older items are deleted hourly.

Deleting doesn't scan the table: HN ids grow over time, so the job walks the table from its oldest row to the
first row that is new enough, and deletes everything below that id. This reads only the rows being deleted, and
we don't need an index on `created_at` (which would cost space and cache).

Note: raising retention on an existing DB doesn't fetch the older days (see TODO.md).

### Stories and comments in separate tables, stored in id order
In SQLite a table is stored in order of its integer primary key. With the HN id as the key, "newest first" is
reading the table backwards from the end, which stops after one page of matches. Separate tables mean
that a story-only query reads the 24 MB stories table instead of a 450 MB table that is mostly comments.
That matters because the most popular feeds are story-only: `score>100`, `type:show`, `host:github.com`.

### Skipping a table that can't match
`SqlBuilder.where` evaluates each condition per table first. Comments have no score or domain, so `score>100`,
`host:x` and `type:show` can never match a comment, and the comments table isn't queried at all. (This keeps the
old version's SQL semantics, including that `-host:x` doesn't match comments either.)

### Help SQLite's query planner with the words
SQLite's planner does well with the plain query (`SELECT id FROM comment WHERE … ORDER BY id DESC LIMIT 31`), except
for words, which are in FTS5 tables that it knows nothing about:

- FTS5 can only combine words within a single MATCH. Written as one `id IN (SELECT rowid … MATCH ?)` per word, a
  query reads every match of every word: "Most AI Code is Garbage." read 172 MB, as one MATCH 2.7 MB.
- The planner doesn't know how many rows a word matches, so it can't tell if it should walk the matches newest first
  until it has a page, or look the other terms up in their indexes.

So `SqlBuilder.plan` handles the words, and leaves the rest to SQLite:

1. **Only words** (`rust | golang -crypto`): a single FTS5 query. It returns ids newest first and stops after one
   page, reading a few index pages.
2. **Words and other terms**: one MATCH for the groups that are only words, then
   - **lookup** if some group of other terms has indexes (`llm author:x`, `rust type:show`, `ai host:x | type:show`):
     the MATCH as a subquery, and SQLite plans the rest. It walks the other index newest first and checks each
     rowid against the MATCH's rowids, so it reads only index pages, however many rows the other index matches.
   - **stream** otherwise (`llm -author:x`, `rust score>100`): the FTS5 query is the outer loop, newest first
     (forced with `CROSS JOIN`), and each row is checked against the other terms until there is a page. The lookup
     would first read all rowids of the words, e.g. 6 MB for `it-is to-a -author:x`, against 0.6 MB.
3. **No words** (`type:show score>10`): the plain query. SQLite walks the table newest first for common terms,
   and uses an index for rare ones.

A group that mixes words with indexed terms or negated words fits none of these, e.g. `author:dang | zstd` in
`ai author:dang | zstd`: it can't go into the MATCH, and it has no index, so SQLite checked every row that matches
`ai`. So `SqlBuilder.split` splits the query into one with the words and one with the rest (`ai zstd` and
`ai author:dang`), runs both and merges their ids. Each such group doubles the queries, so the limit is 64 (6
groups), further groups stay as they are: a query can have up to 50 such groups. 64 queries take ~15 ms with a
warm cache, and read ~1.5 MB cold. With a limit of 4, a third group of common words stayed slow:
`author:dang | people author:pg | think author:tptacek | zstd` read 67 MB on comments, against 0.8 MB. Not for groups with other terms, e.g. `score>2000 | ai`: alone, `score>2000` reads the
whole table (22 MB), while with the common word the newest matches are found right away (0.2 MB).

Measured Nov 2 on a copy of the 60-day Fly DB, as pages read with an empty SQLite cache (what a cold query reads from
disk), against the previous version, which also looked up indexed terms itself and sorted all of their rows:

| | Statements | Before | Now |
|---|---|---|---|
| All 12,254 log queries (stories and comments separately) | 12,993 | 2,670 MB | 1,416 MB |
| … weighted by requests | | 4.15 G pages | 1.54 G pages |
| … p99 / max of a statement | | 4.0 / 23.9 MB | 1.7 / 22.4 MB |
| 148 synthetic query shapes: common and rare words × each kind of term | 148 | 3,877 MB | 485 MB |
| … max of a statement | | 225 MB | 103 MB |

No statement got more than 1.5× worse, and all return the same ids as before and as the plain query.

Then the splitting (Nov 2), same method, on the statements it changes:

| | Statements split | Before | Now |
|---|---|---|---|
| Log queries | 13 | 23.2 MB, max 16.6 MB (`hiring \| type:job \| author:whoishiring`) | 3.6 MB, max 2.1 MB |
| The synthetic shapes above | 16 | 401 MB, max 108 MB (`ai author:dang \| zstd`) | 3.8 MB, max 0.8 MB |
| 96 more shapes: 6 bases × 16 mixed groups | 102 | 1,625 MB, max 235 MB (`author:dang \| people`) | 26 MB, max 0.9 MB |

Same ids, and none worse by more than 0.1 MB. Before restricting it to indexed terms and negated words, splitting
made 5 of those shapes worse, e.g. `score>2000 | ai` from 0.2 to 23.6 MB.

The worst cases left:
- `score` and `comments` have no index, so `score>2000` reads the whole stories table: 22 MB (~1.4 s cold).
  See below for why.
- A common word with a rare `score` or `comments` filter: `ai score>500` reads 17 MB.

### No index on `score` or `num_comments`
Tried Nov 2 on a copy of the 60-day Fly DB (indexes on `story(score)` and `story(num_comments)`, 0.6 MB each, with
fresh statistics). They help rare thresholds, but SQLite then also uses them for common ones:

| Query | Requests in the logs | Without | With |
|---|---|---|---|
| `score>2000`, `comments>1000`, other rare thresholds | few | 22 MB (~1.4 s) | 12 KB (~1 ms) |
| `score>70 comments>30` | 45,220 | 0.4 MB (~23 ms) | 12.6 MB (~0.8 s) |
| `-type:ask -type:show … score>…` | 17,796 | 0.3 MB (~20 ms) | 23 MB (~1.4 s) |
| All log statements: average per request (cold) / worst statement | | 0.67 / 22.4 MB | 0.53 / 25.5 MB |

With the index, SQLite reads every story above the threshold (the other terms aren't in the index), and sorts them,
instead of walking the table newest first, which stops after a page of matches. Its statistics say how many rows
match, but not that `LIMIT 31` lets the walk stop early. The popular feeds that got worse run every minute (when
their cached result expires) and read the same pages each time, so they keep 12–23 MB each of the ~150 MB page cache
busy, pushing out pages that other queries need. The new statistics also changed some other plans for the worse
(`people host:github.com` 0.3 → 1.8 MB).

Using the index only for rare thresholds (count through the index first, write `+score > ?` otherwise, which keeps
SQLite from using it) would keep the gains, but it's more planning code for a few rare queries. Not worth it for now.

### Full-text indexes store only the index
The FTS5 indexes are "contentless": they don't keep a second copy of the text (the table already has it). A regular FTS5 table would,
adding roughly the size of the comments table again. The comment index gets the visible text of the HTML, so tag names and link URLs don't
make it bigger (or match searches). `ItemRepo` updates the index only when a title or comment text changes.

### The status page avoids full scans
Anyone can request `/status`, and monitoring may poll it. `count(*)` on comments, or `min(created_at)` without an
index, would read the whole comments table (or its author index) every time, pushing useful pages out of the cache.
So `/status` counts only stories, and takes the oldest and newest times from the first and last rows.

### Result cache: 60 s, at most 32 MB
Bots and RSS readers request the same few feeds every few seconds. Each result is cached for a minute, so a
popular feed costs one query per minute. The cache has a byte limit so that it can't grow into the memory that
the page cache needs.

### At most 10 pages
Page N needs the newest 30·N+1 ids from each table, so deep pages read more. Only bots go past page 10;
`page=11` gets a 400.

### At most 4 queries at once, for at most 7 seconds
`Db` has 4 connections, and a request waits for a free one. A burst of bot requests queues up instead of
reading many different parts of the file at the same time.

A search that takes longer than 7 s (`HNAPP_SEARCH_TIME_LIMIT_MS`, including the wait for a connection) is
interrupted by SQLite's progress handler and gets a 503. That result is cached like any other, so a client that
repeats a slow query doesn't hold up a connection every time.

### No VACUUM
Deleted rows leave free pages that new rows reuse, so the file stops growing once retention kicks in. It's ~13%
bigger than a freshly built file, which isn't worth a VACUUM (it rewrites the whole file and needs as much free space).


## Known gaps

- Measured locally with a RAM cap, not yet on a real Fly volume.
- The worst known queries read ~23 MB (~1.5 s cold), see above.
- A cold start (after a deploy or restart) reads the popular queries' working set, ~90 MB, once: about 6 s in
  total, spread over the first requests.
