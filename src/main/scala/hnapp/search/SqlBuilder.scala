package hnapp.search

import hnapp.db.ItemRepo
import hnapp.db.ItemRepo.Table
import hnapp.db.Sql
import hnapp.model.Text

import java.util.Locale

/** Translates a parsed query into SQL for one table (stories or comments), with the same
  * semantics as the old version (SearchToken.filter and SearchJoin.filter in search.py).
  *
  * Words are matched as FTS5 phrases, so `node.js` matches "node js", "Node.js", "node-js".
  *
  * SQL NULL semantics are part of the behaviour, e.g. `-host:x` doesn't match items without
  * a domain, and `score>N` never matches comments. Such conditions are evaluated here, per table,
  * so that a table which can't match anything isn't queried at all.
  */
object SqlBuilder {

  /** SQL that returns the ids of matching items in the table, newest first, ending with `LIMIT ?`.
    * None if nothing in the table can match.
    */
  def idsQuery(table: Table[?], query: Query): Option[Sql] =
    where(table, query) match {
      case Cond.Yes => Some(Sql(s"SELECT id FROM ${table.name} ORDER BY id DESC LIMIT ?", Nil))
      case Cond.No | Cond.Unknown => None
      case Cond.Expr(cond) => Some(plan(table, query, cond))
    }

  /** The value of a condition for all rows of a table, or an SQL expression if it depends on the row */
  enum Cond {
    case Yes, No
    /** SQL NULL, e.g. `score > 5` for comments, which have no score. Doesn't match, and neither does its negation. */
    case Unknown
    case Expr(sql: Sql)
  }

  def where(table: Table[?], query: Query): Cond =
    combine(query.groups.map(group => combine(group.map(term(table, _)), and = false)), and = true)

  def term(table: Table[?], term: Term): Cond = {
    val isStory = table == ItemRepo.Stories
    /** @param forComments value for comments, which have no score (NULL), and num_comments = 0 */
    def countCond(sql: String, forComments: Option[Boolean]): Cond =
      if (isStory)
        expr(sql, count(term))
      else
        forComments.fold(Cond.Unknown)(bool)
    val cond = term.prefix match {
      case Prefix.Word =>
        val fts = s"${table.name}_fts"
        expr(s"id IN (SELECT rowid FROM $fts WHERE $fts MATCH ?)", phrase(term.value))
      case Prefix.Author =>
        expr("author_lc = ?", ItemRepo.lowerCase(term.value))
      case Prefix.Host =>
        if (isStory)
          expr("domain = ?", Text.normalizeHost(term.value))
        else
          Cond.Unknown
      case Prefix.Type =>
        (term.value.toLowerCase(Locale.ROOT), isStory) match {
          case ("story", story) => bool(story)
          case ("comment", story) => bool(!story)
          case (subkind, true) => expr("subkind = ?", subkind)
          case (_, false) => Cond.No
        }
      case Prefix.ScoreGt =>
        countCond("score > ?", forComments = None)
      case Prefix.ScoreLt =>
        countCond("score < ?", forComments = None)
      case Prefix.CommentsGt =>
        countCond("num_comments > ?", forComments = Some(0 > count(term)))
      case Prefix.CommentsLt =>
        countCond("num_comments < ?", forComments = Some(0 < count(term)))
    }
    if (term.negate)
      not(cond)
    else
      cond
  }

  /** FTS5 query for a word: a phrase of the tokens in it */
  def phrase(word: String): String = "\"" + word.replace("\"", "\"\"") + "\""

