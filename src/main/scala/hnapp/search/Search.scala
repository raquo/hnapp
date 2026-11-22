package hnapp.search

import hnapp.Config
import hnapp.db.Db
import hnapp.db.ItemRepo
import hnapp.model.Comment
import hnapp.model.Item
import hnapp.model.Story

final case class SearchResults(
  items: List[Item],
  hasMoreItems: Boolean
) {

  /** Changes whenever anything shown in feeds changes. Used as the base of HTTP ETags. */
  lazy val fingerprint: String = Integer.toHexString((items, hasMoreItems).hashCode)
}

/** Runs searches against the database, with results cached for a short time.
  * Bots and RSS readers request the same few feeds over and over. See notes/constraints.md.
  */
class Search(repo: ItemRepo, config: Config) {

  /** None for a search that took too long. Cached too, so that repeating it doesn't hold up the database again. */
  private val cache = new MemoryCache[(Query, Int), Option[SearchResults]](
    ttlMillis = config.cacheTtlSeconds * 1000L,
    maxBytes = config.cacheMaxBytes,
    weight = _.fold(100L)(Search.approxBytes)
  )

  /** @param pageNum 1-based, at most config.maxPage
    * @throws Search.TooSlow if it takes longer than config.searchTimeLimitMillis
    */
  def run(query: Query, pageNum: Int): SearchResults = {
    require(pageNum >= 1 && pageNum <= config.maxPage, s"Bad page: $pageNum")
    val result = cache.getOrCompute((query, pageNum)) {
      try {
        Some(repo.withTimeLimit(config.searchTimeLimitMillis)(repo.consistently(runUncached(query, pageNum))))
      } catch {
        case _: Db.TimeLimitExceeded => None
      }
    }
    result.getOrElse(throw new Search.TooSlow)
  }

  private def runUncached(query: Query, pageNum: Int): SearchResults = {
    val perPage = config.itemsPerPage
    // One extra item to know if there's a next page, like the old version
    val need = pageNum * perPage + 1
    val ids = List(ItemRepo.Stories, ItemRepo.Comments).flatMap { table =>
      SqlBuilder.idsQueries(table, query) match {
        case List(sql) => repo.searchIds(sql, limit = need).map(table -> _)
        case sqls => sqls.flatMap(repo.searchIds(_, limit = need)).distinct.sortBy(-_).take(need).map(table -> _)
      }
    }.sortBy(-_._2)
    val pageIds = ids.slice((pageNum - 1) * perPage, pageNum * perPage)
    SearchResults(
      items = repo.fetch(
        storyIds = pageIds.collect { case (ItemRepo.Stories, id) => id },
        commentIds = pageIds.collect { case (ItemRepo.Comments, id) => id }
      ),
      hasMoreItems = ids.size >= need && pageNum < config.maxPage
    )
  }

  def cacheStats: String = s"${cache.size} entries, ~${cache.bytes / 1024} KB"
}

object Search {

  final class TooSlow extends Exception("Search took too long")

  /** Rough JVM memory used by a result: strings are UTF-16, plus object overhead */
  private def approxBytes(result: SearchResults): Long =
    500L + result.items.iterator.map { item =>
      val chars = item match {
        case s: Story => s.title.fold(0)(_.length) + s.body.fold(0)(_.length) + s.url.fold(0)(_.length)
        case c: Comment => c.body.fold(0)(_.length) + c.storyTitle.fold(0)(_.length)
      }
      300L + 2L * chars
    }.sum
}
