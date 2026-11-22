package hnapp.db

import hnapp.model.Comment
import hnapp.model.Item
import hnapp.model.Story
import org.jsoup.parser.Parser

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import scala.util.Using

/** All SQL that touches the database, except search conditions (see SqlBuilder) */
class ItemRepo(db: Db) {

  import ItemRepo.*

  /** Ids returned by a query from SqlBuilder.idsQueries, which ends with `LIMIT ?` */
  def searchIds(query: Sql, limit: Int): List[Long] = db.withConnection { conn =>
    select(conn, query.text, query.params :+ limit)(_.getLong(1))
  }

  /** See Db.withTimeLimit */
  def withTimeLimit[A](millis: Long)(f: => A): A = db.withTimeLimit(millis)(f)

  /** Runs `f` on one connection, in a transaction, so that its queries see the same version of the data,
    * and don't each wait for a free connection
    */
  def consistently[A](f: => A): A = db.transaction(_ => f)

  /** Items with these ids that are still in the database, newest first */
  def fetch(storyIds: Seq[Long], commentIds: Seq[Long]): List[Item] = db.withConnection { conn =>
    def items(table: Table[?], ids: Seq[Long]): List[Item] =
      if (ids.isEmpty)
        Nil
      else
        select(conn, s"SELECT ${table.columns.mkString(", ")} FROM ${table.name} WHERE id IN (${placeholders(ids.size)})", ids)(table.read)
    (items(Stories, storyIds) ++ items(Comments, commentIds)).sortBy(-_.id)
  }

  /** Insert or update items. Rows that haven't changed are not rewritten. */
  def upsert(items: Seq[Item]): Unit = db.transaction { conn =>
    // Last version of each item, just in case
    val latest = items.groupMapReduce(_.id)(identity)((_, b) => b).values.toList
    upsertInto(conn, Stories, latest.collect { case s: Story => s })
    upsertInto(conn, Comments, latest.collect { case c: Comment => c })
  }

  private def upsertInto[I <: Item](conn: Connection, table: Table[I], items: List[I]): Unit =
    if (items.nonEmpty) {
      // Text currently in the full-text index, to update it if it changed
      val oldText = selectText(conn, table, items.map(_.id))
      Using.resource(conn.prepareStatement(table.upsertSql)) { st =>
        items.foreach { item =>
          table.write(st, item)
          st.addBatch()
        }
        st.executeBatch()
      }
      syncFts(conn, table, items.map(item => (item.id, oldText.get(item.id), table.text(item))))
    }

  /** Update scores, comment counts and titles of existing stories. Returns the number of changed rows. */
  def updateScores(updates: Seq[ScoreUpdate]): Int =
    if (updates.isEmpty)
      0
    else
      // Last update of each story: a story twice would get two full-text index rows (or fail)
      db.transaction(updateScoresIn(_, updates.groupMapReduce(_.id)(identity)((_, b) => b).values.toList))

  private def updateScoresIn(conn: Connection, updates: Seq[ScoreUpdate]): Int = {
    val sql = s"SELECT id, score, num_comments, title FROM story WHERE id IN (${placeholders(updates.size)})"
    val current = select(conn, sql, updates.map(_.id)) { rs =>
      rs.getLong(1) -> ScoreUpdate(rs.getLong(1), optInt(rs, 2), Some(rs.getInt(3)), Option(rs.getString(4)))
    }.toMap
    val changed = updates.flatMap { u =>
      current.get(u.id).flatMap { cur =>
        val next = ScoreUpdate(u.id, u.score, Some(u.numComments.getOrElse(0)), u.title.orElse(cur.title))
        Option.when(next != cur)((cur, next))
      }
    }
    if (changed.nonEmpty) {
      Using.resource(conn.prepareStatement("UPDATE story SET score = ?, num_comments = ?, title = ? WHERE id = ?")) { st =>
        changed.foreach { (_, next) =>
          setOptInt(st, 1, next.score)
          st.setInt(2, next.numComments.getOrElse(0))
          setOpt(st, 3, next.title)
          st.setLong(4, next.id)
          st.addBatch()
        }
        st.executeBatch()
      }
      syncFts(conn, Stories, changed.map((cur, next) => (next.id, Some(cur.title.getOrElse("")), next.title.getOrElse(""))))
    }
    changed.size
  }

