package hnapp.search

import hnapp.Config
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
  * Bots and RSS readers request the same few feeds over and over. See CONSTRAINTS.md.
  */
class Search(repo: ItemRepo, config: Config) {

  private val cache = new MemoryCache[(Query, Int), SearchResults](
    ttlMillis = config.cacheTtlSeconds * 1000L,
    maxBytes = config.cacheMaxBytes,
    weight = Search.approxBytes
  )

  /** @param pageNum 1-based, at most config.maxPage */
  def run(query: Query, pageNum: Int): SearchResults = {
    require(pageNum >= 1 && pageNum <= config.maxPage, s"Bad page: $pageNum")
    cache.getOrCompute((query, pageNum)) {
      val perPage = config.itemsPerPage
      // One extra item to know if there's a next page, like the old version
      val need = pageNum * perPage + 1
      val ids = List(ItemRepo.Stories, ItemRepo.Comments).flatMap { table =>
        SqlBuilder.idsQuery(table, query).fold(Nil)(sql => repo.searchIds(sql, limit = need).map(table -> _))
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
  }

  def cacheStats: String = s"${cache.size} entries, ~${cache.bytes / 1024} KB"
}

object Search {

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
