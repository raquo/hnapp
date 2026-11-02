package hnapp.search

import hnapp.model.Text

/** hnapp search query syntax, ported from the Python version (search.py).
  *
  * A query is a whitespace-separated list of terms. Terms are ANDed together,
  * except where joined by a standalone `|`, which ORs adjacent terms. There
  * are no parentheses, and `|` binds tighter than the implicit AND:
  *
  *   `meteor type:show | host:github.com`  ==  meteor AND (type:show OR host:github.com)
  *
  * Any term can be negated with a `-` prefix: `-host:pravda.ru`.
  */
enum Prefix(val text: String) {
  case Word extends Prefix("word:")
  case Author extends Prefix("author:")
  case Host extends Prefix("host:")
  case Type extends Prefix("type:")
  case ScoreGt extends Prefix("score>")
  case ScoreLt extends Prefix("score<")
  case CommentsGt extends Prefix("comments>")
  case CommentsLt extends Prefix("comments<")
}

final case class Term(prefix: Prefix, value: String, negate: Boolean)

/** AND of groups, each group is an OR of terms. No groups means "match everything". */
final case class Query(groups: List[List[Term]]) {
  def isEmpty: Boolean = groups.isEmpty
  def numTerms: Int = groups.map(_.size).sum
}

object Query {

  /** Longer queries are rejected: nobody needs them, and they are expensive to run */
  val maxLength = 2000
  val maxTerms = 100

  val types: Set[String] = Set("story", "comment", "link", "job", "poll", "ask", "show")

  /** Parse the text query typed by the user. Never fails: invalid terms are dropped,
    * just like the old version did.
    */
  def parse(text: String): Query = {
    val words = text.trim.split("\\s+").iterator.filter(_.nonEmpty).toList
    val tokens = removeBadJoins(words.map(tokenFromWord))
    val groups = groupTokens(tokens)
    Query(groups.map(_.filter(isValid)).filter(_.nonEmpty))
  }

  sealed private trait Token
  private case object Join extends Token
  final private case class TermToken(term: Term) extends Token

  private def tokenFromWord(word: String): Token = {
    val negate = word.startsWith("-")
    val rest = word.stripPrefix("-")
    if (rest == "|") {
      // Negating joins is not valid, so `-|` becomes a (useless) word
      if (negate)
        TermToken(Term(Prefix.Word, rest, negate))
      else
        Join
    } else {
      val lower = rest.toLowerCase
      Prefix.values.find(p => p != Prefix.Word && lower.startsWith(p.text)) match {
        case Some(p) => TermToken(Term(p, rest.drop(p.text.length), negate))
        // Note: `word:foo` is also parsed as a plain word "word:foo", same as in the old version
        case None => TermToken(Term(Prefix.Word, rest, negate))
      }
    }
  }

  /** Remove leading, trailing, and repeated `|` operators */
  private def removeBadJoins(tokens: List[Token]): List[Token] = {
    val noRepeats = tokens.foldLeft(List.empty[Token]) {
      case (Join :: acc, Join) => Join :: acc
      case (acc, t) => t :: acc
    }.reverse
    noRepeats.dropWhile(_ == Join).reverse.dropWhile(_ == Join).reverse
  }

  /** Note: the old Python version had a bug in how it built OR chains of 3+ terms that
    * did not start the query, e.g. `x a | b | c` was effectively evaluated as `x (a | b)`.
    * Here we implement the intended semantics: `x (a | b | c)`.
    */
  private def groupTokens(tokens: List[Token]): List[List[Term]] = {
    val groups = List.newBuilder[List[Term]]
    var current: List[Term] = Nil // reversed
    var pendingJoin = false
    tokens.foreach {
      case Join =>
        pendingJoin = true
      case TermToken(term) =>
        if (pendingJoin) {
          current = term :: current
          pendingJoin = false
        } else {
          if (current.nonEmpty) {
            groups += current.reverse
          }
          current = term :: Nil
        }
    }
    if (current.nonEmpty) {
      groups += current.reverse
    }
    groups.result()
  }

  /** Mirrors the old SearchToken.filter() returning None for terms that should be ignored */
  private def isValid(term: Term): Boolean = term.prefix match {
    case Prefix.Word => Text.normalizeWord(term.value).nonEmpty
    case Prefix.Author => Text.normalizeAuthor(term.value).nonEmpty
    case Prefix.Host => Text.normalizeHost(term.value).nonEmpty
    case Prefix.Type => types.contains(term.value.toLowerCase)
    case Prefix.ScoreGt | Prefix.ScoreLt | Prefix.CommentsGt | Prefix.CommentsLt =>
      Text.parseCount(term.value).isDefined
  }
}