  /** Creation times (epoch seconds) of the stories we have with these ids */
  def storyCreatedAt(ids: Seq[Long]): Map[Long, Long] =
    if (ids.isEmpty)
      Map.empty
    else
      db.withConnection { conn =>
        select(conn, s"SELECT id, created_at FROM story WHERE id IN (${placeholders(ids.size)})", ids) { rs =>
          rs.getLong(1) -> rs.getLong(2)
        }.toMap
      }

  /** Item ids grow over time, so this deletes a range of the oldest ids */
  def deleteCreatedBefore(time: Instant): Int = db.transaction { conn =>
    List(Stories, Comments).map { table =>
      // Walks the table from the oldest item, so it only reads the items to delete
      val firstKept = select(
        conn,
        s"SELECT coalesce((SELECT id FROM ${table.name} WHERE created_at >= ? ORDER BY id LIMIT 1), (SELECT max(id) + 1 FROM ${table.name}), 0)",
        List(time.getEpochSecond)
      )(_.getLong(1)).head
      update(conn, s"DELETE FROM ${table.name}_fts WHERE rowid IN (SELECT id FROM ${table.name} WHERE id < ?)", firstKept)
      update(conn, s"DELETE FROM ${table.name} WHERE id < ?", firstKept)
    }.sum
  }

  def optimize(): Unit = db.optimize()

  /** Cheap enough for the /status page, which anyone can request: doesn't count comments, and reads only the first and last rows (see notes/constraints.md) */
  def stats(): Stats = db.withConnection { conn =>
    def long(sql: String): Option[Long] = select(conn, sql, Nil)(optLong(_, 1)).headOption.flatten
    def created(table: Table[?], order: String) = long(s"SELECT created_at FROM ${table.name} ORDER BY id $order LIMIT 1")
    Stats(
      stories = long("SELECT count(*) FROM story").getOrElse(0L),
      oldest = (created(Stories, "ASC") ++ created(Comments, "ASC")).minOption.map(Instant.ofEpochSecond),
      newest = (created(Stories, "DESC") ++ created(Comments, "DESC")).maxOption.map(Instant.ofEpochSecond)
    )
  }

  def getState(name: String): Option[Long] = db.withConnection { conn =>
    select(conn, "SELECT value FROM ingest_state WHERE name = ?", List(name))(_.getLong(1)).headOption
  }

  def setState(name: String, value: Long): Unit = db.withConnection { conn =>
    val sql = "INSERT INTO ingest_state (name, value) VALUES (?, ?) ON CONFLICT (name) DO UPDATE SET value = excluded.value"
    Using.resource(conn.prepareStatement(sql)) { st =>
      setParams(st, List(name, value))
      st.executeUpdate()
    }
  }

  /** Indexed text of the existing rows of the table */
  private def selectText(conn: Connection, table: Table[?], ids: Seq[Long]): Map[Long, String] = {
    val sql = s"SELECT id, ${table.textColumn} FROM ${table.name} WHERE id IN (${placeholders(ids.size)})"
    select(conn, sql, ids)(rs => rs.getLong(1) -> Option(rs.getString(2)).getOrElse("")).toMap
  }

