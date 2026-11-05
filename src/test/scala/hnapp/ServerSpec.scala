package hnapp

import hnapp.search.Query
import hnapp.search.Search
import hnapp.web.Server
import hnapp.web.Views
import org.jsoup.Jsoup

import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import scala.jdk.OptionConverters.*

/** Routes of a real server on a random port, with a few hand-made items in a temp database */
class ServerSpec extends munit.FunSuite {

  private val config = TestItems.config.copy(hostName = "https://hnapp.test")

  private val repo = TestItems.repo()

  repo.upsert(List(
    TestItems.story(1, "Rust is fast"),
    TestItems.comment(2, "<p>I like rust"),
    TestItems.story(3, "Go is simple"),
    TestItems.comment(4, "Rust again")
  ))

  private var healthy = true

  private val server =
    new Server(config, new Search(repo, config), new Views(config), () => (healthy, "details")).start()

  private val base = s"http://localhost:${server.getURI.getPort}"

  private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

  override def afterAll(): Unit = {
    server.stop()
  }

  private def request(method: String, path: String, headers: (String, String)*): HttpResponse[String] = {
    val builder = HttpRequest.newBuilder(URI.create(base + path)).method(method, HttpRequest.BodyPublishers.noBody())
    headers.foreach((k, v) => builder.header(k, v))
    client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
  }

  private def get(path: String, headers: (String, String)*): HttpResponse[String] =
    request("GET", path, headers*)

  /** Status and body of a GET for a request target that is sent as-is.
    * HttpClient can't send one that isn't a valid URI, e.g. with a raw `|`.
    */
  private def rawGet(target: String): (Int, String) = {
    val response = rawResponse(target, host = "localhost")
    (response.split(' ')(1).toInt, response.drop(response.indexOf("\r\n\r\n") + 4))
  }

  /** The whole response to a GET, also for a Host header that HttpClient doesn't allow to set */
  private def rawResponse(target: String, host: String): String = {
    val socket = new Socket("localhost", server.getURI.getPort)
    try {
      socket.getOutputStream.write(s"GET $target HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8))
      new String(socket.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    } finally {
      socket.close()
    }
  }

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

  test("query with characters that should be percent-encoded but aren't") {
    // Firefox sends this when you press Enter in the address bar
    val (status, body) = rawGet("/json?q=author%3Adang+|+go")
    assertEquals(status, 200, body)
    assert(body.contains("\"query\": \"author:dang | go\""), body)
    assertEquals("\"id\": (\\d+)".r.findAllMatchIn(body).map(_.group(1).toLong).toList, List(4L, 3L))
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
    // Feed readers need absolute URLs, pages don't (see the pagination test)
    assert(response.body.contains("\"https://hnapp.test/rss?q=rust\""), response.body)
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

  test("error pages have the search box, with the query") {
    def searchBox(body: String) = Option(Jsoup.parse(body).selectFirst("#header__searchbox__input")).map(_.attr("value"))
    val tooManyTerms = (1 to Query.maxTerms + 1).map(i => s"w$i")
    for ((path, status, query) <- List(
      ("/?q=" + tooManyTerms.mkString("+"), 400, tooManyTerms.mkString(" ")),
      ("/?page=0&q=rust+%7C+go", 400, "rust | go"),
      ("/rss?page=x&q=rust", 400, "rust"),
      ("/nope?q=rust", 404, "rust"),
      ("/nope", 404, "")
    )) {
      val response = get(path)
      assertEquals((response.statusCode, searchBox(response.body)), (status, Some(query)), path)
      assertEquals(header(response, "Content-Type"), Some("text/html; charset=utf-8"), path)
    }
    // Requests that Jetty rejects before our handler, which doesn't get their query
    for (target <- List("/%2e%2e/db/schema.sql?q=rust", "/a%zz?q=rust")) {
      val (status, body) = rawGet(target)
      assertEquals((status, searchBox(body)), (400, Some("")), target)
      assert(body.contains("400 – Bad Request"), target)
    }
  }

  test("www is redirected to the host name") {
    for (host <- List("www.hnapp.test", "WWW.hnapp.test:8080")) {
      val response = rawResponse("/rss?q=rust+|+go%3E", host)
      assert(response.startsWith("HTTP/1.1 301 "), host)
      assert(response.contains("\r\nLocation: https://hnapp.test/rss?q=rust+|+go%3E\r\n"), response)
    }
    val (status, _) = rawGet("/?q=rust")
    assertEquals(status, 200)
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
    assertEquals(header(head, "Content-Length"), Some(get("/?q=rust").body.getBytes(StandardCharsets.UTF_8).length.toString))
  }

  test("health doesn't depend on ingestion") {
    healthy = false
    val response = get("/health")
    healthy = true
    assertEquals((response.statusCode, response.body), (200, "ok\n"))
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
    for (path <- List("/nope", "/css", "/css/", "/css/../css/hnapp.css", "/db/schema.sql")) {
      assertEquals(get(path).statusCode, 404, path)
    }
    // Only files in static/: Jetty rejects some of these (400), we reject the rest (404)
    for (path <- List("/%2e%2e/db/schema.sql", "/css/%2e%2e/%2e%2e/db/schema.sql", "/..%2fdb/schema.sql")) {
      assert(Set(400, 404).contains(get(path).statusCode), path)
    }
  }
}
