package hnapp.web

import hnapp.model.Comment
import hnapp.model.Item
import hnapp.model.Story
import hnapp.model.Text
import hnapp.search.SearchResults
import io.bullet.borer.Encoder
import io.bullet.borer.Json
import io.bullet.borer.NullOptions.given
import io.bullet.borer.derivation.MapBasedCodecs.*
import scalatags.Text.all.*

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** RSS (Atom) and JSON feeds, matching the output of the old version */
object Feeds {

  // --- JSON ---

  /** Fields are in alphabetical order, because Flask's jsonify sorted keys */
  final case class JsonItem(
    author: Option[String],
    body: Option[String],
    comments_url: String,
    date_posted: String,
    date_updated: String,
    domain: Option[String],
    id: Long,
    num_comments: Int,
    score: Option[Int],
    subtype: String,
    title: Option[String],
    `type`: String,
    url: String
  )

  final case class JsonFeed(has_more_items: Boolean, items: List[JsonItem], query: String)

  // NullOptions: write None as `null`, like the old version
  given Encoder[JsonItem] = deriveEncoder
  given Encoder[JsonFeed] = deriveEncoder

  private val jsonEncodingConfig = Json.EncodingConfig(indent = 2)

  /** Flask serialized datetimes as HTTP dates, e.g. "Thu, 30 Oct 2026 06:47:49 GMT" */
  private val httpDateFormat = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)

  private def httpDate(time: Instant): String = httpDateFormat.format(time.atOffset(ZoneOffset.UTC))

  def json(query: String, result: SearchResults): String = {
    val feed = JsonFeed(
      has_more_items = result.hasMoreItems,
      query = query,
      items = result.items.map { item =>
        val story = item match {
          case s: Story => Some(s)
          case _: Comment => None
        }
        JsonItem(
          id = item.id,
          `type` = item.kind,
          subtype = item.subkind,
          author = item.author,
          title = story.flatMap(_.title),
          body = item.body,
          score = story.flatMap(_.score),
          num_comments = story.fold(0)(_.numComments),
          domain = story.flatMap(_.domain),
          url = item.mainUrl,
          comments_url = item.commentsUrl,
          date_posted = httpDate(item.createdAt),
          date_updated = httpDate(item.updatedAt)
        )
      }
    )
    Json.encode(feed).withConfig(jsonEncodingConfig).toUtf8String
  }

  // --- Atom ---

  /** Atom elements. Scalatags escapes text and attributes the same way for XML as for HTML. */
  private object Atom {
    val feed = tag("feed")
    val entry = tag("entry")
    val title = tag("title")
    val id = tag("id")
    val updated = tag("updated")
    val published = tag("published")
    val link = tag("link", void = true)
    val author = tag("author")
    val name = tag("name")
    val generator = tag("generator")
    val content = tag("content")
    val xmlns = attr("xmlns")
    val xmlBase = attr("xml:base")
    val uri = attr("uri")
  }

  private def atomDate(time: Instant): String =
    DateTimeFormatter.ISO_INSTANT.format(time.truncatedTo(ChronoUnit.SECONDS))

  /** @param title     plain text
    * @param url       HTML page of this search
    * @param feedUrl   URL of this feed
    */
  def atom(title: String, url: String, feedUrl: String, generatorUri: String, result: SearchResults): String = {
    val updated = result.items.map(_.createdAt).maxOption.getOrElse(Instant.now())
    val feed = Atom.feed(Atom.xmlns := "http://www.w3.org/2005/Atom")(
      // The title comes from the user's query, the items were cleaned when ingested
      Atom.title(Text.removeInvalidChars(title)),
      Atom.id(url),
      Atom.updated(atomDate(updated)),
      Atom.link(href := url),
      Atom.link(href := feedUrl, rel := "self"),
      Atom.author(Atom.name("via hnapp")),
      Atom.generator(Atom.uri := generatorUri)("hnapp"),
      result.items.map { item =>
        Atom.entry(Atom.xmlBase := feedUrl)(
          Atom.title(entryTitle(item)),
          Atom.id(item.commentsUrl),
          Atom.updated(atomDate(item.createdAt)),
          Atom.published(atomDate(item.createdAt)),
          Atom.link(href := item.mainUrl),
          Atom.author(Atom.name(item.author.getOrElse(""))),
          Atom.content(tpe := "html")(entryHtml(item).render)
        )
      }
    )
    "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" + feed.render
  }

  private def entryTitle(item: Item): String = item match {
    case story: Story =>
      s"${story.score.getOrElse(0)} – ${story.title.getOrElse("")}"
    case comment: Comment =>
      val storyTitle = comment.storyTitle.filter(_ => comment.storyId.isDefined).getOrElse("(unknown story)")
      s"${comment.author.getOrElse("")} comments on \"$storyTitle\""
  }

  private def entryHtml(item: Item): Frag = item match {
    case story: Story =>
      p(
        Text.countLabel(story.score.getOrElse(0), "point") + ", ",
        a(href := story.commentsUrl)(Text.countLabel(story.numComments, "comment"))
      )
    case comment: Comment =>
      frag(
        raw(comment.body.getOrElse("")),
        " ",
        hr,
        p(a(href := comment.commentsUrl)("link"))
      )
  }
}