  /** Update the full-text index for rows whose text changed.
    * Rows are (id, text before the change if the row existed, text after), as returned by Table.text.
    */
  private def syncFts(conn: Connection, table: Table[?], rows: Seq[(Long, Option[String], String)]): Unit = {
    val changed = rows.filter((_, before, after) => !before.contains(after))
    if (changed.nonEmpty) {
      val fts = s"${table.name}_fts"
      Using.resource(conn.prepareStatement(s"DELETE FROM $fts WHERE rowid = ?")) { del =>
        Using.resource(conn.prepareStatement(s"INSERT INTO $fts (rowid, ${table.textColumn}) VALUES (?, ?)")) { ins =>
          changed.foreach { (id, before, after) =>
            if (before.isDefined) {
              del.setLong(1, id)
              del.addBatch()
            }
            ins.setLong(1, id)
            ins.setString(2, table.indexedText(after))
            ins.addBatch()
          }
          del.executeBatch()
          ins.executeBatch()
        }
      }
    }
  }

  /** Rows returned by a query, read with `read` */
  private def select[A](conn: Connection, sql: String, params: Seq[Param])(read: ResultSet => A): List[A] =
    Using.resource(conn.prepareStatement(sql)) { st =>
      setParams(st, params)
      Using.resource(st.executeQuery()) { rs =>
        val rows = List.newBuilder[A]
        while (rs.next()) rows += read(rs)
        rows.result()
      }
    }

  private def update(conn: Connection, sql: String, param: Long): Int =
    Using.resource(conn.prepareStatement(sql)) { st =>
      st.setLong(1, param)
      st.executeUpdate()
    }
}

object ItemRepo {

  final case class ScoreUpdate(id: Long, score: Option[Int], numComments: Option[Int], title: Option[String])

  final case class Stats(stories: Long, oldest: Option[Instant], newest: Option[Instant])

  /** How items of one kind are stored */
  sealed abstract class Table[I <: Item](val name: String, val columns: List[String], val textColumn: String) {

    def write(st: PreparedStatement, item: I): Unit

    def read(rs: ResultSet): I

    /** Source of the full-text indexed text, as stored in textColumn */
    def text(item: I): String

    /** What goes into the full-text index */
    def indexedText(text: String): String

    /** Insert, or update if anything changed */
    val upsertSql: String = {
      val mutable = columns.filterNot(Set("id", "created_at"))
      s"INSERT INTO $name (${columns.mkString(", ")}) VALUES (${placeholders(columns.size)})" +
        " ON CONFLICT (id) DO UPDATE SET " + mutable.map(c => s"$c = excluded.$c").mkString(", ") +
        mutable.map(s"$name." + _).mkString(" WHERE (", ", ", ")") +
        mutable.map("excluded." + _).mkString(" IS NOT (", ", ", ")")
    }

    private val positions = columns.zipWithIndex.map((c, i) => c -> (i + 1)).toMap

    /** 1-based position of a column in statements and results that list all `columns` (write, read) */
    protected def at(column: String): Int = positions(column)
  }

  object Stories extends Table[Story](
    "story",
    List("id", "subkind", "author", "author_lc", "title", "body", "url", "domain", "score", "num_comments", "created_at", "updated_at"),
    textColumn = "title"
  ) {
    def write(st: PreparedStatement, item: Story): Unit = {
      st.setLong(at("id"), item.id)
      st.setString(at("subkind"), item.subkind)
      setOpt(st, at("author"), item.author)
      setOpt(st, at("author_lc"), item.author.map(lowerCase))
      setOpt(st, at("title"), item.title)
      setOpt(st, at("body"), item.body)
      setOpt(st, at("url"), item.url)
      setOpt(st, at("domain"), item.domain)
      setOptInt(st, at("score"), item.score)
      st.setInt(at("num_comments"), item.numComments)
      st.setLong(at("created_at"), item.createdAt.getEpochSecond)
      st.setLong(at("updated_at"), item.updatedAt.getEpochSecond)
    }

    def read(rs: ResultSet): Story = Story(
      id = rs.getLong(at("id")),
      subkind = rs.getString(at("subkind")),
      author = Option(rs.getString(at("author"))),
      title = Option(rs.getString(at("title"))),
      body = Option(rs.getString(at("body"))),
      url = Option(rs.getString(at("url"))),
      domain = Option(rs.getString(at("domain"))),
      score = optInt(rs, at("score")),
      numComments = rs.getInt(at("num_comments")),
      createdAt = Instant.ofEpochSecond(rs.getLong(at("created_at"))),
      updatedAt = Instant.ofEpochSecond(rs.getLong(at("updated_at")))
    )

    def text(item: Story): String = item.title.getOrElse("")

    def indexedText(text: String): String = text
  }

