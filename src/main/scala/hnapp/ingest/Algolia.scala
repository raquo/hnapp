package hnapp.ingest

import hnapp.model.Comment
import hnapp.model.Item
import hnapp.model.Story
import hnapp.model.Text
import io.bullet.borer.Decoder
import io.bullet.borer.Dom
import io.bullet.borer.Json
import io.bullet.borer.NullOptions.given
import io.bullet.borer.derivation.MapBasedCodecs.*

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.annotation.tailrec
import scala.util.Try

/** Client for the HN Algolia API (https://hn.algolia.com/api), used only to ingest items in bulk */
class Algolia {

  import Algolia.*

  private val http = new Http

  /** Read all items created in (from, to], newest first, in batches of up to 1000. */
  def itemsCreatedBetween(from: Long, to: Option[Long], tags: String = allTags)(onBatch: List[Hit] => Unit): Unit =
    window[Hit](from, to, tags, itemAttributes)(onBatch)

  /** Like `itemsCreatedBetween`, but only fetches score, comment count and title (small responses) */
  def scoresCreatedBetween(from: Long, to: Option[Long])(onBatch: List[ScoreHit] => Unit): Unit =
    window[ScoreHit](from, to, "story", scoreAttributes)(onBatch)

  /** Current score, comment count and title of these stories, in requests of up to `maxIdsPerRequest` ids.
    * Ids that Algolia doesn't have as a story are left out: dead and deleted stories, and jobs and polls,
    * which have no `story_<id>` tag.
    */
  def scoresOf(ids: Seq[Long]): List[ScoreHit] =
    byIds[ScoreHit](ids, "story", scoreAttributes)

  /** Like `scoresOf`, but whole stories */
  def storiesOf(ids: Seq[Long]): List[Hit] =
    byIds[Hit](ids, "story", itemAttributes)

  private def byIds[H <: BaseHit: Decoder](ids: Seq[Long], kindTags: String, attributes: String): List[H] =
    ids.distinct.grouped(maxIdsPerRequest).toList.flatMap { group =>
      val page = fetch(List(
        "tags" -> idTags(kindTags, group),
        "attributesToRetrieve" -> attributes,
        "hitsPerPage" -> group.size.toString
      ))
      Thread.sleep(pageDelayMillis)
      validHits[H](page)
    }

  /** Algolia returns at most 1000 hits per query, so we page backwards in time by `created_at_i`
    * instead of using Algolia's `page` param. Batches may overlap by a few items.
    *
    * Broken hits are skipped (see `validHits`), so that a single broken item can't stop ingestion.
    * A page with only broken hits fails: Algolia's format may have changed, which must not look like a success.
    * Without a valid hit, there's also no time to continue from.
    *
    * `nbHits` can be a rough estimate, so a full page always means that there may be more.
    */
  private def window[H <: BaseHit: Decoder](
    from: Long,
    to: Option[Long],
    tags: String,
    attributes: String
  )(
    onBatch: List[H] => Unit
  ): Unit = {
    @tailrec
    def loop(before: Option[Long]): Unit = {
      val filters = (s"created_at_i>$from" :: before.map(b => s"created_at_i<=$b").toList).mkString(",")
      val page = fetch(List(
        "tags" -> tags,
        "numericFilters" -> filters,
        "attributesToRetrieve" -> attributes,
        "hitsPerPage" -> maxHitsPerPage.toString
      ))
      val valid = validHits[H](page)
      if (page.hits.nonEmpty && valid.isEmpty) {
        throw new AlgoliaError(s"No valid hits in a page of ${page.hits.size} before ${before.getOrElse("now")}")
      }
      if (valid.nonEmpty) {
        onBatch(valid)
      }
      if (page.hits.nonEmpty && (page.hits.size >= maxHitsPerPage || page.nbHits > page.hits.size)) {
        val oldest = valid.map(_.created_at_i).min
        // Avoid an endless loop if 1000+ items had the same timestamp (never happens in practice)
        val nextBefore =
          if (before.contains(oldest))
            oldest - 1
          else
            oldest
        Thread.sleep(pageDelayMillis)
        loop(Some(nextBefore))
      }
    }
    loop(to)
  }

  private[ingest] def fetch(params: List[(String, String)]): Page = {
    val url = (params ++ fixedParams)
      .map((k, v) => s"$k=${URLEncoder.encode(v, StandardCharsets.UTF_8)}")
      .mkString(baseUrl + "?", "&", "")
    val response = http.get(url)
    if (response.statusCode() != 200) {
      val body = new String(response.body(), StandardCharsets.UTF_8).take(500)
      throw new AlgoliaError(s"Algolia responded with HTTP ${response.statusCode()} to $url: $body")
    }
    Json.decode(response.body()).to[Page].value
  }
}

object Algolia {

  val baseUrl = "https://hn.algolia.com/api/v1/search_by_date"

  val maxHitsPerPage = 1000

  private val pageDelayMillis = 100L

  /** Everything except poll options */
  val allTags = "(story,comment,poll,job)"

  /** Every item has one of these in `_tags` */
  private val kindTags = Set("story", "comment", "poll", "job")

  /** Algolia rejects request lines over 4094 bytes, and 200 ids take ~3.6 KB */
  val maxIdsPerRequest = 200

