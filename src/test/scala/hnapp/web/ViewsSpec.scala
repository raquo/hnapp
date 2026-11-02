package hnapp.web

import hnapp.Config
import hnapp.TestItems
import hnapp.model.Item
import hnapp.search.SearchResults
import org.jsoup.Jsoup

class ViewsSpec extends munit.FunSuite {

  private val config = Config(
    hostName = "", port = 0, dbPath = "unused.db", itemsPerPage = 30, maxPage = 10, retentionDays = 30,
    cacheTtlSeconds = 60, cacheMaxBytes = 1024, searchTimeLimitMillis = 3000, ingestEnabled = false
  )

  private val views = new Views(config)

  private val urls = Views.Urls(self = "/", prev = "/", next = "/", rss = "/rss", json = "/json")

  private def story(domain: String) = TestItems.story(1, "t", domain = domain)

  private def page(query: String, items: List[Item] = Nil) = views.searchPageHtml(
    Views.Page(title = query, ogTitle = query, query = Some(query), pageNum = Some(2)),
    Some(SearchResults(items, hasMoreItems = false)),
    urls
  )

  test("query is escaped") {
    val query = "</script><script>alert(1)</script> \"'&"
    val doc = Jsoup.parse(page(query))
    assertEquals(doc.select("#header__searchbox__input").attr("value"), query)
    assertEquals(doc.title, query)
  }

  test("front page and results are separate pages") {
    val front = Jsoup.parse(views.searchPageHtml(Views.Page(title = "t", ogTitle = "t"), None, urls))
    assert(front.select("#items").isEmpty)
    assert(!front.select(".feature__list__item").isEmpty)
    val results = Jsoup.parse(page("foo", List(story("example.com"))))
    assert(results.select(".feature__list__item").isEmpty)
    assertEquals(results.select("#items .item").size, 1)
  }

  test("syntax panel is open only when asked") {
    def syntax(show: Boolean) =
      Jsoup.parse(views.searchPageHtml(Views.Page(title = "t", ogTitle = "t", showSyntax = show), None, urls)).select("details#syntax")
    assert(syntax(show = true).hasAttr("open"))
    assert(!syntax(show = false).hasAttr("open"))
  }

  test("no inline scripts or event handlers") {
    val html = page("foo", List(story("example.com")))
    val doc = Jsoup.parse(html)
    assertEquals(doc.select("script").eachAttr("src").size, doc.select("script").size)
    assertEquals(doc.select("*").stream().filter(_.attributes().asList().stream().anyMatch(_.getKey.startsWith("on"))).count(), 0L)
  }

  test("domain links are URL-encoded") {
    val doc = Jsoup.parse(page("foo", List(story("a&b=c"))))
    assertEquals(doc.select(".item__domain a").attr("href"), "/?q=host%3Aa%26b%3Dc")
  }
}
