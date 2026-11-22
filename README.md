# hnapp

hnapp is a faceted search engine for [Hacker News](https://news.ycombinator.com/) that lets you subscribe to new search results via RSS or JSON.

The live service is hosted on [hnapp.com](https://hnapp.com).

hnapp has been online since 2011.


## Features

- Search results delivered via RSS (Atom), JSON, or mobile-friendly web pages
- Full-text search with stemming, plus filters such as `author:`, `host:`, `type:`, `score>N`, `comments>N`, `|` (or) and `-` (not)
- Search over the last 90 days of HN stories and comments


## How it works

- Scala 3 on Jetty, compiled to a GraalVM native image
- SQLite with FTS5 full-text indexes, DB in a single file
- Memory cache for popular queries
- One process does everything: it serves requests and keeps the database up to date from the APIs in the background, so there is no cron job or separate database server
- Most data comes from the [HN Algolia API](https://hn.algolia.com/api), plus we get front page ids from the [official HN API](https://github.com/HackerNews/API).

hnapp is designed to run on the smallest [Fly.io](https://fly.io) machine (256 MB of RAM), with a database several times bigger than that. [notes/constraints.md](notes/constraints.md) explains how.

The code is not particularly pretty, because that wasn't a requirement in this project, but it works well, is easy to host & maintain.

Until November 2026, hnapp was a Python / Flask / PostgreSQL app. The new Scala app behaves essentially identically, except it's more robust, much faster, and more efficient.


## Running locally

You need JDK 21+ and [sbt](https://www.scala-sbt.org/) 2.

```bash
HNAPP_DB_PATH=data/hnapp.db PORT=8088 HNAPP_HOST_NAME=http://localhost:8088 sbt run
```

Then open http://localhost:8088. The database is `data/hnapp.db` (git-ignored). On an empty database, the app first downloads the last 90 days of items from Algolia, which takes ~15 minutes. Set `HNAPP_RETENTION_DAYS=2` for a quick start, or `HNAPP_INGEST_ENABLED=false` to fetch nothing.

Tests use their own temporary databases and don't call Algolia:

```bash
sbt --server testFull
```

You can also run locally in docker – see below.


## Configuration

All settings are environment variables, see [Config.scala](src/main/scala/hnapp/Config.scala).

| Variable | Default | |
|---|---|---|
| `HNAPP_HOST_NAME` | | Public URL without a trailing slash, e.g. `https://hnapp.com`. Used in feeds and links. |
| `PORT` | `8080` | |
| `HNAPP_DB_PATH` | `data/hnapp.db` | SQLite file, on a persistent volume. The Docker image sets it to `/data/hnapp.db`. |
| `HNAPP_RETENTION_DAYS` | `90` | Older items are deleted. |
| `HNAPP_INGEST_ENABLED` | `true` | `false` stops all requests to the APIs. |
| `HNAPP_ITEMS_PER_PAGE` | `30` | |
| `HNAPP_MAX_PAGE` | `10` | Deeper pages are rejected. |
| `HNAPP_CACHE_TTL_SECONDS` | `60` | How long search results are cached. |
| `HNAPP_CACHE_MAX_MB` | `32` | Memory limit for cached results. |
| `HNAPP_SEARCH_TIME_LIMIT_MS` | `7000` | A slower search fails with a 503. |


## Hosting requirements

- **Exactly one instance.** The database is a single SQLite file on a persistent volume, which only one machine can mount.
- **RAM:** 256 MB is enough. The app uses ~50–100 MB. The OS page cache uses the rest to keep the most-read parts of the database file in memory, so popular queries don't hit the disk; the whole file doesn't fit, and doesn't need to. Run it with `-Xmx128m`, as the Dockerfile does.
- **Disk:** a persistent volume of at least 1 GB, mounted at the directory of `HNAPP_DB_PATH`. 90 days of data is ~700 MB, and the file stops growing once old items start being deleted. If not using a volume, the data is downloaded again on every container start.
- **CPU:** one shared core.
- **Network:** outbound HTTPS to `hn.algolia.com` and `hacker-news.firebaseio.com`. About 1,800 requests and 70 MB per day.
- **No backups needed:** all the data can be downloaded from Algolia again.


## Deploying to Fly.io

hnapp.com runs on Fly.io as the app `hnapp` (see [fly.toml](fly.toml)). The image is built on Fly's remote builder (the default), which takes a few minutes. To build and deploy:

```bash
fly deploy --ha=false
```

The database is on the Fly volume `hnapp_data`, which `fly.toml` mounts at `/data` (`[mounts]`), where the Docker image expects it (`HNAPP_DB_PATH=/data/hnapp.db`). A volume belongs to one machine, so `--ha=false` is required: Fly would otherwise create a second machine, with its own volume and its own database.

To set up a new Fly app, change `app` and `HNAPP_HOST_NAME` in `fly.toml`, then:

```bash
fly apps create <app-name>
fly volumes create hnapp_data --region yyz --size 2 --app <app-name>
fly deploy --ha=false
fly certs add <your-domain> --app <app-name>
```

To run without a volume, delete the `[mounts]` section from `fly.toml` and skip `fly volumes create`. The database is then written to the machine's root filesystem, which Fly resets on every deploy and restart, so each start downloads all the data again (~15 minutes for 90 days; a smaller `HNAPP_RETENTION_DAYS` in `[env]` makes it shorter). Search results are incomplete until it's done.

Fly checks `/health`. `/status` shows the database and ingestion state, and returns 503 when ingestion is more than 15 minutes behind. Logs mark the app's failures with `ERROR` and ingestion with `INGEST`.

More in [notes/fly.md](notes/fly.md).

## Deploying to Any Docker Host

The same [Dockerfile](Dockerfile) works on any Docker host. Building it is a bit slow, because it compiles the native image:

```bash
docker build -t hnapp .
docker run -d -p 8080:8080 -v hnapp-data:/data -e HNAPP_HOST_NAME=https://example.com hnapp
```

`-v hnapp-data:/data` keeps the database in a Docker volume named `hnapp-data`, the counterpart of the Fly volume. Without it, the database lives inside the container, and is downloaded again whenever the container is recreated.


## Dev notes

See the mostly Claude-maintained [notes/](notes) directory.


## Author

Nikita Gazarov – [@raquo](https://twitter.com/raquo)

Bug reports, feature requests, and live service issues: please open an issue on GitHub.


## License

MIT – see [LICENSE.md](LICENSE.md)
