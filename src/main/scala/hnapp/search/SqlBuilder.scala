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

  /** SQL queries that each return ids of matching items in the table, newest first, ending with `LIMIT ?`.
    * Usually one query; more if the query was split (see `split`). Together they return the newest matching ids:
    * the caller merges them, without duplicates. Empty if nothing in the table can match.
    */
  def idsQueries(table: Table[?], query: Query): List[Sql] =
    where(table, query) match {
      case Cond.Yes => List(Sql(s"SELECT id FROM ${table.name} ORDER BY id DESC LIMIT ?", Nil))
      case Cond.No | Cond.Unknown => Nil
      case Cond.Expr(_) => split(groups(table, query), maxQueries).map(plan(table, _))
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

  /** Picks the way to get the newest matching ids. SQLite's query planner does well with the plain query, except
    * for words, which are in FTS5 tables that it knows nothing about: FTS5 can only combine words within a single
    * MATCH, and the planner doesn't know how many rows a word matches. So we handle the words:
    *
    *  1. Only words (some may be negated), e.g. `rust | golang -crypto`: a single FTS5 query, which returns rowids
    *     newest first and stops after a page of them.
    *  2. Words and other terms: one MATCH for the groups that are only words. Then either
    *     a. "lookup", if some group of other terms can be found with indexes, e.g. `llm author:x`: the MATCH as
    *        one subquery, and SQLite plans the rest. It walks the index newest first, and checks each rowid against
    *        the rowids that the MATCH returns, so it only reads index pages, however many rows the index matches.
    *     b. "stream" otherwise, e.g. `llm -author:x`: the FTS5 query is the outer loop, newest first (forced with
    *        CROSS JOIN), and each row it returns is checked against the other terms, until there is a page of
    *        matches. The lookup would read all rowids of very common words first.
    *  3. No (positive) words, e.g. `type:show score>10`: the plain query, SQLite plans it.
    *
    * A group that mixes words with other terms, e.g. `author:dang | zstd`, fits none of these, so the query is
    * split first, see `split`.
    *
    * See notes/constraints.md for measurements.
    */
  private def plan(table: Table[?], groups: List[Group]): Sql = {
    val t = table.name
    val fts = s"${t}_fts"
    def negativeWord(group: Group) = group match {
      case List(Left(t)) => t.negate
      case _ => false
    }
    def indexed(item: Either[Term, Sql]) = positiveWord(item) || item.exists(sql => indexedConditions.contains(sql.text))
    val (ftsGroups, rest) = groups.partition(g => g.nonEmpty && (g.forall(positiveWord) || negativeWord(g)))
    val positive = ftsGroups.filterNot(negativeWord)
    val negative = ftsGroups.collect { case List(Left(t)) if t.negate => t }

    if (positive.isEmpty) {
      // 3. SQLite plans it
      val cond = combineSql(groups.map(g => combineSql(g.map(sql(table, _)), and = false)), and = true)
      Sql(s"SELECT id FROM $t WHERE ${cond.text} ORDER BY id DESC LIMIT ?", cond.params)
    } else {
      val included = positive.map(_.collect { case Left(t) => phrase(t.value) }.mkString("(", " OR ", ")")).mkString(" AND ")
      val matchQuery = negative.foldLeft(included)((acc, t) => s"($acc) NOT ${phrase(t.value)}")
      if (rest.isEmpty) {
        // 1. FTS only
        Sql(s"SELECT rowid FROM $fts WHERE $fts MATCH ? ORDER BY rowid DESC LIMIT ?", List(matchQuery))
      } else {
        val filters = rest.map { group =>
          val alternatives = group.map(sql(table, _))
          Sql(alternatives.map(_.text).mkString("(", " OR ", ")"), alternatives.flatMap(_.params))
        }
        val filterText = filters.map(" AND " + _.text).mkString
        val filterParams = filters.flatMap(_.params)
        if (rest.exists(g => g.nonEmpty && g.forall(indexed)))
          // 2b. Lookup
          Sql(
            s"SELECT id FROM $t WHERE id IN (SELECT rowid FROM $fts WHERE $fts MATCH ?)$filterText ORDER BY id DESC LIMIT ?",
            matchQuery :: filterParams
          )
        else
          // 2a. Stream
          Sql(
            s"SELECT $fts.rowid FROM $fts CROSS JOIN $t ON $t.id = $fts.rowid WHERE $fts MATCH ?$filterText ORDER BY $fts.rowid DESC LIMIT ?",
            matchQuery :: filterParams
          )
      }
    }
  }

  /** The alternatives of a query group that depend on the row: words (kept as terms, for FTS5 queries), and the
    * SQL of other terms. Alternatives that can't match in this table are left out.
    */
  private type Group = List[Either[Term, Sql]]

  /** The groups that depend on the row. A group that is always true for this table is left out. */
  private def groups(table: Table[?], query: Query): List[Group] =
    query.groups.flatMap { group =>
      val conds = group.map(t => t -> term(table, t))
      Option.unless(conds.exists(_._2 == Cond.Yes)) {
        conds.collect {
          case (t, _) if t.prefix == Prefix.Word => Left(t)
          case (_, Cond.Expr(sql)) => Right(sql)
        }
      }
    }

  private def positiveWord(item: Either[Term, Sql]) = item.left.exists(!_.negate)

  /** At most this many queries per table for a query, see `split`. Each split group doubles the queries, and a query
    * can have up to 50 such groups. 64 queries take ~15 ms with a warm cache, and read ~1.5 MB cold.
    */
  private val maxQueries = 64

  /** Splits a group that mixes positive words with indexed conditions or negated words into two queries, one with
    * the words and one with the rest, e.g. `ai author:dang | zstd` into `ai zstd` and `ai author:dang`. A query of
    * either shape is fast (see `plan`), but the mixed group can't go into the FTS5 query, nor be found with an
    * index, so SQLite would check every row that matches `ai`. Splits further groups like that while there are
    * at most `maxQueries` queries; any remaining ones stay as they are.
    *
    * Not for other conditions, e.g. `score>2000 | ai`: alone, `score>2000` reads the whole table, while with the
    * common word, the newest matches are found right away.
    */
  private def split(groups: List[Group], maxQueries: Int): List[List[Group]] = {
    def splittable(item: Either[Term, Sql]) = item.fold(_ => true, sql => indexedConditions.contains(sql.text))
    val i = groups.indexWhere(g => g.exists(positiveWord) && !g.forall(positiveWord) && g.forall(splittable))
    if (i < 0 || maxQueries < 2)
      List(groups)
    else {
      val (words, rest) = groups(i).partition(positiveWord)
      List(words, rest).flatMap(g => split(groups.updated(i, g), maxQueries / 2))
    }
  }

  /** SQL for an alternative. A word always depends on the row. */
  private def sql(table: Table[?], item: Either[Term, Sql]): Sql = item match {
    case Right(sql) => sql
    case Left(word) =>
      term(table, word) match {
        case Cond.Expr(sql) => sql
        case cond => throw new IllegalStateException(s"Word $word is $cond")
      }
  }

  /** Like `combine`, for conditions that all depend on the row */
  private def combineSql(parts: List[Sql], and: Boolean): Sql =
    combine(parts.map(Cond.Expr(_)), and) match {
      case Cond.Expr(sql) => sql
      case cond => throw new IllegalStateException(s"$parts combined to $cond")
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
