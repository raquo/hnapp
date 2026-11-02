package hnapp.model

import java.nio.charset.StandardCharsets

object Text {

  /** Postgres' English stop words. The old version used `plainto_tsquery('english', word)`,
    * which reduces these words to nothing, so a term consisting only of them was ignored.
    */
  val stopWords: Set[String] = Set(
    "i", "me", "my", "myself", "we", "our", "ours", "ourselves", "you", "your", "yours",
    "yourself", "yourselves", "he", "him", "his", "himself", "she", "her", "hers", "herself",
    "it", "its", "itself", "they", "them", "their", "theirs", "themselves", "what", "which",
    "who", "whom", "this", "that", "these", "those", "am", "is", "are", "was", "were", "be",
    "been", "being", "have", "has", "had", "having", "do", "does", "did", "doing", "a", "an",
    "the", "and", "but", "if", "or", "because", "as", "until", "while", "of", "at", "by",
    "for", "with", "about", "against", "between", "into", "through", "during", "before",
    "after", "above", "below", "to", "from", "up", "down", "in", "out", "on", "off", "over",
    "under", "again", "further", "then", "once", "here", "there", "when", "where", "why",
    "how", "all", "any", "both", "each", "few", "more", "most", "other", "some", "such", "no",
    "nor", "not", "only", "own", "same", "so", "than", "too", "very", "s", "t", "can", "will",
    "just", "don", "should", "now"
  )

  /** Word as sent to Algolia, or empty if this word should be ignored */
  def normalizeWord(raw: String): String = {
    // Quotes and leading dashes would be interpreted by Algolia's advanced syntax
    val cleaned = raw.replace("\"", "").dropWhile(_ == '-')
    val alnum = cleaned.filter(_.isLetterOrDigit).toLowerCase
    if (alnum.isEmpty || stopWords.contains(alnum))
      ""
    else
      cleaned
  }

  def normalizeAuthor(raw: String): String = raw.filter(c => c.isLetterOrDigit || c == '_' || c == '-')

  def normalizeHost(raw: String): String = raw.toLowerCase.stripPrefix("www.")

  def parseCount(raw: String): Option[Int] =
    Option.when(raw.nonEmpty && raw.length <= 9 && raw.forall(c => c >= '0' && c <= '9'))(raw.toInt)

  /** E.g. "1 comment", "2 comments" */
  def countLabel(n: Long, singular: String): String =
    if (n == 1)
      s"1 $singular"
    else
      s"$n ${singular}s"

  /** Removes characters that XML 1.0 doesn't allow: control characters other than whitespace,
    * and unpaired surrogates (which also can't be encoded as UTF-8, and make borer throw).
    */
  def removeInvalidChars(s: String): String = invalidCharsRegex.replaceAllIn(s, "")

  private val invalidCharsRegex = "[^\\t\\n\\r\\x20-\\uD7FF\\uE000-\\uFFFD\\x{10000}-\\x{10FFFF}]".r

  /** Only http(s) links are shown: other schemes like `javascript:` could run scripts */
  def isWebUrl(url: String): Boolean = webUrlRegex.findPrefixOf(url).isDefined

  private val webUrlRegex = "(?i)^https?://".r

  /** Domain of a URL the way the old scraper computed it: lowercase hostname without `www.` */
  def domainOf(url: String): Option[String] =
    // Lenient on purpose, like Python's urlparse: HN URLs are not always valid URIs
    urlAuthorityRegex.findFirstMatchIn(url.trim).flatMap { m =>
      val host = m.group(1).split('@').last.takeWhile(_ != ':')
      Option.when(host.nonEmpty)(normalizeHost(host))
    }

  private val urlAuthorityRegex = "^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#]*)".r

  private val unreservedChars: Set[Char] =
    (('a' to 'z') ++ ('A' to 'Z') ++ ('0' to '9') ++ "_.-/").toSet

  /** Same as Python 2's `urllib.quote`, which the old version used */
  def quote(s: String): String = {
    val sb = new StringBuilder
    s.getBytes(StandardCharsets.UTF_8).foreach { b =>
      val c = (b & 0xff).toChar
      if (unreservedChars.contains(c))
        sb.append(c)
      else
        sb.append(f"%%${b & 0xff}%02X")
    }
    sb.toString
  }
}
