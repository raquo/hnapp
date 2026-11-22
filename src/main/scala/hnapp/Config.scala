package hnapp

/** All settings come from environment variables, so that the same Docker image runs anywhere */
final case class Config(
  /** URL where the app is hosted e.g. https://hnapp.com (without trailing slash) */
  hostName: String,
  port: Int,
  /** SQLite database file. Must be on a persistent volume, or the data is fetched again on every start. */
  dbPath: String,
  itemsPerPage: Int,
  /** Requests for pages after this one are rejected (only bots go that deep) */
  maxPage: Int,
  /** Items older than this are deleted. 90 days by default, see notes/constraints.md. */
  retentionDays: Int,
  /** How long to cache search results */
  cacheTtlSeconds: Int,
  /** Approximate memory limit for cached search results */
  cacheMaxBytes: Long,
  /** A search that takes longer fails (503), so that a slow query can't hold a database connection for long */
  searchTimeLimitMillis: Int,
  /** Turn off to work on the UI without hitting Algolia */
  ingestEnabled: Boolean
)

object Config {

  def fromEnv(): Config = {
    def env(name: String): Option[String] = sys.env.get(name).map(_.trim).filter(_.nonEmpty)
    def int(name: String, default: Int): Int =
      env(name).fold(default)(_.toIntOption.getOrElse(throw new IllegalArgumentException(s"$name must be an integer")))
    Config(
      hostName = env("HNAPP_HOST_NAME").getOrElse("").stripSuffix("/"),
      port = int("PORT", 8080),
      dbPath = env("HNAPP_DB_PATH").getOrElse("data/hnapp.db"),
      itemsPerPage = int("HNAPP_ITEMS_PER_PAGE", 30),
      maxPage = int("HNAPP_MAX_PAGE", 10),
      retentionDays = int("HNAPP_RETENTION_DAYS", 90),
      cacheTtlSeconds = int("HNAPP_CACHE_TTL_SECONDS", 60),
      cacheMaxBytes = int("HNAPP_CACHE_MAX_MB", 32) * 1024L * 1024L,
      searchTimeLimitMillis = int("HNAPP_SEARCH_TIME_LIMIT_MS", 7000),
      ingestEnabled = env("HNAPP_INGEST_ENABLED").forall(_ != "false")
    )
  }
}
