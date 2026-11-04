package hnapp.ingest

import hnapp.model.Comment
import hnapp.model.Item
import hnapp.model.Story
import hnapp.model.Text
import io.bullet.borer.Decoder
import io.bullet.borer.Json
import io.bullet.borer.NullOptions.given
import io.bullet.borer.derivation.MapBasedCodecs.*

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import scala.annotation.tailrec
import scala.util.Try

/** Client for the HN Algolia API (https://hn.algolia.com/api), used only to ingest items in bulk */
class Algolia {

  import Algolia.*

  private val client = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5))
    .followRedirects(HttpClient.Redirect.NORMAL)
    .build()

  /** Read all items created in (from, to], newest first, in batches of up to 1000. */
  def itemsCreatedBetween(from: Long, to: Option[Long], tags: String = allTags)(onBatch: List[Hit] => Unit): Unit =
    window[Response, Hit](from, to, tags, itemAttributes)(onBatch)

  /** Like `itemsCreatedBetween`, but only fetches score, comment count and title (small responses) */
  def scoresCreatedBetween(from: Long, to: Option[Long])(onBatch: List[ScoreHit] => Unit): Unit =
    window[ScoreResponse, ScoreHit](from, to, "story", scoreAttributes)(onBatch)

  /** Current score, comment count and title of these stories, in requests of up to `maxIdsPerRequest` ids.
    * Ids that Algolia doesn't have as a story are left out: dead and deleted stories, and jobs and polls,
    * which have no `story_<id>` tag.
    */
  def scoresOf(ids: Seq[Long]): List[ScoreHit] =
    byIds[ScoreResponse, ScoreHit](ids, "story", scoreAttributes)

  /** Like `scoresOf`, but whole stories */
  def storiesOf(ids: Seq[Long]): List[Hit] =
    byIds[Response, Hit](ids, "story", itemAttributes)

  private def byIds[R <: HitsPage[H]: Decoder, H <: BaseHit](ids: Seq[Long], kindTags: String, attributes: String): List[H] =
    ids.distinct.grouped(maxIdsPerRequest).toList.flatMap { group =>
      val hits = fetch[R](List(
        "tags" -> idTags(kindTags, group),
        "attributesToRetrieve" -> attributes,
        "hitsPerPage" -> group.size.toString
      )).hits
      Thread.sleep(pageDelayMillis)
      hits.filter(_.objectID.toLongOption.isDefined)
    }

  /** Algolia returns at most 1000 hits per query, so we page backwards in time by `created_at_i`
    * instead of using Algolia's `page` param. Batches may overlap by a few items.
    *
    * Hits without a numeric id are skipped, so that a single broken item can't stop ingestion.
    */
  private def window[R <: HitsPage[H]: Decoder, H <: BaseHit](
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
      val response = fetch[R](List(
        "tags" -> tags,
        "numericFilters" -> filters,
        "attributesToRetrieve" -> attributes,
        "hitsPerPage" -> maxHitsPerPage.toString
      ))
      val batch = response.hits
      val (valid, invalid) = batch.partition(_.objectID.toLongOption.isDefined)
      if (invalid.nonEmpty) {
        System.err.println(s"${Instant.now()} skipped ${invalid.size} Algolia hits without a numeric id: ${invalid.take(3)}")
      }
      if (valid.nonEmpty) {
        onBatch(valid)
      }
      if (batch.nonEmpty && response.nbHits > batch.size) {
        val oldest = batch.map(_.created_at_i).min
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

  private def fetch[R: Decoder](params: List[(String, String)]): R = {
    val url = (params ++ fixedParams)
      .map((k, v) => s"$k=${URLEncoder.encode(v, StandardCharsets.UTF_8)}")
      .mkString(baseUrl + "?", "&", "")
    val request = HttpRequest.newBuilder(URI.create(url))
      .timeout(Duration.ofSeconds(20))
      .header("User-Agent", "hnapp (https://github.com/raquo/hnapp)")
      .GET()
      .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
    if (response.statusCode() != 200) {
      val body = new String(response.body(), StandardCharsets.UTF_8).take(500)
      throw new AlgoliaError(s"Algolia responded with HTTP ${response.statusCode()} to $url: $body")
    }
    Json.decode(response.body()).to[R].value
  }
}

object Algolia {

  val baseUrl = "https://hn.algolia.com/api/v1/search_by_date"

  val maxHitsPerPage = 1000

  private val pageDelayMillis = 100L

  /** Everything except poll options */
  val allTags = "(story,comment,poll,job)"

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

    /** Algolia.window only returns hits with a numeric objectID */
    def id: Long = objectID.toLong
  }

  sealed trait HitsPage[H] {

    def hits: List[H]

    def nbHits: Int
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

  final case class Response(hits: List[Hit], nbHits: Int) extends HitsPage[Hit]

  final case class ScoreHit(
    objectID: String = "",
    created_at_i: Long,
    title: Option[String] = None,
    points: Option[Int] = None,
    num_comments: Option[Int] = None
  ) extends BaseHit

  final case class ScoreResponse(hits: List[ScoreHit], nbHits: Int) extends HitsPage[ScoreHit]

  // NullOptions: Algolia sends `null` for missing values. Unknown fields are skipped, missing ones use the defaults.
  given Decoder[Hit] = deriveDecoder
  given Decoder[Response] = deriveDecoder
  given Decoder[ScoreHit] = deriveDecoder
  given Decoder[ScoreResponse] = deriveDecoder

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
