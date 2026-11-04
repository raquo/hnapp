package hnapp.ingest

import io.bullet.borer.Json

/** Client for the official HN API (https://github.com/HackerNews/API), used only for the front page */
class HackerNews {

  import HackerNews.*

  private val http = new Http

  /** Ids of the stories on the front page and the pages after it, up to 500, in rank order. Includes jobs. */
  def frontPageIds(): List[Long] = {
    val response = http.get(topStoriesUrl)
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
