package hnapp.web

import hnapp.Config

class StaticAssetsSpec extends munit.FunSuite {

  private val config = Config(
    hostName = "",
    port = 0,
    dbPath = "unused.db",
    itemsPerPage = 30,
    maxPage = 10,
    retentionDays = 30,
    cacheTtlSeconds = 60,
    searchTimeLimitMillis = 3000,
    cacheMaxBytes = 1024,
    ingestEnabled = false
  )

  private val views = new Views(config)

  /** Local files referenced by href/src attributes, e.g. "/css/hnapp.css" (not page links like "/rss?q=") */
  private def assetPaths(html: String): List[String] =
    """(?:href|src)=["'](/[^"'?#]*\.[a-z0-9]+)(?:\?[^"']*)?["']""".r.findAllMatchIn(html).map(_.group(1)).toList.distinct

  test("every asset referenced by the page layout exists") {
    // The old repo's normalize.css was a symlink into an uncommitted bower/ dir, and was silently missing here
    val html = views.searchPageHtml(
      Views.Page(title = "t", ogTitle = "t"),
      searchResultsOpt = None,
      urls = Views.Urls(self = "/", prev = "/", next = "/", rss = "/rss", json = "/json")
    )
    val paths = assetPaths(html)
    assert(paths.contains("/css/normalize.css"), paths)
    assert(paths.contains("/css/hnapp.css"), paths)
    assert(paths.contains("/js/hnapp.js"), paths)
    val missing = paths.filter(p => getClass.getClassLoader.getResource("static" + p) == null)
    assertEquals(missing, Nil)
  }
}
