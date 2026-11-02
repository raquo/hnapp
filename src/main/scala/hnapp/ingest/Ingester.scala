package hnapp.ingest

import hnapp.db.ItemRepo
import hnapp.model.Text

import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Copies recent HN items from Algolia into the database, and deletes old ones. See README.md.
  *
  * All jobs run on a single thread, so they never overlap. All writes are idempotent,
  * so running two instances at once (e.g. during a deploy) is harmless.
  */
class Ingester(
  algolia: Algolia,
  repo: ItemRepo,
  retentionDays: Int
) {

  import Ingester.*

  private val lastSuccess = new ConcurrentHashMap[String, Instant]()

  private val startedAt = Instant.now()

  private var scheduler: Option[ScheduledExecutorService] = None

  def start(): Unit = {
    val s = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("ingester").daemon(true).factory())
    def schedule(name: String, initialDelay: Duration, delay: Duration)(job: => String): Unit =
      s.scheduleWithFixedDelay(() => runJob(name)(job), initialDelay.toSeconds, delay.toSeconds, TimeUnit.SECONDS)
    schedule(NewItems, Duration.ZERO, Duration.ofMinutes(1))(ingestNewItems())
    schedule(Scores, Duration.ofSeconds(30), Duration.ofMinutes(5))(refreshScores())
    schedule(Settle, Duration.ofMinutes(2), Duration.ofHours(1))(settle())
    schedule(Retention, Duration.ofMinutes(1), Duration.ofHours(1))(deleteOld())
    scheduler = Some(s)
  }

  def stop(): Unit = scheduler.foreach(_.shutdownNow())

  /** How long ago the new items job last succeeded (or since the app started, if never) */
  def newItemsLag: Duration = Duration.between(Option(lastSuccess.get(NewItems)).getOrElse(startedAt), Instant.now())

  def status: List[(String, Option[Instant])] =
    List(NewItems, Scores, Settle, Retention).map(name => name -> Option(lastSuccess.get(name)))

  /** @param job returns a summary for the log */
  private def runJob(name: String)(job: => String): Unit = {
    val startTime = System.currentTimeMillis()
    try {
      val summary = job
      lastSuccess.put(name, Instant.now())
      println(s"${Instant.now()} ingest $name: $summary in ${System.currentTimeMillis() - startTime}ms")
    } catch {
      // Catch everything: an exception would cancel all future runs of the job
      case e: Throwable =>
        System.err.println(s"${Instant.now()} ingest job $name failed:")
        e.printStackTrace()
    }
  }

  private def retentionStart: Long = Instant.now().minus(Duration.ofDays(retentionDays)).getEpochSecond

  /** New items since the last run, with some overlap for items that Algolia indexed late.
    * If the DB is empty or far behind, this is the backfill.
    */
  private def ingestNewItems(): String = {
    val cursor = repo.getState(NewItemsCursor).getOrElse(retentionStart)
    val from = (cursor - overlapSeconds).max(retentionStart)
    var maxSeen = cursor
    var count = 0
    algolia.itemsCreatedBetween(from, to = None) { hits =>
      repo.upsert(hits.map(_.toItem))
      maxSeen = maxSeen.max(hits.map(_.created_at_i).max)
      count += hits.size
    }
    // Only move the cursor once the whole window is saved, so an interrupted backfill is resumed
    repo.setState(NewItemsCursor, maxSeen)
    s"$count items since ${Instant.ofEpochSecond(from)}"
  }

  /** Scores of stories change a lot in their first two days, and barely afterwards */
  private def refreshScores(): String = {
    val from = Instant.now().minus(Duration.ofHours(48)).getEpochSecond
    var count = 0
    var changed = 0
    algolia.scoresCreatedBetween(from, to = None) { hits =>
      changed += repo.updateScores(hits.map { h =>
        ItemRepo.ScoreUpdate(h.id, h.points, h.num_comments, h.title.map(Text.removeInvalidChars))
      })
      count += hits.size
    }
    s"$changed of $count stories changed"
  }

  /** Re-read every item once after HN's 2-hour edit window closes. Also picks up anything
    * that Algolia indexed later than the new items job's overlap.
    */
  private def settle(): String = {
    val now = Instant.now()
    val from = now.minus(Duration.ofHours(3)).getEpochSecond
    val to = now.minus(Duration.ofHours(2)).getEpochSecond
    var count = 0
    algolia.itemsCreatedBetween(from, Some(to)) { hits =>
      repo.upsert(hits.map(_.toItem))
      count += hits.size
    }
    s"$count items"
  }

  private def deleteOld(): String = {
    val deleted = repo.deleteCreatedBefore(Instant.ofEpochSecond(retentionStart))
    repo.optimize()
    s"deleted $deleted items"
  }
}

object Ingester {

  private val NewItems = "new-items"
  private val Scores = "scores"
  private val Settle = "settle"
  private val Retention = "retention"

  private val NewItemsCursor = "new_items_cursor"

  private val overlapSeconds = 5 * 60L
}
