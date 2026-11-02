package hnapp.web

import hnapp.Config
import hnapp.Resources
import hnapp.model.Comment
import hnapp.model.Item
import hnapp.model.Story
import hnapp.model.Text
import hnapp.search.SearchResults
import scalatags.Text.all.*

import java.time.Duration
import java.time.Instant

/** HTML pages, ported from the old Jinja templates */
class Views(config: Config) {

  import Views.*

  private val mainTag = tag("main")
  private val sectionTag = tag("section")
  private val headerTag = tag("header")
  private val titleTag = tag("title")
  private val detailsTag = tag("details")
  private val summaryTag = tag("summary")

  private val disabled = attr("disabled")

  private val frontHtml = Resources.text("templates/front.html")
  private val syntaxHtml = Resources.text("templates/syntax.html")
  private val footerHtml = Resources.text("templates/footer.html")

  def searchPageHtml(
    page: Page,
    searchResultsOpt: Option[SearchResults],
    urls: Urls
  ): String = {
    pageLayoutHtml(page)(
      mainTag(
        renderPageHeader(page.query, page.showSyntax),
        searchResultsOpt match {
          case None =>
            sectionTag(raw(frontHtml))
          case Some(result) =>
            sectionTag(
              subscribe("subscribe--non-mobile", urls),
              div(id := "items")(renderItems(result)),
              renderPagination(page, result, urls),
              subscribe("subscribe--mobile", urls)
            )
        },
        raw(footerHtml)
      )
    )
  }

  private def renderPagination(
    page: Page,
    result: SearchResults,
    urls: Urls
  ): Frag =
    div(id := "pagination")(
      a(
        id := "prev-link",
        disabledIf(page.pageNum.forall(_ <= 1)),
        href := urls.prev
      )(
        raw("&larr;&nbsp;"),
        span("prev")
      ),
      a(
        id := "page-link",
        href := urls.self
      )(
        page.pageNum.getOrElse(1).toString
      ),
      a(
        id := "next-link",
        disabledIf(!result.hasMoreItems),
        href := urls.next
      )(
        span("next"),
        raw("&nbsp;&rarr;")
      )
    )

  private def disabledIf(condition: Boolean): Modifier =
    if (condition)
      Seq(cls := "disabled", disabled := "disabled")
    else
      Seq.empty[Modifier]

  /** @param query shown in the search box, so that the user can fix it */
  def errorPage(error: String, query: Option[String]): String = {
    pageLayoutHtml(Page(title = s"hnapp – $error", ogTitle = "hnapp"))(
      mainTag(
        renderPageHeader(query, showSyntax = false),
        sectionTag(h1(error)),
        raw(footerHtml)
      )
    )
  }

  private def renderItems(result: SearchResults): Frag = {
    val now = Instant.now()
    if (result.items.isEmpty) {
      div(cls := "items__no-results")(
        h2("Nothing found :("),
        p("Check your spelling and syntax?")
      )
    } else {
      result.items.map {
        case story: Story => renderStory(story, now)
        case comment: Comment => renderComment(comment, now)
      }
    }
  }

  private def renderStory(item: Story, now: Instant): Frag = {
    // Stories without a link (Ask HN etc.) link to other stories of their kind instead
    val (domainQuery, domainLabel) = item.domain match {
      case None => ("type:" + item.subkind, item.subkind)
      case Some(domain) => ("host:" + domain, domain)
    }
    div(cls := "item item--story")(
      div(cls := s"item__score item__score--${numDigits(item.score)}-digits")(
        item.score.fold("")(_.toString)
      ),
      div(cls := "item--story__main")(
        a(href := item.mainUrl, cls := "item__link")(item.title.getOrElse("")),
        " ",
        span(cls := "item__domain")(
          "— ",
          a(href := searchUrl(domainQuery))(domainLabel)
        ),
        div(cls := "item--story__subline")(
          a(cls := "item--story__author-link", href := item.authorUrl)(item.author.getOrElse("")),
          " ",
          span(cls := "nowrap")(timeSince(item.createdAt, now)),
          " ",
          a(cls := "item--story__comments-link", href := item.commentsUrl)(
            Text.countLabel(item.numComments, "comment")
          )
        )
      )
    )
  }

  private def renderComment(item: Comment, now: Instant): Frag = {
    div(cls := "item item--comment")(
      div(cls := "item--comment-top")(
        a(cls := "item--comment-top__author", href := item.authorUrl)(item.author.getOrElse("")),
        " on ",
        item.storyId match {
          case None => "(unknown story)"
          case Some(storyId) => a(href := Item.commentsUrl(storyId))(item.storyTitle.getOrElse(""))
        },
        " ",
        span(cls := "nowrap")(timeSince(item.createdAt, now)),
        " ",
        span(cls := "nowrap")(
          a(cls := "item--comment-top__link", href := item.commentsUrl)("link"),
          item.parentCommentId.map { parentId =>
            frag(
              " ",
              a(cls := "item--comment-top__parent-link", href := Item.commentsUrl(parentId))("parent")
            )
          }
        )
      ),
      div(cls := "item--comment__main")(
        div(cls := "item__body")(raw(item.body.getOrElse("")))
      )
    )
  }

