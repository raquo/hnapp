# hnapp

hnapp is a search engine for Hacker News that lets you subscribe to new search results via RSS or JSON. Use it to keep up with your favourite technologies, keep an eye on mentions of your product, filter out topics you don't care about, or follow what your friends are talking about. See [hnapp.com](https://hnapp.com) for examples.

This is a rewrite of the [original Python version](https://github.com/raquo/hnapp) in Scala 3. It keeps the same UI, query syntax and URLs. Search runs on SQLite full-text search (FTS5) instead of Postgres, and instead of scraping Hacker News item by item, it copies new items, scores and comment counts from the [HN Algolia API](https://hn.algolia.com/api) in bulk, and only keeps the last 60 days of data. Search results are cached in memory for a minute. It is built to run in a 256 MB machine, see [CONSTRAINTS.md](CONSTRAINTS.md).


## Search syntax

| Syntax | Meaning |
|---|---|
| `rust` | Story title or comment text contains the word (English stemming: `programming` also matches `programs`) |
| `node.js` | Words with punctuation match as a phrase: "Node.js", "node js", "node-js" |
| `author:pg` | Posted by this user (case-insensitive) |
| `host:github.com` | Story links to this domain (`www.` is ignored) |
| `type:story` | Also `comment`, `ask`, `show`, `link`, `job`, `poll` |
| `score>100`, `score<10` | Story points. Never matches comments or jobs, as they have no points |
| `comments>50`, `comments<10` | Number of comments on a story. Comments count as having none, so `comments<10` matches all comments |
| `type:show \| type:ask` | OR. Binds tighter than the implicit AND between terms |
| `-host:pravda.ru` | Any term can be negated |


## Development

Requires JDK 21+ and sbt. The database is an SQLite file, `data/hnapp.db` by default (`HNAPP_DB_PATH`).

```
sbt run    # http://localhost:8080
sbt test
```

On start, the app creates its tables and fetches the last 60 days of items from Algolia (about 10 minutes).
Set `HNAPP_RETENTION_DAYS=2` for a quicker start, or `HNAPP_INGEST_ENABLED=false` to not fetch anything.

Configuration is done with environment variables, see `Config.scala`. Project status and open tasks are in [TODO.md](TODO.md).


## Deployment

The Dockerfile compiles the app to a native binary with GraalVM, which starts in milliseconds and needs little memory.

```
docker build -t hnapp .
docker run --rm -p 8080:8080 -v hnapp-data:/data -e HNAPP_HOST_NAME=http://localhost:8080 hnapp
```


## Ingestion

All jobs run on one thread and only upsert, so two instances running at once (e.g. during a deploy) do no harm.

| Job | Every | What it does |
|---|---|---|
| new items | 90 s | Items created since the newest one we have, minus 5 minutes for items that Algolia indexed late. On an empty DB this is the backfill. |
| scores | 20 min | Points, comment counts and titles of stories from the last 48 h, which is when they change most. |
| front page | 5 min | The same for older stories that are on HN's front page or the next pages (`topstories` from the official HN API, up to 500 ids, of which the first 200 older than 48 h): HN's second chance pool puts some stories there days later, where they get most of their points. Also adds the stories on it that we don't have, e.g. ones that were dead when the new items job read them and were restored later. |
| sweep | 1 day | The same for stories 2–10 days old, for late votes and comments. Older stories keep their last values, unless they make the front page. |
| settle | 1 h | Re-reads items once they are 2 h old and HN's edit window has closed, from where the last run ended. |
| retention | 1 h | Deletes items older than `HNAPP_RETENTION_DAYS`. |

`/status` is for people: it returns 503 if the newest item that the new items job has read is over 15 minutes old. Fly's health check uses
`/health`, which only tells if the server responds: a failing check takes the machine out of routing, and an Algolia
outage shouldn't take down search. Neither makes Fly restart the machine, health checks don't do that.

A job that fails logs to stderr, and runs again at its next scheduled time. Getting no data fails the scores, sweep and
front page jobs, since that can't be right, and so does a page with only broken hits. It doesn't fail the new items and settle jobs,
since HN may be down: they read the same items again next time. Running out of memory on any thread ends the
process (`-XX:+ExitOnOutOfMemoryError` in the `Dockerfile`), and Fly restarts it (`on-failure`). After 10 restarts in a short time, Fly stops the machine, and the next request starts it again.
Other fatal errors don't end it: Jetty logs them and responds with a 500, and a job logs them and runs again next time.

Log lines have markers to search for: `ERROR` on the app's failures, `INGEST` on the ingestion jobs' messages, both on a
failed job. Case-sensitive. A request URL can contain these words too, and stack trace lines have no marker.

Algolia was chosen over the official HN API, which the old version scraped item by item: one Algolia request
returns up to 1000 items with current points, comment counts and story titles. The HN API is only used for the
list of front page ids, whose scores then come from Algolia in one request of up to 200 ids. Dead and deleted items are not
handled: Algolia drops them, but we keep our copy until it's deleted by retention.

Requests per day, measured Nov 4 (with `attributesToRetrieve` limited to what each job needs; new items and
settle at a quiet hour, so busier hours are bigger):

| Job | Requests per run | Size per run | Runs per day | Per day |
|---|---|---|---|---|
| new items (the last ~6.5 min, ~55 items) | 1 | ~27 KB | 960 | 960 requests, ~26 MB |
| scores (0–48 h, ~2,350 stories) | 3 pages of 1000 | ~340 KB | 72 | 216 requests, ~24 MB |
| front page (200 of ~240 older ids) | 1 HN API + 1 Algolia | ~4.5 KB + ~34 KB | 288 | 576 requests, ~11 MB |
| sweep (2–10 days, ~7,700 stories) | 8 pages of 1000 | ~1.1 MB | 1 | 8 requests, ~1.1 MB |
| settle (items 2–3 h old, ~250–600) | 1 | ~0.15–0.35 MB | 24 | 24 requests, ~6 MB |
| total | | | | ~1,800 requests, ~70 MB |


## Differences from the old version

Fixed:
- Scores are kept up to date for 48 hours (every 20 minutes), then daily until 10 days, and every 5 minutes for
  older stories on the front page or the next pages. The old version only refreshed the newest and front-page stories, so `score>N` feeds
  missed stories that got their points later.
- Comment counts come from the source instead of being counted locally, which drifted.
- Comments always have their story title, instead of "(unknown story)".
- `x a | b | c` means `x (a | b | c)`. The old version dropped `c`.
- `score>0` no longer causes a 500 error.
- RSS: "1 point" instead of "1 points", and titles are HTML-escaped.

Matching changed slightly with the switch to SQLite full-text search (measured on 30 days of data and the
words people searched for in the old logs):
- English stemming is Porter instead of Snowball. 98% of the old matches are still found, plus ~7% new ones,
  mostly good ones (`llm` now also matches `llms`). Some forms no longer match each other, e.g. `die` / `died`.
- Words with punctuation match as a phrase, so `node.js` also matches "Node JS" and "node-js", where the old
  version only matched the exact spelling.
- Words joined by punctuation in the text are found on their own: `scala` matches "Scala/Akka", `angular` matches
  "Angular.js", and `newest` matches a link shown as "news.ycombinator.com/newest". The old version kept such
  tokens whole (as a path, host or URL), so it didn't.
- Only the visible text of comments is searched, not the link URLs in their HTML.

Kept the same on purpose: `author:` is case-insensitive, `host:` ignores `www.`, `-host:x` doesn't match items
without a domain, comments count as having 0 comments, results are ordered by id (newest first), and
the text of Ask HN stories is not searched.


## Code overview

Packages in `src/main/scala/hnapp`, each depending only on the ones listed before it:

- `model` – `Item` (`Story` and `Comment`), `Text` helpers
- `db` – `Db` connection pool, `ItemRepo` and `resources/db/schema.sql`
- `ingest` – `Algolia` and `HackerNews` clients, `HtmlSanitizer`, `Ingester` jobs that copy items from Algolia into the database
- `search` – `Query` syntax parser, `SqlBuilder` that translates it into SQL, `Search` with its `MemoryCache`
- `web` – `Server` routes on top of Jetty (its core API, no servlets), `Views` HTML pages, RSS (Atom) and JSON `Feeds`
- `hnapp` itself – `Main`, `Config`, `Resources`


## License

MIT
