package hnapp.ingest

import hnapp.TestItems

import java.time.Duration
import java.time.Instant

class IngesterSpec extends munit.FunSuite {

  private val now = Instant.now().getEpochSecond

  private class StubAlgolia(items: List[Algolia.Hit] = Nil, scores: List[Algolia.ScoreHit] = Nil) extends Algolia {
    override def itemsCreatedBetween(from: Long, to: Option[Long], tags: String)(onBatch: List[Algolia.Hit] => Unit): Unit =
      if (items.nonEmpty) onBatch(items)
    override def scoresCreatedBetween(from: Long, to: Option[Long])(onBatch: List[Algolia.ScoreHit] => Unit): Unit =
      if (scores.nonEmpty) onBatch(scores)
  }

  private def ingester(algolia: Algolia) = {
    val repo = TestItems.repo()
    (new Ingester(algolia, new HackerNews, repo, retentionDays = 60), repo)
  }

  test("settle moves its cursor only if it read something, and doesn't fail otherwise") {
    val (empty, emptyRepo) = ingester(new StubAlgolia())
    empty.settle()
    assertEquals(emptyRepo.getState(Ingester.SettleCursor), None)

    val hit = Algolia.Hit(objectID = "1", created_at_i = now - 3 * 3600, _tags = List("story"), title = Some("t"))
    val (full, fullRepo) = ingester(new StubAlgolia(items = List(hit)))
    full.settle()
    assert(fullRepo.getState(Ingester.SettleCursor).isDefined)
  }

  test("scores and sweep fail if there are no stories") {
    val (empty, _) = ingester(new StubAlgolia())
    intercept[Algolia.AlgoliaError](empty.refreshScores())
    intercept[Algolia.AlgoliaError](empty.sweep())

    val (full, _) = ingester(new StubAlgolia(scores = List(Algolia.ScoreHit(objectID = "1", created_at_i = now))))
    assertEquals(full.refreshScores(), "0 of 1 stories changed")
    assertEquals(full.sweep(), "0 of 1 stories changed")
  }

  test("lag is the age of the newest item read, or the time since the start if there's none yet") {
    val (job, repo) = ingester(new StubAlgolia())
    assert(job.newItemsLag.compareTo(Duration.ofMinutes(1)) < 0)
    repo.setState(Ingester.NewItemsCursor, now - 3600)
    assert(job.newItemsLag.compareTo(Duration.ofMinutes(59)) > 0)
  }
}
