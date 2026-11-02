package hnapp.web

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import hnapp.Config
import hnapp.Resources
import hnapp.model.Text
import hnapp.search.Query
import hnapp.search.Search
import hnapp.search.SearchResults

import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ExecutorService

/** Routes, ported from the old Flask app (hnapp.py)
  *
  * @param healthCheck returns (healthy, details) for the /status page
  */
class Server(config: Config, search: Search, views: Views, executor: ExecutorService, healthCheck: () => (Boolean, String)) {

  final private case class Response(
    status: Int,
    contentType: String,
    body: Array[Byte],
    headers: List[(String, String)] = Nil
  )

  private object Response {
    def html(status: Int, body: String, headers: List[(String, String)] = Nil): Response =
      Response(status, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8), headers)
    def text(status: Int, body: String): Response =
      Response(status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8))
    def redirect(url: String): Response =
      Response(302, "text/plain; charset=utf-8", Array.emptyByteArray, List("Location" -> url))
  }

  private class BadRequest(message: String) extends Exception(message)

  private val cacheHeaders = List("Cache-Control" -> s"public, max-age=${config.cacheTtlSeconds}")

  def start(): HttpServer = {
    val server = HttpServer.create(new InetSocketAddress(config.port), 0)
    server.setExecutor(executor)
    server.createContext("/", exchange => handle(exchange))
    server.start()
    server
  }

  private def handle(exchange: HttpExchange): Unit = {
    val startedAt = System.nanoTime()
    val method = exchange.getRequestMethod
    val path = exchange.getRequestURI.getRawPath
    val rawQuery = Option(exchange.getRequestURI.getRawQuery)
    val response =
      try {
        if (method != "GET" && method != "HEAD")
          Response.text(405, "Method Not Allowed")
        else
          route(path, parseParams(rawQuery), Option(exchange.getRequestHeaders.getFirst("If-None-Match")))
      } catch {
        case e: BadRequest =>
          errorResponse(400, s"400 – Bad Request: ${e.getMessage}")
        case e: Throwable =>
          System.err.println(s"Error handling $path ${rawQuery.getOrElse("")}:")
          e.printStackTrace()
          errorResponse(500, "500 – Internal Server Error")
      }
    try {
      val headers = exchange.getResponseHeaders
      headers.set("Content-Type", response.contentType)
      headers.set("Content-Security-Policy", Server.contentSecurityPolicy)
      response.headers.foreach((k, v) => headers.set(k, v))
      if (method == "HEAD" || response.body.isEmpty) {
        exchange.sendResponseHeaders(response.status, -1)
      } else {
        exchange.sendResponseHeaders(response.status, response.body.length)
        exchange.getResponseBody.write(response.body)
      }
    } finally {
      exchange.close()
    }
    val millis = (System.nanoTime() - startedAt) / 1000000
    println(s"${Instant.now()} ${response.status} $method $path${rawQuery.fold("")("?" + _)} ${millis}ms")
  }

  private def route(path: String, params: Map[String, String], ifNoneMatch: Option[String]): Response = path match {
    case "/" | "/rss" | "/json" =>
      searchRoute(path, params, ifNoneMatch)
    // Health check for Fly, fails if ingestion is stuck
    case "/status" =>
      val (healthy, details) = healthCheck()
      if (healthy)
        Response.text(200, "ok\n\n" + details)
      else
        Response.text(503, "ingestion is behind\n\n" + details)
    case _ =>
      staticFile(path).getOrElse(errorResponse(404, "404 – Page Not Found"))
  }

  private def searchRoute(path: String, params: Map[String, String], ifNoneMatch: Option[String]): Response = {
    // "" for the search page, "rss" or "json" for feeds
    val format = path.drop(1)
    val textQuery = params.get("q")
    val pageNum = intParam(params, "page", 1)
    val showSyntax = intParam(params, "show_syntax", 0) != 0
    if (pageNum < 1) {
      throw new BadRequest("page must be positive")
    }
    // Only bots page this deep, and they're not worth the database queries
    if (pageNum > config.maxPage) {
      throw new BadRequest(s"page must be at most ${config.maxPage}")
    }
    if (format.nonEmpty && textQuery.isEmpty) {
      throw new BadRequest("missing q param")
    }

    if (params.get("legacy").contains("1")) {
      // Users who created their filters on the alpha version new.hnapp.com
      // don't expect comments, so we fix it for them
      Response.redirect(queryUrl(textQuery.map("type:story " + _), format = format))
    } else {
      textQuery match {
        case None =>
          Response.html(200, searchPageHtml(textQuery, None, pageNum, showSyntax))
        case Some(q) =>
          val result = search.run(parseQuery(q), pageNum)
          format match {
            case "rss" =>
              feedResponse(format, result, "application/atom+xml; charset=utf-8", ifNoneMatch) {
                Feeds.atom(
                  title = title(textQuery),
                  url = queryUrl(textQuery),
                  feedUrl = queryUrl(textQuery, format = "rss"),
                  generatorUri = config.hostName,
                  result = result
                )
              }
            case "json" =>
              feedResponse(format, result, "application/json", ifNoneMatch)(Feeds.json(q, result))
            case _ =>
              Response.html(200, searchPageHtml(textQuery, Some(result), pageNum, showSyntax), cacheHeaders)
          }
      }
    }
  }

  private def parseQuery(q: String): Query = {
    if (q.length > Query.maxLength) {
      throw new BadRequest(s"query must be at most ${Query.maxLength} characters")
    }
    val query = Query.parse(q)
    if (query.numTerms > Query.maxTerms) {
      throw new BadRequest(s"query must have at most ${Query.maxTerms} terms")
    }
    query
  }

  private def searchPageHtml(textQuery: Option[String], result: Option[SearchResults], pageNum: Int, showSyntax: Boolean): String = {
    val urls = Views.Urls(
      self = queryUrl(textQuery, pageNum),
      prev = queryUrl(textQuery, (pageNum - 1).max(1)),
      next = queryUrl(textQuery, pageNum + 1),
      rss = queryUrl(textQuery, format = "rss"),
      json = queryUrl(textQuery, format = "json")
    )
    val page = Views.Page(
      title = title(textQuery),
      ogTitle = textQuery.fold("hnapp – Hacker News RSS")(q => s"hnapp search: \"${displayQuery(q)}\""),
      query = textQuery,
      pageNum = Some(pageNum),
      rssUrl = textQuery.map(_ => urls.rss),
      showSyntax = showSyntax
    )
    views.searchPageHtml(page, result, urls)
  }

  /** Feed readers send back the ETag, and we can reply with an empty 304 if nothing changed.
    * Not used for HTML, which shows relative times ("5 minutes ago").
    */
  private def feedResponse(format: String, result: SearchResults, contentType: String, ifNoneMatch: Option[String])(render: => String): Response = {
    val etag = s"\"$format-${result.fingerprint}\""
    val headers = ("ETag" -> etag) :: cacheHeaders
    if (ifNoneMatch.exists(_.split(',').map(_.trim).contains(etag)))
      Response(304, contentType, Array.emptyByteArray, headers)
    else
      Response(200, contentType, render.getBytes(StandardCharsets.UTF_8), headers)
  }

  private def title(textQuery: Option[String]): String = textQuery match {
    case Some(q) => s"${displayQuery(q)} – hnapp"
    case None => "hnapp – Hacker News Search With RSS & JSON Feeds"
  }

  /** The empty query matches everything */
  private def displayQuery(q: String): String =
    if (q.nonEmpty)
      q
    else
      "HN Firehose"

  private def errorResponse(status: Int, message: String): Response =
    Response.html(status, views.errorPage(message))

  private def intParam(params: Map[String, String], name: String, default: Int): Int =
    params.get(name) match {
      case None => default
      case Some(v) => v.trim.toIntOption.getOrElse(throw new BadRequest(s"bad $name param"))
    }

  /** Compile URL given a query and output format ("", "rss" or "json"), like the old `query_url` */
  def queryUrl(textQuery: Option[String], pageNum: Int = 1, format: String = ""): String = {
    val base = s"${config.hostName}/$format"
    textQuery match {
      case None => base
      case Some(q) if pageNum == 1 => s"$base?q=${Text.quote(q)}"
      case Some(q) => s"$base?q=${Text.quote(q)}&page=$pageNum"
    }
  }

  /** Like Flask's `args.get`, the first value of a repeated param wins */
  private def parseParams(rawQuery: Option[String]): Map[String, String] =
    rawQuery.toList.flatMap(_.split('&')).filter(_.nonEmpty).reverse.map { pair =>
      val (k, v) = pair.indexOf('=') match {
        case -1 => (pair, "")
        case i => (pair.take(i), pair.drop(i + 1))
      }
      decode(k) -> decode(v)
    }.toMap

  private def decode(s: String): String =
    try {
      URLDecoder.decode(s, StandardCharsets.UTF_8)
    } catch {
      case _: IllegalArgumentException => throw new BadRequest("malformed URL")
    }

  private def staticFile(path: String): Option[Response] =
    if (path.contains("..") || !path.startsWith("/") || path.endsWith("/"))
      None
    else
      Resources.bytes("static" + path).map { bytes =>
        val ext = path.drop(path.lastIndexOf('.') + 1).toLowerCase
        val contentType = Server.contentTypes.getOrElse(ext, "application/octet-stream")
        Response(200, contentType, bytes, List("Cache-Control" -> "public, max-age=3600"))
      }
}

object Server {

  private val contentTypes = Map(
    "css" -> "text/css; charset=utf-8",
    "js" -> "application/javascript; charset=utf-8",
    "png" -> "image/png",
    "ico" -> "image/x-icon",
    "svg" -> "image/svg+xml",
    "txt" -> "text/plain; charset=utf-8",
    "html" -> "text/html; charset=utf-8"
  )

  /** Scripts only from our own files, so that injected HTML can't run any.
    * Styles aren't restricted, because the pages use `style` attributes.
    */
  private val contentSecurityPolicy = "script-src 'self'; object-src 'none'; base-uri 'none'"
}
