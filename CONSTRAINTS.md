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

### Choosing the query plan ourselves
SQLite's query planner sees `ORDER BY id DESC LIMIT 31` and prefers walking the table newest-first, checking
each row against the search index. For a rare word, that reads the whole comments table: 245 MB, ~15 s on Fly's
disk, for one query. So `SqlBuilder.plan` picks one of three plans:

1. **Only words** (`rust | golang -crypto`): a single full-text query. The index returns ids newest first and
   stops after one page. Reads a few index pages.
2. **Some group is only words and indexed equalities** (`author:pg`, `host:x`, `type:show`): look those up in their
   indexes first, then check the rest of the query on those rows only. Forced with `CROSS JOIN`, because the
   planner would otherwise go back to walking the table.
3. **Anything else** (`score>100 -host:github.com`): walk the table newest first. Fine because such queries match
   often (so they stop early), and are almost always story-only.

These return exactly the same results as the plain query for all 12,254 log queries.

### Full-text indexes store only the index
The FTS5 indexes are "contentless": they don't keep a second copy of the text (the table already has it). A regular FTS5 table would,
adding roughly the size of the comments table again. The comment index gets the visible text of the HTML, so tag names and link URLs don't
make it bigger (or match searches). `ItemRepo` updates the index only when a title or comment text changes.

### The status page avoids full scans
Fly's health check requests `/status` every 30 seconds. `count(*)` on comments, or `min(created_at)` without an
index, would read the whole comments table (or its author index) every time, pushing useful pages out of the cache.
So `/status` counts only stories, and takes the oldest and newest times from the first and last rows.

### Result cache: 60 s, at most 32 MB
Bots and RSS readers request the same few feeds every few seconds. Each result is cached for a minute, so a
popular feed costs one query per minute. The cache has a byte limit so that it can't grow into the memory that
the page cache needs.

### At most 10 pages
Page N needs the newest 30·N+1 ids from each table, so deep pages read more. Only bots go past page 10;
`page=11` gets a 400.

### At most 4 queries at once
`Db` has 4 connections, and a request waits for a free one. A burst of bot requests queues up instead of
reading many different parts of the file at the same time.

### No VACUUM
Deleted rows leave free pages that new rows reuse, so the file stops growing once retention kicks in. It's ~13%
bigger than a freshly built file, which isn't worth a VACUUM (it rewrites the whole file and needs as much free space).


## Known gaps

- Measured locally with a RAM cap, not yet on a real Fly volume.
- SQLite has no query time limit. The worst known query reads ~26 MB (~1.6 s).
- A cold start (after a deploy or restart) reads the popular queries' working set, ~90 MB, once: about 6 s in
  total, spread over the first requests.
