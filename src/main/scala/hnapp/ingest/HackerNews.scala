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
    decodeIds(response.body())
  }
}

object HackerNews {

  val topStoriesUrl = "https://hacker-news.firebaseio.com/v0/topstories.json"

  class HackerNewsError(message: String) extends Exception(message)

  /** @throws HackerNewsError if there are no ids: HN always has a front page */
  private[ingest] def decodeIds(json: Array[Byte]): List[Long] = {
    val ids = Json.decode(json).to[List[Long]].value
    if (ids.isEmpty) {
      throw new HackerNewsError(s"No ids from $topStoriesUrl")
    }
    ids
  }
}
