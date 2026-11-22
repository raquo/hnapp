# Fly.io

App `hnapp`, region `yyz`, one 256 MB machine with the `hnapp_data` volume (2 GB) at `/data` (`[mounts]` in `fly.toml`). The DB is `/data/hnapp.db` (`HNAPP_DB_PATH`, set in the `Dockerfile`). hnapp.com, www.hnapp.com and hnapp.fly.dev all reach the same machine.

- Deploy with `fly deploy --ha=false`, run on your computer (nothing deploys automatically, e.g. on a push). Always `--ha=false`: the SQLite DB is on the machine's volume, so there must be exactly one machine. The native image is built on Fly's amd64 remote builder (flyctl's default, a few minutes). The Docker build runs the tests first, so a failing test stops the deploy before it touches the machine.
- Rollback: `fly releases --image` lists the images, then `fly deploy --image registry.fly.io/hnapp:<tag>`.
- fly.toml: top-level keys like `swap_size_mb` must come before the first `[section]`, otherwise TOML puts them in that section and Fly silently ignores them.
- The image has `gzip` but no `sqlite3` CLI and no `ps`.
- Memory: `fly ssh console -C "sh -c '...'"` and read `/proc/meminfo`, and `/proc/<pid>/status` (VmRSS, VmHWM, VmSwap, Threads) of the process whose `/proc/<pid>/cmdline` contains `/app/hnapp`. Normal: ~50–100 MB RSS, swap (128 MB) barely used.
- No volume snapshots (off for `hnapp_data`): all the data can be refetched from Algolia (~10 minutes for 60 days, so ~15 for 90).
- Copying the DB to your computer: see [copy-db.md](copy-db.md).


## Health and crashes

- Fly's health check is `/health` (always 200, no DB, not in the access log). A failing check only takes the machine out of routing, it never restarts it, so it must not depend on Algolia. `/status` is for people: 503 if the newest ingested item is over 15 minutes old.
- Out of memory ends the process (`-XX:+ExitOnOutOfMemoryError`), and Fly restarts it (`on-failure`) in ~3–6 s. After 10 restarts in a short time Fly stops the machine (`max restart count of 10`); ingestion stops too, and the next request starts it again.
- A stack overflow is a 500 and the app keeps running, but it fills `fly logs` with the trace. Neither it nor the out of memory line has the `ERROR` marker.
- Logs: search for `ERROR` (the app's failures) and `INGEST` (ingestion jobs), case-sensitive. `fly logs` only keeps the last ~100 lines, Log Search 7 days.


## Proxy

Fly's HTTP proxy rejects a raw `<`, `>` or `"` in the URL before the request reaches the app (browsers always encode them; some old feed readers didn't, those URLs are now broken for the sake of ops simplicity. Logs showed only a handful of users had unescaped queries). Other raw characters (`|{}^\` and backtick) reach the app, and Jetty accepts them. http → https is a 301 from the proxy (`force_https`); `www.` → bare host is a 301 from the app, since the proxy can't redirect by host.


## DNS (DigitalOcean)

Keep, for Fly's Let's Encrypt certs: the `_fly-ownership` TXT records, and the challenge CNAMEs `_acme-challenge.hnapp.com` and `_acme-challenge.www.hnapp.com`.
