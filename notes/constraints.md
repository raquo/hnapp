# Memory and disk constraints

hnapp runs on the smallest Fly.io machine: **shared-cpu-1x with 256 MB of RAM**, with its data in an SQLite file on a Fly volume. The database is bigger than the RAM, and the disk is slow, so much of the design is about which parts of the file a request has to read.


## The constraints

**RAM: 256 MB**, shared by:

| What | Size |
|---|---|
| The app (GraalVM native image, `-Xmx128m`) | 17 MB idle, ~50–100 MB RSS in production |
| Search result cache (`HNAPP_CACHE_MAX_MB`) | at most 32 MB, included above |
| SQLite's own page cache | 4 MB per connection × 4 connections |
| Linux page cache: recently read parts of the DB file | **whatever is left, ~125–150 MB** |

The page cache is what makes queries fast: a page of the file that is in it costs nothing to read again. A JVM instead of the native image would need ~100 MB more, and a separate database server would need RAM of its own, which is why the app is a native binary and the database is SQLite in the same process.

**Disk: 16 MiB/s, 4000 IOPS** (Fly's limit for volumes on shared-cpu-1x). Every megabyte that isn't in the page cache costs ~60 ms. A query that reads a whole table would take seconds to tens of seconds.

**CPU: 1 shared core.** Jetty runs on platform threads (up to 64), not virtual threads: a virtual thread holds its carrier while SQLite runs, and with one carrier, one slow search held up every request.

**Data size.** About 11–12K items per day, mostly comments. 60 days: ~520 MB, ~60K stories. 90 days: 672 MB (comments 457, comment index 149, stories 24).

So the file is 3–4× the RAM left for caching it. That's fine as long as the queries people actually run keep touching the same small part of it: at 90 days with RAM capped at 128 MB, the 300 most requested queries read 87 MB once, then nothing on repeat. All 12,254 distinct queries from the old logs read 170–200 MB.


## What we do about it

### Retention: 90 days (`HNAPP_RETENTION_DAYS`)
Nobody subscribes to old results; the feeds are about new items. Older items are deleted hourly.

Deleting doesn't scan the table: HN ids grow over time, so the job walks the table from its oldest row to the first row that is new enough, and deletes everything below that id. This reads only the rows being deleted, and needs no index on `created_at`.

Raising retention on an existing DB doesn't fetch the older days: the new items cursor is already at "now", so the DB grows to the new window over time instead (from 60 to 90 days: nothing is deleted for 30 days). Rebuild the DB to have them at once.

### Stories and comments in separate tables, stored in id order
In SQLite a table is stored in order of its integer primary key. With the HN id as the key, "newest first" is reading the table backwards from the end, which stops after one page of matches. Separate tables mean that a story-only query reads the ~24 MB stories table instead of a table that is mostly comments. That matters because the most popular feeds are story-only: `score>100`, `type:show`, `host:github.com`.

### Skipping a table that can't match
`SqlBuilder.where` evaluates each condition per table first. Comments have no score or domain, so `score>100`, `host:x` and `type:show` can never match a comment, and the comments table isn't queried at all. (This keeps the old version's semantics, including that `-host:x` doesn't match comments either.)

### Help SQLite's query planner with the words
SQLite's planner does well with the plain query (`SELECT id FROM comment WHERE … ORDER BY id DESC LIMIT 31`), except for words, which are in FTS5 tables that it knows nothing about:

- FTS5 can only combine words within a single MATCH. Written as one `id IN (SELECT rowid … MATCH ?)` per word, a query reads every match of every word: "Most AI Code is Garbage." read 172 MB, as one MATCH 2.7 MB.
- The planner doesn't know how many rows a word matches, so it can't tell if it should walk the matches newest first until it has a page, or look the other terms up in their indexes.

So `SqlBuilder.plan` handles the words, and leaves the rest to SQLite:

1. **Only words** (`rust | golang -crypto`): a single FTS5 query. It returns ids newest first and stops after one page, reading a few index pages.
2. **Words and other terms**: one MATCH for the groups that are only words, then
   - **lookup** if some group of other terms has indexes (`llm author:x`, `rust type:show`, `ai host:x | type:show`): the MATCH as a subquery, and SQLite plans the rest. It walks the other index newest first and checks each rowid against the MATCH's rowids, so it reads only index pages, however many rows the other index matches.
   - **stream** otherwise (`llm -author:x`, `rust score>100`): the FTS5 query is the outer loop, newest first (forced with `CROSS JOIN`), and each row is checked against the other terms until there is a page. The lookup would first read all rowids of the words, e.g. 6 MB for `it-is to-a -author:x`, against 0.6 MB.
3. **No words** (`type:show score>10`): the plain query. SQLite walks the table newest first for common terms, and uses an index for rare ones.

A group that mixes words with indexed terms or negated words fits none of these, e.g. `author:dang | zstd` in `ai author:dang | zstd`: it can't go into the MATCH, and it has no index, so SQLite would check every row that matches `ai` (108 MB). So `SqlBuilder.split` splits the query into one with the words and one with the rest (`ai zstd` and `ai author:dang`), runs both and merges their ids (0.4 MB). Each such group doubles the queries, so the limit is 64 (6 groups), further groups stay as they are. 64 queries take ~15 ms warm, ~1.5 MB cold. Not for groups with other terms, e.g. `score>2000 | ai`: alone, `score>2000` reads the whole table (22 MB), while with the common word the newest matches are found right away (0.2 MB).

Measured on a copy of the 60-day DB with all log queries and 148 synthetic shapes (common and rare words × each kind of term): the log queries read 1.4 GB in total cold, p99 1.7 MB per statement. To check that a change keeps the results, diff `QueryBench`'s `idsOut` between runs (see [todo.md](todo.md)).

The worst cases left:
- `score` and `comments` have no index, so `score>2000` reads the whole stories table: 22 MB (~1.4 s cold).
- A common word with a rare `score` or `comments` filter: `ai score>500` reads 17 MB.

### No index on `score` or `num_comments`
Tried on a copy of the 60-day DB. They help rare thresholds (`score>2000`: 22 MB → 12 KB), but SQLite then also uses them for common ones, reading every story above the threshold and sorting them, instead of walking the table newest first and stopping after a page: `score>70 comments>30` (45K requests in the logs) 0.4 → 12.6 MB, and `-type:ask -type:show … score>…` 0.3 → 23 MB. Those popular feeds run every minute, so they'd keep 12–23 MB each of the page cache busy.

Using the index only for rare thresholds (count through the index first, write `+score > ?` otherwise, which keeps SQLite from using it) would keep the gains, but it's more planning code for a few rare queries. Not worth it for now.

### Full-text indexes store only the index
The FTS5 indexes are "contentless": they don't keep a second copy of the text. The comment index gets the visible text of the HTML, so tag names and link URLs don't make it bigger (or match searches). `ItemRepo` updates the index only when a title or comment text changes.

### The status page avoids full scans
Anyone can request `/status`, and monitoring may poll it. `count(*)` on comments, or `min(created_at)` without an index, would read the whole comments table every time, pushing useful pages out of the cache. So `/status` counts only stories, and takes the oldest and newest times from the first and last rows.

### Result cache: 60 s, at most 32 MB
Bots and RSS readers request the same few feeds every few seconds. Each result is cached for a minute, so a popular feed costs one query per minute. The byte limit keeps it out of the memory that the page cache needs.

### At most 10 pages
Page N needs the newest 30·N+1 ids from each table, so deep pages read more. Only bots go past page 10; `page=11` gets a 400.

### At most 4 queries at once, for at most 7 seconds
`Db` has 4 connections. A search's queries share one connection and one read transaction, and a burst of requests queues up instead of reading many parts of the file at the same time. If no connection is free within 10 s, it's a 503 that isn't cached.

Once a search has a connection, it has 7 s (`HNAPP_SEARCH_TIME_LIMIT_MS`), then SQLite's progress handler interrupts it and it gets a 503. That result is cached like any other, so a client that repeats a slow query doesn't hold up a connection every time.

### No VACUUM
Deleted rows leave free pages that new rows reuse, so the file stops growing once retention kicks in. It's ~13% bigger than a freshly built file, which isn't worth a VACUUM (it rewrites the whole file and needs as much free space).


## Known gaps

- Cold start working set and worst queries not yet measured on the real Fly volume.
- A cold start (after a deploy or restart) reads the popular queries' working set, ~90 MB, once: about 6 s in total, spread over the first requests (estimated from the disk limit).
