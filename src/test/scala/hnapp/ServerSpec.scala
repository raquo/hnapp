package hnapp

import hnapp.search.Query
import hnapp.search.Search
import hnapp.web.Server
import hnapp.web.Views
import org.jsoup.Jsoup

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.Executors
import scala.jdk.OptionConverters.*

/** Routes of a real server on a random port, with a few hand-made items in a temp database */
class ServerSpec extends munit.FunSuite {

  private val config = TestItems.config

  private val repo = TestItems.repo()

  repo.upsert(List(
    TestItems.story(1, "Rust is fast"),
    TestItems.comment(2, "<p>I like rust"),
    TestItems.story(3, "Go is simple"),
    TestItems.comment(4, "Rust again")
  ))

  private var healthy = true

  private val executor = Executors.newVirtualThreadPerTaskExecutor()

  private val server =
    new Server(config, new Search(repo, config), new Views(config), executor, () => (healthy, "details")).start()

  private val base = s"http://localhost:${server.getAddress.getPort}"

  private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

  override def afterAll(): Unit = {
    server.stop(0)
    executor.shutdown()
  }

  private def request(method: String, path: String, headers: (String, String)*): HttpResponse[String] = {
    val builder = HttpRequest.newBuilder(URI.create(base + path)).method(method, HttpRequest.BodyPublishers.noBody())
    headers.foreach((k, v) => builder.header(k, v))
    client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
  }

  private def get(path: String, headers: (String, String)*): HttpResponse[String] =
    request("GET", path, headers*)

  private def header(response: HttpResponse[?], name: String): Option[String] =
    response.headers.firstValue(name).toScala

  /** Item ids on an HTML search page, from the comments links */
  private def pageIds(response: HttpResponse[String]): List[Long] = {
    val links = Jsoup.parse(response.body).select(".item--story__comments-link, .item--comment-top__link")
    links.eachAttr("href").toArray.toList.map(_.toString.stripPrefix("https://news.ycombinator.com/item?id=").toLong)
  }

  test("front page") {
    val response = get("/")
    assertEquals(response.statusCode, 200)
    assertEquals(header(response, "Content-Type"), Some("text/html; charset=utf-8"))
    assertEquals(header(response, "Cache-Control"), None)
    assert(header(response, "Content-Security-Policy").exists(_.contains("script-src 'self'")))
    assert(!Jsoup.parse(response.body).select(".feature__list__item").isEmpty)
  }

  test("search page with pagination") {
    val page1 = get("/?q=rust")
    assertEquals(page1.statusCode, 200)
    assertEquals(header(page1, "Cache-Control"), Some("public, max-age=0"))
    val doc = Jsoup.parse(page1.body)
    assertEquals(doc.title, "rust – hnapp")
    assertEquals(pageIds(page1), List(4L, 2L))
    assert(!doc.select("#next-link").hasClass("disabled"))
    assertEquals(doc.select("#next-link").attr("href"), "/?q=rust&page=2")
    assertEquals(doc.select("link[rel=alternate]").attr("href"), "/rss?q=rust")

    val page2 = get("/?q=rust&page=2")
    assertEquals(pageIds(page2), List(1L))
    assert(Jsoup.parse(page2.body).select("#next-link").hasClass("disabled"))
  }

  test("query params") {
    assertEquals(Jsoup.parse(get("/?q=").body).title, "HN Firehose – hnapp")
    // Like Flask, the first value wins
    assertEquals(Jsoup.parse(get("/?q=go&q=rust").body).title, "go – hnapp")
    assertEquals(pageIds(get("/?q=author%3Adang+%7C+go")), List(4L, 3L))
  }

  test("JSON feed") {
    val response = get("/json?q=rust")
    assertEquals(response.statusCode, 200)
    assertEquals(header(response, "Content-Type"), Some("application/json"))
    assert(response.body.contains("\"query\": \"rust\""), response.body)
    assert(response.body.contains("\"has_more_items\": true"), response.body)
    assertEquals("\"id\": (\\d+)".r.findAllMatchIn(response.body).map(_.group(1).toLong).toList, List(4L, 2L))
  }

  test("Atom feed with ETag") {
    val response = get("/rss?q=rust")
    assertEquals(response.statusCode, 200)
    assertEquals(header(response, "Content-Type"), Some("application/atom+xml; charset=utf-8"))
    assert(response.body.contains("<title>rust – hnapp</title>"), response.body)
    val etag = header(response, "ETag").getOrElse(fail("no ETag"))

    val notModified = get("/rss?q=rust", "If-None-Match" -> s"W/\"other\", $etag")
    assertEquals(notModified.statusCode, 304)
    assertEquals(notModified.body, "")
    assertEquals(get("/rss?q=rust", "If-None-Match" -> "\"other\"").statusCode, 200)
    // Different format, different ETag
    assertEquals(get("/json?q=rust", "If-None-Match" -> etag).statusCode, 200)
  }

  test("bad requests") {
    val tooManyTerms = (1 to Query.maxTerms + 1).map(i => s"w$i").mkString("+")
    for (path <- List("/rss", "/json", "/?page=0", "/?page=11", "/?page=x", "/?show_syntax=x", "/?q=" + "x" * 2001, "/?q=" + tooManyTerms)) {
      val response = get(path)
      assertEquals(response.statusCode, 400, path)
      assert(response.body.contains("400 – Bad Request"), path)
    }
  }

  test("legacy filters are redirected to stories only") {
    def location(path: String) = {
      val response = get(path)
      assertEquals(response.statusCode, 302, path)
      header(response, "Location")
    }
    assertEquals(location("/?q=x&legacy=1"), Some("/?q=type%3Astory%20x"))
    assertEquals(location("/rss?q=x&legacy=1"), Some("/rss?q=type%3Astory%20x"))
    assertEquals(location("/?legacy=1"), Some("/"))
  }

  test("methods") {
    assertEquals(request("POST", "/").statusCode, 405)
    val head = request("HEAD", "/?q=rust")
    assertEquals(head.statusCode, 200)
    assertEquals(head.body, "")
  }

  test("status") {
    healthy = true
    val ok = get("/status")
    assertEquals((ok.statusCode, ok.body), (200, "ok\n\ndetails"))
    healthy = false
    val behind = get("/status")
    assertEquals((behind.statusCode, behind.body), (503, "ingestion is behind\n\ndetails"))
    healthy = true
  }

  test("static files") {
    val css = get("/css/hnapp.css")
    assertEquals(css.statusCode, 200)
    assertEquals(header(css, "Content-Type"), Some("text/css; charset=utf-8"))
    assertEquals(header(css, "Cache-Control"), Some("public, max-age=3600"))
    for (path <- List("/nope", "/css/", "/css/../css/hnapp.css")) {
      assertEquals(get(path).statusCode, 404, path)
    }
  }
}