  object Comments extends Table[Comment](
    "comment",
    List("id", "author", "author_lc", "body", "story_id", "story_title", "parent_id", "created_at", "updated_at"),
    textColumn = "body"
  ) {
    def write(st: PreparedStatement, item: Comment): Unit = {
      st.setLong(at("id"), item.id)
      setOpt(st, at("author"), item.author)
      setOpt(st, at("author_lc"), item.author.map(lowerCase))
      setOpt(st, at("body"), item.body)
      setOptLong(st, at("story_id"), item.storyId)
      setOpt(st, at("story_title"), item.storyTitle)
      setOptLong(st, at("parent_id"), item.parentId)
      st.setLong(at("created_at"), item.createdAt.getEpochSecond)
      st.setLong(at("updated_at"), item.updatedAt.getEpochSecond)
    }

    def read(rs: ResultSet): Comment = Comment(
      id = rs.getLong(at("id")),
      author = Option(rs.getString(at("author"))),
      body = Option(rs.getString(at("body"))),
      storyId = optLong(rs, at("story_id")),
      storyTitle = Option(rs.getString(at("story_title"))),
      parentId = optLong(rs, at("parent_id")),
      createdAt = Instant.ofEpochSecond(rs.getLong(at("created_at"))),
      updatedAt = Instant.ofEpochSecond(rs.getLong(at("updated_at")))
    )

    def text(item: Comment): String = item.body.getOrElse("")

    def indexedText(text: String): String = visibleText(text)
  }

  /** Text of sanitized HTML as a reader sees it. Tags are replaced with spaces (like the old
    * Postgres version, which skipped them), so `a<p>b` is two words, and link URLs are not searchable.
    */
  def visibleText(html: String): String =
    Parser.unescapeEntities(tagRegex.replaceAllIn(html, " "), false)

  private val tagRegex = "<[^>]*>".r

  def lowerCase(s: String): String = s.toLowerCase(java.util.Locale.ROOT)

  private def placeholders(n: Int): String = List.fill(n)("?").mkString(", ")

  private type Param = String | Int | Long

  private def setParams(st: PreparedStatement, params: Seq[Param]): Unit =
    params.zipWithIndex.foreach {
      case (s: String, i) => st.setString(i + 1, s)
      case (n: Int, i) => st.setInt(i + 1, n)
      case (n: Long, i) => st.setLong(i + 1, n)
    }

  private def setOpt(st: PreparedStatement, i: Int, v: Option[String]): Unit =
    v.fold(st.setNull(i, Types.VARCHAR))(st.setString(i, _))

  private def setOptInt(st: PreparedStatement, i: Int, v: Option[Int]): Unit =
    v.fold(st.setNull(i, Types.INTEGER))(st.setInt(i, _))

  private def setOptLong(st: PreparedStatement, i: Int, v: Option[Long]): Unit =
    v.fold(st.setNull(i, Types.BIGINT))(st.setLong(i, _))

  private def optInt(rs: ResultSet, i: Int): Option[Int] = {
    val v = rs.getInt(i)
    Option.unless(rs.wasNull())(v)
  }

  private def optLong(rs: ResultSet, i: Int): Option[Long] = {
    val v = rs.getLong(i)
    Option.unless(rs.wasNull())(v)
  }
}