  /** Picks one of three ways to get the newest matching ids:
    *
    *  1. Only words (some may be negated): a single FTS5 query, which returns rowids newest first and stops early.
    *  2. Some group consists only of (positive) words and indexed equalities like `author:x`: the union of those
    *     index lookups is the outer loop (forced with CROSS JOIN), filtered by the whole condition.
    *  3. Otherwise walk the table newest first. Fine when matches are common, e.g. `score>100` on stories.
    *
    * Without this, SQLite tends to pick 3 for queries with words, which can read the whole comments table.
    * See CONSTRAINTS.md.
    */
  private def plan(table: Table[?], query: Query, cond: Sql): Sql = {
    val fts = s"${table.name}_fts"
    // Terms of each group that depend on the row. A group that is always true for this table is dropped.
    val groups: List[List[Either[Term, Sql]]] = query.groups.flatMap { group =>
      val conds = group.map(t => t -> term(table, t))
      Option.unless(conds.exists(_._2 == Cond.Yes)) {
        conds.collect {
          case (t, _) if t.prefix == Prefix.Word => Left(t)
          case (_, Cond.Expr(sql)) => Right(sql)
        }
      }
    }
    def positiveWord(item: Either[Term, Sql]) = item.left.exists(!_.negate)
    val positive = groups.filter(g => g.nonEmpty && g.forall(positiveWord))
    val negative = groups.collect { case List(Left(t)) if t.negate => t }

    if (positive.nonEmpty && positive.size + negative.size == groups.size) {
      // 1. FTS only
      val included = positive.map(_.collect { case Left(t) => phrase(t.value) }.mkString("(", " OR ", ")")).mkString(" AND ")
      val matchQuery = negative.foldLeft(included)((acc, t) => s"($acc) NOT ${phrase(t.value)}")
      Sql(s"SELECT rowid FROM $fts WHERE $fts MATCH ? ORDER BY rowid DESC LIMIT ?", List(matchQuery))
    } else {
      def indexed(item: Either[Term, Sql]) = positiveWord(item) || item.exists(sql => indexedConditions.contains(sql.text))
      groups.find(g => g.nonEmpty && g.forall(indexed)) match {
        case Some(driver) =>
          // 2. Candidates from indexes
          val candidates = driver.map {
            case Left(t) => Sql(s"SELECT rowid FROM $fts WHERE $fts MATCH ?", List(phrase(t.value)))
            case Right(sql) => Sql(s"SELECT id FROM ${table.name} WHERE ${sql.text}", sql.params)
          }
          val t = table.name
          Sql(
            s"WITH c(cid) AS (${candidates.map(_.text).mkString(" UNION ")}) SELECT $t.id FROM c CROSS JOIN $t ON $t.id = c.cid" +
              s" WHERE ${cond.text} ORDER BY $t.id DESC LIMIT ?",
            candidates.flatMap(_.params) ++ cond.params
          )
        case None =>
          // 3. Scan
          Sql(s"SELECT id FROM ${table.name} WHERE ${cond.text} ORDER BY id DESC LIMIT ?", cond.params)
      }
    }
  }

  /** Conditions that are lookups in an index (see schema.sql) */
  private val indexedConditions = Set("author_lc = ?", "domain = ?", "subkind = ?")

  private def expr(text: String, param: String | Int): Cond = Cond.Expr(Sql(text, List(param)))

  private def bool(b: Boolean): Cond =
    if (b)
      Cond.Yes
    else
      Cond.No

  private def not(cond: Cond): Cond = cond match {
    case Cond.Yes => Cond.No
    case Cond.No => Cond.Yes
    case Cond.Unknown => Cond.Unknown
    case Cond.Expr(sql) => Cond.Expr(sql.copy(text = s"NOT (${sql.text})"))
  }

  /** AND or OR of conditions, simplifying constants. The result is only used as a WHERE condition
    * (groups are never negated), so NULL can be treated as false, except that an OR of only NULLs is NULL.
    */
  private def combine(parts: List[Cond], and: Boolean): Cond = {
    val (absorbing, neutral, op) =
      if (and)
        (Cond.No, Cond.Yes, " AND ")
      else
        (Cond.Yes, Cond.No, " OR ")
    val exprs = parts.collect { case Cond.Expr(sql) => sql }
    val hasNull = parts.contains(Cond.Unknown)
    if (parts.contains(absorbing))
      absorbing
    else if (exprs.isEmpty && hasNull)
      Cond.Unknown
    else if (exprs.isEmpty)
      neutral
    else if (hasNull && and)
      Cond.No
    else if (exprs.size == 1)
      Cond.Expr(exprs.head)
    else
      Cond.Expr(Sql(exprs.map(_.text).mkString("(", op, ")"), exprs.flatMap(_.params)))
  }

  /** Query.parse only keeps numeric terms with valid counts */
  private def count(term: Term): Int =
    Text.parseCount(term.value).getOrElse(throw new IllegalArgumentException(s"Bad count: $term"))
}
