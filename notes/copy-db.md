# Copying the database locally

`fly ssh sftp get` is slow: ~400 KB/s, 27 minutes for a 516 MB DB and its WAL. A tar stream over SSH is faster: 256 MB compressed at ~615 KB/s, 7 minutes. Both files in one stream, so they match:

```
fly ssh console --app hnapp -C "tar czf - -C /data hnapp.db hnapp.db-wal" > db.tgz
```

- The app keeps writing while the file is copied. New items go to the WAL, and a checkpoint copies them into `hnapp.db`; if one happens mid-copy, the copy is torn. Run `PRAGMA quick_check` on the copy before trusting it, and copy again if it fails.
- Reading the whole file pushes the DB's working set out of the machine's page cache, so queries are cold (slower) for a while afterwards.
- Locally, point `HNAPP_DB_PATH` at the copy (the default is `data/hnapp.db`, git-ignored).
