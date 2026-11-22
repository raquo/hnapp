# Notes for Claude

hnapp: Hacker News search with RSS / JSON feeds. Scala 3, SQLite (FTS5), GraalVM native image on one 256 MB Fly.io
machine. Live on hnapp.com.

Notes, in `notes/`:

- [todo.md](notes/todo.md) – decisions, open tasks, how to run tests and the app locally. Start here.
- [constraints.md](notes/constraints.md) – why storage and queries work the way they do in 256 MB of RAM: tables, query plans, limits.
- [ingestion.md](notes/ingestion.md) – the Algolia / HN API jobs, their schedules and failure handling.
- [fly.md](notes/fly.md) – deploying, rollback, health checks, crashes, logs, proxy quirks, DNS.
- [copy-db.md](notes/copy-db.md) – copying the production DB to your computer.
