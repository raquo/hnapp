package hnapp.db

import hnapp.TestItems
import hnapp.search.Query
import hnapp.search.Search

import java.time.Instant

class ItemRepoSpec extends munit.FunSuite {

  private val tmp = FunFixture[(ItemRepo, Search)](
    setup = { _ =>
      val repo = TestItems.repo()
      (repo, new Search(repo, TestItems.config))
    },
    teardown = _ => ()
  )

  private def story(id: Long, title: String) = TestItems.story(id, title)

  private def comment(id: Long, body: String) = TestItems.comment(id, body)

  private def search(s: Search, q: String, page: Int = 1) = {
    val result = s.run(Query.parse(q), page)
    (result.items.map(_.id), result.hasMoreItems)
  }

  tmp.test("time limit interrupts a slow statement, and the connection works afterwards") { (repo, _) =>
    // Counts to the limit
    val counting = Sql("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n) SELECT count(*) FROM (SELECT i FROM n LIMIT ?)", Nil)
    val startedAt = System.nanoTime()
    intercept[Db.TimeLimitExceeded] {
      repo.withTimeLimit(100)(repo.searchIds(counting, Int.MaxValue))
    }
    assert((System.nanoTime() - startedAt) / 1000000 < 2000)
    // No limit outside of withTimeLimit
    assertEquals(repo.searchIds(counting, 2000000), List(2000000L))
    assertEquals(repo.withTimeLimit(1000)(repo.searchIds(counting, 5)), List(5L))
  }

  tmp.test("time limit in a transaction rolls it back, and nested calls share one connection") { (repo, s) =>
    val counting = Sql("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n) SELECT count(*) FROM (SELECT i FROM n LIMIT ?)", Nil)
    intercept[Db.TimeLimitExceeded] {
      repo.withTimeLimit(100)(repo.consistently(repo.searchIds(counting, Int.MaxValue)))
    }
    // The wait for a connection doesn't count: both of the pool's 2 connections are busy for 500 ms
    val holding = new java.util.concurrent.CountDownLatch(2)
    val holders = List.fill(2)(Thread.ofPlatform().start(() => repo.consistently {
      repo.getState("x")
      holding.countDown()
      Thread.sleep(500)
    }))
    holding.await()
    assertEquals(repo.withTimeLimit(200)(repo.consistently(repo.searchIds(counting, 5))), List(5L))
    holders.foreach(_.join())
    // The pool has 2 connections: nested calls would run out of them if each took one
    repo.consistently {
      repo.consistently {
        repo.consistently {
          repo.upsert(List(story(1, "Rust is fast")))
          repo.setState("x", 1)
        }
      }
      assertEquals(repo.getState("x"), Some(1L))
    }
    assertEquals(search(s, "rust"), (List(1L), false))
    // A failed transaction is rolled back, and the connection works afterwards
    intercept[IllegalStateException] {
      repo.consistently {
        repo.setState("x", 2)
        throw new IllegalStateException
      }
    }
    assertEquals(repo.getState("x"), Some(1L))
  }

  tmp.test("search merges stories and comments newest first, with pages") { (repo, s) =>
    repo.upsert(List(story(1, "Rust is fast"), comment(2, "<p>I like rust"), story(3, "Go is simple"), comment(4, "Rust again")))
    assertEquals(search(s, "rust"), (List(4L, 2L), true))
    assertEquals(search(s, "rust", page = 2), (List(1L), false))
    assertEquals(search(s, "rust -author:dang"), (List(1L), false))
    assertEquals(search(s, "score>0"), (List(3L, 1L), false))
    assertEquals(search(s, "author:DANG | go"), (List(4L, 3L), true))
    assertEquals(repo.fetch(Nil, List(2L)).map(_.body), List(Some("<p>I like rust")))
  }

  tmp.test("comment index has visible text only, and punctuated words are phrases") { (repo, s) =>
    repo.upsert(List(
      comment(1, """<p>See <a href="https://www.theguardian.com/x" rel="nofollow">this</a> on Node&#x2F;JS"""),
      comment(2, "<p>node is not<p>js")
    ))
    assertEquals(search(s, "theguardian"), (Nil, false))
    assertEquals(search(s, "nofollow"), (Nil, false))
    assertEquals(search(s, "node.js"), (List(1L), false))
    assertEquals(search(s, "node"), (List(2L, 1L), false))
  }

  tmp.test("edits update the full-text index") { (repo, s) =>
    repo.upsert(List(story(1, "Old title"), comment(2, "old text")))
    repo.upsert(List(story(1, "New title"), comment(2, "new text")))
    assertEquals(search(s, "old"), (Nil, false))
    assertEquals(search(s, "new"), (List(2L, 1L), false))
    assertEquals(repo.updateScores(List(ItemRepo.ScoreUpdate(1, Some(50), Some(3), Some("Newer title")))), 1)
    assertEquals(repo.updateScores(List(ItemRepo.ScoreUpdate(1, Some(50), Some(3), None))), 0)
    assertEquals(search(s, "new"), (List(2L), false))
    assertEquals(search(s, "newer score>49 comments>2"), (List(1L), false))
    // The same story twice in one call
    val twice = List(ItemRepo.ScoreUpdate(1, Some(51), Some(3), Some("Twice")), ItemRepo.ScoreUpdate(1, Some(52), Some(3), Some("Twice again")))
    assertEquals(repo.updateScores(twice), 1)
    assertEquals(search(s, "twice"), (List(1L), false))
  }

  tmp.test("retention deletes old items and their index entries") { (repo, s) =>
    repo.upsert(List(story(1, "rust"), comment(2, "rust"), story(3, "rust"), comment(4, "rust")))
    assertEquals(repo.deleteCreatedBefore(Instant.ofEpochSecond(1003)), 2)
    assertEquals(search(s, "rust"), (List(4L, 3L), false))
    val stats = repo.stats()
    assertEquals((stats.stories, stats.oldest, stats.newest), (1L, Some(Instant.ofEpochSecond(1003)), Some(Instant.ofEpochSecond(1004))))
    assertEquals(repo.deleteCreatedBefore(Instant.ofEpochSecond(5000)), 2)
    assertEquals(search(s, ""), (Nil, false))
  }

  tmp.test("story creation times, for stories only") { (repo, _) =>
    repo.upsert(List(story(1, "a"), comment(2, "b"), story(3, "c")))
    assertEquals(repo.storyCreatedAt(List(1L, 2L, 3L, 5L)), Map(1L -> 1001L, 3L -> 1003L))
    assertEquals(repo.storyCreatedAt(Nil), Map.empty[Long, Long])
  }
}
