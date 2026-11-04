package hnapp.ingest

import io.bullet.borer.Json

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Client for the official HN API (https://github.com/HackerNews/API), used only for the front page */
class HackerNews {

  import HackerNews.*

  private val client = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5))
    .followRedirects(HttpClient.Redirect.NORMAL)
    .build()

  /** Ids of the stories on the front page and the pages after it, up to 500, in rank order. Includes jobs. */
  def frontPageIds(): List[Long] = {
    val request = HttpRequest.newBuilder(URI.create(topStoriesUrl))
      .timeout(Duration.ofSeconds(20))
      .header("User-Agent", "hnapp (https://github.com/raquo/hnapp)")
      .GET()
      .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
    if (response.statusCode() != 200) {
      throw new HackerNewsError(s"HN API responded with HTTP ${response.statusCode()} to $topStoriesUrl")
    }
    Json.decode(response.body()).to[List[Long]].value
  }
}

object HackerNews {

  val topStoriesUrl = "https://hacker-news.firebaseio.com/v0/topstories.json"

  class HackerNewsError(message: String) extends Exception(message)
}