  private def subscribe(modifierCls: String, urls: Urls): Frag =
    div(cls := s"subscribe $modifierCls")(
      span(cls := "subscribe__text")(
        "Subscribe to this search:",
        raw("&nbsp;&nbsp;"),
        a(cls := "subscribe__rss-link", href := urls.rss)("RSS"),
        ", ",
        a(cls := "subscribe__json-link", href := urls.json)("JSON")
      )
    )

  private def renderPageHeader(query: Option[String], showSyntax: Boolean): Frag =
    headerTag(
      form(cls := "clearfix", method := "get", action := "/", autocomplete := "off")(
        a(href := "/", id := "header__logo")(
          span(id := "header__logo__symbol"),
          span(id := "header__logo__text")("hnapp")
        ),
        button(
          id := "header__submit",
          tpe := "submit",
          tabindex := 2
        )(
          span(id := "header__submit__text--full")("Search"),
          span(id := "header__submit__text--compact")("Go")
        ),
        div(id := "header__searchbox")(
          input(
            id := "header__searchbox__input",
            name := "q",
            tpe := "text",
            value := query.getOrElse(""),
            tabindex := 1,
            attr("autocorrect") := "off",
            attr("autocapitalize") := "off",
            placeholder := "Enter search query, e.g.   twitter | facebook score>10 host:techcrunch.com"
          )
        )
      ),
      detailsTag(id := "syntax", Option.when(showSyntax)(attr("open").empty))(
        summaryTag(id := "syntax__toggle", cls := "no-outline", tabindex := 3)(
          "Advanced search: filter by author, host, score, etc."
        ),
        div(id := "syntax__content", cls := "clearfix")(
          raw(syntaxHtml)
        )
      )
    )

  private def pageLayoutHtml(page: Page)(pageContent: Frag): String = {
    val icon = (size: String) => s"/img/icons/hnapp-icon-$size.png"
    "<!DOCTYPE html>\n" + html(lang := "en")(
      head(
        meta(charset := "utf-8"),
        titleTag(page.title),
        meta(name := "author", content := "Nikita Gazarov"),
        meta(name := "keywords", content := metaKeywords),
        meta(name := "description", content := metaDescription),
        meta(name := "viewport", content := "width=device-width, initial-scale=1.0, maximum-scale=2.0"),
        link(rel := "icon", tpe := "image/png", attr("sizes") := "152x152", href := icon("152x152")),
        link(rel := "icon", tpe := "image/png", attr("sizes") := "76x76", href := icon("76x76")),
        link(rel := "shortcut icon", href := icon("16x16")),
        link(rel := "icon", attr("sizes") := "192x192", href := icon("192x192")),
        Seq("192x192", "152x152", "120x120", "76x76", "64x64", "60x60", "48x48", "32x32", "16x16").map { size =>
          link(rel := "apple-touch-icon-precomposed", attr("sizes") := size, href := icon(size))
        },
        link(rel := "stylesheet", href := "/css/normalize.css"),
        link(rel := "stylesheet", href := "/css/hnapp.css"),
        // `?new` so that browsers don't use the old single-page app script from their cache
        script(src := "/js/hnapp.js?v3", attr("defer").empty),
        meta(attr("property") := "og:title", content := page.ogTitle),
        meta(attr("property") := "og:description", content := metaDescription),
        meta(attr("property") := "og:site_name", content := "hnapp"),
        meta(attr("property") := "og:image", content := config.hostName + icon("120x120")),
        meta(name := "twitter:card", content := "summary"),
        meta(name := "twitter:title", content := page.title),
        meta(name := "twitter:description", content := metaDescription),
        meta(name := "twitter:site", content := "@hnapp"),
        page.rssUrl.map { url =>
          link(rel := "alternate", tpe := "application/rss+xml", attr("title") := page.title, href := url)
        }
      ),
      body(pageContent)
    ).render
  }
}

object Views {

  val metaKeywords = "Hacker News,RSS,hnapp"

  val metaDescription = "Get only the stories and comments you want. Follow users, keywords, jobs, mentions of your product, etc."

  final case class Page(
    title: String,
    ogTitle: String,
    query: Option[String] = None,
    pageNum: Option[Int] = None,
    rssUrl: Option[String] = None,
    showSyntax: Boolean = false
  )

  final case class Urls(
    self: String,
    prev: String,
    next: String,
    rss: String,
    json: String
  )

  /** Search page link */
  def searchUrl(query: String): String = "/?q=" + Text.quote(query)

  /** E.g. "3 days ago", ported from the old version */
  def timeSince(time: Instant, now: Instant): String = {
    val diff = Duration.between(time, now)
    val days = diff.toDays
    val seconds = diff.getSeconds - days * 86400
    val periods = List(
      days / 365 -> "year",
      days / 30 -> "month",
      days / 7 -> "week",
      days -> "day",
      seconds / 3600 -> "hour",
      seconds / 60 -> "minute",
      seconds -> "second"
    )
    periods.collectFirst {
      case (n, unit) if n > 0 => Text.countLabel(n, unit) + " ago"
    }.getOrElse("just now")
  }

  def numDigits(score: Option[Int]): Int = score match {
    case Some(s) if s > 0 => s.toString.length
    case _ => 1
  }
}
