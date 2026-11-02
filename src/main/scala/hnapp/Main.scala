package hnapp

import hnapp.db.Db
import hnapp.db.ItemRepo
import hnapp.ingest.Algolia
import hnapp.ingest.Ingester
import hnapp.search.Search
import hnapp.web.Server
import hnapp.web.Views

import java.time.Duration
import java.util.concurrent.Executors

object Main {

  def main(args: Array[String]): Unit = {
    val config = Config.fromEnv()
    val db = new Db(config.dbPath, poolSize = 4)
    db.migrate()
    val repo = new ItemRepo(db)
    val ingester = new Ingester(new Algolia, repo, config.retentionDays)
    if (config.ingestEnabled) {
      ingester.start()
    }

    val search = new Search(repo, config)
    val healthCheck = () => {
      val lag = ingester.newItemsLag
      val healthy = !config.ingestEnabled || lag.compareTo(maxIngestLag) < 0
      val stats = repo.stats()
      val details = (
        s"stories: ${stats.stories}, oldest: ${stats.oldest.getOrElse("-")}, newest: ${stats.newest.getOrElse("-")}" ::
          s"cache: ${search.cacheStats}" ::
          ingester.status.map((job, at) => s"$job last succeeded: ${at.getOrElse("never")}")
      ).mkString("\n")
      (healthy, details)
    }

    val executor = Executors.newVirtualThreadPerTaskExecutor()
    val server = new Server(config, search, new Views(config), executor, healthCheck).start()
    println(s"hnapp listening on port ${config.port}")
    sys.addShutdownHook {
      server.stop(1)
      ingester.stop()
      executor.shutdown()
    }
  }

  /** The new items job runs every minute; the initial backfill takes a few minutes */
  private val maxIngestLag = Duration.ofMinutes(15)
}