  /** E.g. `story,(story_1,story_2)`: comma is AND, parentheses are OR.
    * Comments also have their story's `story_<id>` tag, hence the kind tags.
    */
  def idTags(kindTags: String, ids: Seq[Long]): String =
    ids.map(id => s"story_$id").mkString(s"$kindTags,(", ",", ")")

  /** Fields that all hits have */
  sealed trait BaseHit {

    def objectID: String

    def created_at_i: Long

    /** Only for hits without a `problem`, see `validHits` */
    def id: Long = objectID.toLong

    /** Why we can't use this hit */
    def problem: Option[String] = Option.when(objectID.toLongOption.isEmpty)("no numeric id")
  }

  final case class Hit(
    objectID: String = "",
    created_at_i: Long,
    _tags: List[String] = Nil,
    title: Option[String] = None,
    url: Option[String] = None,
    author: Option[String] = None,
    points: Option[Int] = None,
    num_comments: Option[Int] = None,
    story_text: Option[String] = None,
    comment_text: Option[String] = None,
    story_id: Option[Long] = None,
    story_title: Option[String] = None,
    parent_id: Option[Long] = None,
    updated_at: Option[String] = None
  ) extends BaseHit {

    /** Without a kind, we would guess which table the item goes to */
    override def problem: Option[String] =
      super.problem.orElse(Option.when(!_tags.exists(kindTags.contains))("no kind in _tags"))

    /** Text fields are cleaned with Text.removeInvalidChars, so they can go into any output format */
    def toItem: Item = {
      val clean = Text.removeInvalidChars
      val cleanAuthor = author.map(clean)
      val createdAt = Instant.ofEpochSecond(created_at_i)
      val updatedAt = updated_at.flatMap(s => Try(Instant.parse(s)).toOption).getOrElse(createdAt)
      def html(text: Option[String]) = text.map(clean).filter(_.nonEmpty).map(HtmlSanitizer.clean)
      if (_tags.contains("comment")) {
        Comment(
          id = id,
          author = cleanAuthor,
          body = html(comment_text),
          storyId = story_id,
          storyTitle = story_title.map(clean),
          parentId = parent_id,
          createdAt = createdAt,
          updatedAt = updatedAt
        )
      } else {
        val webUrl = url.map(clean(_).trim).filter(Text.isWebUrl)
        val domain = webUrl.flatMap(Text.domainOf)
        val cleanTitle = title.map(clean)
        // Same logic as the old scraper
        val subkind =
          if (_tags.contains("job"))
            "job"
          else if (_tags.contains("poll"))
            "poll"
          else if (cleanTitle.exists(_.toLowerCase.startsWith("show hn:")))
            "show"
          else if (domain.isEmpty)
            "ask"
          else
            "link"
        Story(
          id = id,
          subkind = subkind,
          author = cleanAuthor,
          title = cleanTitle,
          body = html(story_text),
          score = points,
          numComments = num_comments.getOrElse(0),
          url = webUrl.filter(_ => domain.isDefined),
          domain = domain,
          createdAt = createdAt,
          updatedAt = updatedAt
        )
      }
    }
  }

  final case class ScoreHit(
    objectID: String = "",
    created_at_i: Long,
    title: Option[String] = None,
    points: Option[Int] = None,
    num_comments: Option[Int] = None
  ) extends BaseHit

  /** Hits of the page that decode as H, and have no `problem`. The others are skipped (and logged), e.g. a hit
    * without `created_at_i`, or with a field of the wrong type, which would otherwise fail the whole page,
    * and with it the job, on every retry.
    */
  private[ingest] def validHits[H <: BaseHit: Decoder](page: Page): List[H] = {
    val decoded = page.hits.map(hit => hit -> Json.transEncode(hit).transDecode.to[H].valueEither)
    val problems = decoded.flatMap { (hit, result) =>
      result.fold(e => Some(e.getMessage), _.problem).map(problem => s"$problem in ${hit.toString.take(300)}")
    }
    if (problems.nonEmpty) {
      System.err.println(s"${Instant.now()} ERROR INGEST skipped ${problems.size} broken Algolia hits, e.g. ${problems.take(3).mkString("; ")}")
    }
    decoded.collect { case (_, Right(h)) if h.problem.isEmpty => h }
  }

  /** A page of search results. Hits are decoded one by one, see `validHits`. */
  final case class Page(hits: List[Dom.Element], nbHits: Int)

  // NullOptions: Algolia sends `null` for missing values. Unknown fields are skipped, missing ones use the defaults.
  given Decoder[Hit] = deriveDecoder
  given Decoder[ScoreHit] = deriveDecoder
  given Decoder[Page] = deriveDecoder

  class AlgoliaError(message: String) extends Exception(message)

  private val itemAttributes = List(
    "_tags", "title", "url", "author", "points", "num_comments", "story_text", "comment_text",
    "story_id", "story_title", "parent_id", "created_at_i", "updated_at"
  ).mkString(",")

  private val scoreAttributes = "title,points,num_comments,created_at_i"

  private val fixedParams = List(
    "attributesToHighlight" -> "[]",
    "attributesToSnippet" -> "[]"
  )
}
