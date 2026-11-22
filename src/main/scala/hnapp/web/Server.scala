package hnapp.web

import hnapp.Config
import hnapp.Resources
import hnapp.db.Db
import hnapp.model.Text
import hnapp.search.Query
import hnapp.search.Search
import hnapp.search.SearchResults
import org.eclipse.jetty.http.HttpStatus
import org.eclipse.jetty.server.Handler
import org.eclipse.jetty.server.HttpConfiguration
import org.eclipse.jetty.server.HttpConnectionFactory
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.server.handler.ErrorHandler
import org.eclipse.jetty.server.Server as JettyServer
import org.eclipse.jetty.server.Response as JettyResponse
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.QueuedThreadPool

import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.util.Try
import scala.util.control.NonFatal

/** Routes, ported from the old Flask app (hnapp.py), on Jetty.
  *
  * Not the JDK's built-in HttpServer: it rejects URLs with characters that should be percent-encoded but
  * aren't, e.g. `?q=a+|+b`, which Firefox sends when you press Enter in the address bar.
  *
  * @param healthCheck returns (healthy, details) for the /status page
  */
class Server(config: Config, search: Search, views: Views, healthCheck: () => (Boolean, String)) {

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
    def redirect(url: String, status: Int = 302): Response =
      Response(status, "text/plain; charset=utf-8", Array.emptyByteArray, List("Location" -> url))
  }

  private class BadRequest(message: String) extends Exception(message)

  /** `www.` + our host name, which redirects to our host name, e.g. www.hnapp.com to hnapp.com */
  private val wwwHost: Option[String] =
    Try(Option(java.net.URI.create(config.hostName).getHost)).toOption.flatten.map("www." + _)

  private val cacheHeaders = List("Cache-Control" -> s"public, max-age=${config.cacheTtlSeconds}")

  /** Handlers block on the database. Platform threads, not virtual ones: a virtual thread holds on to its carrier
    * thread while SQLite runs (native code), and there are as many carriers as CPUs, i.e. one on Fly, so a single
    * slow search would hold up every other request, cached ones and /status included.
    */
  def start(): JettyServer = {
    val server = new JettyServer(new QueuedThreadPool(Server.maxThreads))
    val httpConfig = new HttpConfiguration()
    httpConfig.setSendServerVersion(false)
    val connector = new ServerConnector(server, new HttpConnectionFactory(httpConfig))
    connector.setPort(config.port)
    server.addConnector(connector)
    server.setHandler(new Handler.Abstract {
      override def handle(request: Request, response: JettyResponse, callback: Callback): Boolean = {
        Server.this.handle(request, response, callback)
        true
      }
    })
    // For requests that Jetty rejects before our handler, e.g. an ambiguous path like `/a/%2e%2e/b` (400).
    // For most of them, Jetty doesn't keep the URI, so there's no query to show.
    server.setErrorHandler(new ErrorHandler {
      override def generateResponse(
        request: Request,
        jettyResponse: JettyResponse,
        code: Int,
        message: String,
        cause: Throwable,
        callback: Callback
      ): Unit = {
        val query = Try(Option(request.getHttpURI.getQuery)).toOption.flatten
        val response = errorResponse(code, s"$code – ${HttpStatus.getMessage(code)}", searchQuery(query))
        send(request.getMethod, response, jettyResponse, callback)
      }
    })
    server.start()
    server
  }

  private def handle(request: Request, jettyResponse: JettyResponse, callback: Callback): Unit = {
    val startedAt = System.nanoTime()
    val method = request.getMethod
    val path = request.getHttpURI.getPath
    val rawQuery = Option(request.getHttpURI.getQuery)
    val response =
      try {
        if (wwwHost.exists(_.equalsIgnoreCase(Request.getServerName(request))))
          Response.redirect(config.hostName + request.getHttpURI.getPathQuery, status = 301)
        else if (method != "GET" && method != "HEAD")
          Response.text(405, "Method Not Allowed")
        else
          route(path, parseParams(rawQuery), Option(request.getHeaders.get("If-None-Match")))
      } catch {
        case e: BadRequest =>
          errorResponse(400, s"400 – Bad Request: ${e.getMessage}", searchQuery(rawQuery))
        case _: Db.Busy =>
          errorResponse(503, "503 – The server is busy. Please try again in a minute.", searchQuery(rawQuery))
        case _: Search.TooSlow =>
          errorResponse(503, "503 – This search timed out (probably due to query complexity). This is not expected in normal use. Please email me the query.", searchQuery(rawQuery))
        case NonFatal(e) =>
          System.err.println(s"${Instant.now()} ERROR handling $path ${rawQuery.getOrElse("")}: $e")
          e.printStackTrace()
          errorResponse(500, "500 – Internal Server Error", searchQuery(rawQuery))
      }
    send(method, response, jettyResponse, callback)
    val millis = (System.nanoTime() - startedAt) / 1000000
    // Fly requests /health every 30 seconds, which would push everything else out of `fly logs`
    if (path != "/health") {
      println(s"${Instant.now()} ${response.status} $method $path${rawQuery.fold("")("?" + _)} ${millis}ms")
    }
  }

  private def send(method: String, response: Response, jettyResponse: JettyResponse, callback: Callback): Unit = {
    jettyResponse.setStatus(response.status)
    val headers = jettyResponse.getHeaders
    headers.put("Content-Type", response.contentType)
    headers.put("Content-Security-Policy", Server.contentSecurityPolicy)
    response.headers.foreach((k, v) => headers.put(k, v))
    if (method == "HEAD") {
      // The length of the body that GET would return
      headers.put("Content-Length", response.body.length.toLong)
      callback.succeeded()
    } else if (response.body.isEmpty) {
      callback.succeeded()
    } else {
      jettyResponse.write(true, ByteBuffer.wrap(response.body), callback)
    }
  }

  private def route(path: String, params: Map[String, String], ifNoneMatch: Option[String]): Response = path match {
    case "/" | "/rss" | "/json" =>
      searchRoute(path, params, ifNoneMatch)
    // Health check for Fly: a failing one takes the machine out of routing, so it only tells if the server responds.
    // Must not depend on the database or on ingestion: search works without Algolia, from what we already have.
    case "/health" =>
      Response.text(200, "ok\n")
    // For people, fails if ingestion is stuck
    case "/status" =>
      val (healthy, details) = healthCheck()
      if (healthy)
        Response.text(200, "ok\n\n" + details)
      else
        Response.text(503, "ingestion is behind\n\n" + details)
    // TEMPORARY, crash recovery tests on new.hnapp.com: commented out for hnapp.com (see notes/todo.md)
    // case "/crash/oom" if config.hostName == Server.crashTestHostName =>
    //   var chunks = List.empty[Array[Byte]]
    //   while (true) {
    //     chunks = new Array[Byte](1024 * 1024) :: chunks
    //   }
    //   Response.text(200, s"${chunks.size} chunks\n")
    // case "/crash/stack-overflow" if config.hostName == Server.crashTestHostName =>
    //   def recurse(depth: Int): Int = recurse(depth + 1) + 1
    //   Response.text(200, s"${recurse(0)}\n")
    // case "/crash/exit" if config.hostName == Server.crashTestHostName =>
    //   Runtime.getRuntime.halt(1)
    //   Response.text(200, "still here\n")
    // END TEMPORARY
    case _ =>
      staticFile(path).getOrElse(errorResponse(404, "404 – Page Not Found", params.get("q")))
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
      Response.redirect(queryPath(textQuery.map("type:story " + _), format = format))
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
      self = queryPath(textQuery, pageNum),
      prev = queryPath(textQuery, (pageNum - 1).max(1)),
      next = queryPath(textQuery, pageNum + 1),
      rss = queryPath(textQuery, format = "rss"),
      json = queryPath(textQuery, format = "json")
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

  /** An HTML page with the search box, which shows `query` so that the user can fix it */
  private def errorResponse(status: Int, message: String, query: Option[String]): Response =
    Response.html(status, views.errorPage(message, query))

  /** The `q` param, if there is one that can be decoded */
  private def searchQuery(rawQuery: Option[String]): Option[String] =
    Try(parseParams(rawQuery).get("q")).toOption.flatten

  private def intParam(params: Map[String, String], name: String, default: Int): Int =
    params.get(name) match {
      case None => default
      case Some(v) => v.trim.toIntOption.getOrElse(throw new BadRequest(s"bad $name param"))
    }

  /** Absolute URL, for feeds that are read elsewhere */
  private def queryUrl(textQuery: Option[String], pageNum: Int = 1, format: String = ""): String =
    config.hostName + queryPath(textQuery, pageNum, format)

  /** Path and query given a query and output format ("", "rss" or "json"), like the old `query_url`.
    * Without the host name, so that links in pages also work on localhost or hnapp.fly.dev.
    */
  private def queryPath(textQuery: Option[String], pageNum: Int = 1, format: String = ""): String = {
    val base = s"/$format"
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

  /** Only files with a known extension, which also rules out directories (`/css` would list its files in dev) */
  private def staticFile(path: String): Option[Response] =
    if (path.contains("..") || !path.startsWith("/"))
      None
    else
      for {
        contentType <- Server.contentTypes.get(path.drop(path.lastIndexOf('.') + 1).toLowerCase)
        bytes <- Resources.bytes("static" + path)
      } yield Response(200, contentType, bytes, List("Cache-Control" -> "public, max-age=3600"))
}

object Server {

  /** Requests beyond this wait in Jetty's queue. Most of these threads wait for one of the few database connections. */
  private val maxThreads = 64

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

  // TEMPORARY: the crash routes only work on this host, in case they're deployed to hnapp.com by mistake
  // private val crashTestHostName = "https://new.hnapp.com"
}
