package hnapp.ingest

import hnapp.db.ItemRepo
import hnapp.model.Text

import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Copies recent HN items from Algolia into the database, and deletes old ones. See notes/ingestion.md.
  *
  * All jobs run on a single thread, so they never overlap. All writes are idempotent,
  * so running two instances at once (e.g. during a deploy) is harmless.
  */
class Ingester(
  algolia: Algolia,
  hackerNews: HackerNews,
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
    schedule(NewItems, Duration.ZERO, Duration.ofSeconds(90))(ingestNewItems())
    schedule(Scores, Duration.ofSeconds(30), Duration.ofMinutes(20))(refreshScores())
    schedule(FrontPage, Duration.ofSeconds(45), Duration.ofMinutes(5))(refreshFrontPage())
    schedule(Sweep, Duration.ofMinutes(10), Duration.ofDays(1))(sweep())
    schedule(Settle, Duration.ofMinutes(2), Duration.ofHours(1))(settle())
    schedule(Retention, Duration.ofMinutes(1), Duration.ofHours(1))(deleteOld())
    scheduler = Some(s)
  }

  def stop(): Unit = scheduler.foreach(_.shutdownNow())

  /** Age of the newest item that the new items job has read (or time since the app started, if it hasn't finished yet).
    * Not the time of its last success: it also succeeds if Algolia stops getting new items.
    */
  def newItemsLag: Duration = {
    val newest = repo.getState(NewItemsCursor).map(Instant.ofEpochSecond).getOrElse(startedAt)
    Duration.between(newest, Instant.now())
  }

  def status: List[(String, Option[Instant])] =
    List(NewItems, Scores, FrontPage, Sweep, Settle, Retention).map(name => name -> Option(lastSuccess.get(name)))

  /** @param job returns a summary for the log */
  private def runJob(name: String)(job: => String): Unit = {
    val startTime = System.currentTimeMillis()
    try {
      val summary = job
      lastSuccess.put(name, Instant.now())
      println(s"${Instant.now()} INGEST $name: $summary in ${System.currentTimeMillis() - startTime}ms")
    } catch {
      case _: InterruptedException =>
        println(s"${Instant.now()} INGEST $name: interrupted, shutting down")
      // Catch everything: an exception would cancel all future runs of the job
      case e: Throwable =>
        System.err.println(s"${Instant.now()} ERROR INGEST $name failed: $e")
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
    // Only move the cursor once the whole window is saved, so an interrupted backfill is resumed.
    // Not past now: a single item with a bad timestamp in the future would stop this job until then.
    repo.setState(NewItemsCursor, maxSeen.min(Instant.now().getEpochSecond))
    s"$count items since ${Instant.ofEpochSecond(from)}"
  }

  /** Scores of stories change a lot in their first two days, and barely afterwards */
  private[ingest] def refreshScores(): String = {
    val (changed, count) = refreshScoresCreatedBetween(scoresStart, to = None)
    s"$changed of $count stories changed"
  }

  /** Stories older than 48 h that are on the front page or the next pages: HN's second chance pool puts some
    * stories there days later, where they get most of their points. Also adds the stories that we don't have,
    * e.g. ones that were dead when the new items job read them, and were restored later.
    */
  private def refreshFrontPage(): String = {
    val ids = hackerNews.frontPageIds()
    val createdAt = repo.storyCreatedAt(ids)
    // In rank order, so that one request covers the first pages; the last ~40 rarely get many points
    val older = ids.filter(id => createdAt.get(id).exists(_ <= scoresStart)).take(Algolia.maxIdsPerRequest)
    val changed = repo.updateScores(algolia.scoresOf(older).map(scoreUpdate))
    val missing = ids.filterNot(createdAt.contains)
    // Recent stories that the new items job hasn't read yet are added here too, which is harmless
    val added = algolia.storiesOf(missing).filter(_.created_at_i >= retentionStart).map(_.toItem)
    repo.upsert(added)
    s"$changed of ${older.size} older stories changed, added ${added.size} of ${missing.size} missing"
  }

  /** Late votes and comments on stories that aren't on the front page any more. Older stories rarely change. */
  private[ingest] def sweep(): String = {
    val to = scoresStart
    val from = Instant.ofEpochSecond(to).minus(sweepAge).getEpochSecond
    val (changed, count) = refreshScoresCreatedBetween(from, Some(to))
    s"$changed of $count stories changed"
  }

  /** @return (changed, read)
    * @throws Algolia.AlgoliaError if there are no stories. These windows are days long, so something must be wrong.
    */
  private def refreshScoresCreatedBetween(from: Long, to: Option[Long]): (Int, Int) = {
    var count = 0
    var changed = 0
    algolia.scoresCreatedBetween(from, to) { hits =>
      changed += repo.updateScores(hits.map(scoreUpdate))
      count += hits.size
    }
    if (count == 0) {
      throw new Algolia.AlgoliaError(s"No stories created after ${Instant.ofEpochSecond(from)}, before ${to.fold("now")(Instant.ofEpochSecond(_).toString)}")
    }
    (changed, count)
  }

  private def scoreUpdate(hit: Algolia.ScoreHit): ItemRepo.ScoreUpdate =
    ItemRepo.ScoreUpdate(hit.id, hit.points, hit.num_comments, hit.title.map(Text.removeInvalidChars))

  /** Stories created after this get their scores refreshed by the scores job */
  private def scoresStart: Long = Instant.now().minus(scoresAge).getEpochSecond

  /** Re-read every item once after HN's 2-hour edit window closes. Also picks up anything
    * that Algolia indexed later than the new items job's overlap.
    */
  private[ingest] def settle(): String = {
    val to = Instant.now().minus(Duration.ofHours(2)).getEpochSecond
    // Continues where the last run ended: runs are more than an hour apart (fixed delay, and other jobs on the
    // same thread), and a failed run is retried. After a long downtime, the new items job reads the rest.
    val from = repo.getState(SettleCursor).getOrElse(to - 3600).max(to - maxSettleSeconds)
    var count = 0
    algolia.itemsCreatedBetween(from, Some(to)) { hits =>
      repo.upsert(hits.map(_.toItem))
      count += hits.size
    }
    // No items can mean an HN outage, so it's not a failure. It can also be a problem at Algolia, so read this window
    // again next time. That can't pile up: the window is limited by maxSettleSeconds.
    if (count > 0) {
      repo.setState(SettleCursor, to)
    }
    s"$count items since ${Instant.ofEpochSecond(from)}"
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
  private val FrontPage = "front-page"
  private val Sweep = "sweep"
  private val Settle = "settle"
  private val Retention = "retention"

  private[ingest] val NewItemsCursor = "new_items_cursor"
  private[ingest] val SettleCursor = "settle_cursor"

  /** The settle job reads at most this much at once */
  private val maxSettleSeconds = 24 * 3600L

  private val overlapSeconds = 5 * 60L

  private val scoresAge = Duration.ofHours(48)

  /** The sweep reads stories created this long before `scoresAge`, i.e. 2–10 days old */
  private val sweepAge = Duration.ofDays(8)
}
