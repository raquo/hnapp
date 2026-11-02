package hnapp.ingest

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.safety.Safelist

/** Port of the old scraper's `bleach_html`: keeps only the markup that HN produces.
  *
  * HN separates paragraphs with a bare `<p>` (no closing tag, no `<p>` before the first
  * paragraph), so like the old version we wrap the text into proper paragraphs first.
  */
object HtmlSanitizer {

  private val safelist = Safelist.none()
    .addTags("a", "i", "p", "pre", "code")
    .addAttributes("a", "href")
    .addProtocols("a", "href", "http", "https", "mailto")

  private val outputSettings = new Document.OutputSettings().prettyPrint(false)

  def clean(html: String): String = {
    val wrapped = "<p>" + html.replace("<p>", "</p>\n\n<p>") + "</p>"
    Jsoup.clean(wrapped, "", safelist, outputSettings).replace("<p></p>", "")
  }
}
