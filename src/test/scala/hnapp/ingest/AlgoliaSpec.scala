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
