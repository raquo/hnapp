package hnapp.ingest

import hnapp.model.Comment
import hnapp.model.Story
import io.bullet.borer.Json

class AlgoliaSpec extends munit.FunSuite {

  test("hits decode with nulls, missing and unknown fields, and broken hits are skipped") {
    val json =
      """{"nbHits": 6, "page": 0, "hits": [
        |  {"objectID": "2", "created_at_i": 1000, "_tags": ["comment"], "comment_text": "hi", "story_id": 1, "parent_id": 1, "points": null, "extra": [1]},
        |  {"objectID": "1", "created_at_i": 999, "_tags": ["story"], "title": "Show HN: x", "url": null},
        |  {"created_at_i": 998},
        |  {"objectID": "3"},
        |  {"objectID": "4", "created_at_i": null},
        |  {"objectID": "5", "created_at_i": 997, "points": "many"}
        |]}""".stripMargin
    val page = Json.decode(json.getBytes("UTF-8")).to[Algolia.Page].value
    assertEquals(page.nbHits, 6)
    val hits = Algolia.validHits[Algolia.Hit](page)
    assertEquals(hits.map(_.toItem).map(i => (i.id, i.subkind)), List((2L, "comment"), (1L, "show")))
    assertEquals(Algolia.validHits[Algolia.ScoreHit](page).map(_.id), List(2L, 1L))
  }

  test("hits without a kind in _tags are skipped, except for scores, which don't read _tags") {
    val page = Json.decode(
      """{"nbHits": 4, "hits": [
        |  {"objectID": "1", "created_at_i": 1000, "_tags": ["job", "author_x"]},
        |  {"objectID": "2", "created_at_i": 1000},
        |  {"objectID": "3", "created_at_i": 1000, "_tags": []},
        |  {"objectID": "4", "created_at_i": 1000, "_tags": ["author_x", "story_4"]}
        |]}""".stripMargin.getBytes("UTF-8")
    ).to[Algolia.Page].value
    assertEquals(Algolia.validHits[Algolia.Hit](page).map(_.id), List(1L))
    assertEquals(Algolia.validHits[Algolia.ScoreHit](page).map(_.id), List(1L, 2L, 3L, 4L))
  }

  /** Answers requests with these pages, in order */
  private class ScriptedAlgolia(pages: Algolia.Page*) extends Algolia {
    private val remaining = scala.collection.mutable.Queue(pages*)
    var requests = 0
    override private[ingest] def fetch(params: List[(String, String)]): Algolia.Page = {
      requests += 1
      remaining.dequeue()
    }
  }

  private def page(nbHits: Int, hits: String*): Algolia.Page =
    Json.decode(s"""{"nbHits": $nbHits, "hits": [${hits.mkString(",")}]}""".getBytes("UTF-8")).to[Algolia.Page].value

  private def hit(id: Int): String = s"""{"objectID": "$id", "created_at_i": ${10000 - id}, "_tags": ["story"]}"""

  private def readWindow(algolia: Algolia): List[Long] = {
    val ids = List.newBuilder[Long]
    algolia.itemsCreatedBetween(from = 0, to = None)(ids ++= _.map(_.id))
    ids.result()
  }

  test("a full page is followed by another one, even if nbHits says that there are no more") {
    val algolia = ScriptedAlgolia(page(Algolia.maxHitsPerPage, (1 to Algolia.maxHitsPerPage).map(hit)*), page(1, hit(5000)), page(0))
    assertEquals(readWindow(algolia).size, Algolia.maxHitsPerPage + 1)
    assertEquals(algolia.requests, 2)
  }

  test("a page that's not full is followed by another one only if nbHits says that there are more") {
    val done = ScriptedAlgolia(page(1, hit(1)))
    assertEquals(readWindow(done), List(1L))
    assertEquals(done.requests, 1)
    val more = ScriptedAlgolia(page(5, hit(1)), page(0))
    assertEquals(readWindow(more), List(1L))
    assertEquals(more.requests, 2)
  }

  test("a page with only broken hits fails, also if it's the last one") {
    intercept[Algolia.AlgoliaError](readWindow(ScriptedAlgolia(page(1, "{}"))))
    intercept[Algolia.AlgoliaError](readWindow(ScriptedAlgolia(page(5, "{}"))))
  }

  test("no hits at all is not a failure of the window") {
    assertEquals(readWindow(ScriptedAlgolia(page(0))), Nil)
  }

  test("an empty front page fails") {
    assertEquals(HackerNews.decodeIds("[2, 1]".getBytes("UTF-8")), List(2L, 1L))
    intercept[HackerNews.HackerNewsError](HackerNews.decodeIds("[]".getBytes("UTF-8")))
  }

  test("id lookups are an OR of story_<id> tags, within the request line limit") {
    assertEquals(Algolia.idTags("story", List(1L, 22L)), "story,(story_1,story_22)")
    // Algolia rejects request lines over 4094 bytes. With 9-digit ids (HN is at 50M now), the other params take ~300.
    val tags = Algolia.idTags("story", List.fill(Algolia.maxIdsPerRequest)(999999999L))
    val encoded = java.net.URLEncoder.encode(tags, java.nio.charset.StandardCharsets.UTF_8)
    assert(encoded.length + 300 < 4094, encoded.length)
  }

  test("only http(s) story links are kept") {
    def hit(url: String) = Algolia.Hit(objectID = "1", created_at_i = 0L, _tags = List("story"), url = Some(url), title = Some("t"))
    def story(url: String) = hit(url).toItem.asInstanceOf[Story]
    val link = story(" HTTPS://example.com/x ")
    assertEquals((link.url, link.domain, link.subkind), (Some("HTTPS://example.com/x"), Some("example.com"), "link"))
    for (url <- List("javascript://example.com/%0Aalert(1)", "data://example.com/text/html,x", "ftp://example.com/")) {
      val item = story(url)
      assertEquals((item.url, item.domain, item.subkind, item.mainUrl), (None, None, "ask", item.commentsUrl), url)
    }
  }

  test("author links are URL-encoded") {
    val item = Algolia.Hit(objectID = "1", created_at_i = 0L, author = Some("a&b=1#x")).toItem
    assertEquals(item.authorUrl, "https://news.ycombinator.com/user?id=a%26b%3D1%23x")
  }

  test("hit text fields are cleaned of invalid XML characters") {
    val hit = Algolia.Hit(objectID = "1", created_at_i = 0L, _tags = List("comment"), author = Some("a\u0001"),
      comment_text = Some("x\uD800y"), story_title = Some("s\u0002"))
    val item = hit.toItem.asInstanceOf[Comment]
    assertEquals((item.author, item.body, item.storyTitle), (Some("a"), Some("<p>xy</p>"), Some("s")))
  }
}
