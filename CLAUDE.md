# Notes for Claude

Start with TODO.md (status and open tasks), then README.md and CONSTRAINTS.md.


## Fly.io

App `hnapp`, region `yyz`, one 256 MB machine with the `hnapp_data` volume (2 GB) at `/data`. Live on
hnapp.com since Nov 5 (DNS at DigitalOcean); new.hnapp.com and hnapp.fly.dev reach the same machine.

- Deploy: `fly deploy --remote-only --ha=false`. Always `--ha=false`: the SQLite DB is on the machine's volume, so
  there must be exactly one machine. `--remote-only` builds the native image on Fly's amd64 builder (a few minutes).
- Rollback: `fly releases --image` lists the images, then `fly deploy --image registry.fly.io/hnapp:<tag>`.
- fly.toml: top-level keys like `swap_size_mb` must come before the first `[section]`, otherwise TOML puts them
  in that section and Fly silently ignores them.
- The image has `gzip` but no `sqlite3` CLI and no `ps`.
- Memory: `fly ssh console -C "sh -c '...'"` and read `/proc/meminfo`, and `/proc/<pid>/status` (VmRSS, VmHWM,
  VmSwap, Threads) of the process whose `/proc/<pid>/cmdline` contains `/app/hnapp`.

### Copying the database locally

`fly ssh sftp get` is slow: ~400 KB/s, 27 minutes for the 516 MB DB and its WAL. A tar stream over SSH is
faster: 256 MB compressed at ~615 KB/s, 7 minutes (Nov 1). Both files in one stream, so they match:

```
fly ssh console --app hnapp -C "tar czf - -C /data hnapp.db hnapp.db-wal" > db.tgz
```

- The app keeps writing while the file is copied. New items go to the WAL, and a checkpoint copies them into
  `hnapp.db`; if one happens mid-copy, the copy is torn (the 27-minute sftp copy was, the 7-minute tar one
  wasn't). Run `PRAGMA quick_check` on the copy before trusting it, and copy again if it fails.
- Reading the whole file pushes the DB's working set out of the machine's page cache, so queries are cold
  (slower) for a while afterwards.
