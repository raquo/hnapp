-- Applied on every start, so every statement must be idempotent.
-- Statements are separated by semicolons at the end of a line (see Db.migrate).
--
-- Stories and comments live in separate tables, each stored in id order (rowid = HN id),
-- so that "newest first" is a backwards walk of the table, and a query that can't match
-- one kind of item (e.g. `score>100` never matches comments) skips that table entirely.
-- Times are unix epoch seconds.

CREATE TABLE IF NOT EXISTS story (
  id           INTEGER PRIMARY KEY,
  subkind      TEXT NOT NULL,      -- link | ask | show | poll | job
  author       TEXT,
  author_lc    TEXT,               -- lowercase author, for author:
  title        TEXT,
  body         TEXT,               -- sanitized HTML
  url          TEXT,
  domain       TEXT,               -- lowercase hostname without www.
  score        INTEGER,            -- null for jobs
  num_comments INTEGER NOT NULL,
  created_at   INTEGER NOT NULL,
  updated_at   INTEGER NOT NULL    -- as reported by Algolia
);

CREATE TABLE IF NOT EXISTS comment (
  id           INTEGER PRIMARY KEY,
  author       TEXT,
  author_lc    TEXT,
  body         TEXT,               -- sanitized HTML
  story_id     INTEGER,
  story_title  TEXT,
  parent_id    INTEGER,
  created_at   INTEGER NOT NULL,
  updated_at   INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS story_author ON story (author_lc);
CREATE INDEX IF NOT EXISTS story_domain ON story (domain);
CREATE INDEX IF NOT EXISTS story_subkind ON story (subkind);
CREATE INDEX IF NOT EXISTS comment_author ON comment (author_lc);

-- Full-text indexes: story titles, and the visible text of comments (without HTML tags and link
-- URLs, like the old Postgres version). Contentless: they only store the index, and are kept in
-- sync by ItemRepo, with rowid = item id. `porter` is English stemming.
CREATE VIRTUAL TABLE IF NOT EXISTS story_fts USING fts5 (title, content='', contentless_delete=1, tokenize='porter unicode61');
CREATE VIRTUAL TABLE IF NOT EXISTS comment_fts USING fts5 (body, content='', contentless_delete=1, tokenize='porter unicode61');

-- Small key-value store for ingestion progress
CREATE TABLE IF NOT EXISTS ingest_state (
  name  TEXT PRIMARY KEY,
  value INTEGER NOT NULL
);
