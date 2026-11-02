package hnapp.search

import hnapp.db.ItemRepo
import hnapp.db.ItemRepo.{Comments, Stories}
import hnapp.db.Sql
import hnapp.search.SqlBuilder.Cond

class SqlBuilderSpec extends munit.FunSuite {

  private def where(table: ItemRepo.Table[?], q: String) = SqlBuilder.where(table, Query.parse(q))

  private def ids(table: ItemRepo.Table[?], q: String) = SqlBuilder.idsQueries(table, Query.parse(q))

  private def expr(text: String, params: (String | Int)*) = Cond.Expr(Sql(text, params.toList))

  test("empty query matches everything") {
    assertEquals(where(Stories, ""), Cond.Yes)
    assertEquals(ids(Comments, ""), List(Sql("SELECT id FROM comment ORDER BY id DESC LIMIT ?", Nil)))
  }

  test("word is an FTS phrase") {
    assertEquals(where(Stories, "node.js"), expr("id IN (SELECT rowid FROM story_fts WHERE story_fts MATCH ?)", "\"node.js\""))
    assertEquals(SqlBuilder.phrase("a\"b"), "\"a\"\"b\"")
  }

  test("groups are ANDed, alternatives ORed") {
    assertEquals(
      where(Stories, "score>100 type:show | host:www.GitHub.com"),
      expr("(score > ? AND (subkind = ? OR domain = ?))", 100, "show", "github.com")
    )
  }

  test("negation") {
    assertEquals(where(Comments, "-author:PG"), expr("NOT (author_lc = ?)", "pg"))
  }

  test("conditions that can't match a table skip it") {
    // Comments have no score or domain (NULL), and num_comments = 0
    assertEquals(ids(Comments, "score>100"), Nil)
    assertEquals(ids(Comments, "-score>100"), Nil)
    assertEquals(ids(Comments, "host:github.com"), Nil)
    assertEquals(ids(Comments, "comments>5"), Nil)
    assertEquals(ids(Stories, "type:comment"), Nil)
    assertEquals(ids(Comments, "type:show"), Nil)
    assertEquals(where(Comments, "comments<5"), Cond.Yes)
    assertEquals(where(Comments, "type:comment rust | score>5"), where(Comments, "rust"))
    assertEquals(where(Stories, "type:story | author:pg"), Cond.Yes)
    assertEquals(where(Stories, "type:story -author:pg"), expr("NOT (author_lc = ?)", "pg"))
  }

  test("numeric filters, incl. score>0 which crashed the old version") {
    assertEquals(
      where(Stories, "score>0 score<10 comments>5 comments<50"),
      expr("(score > ? AND score < ? AND num_comments > ? AND num_comments < ?)", 0, 10, 5, 50)
    )
  }

  test("OR chains of 3+ terms after another term keep all alternatives") {
    assertEquals(
      ids(Stories, "x foo | bar | baz").map(_.params),
      List(List("(\"x\") AND (\"foo\" OR \"bar\" OR \"baz\")"))
    )
  }

  test("plan: words only is a single FTS query") {
    assertEquals(
      ids(Comments, "rust | golang -crypto"),
      List(Sql(
        "SELECT rowid FROM comment_fts WHERE comment_fts MATCH ? ORDER BY rowid DESC LIMIT ?",
        List("((\"rust\" OR \"golang\")) NOT \"crypto\"")
      ))
    )
  }

  test("plan: words and other terms without an index stream from FTS, rows are filtered by the other terms") {
    assertEquals(
      ids(Comments, "llm -author:x"),
      List(Sql(
        "SELECT comment_fts.rowid FROM comment_fts CROSS JOIN comment ON comment.id = comment_fts.rowid" +
          " WHERE comment_fts MATCH ? AND (NOT (author_lc = ?)) ORDER BY comment_fts.rowid DESC LIMIT ?",
        List("(\"llm\")", "x")
      ))
    )
    assertEquals(
      ids(Stories, "rust -crypto score>10 comments>5 | -go").map(_.params),
      List(List("((\"rust\")) NOT \"crypto\"", 10, 5, "\"go\""))
    )
  }

  test("plan: words and other terms that can be found with indexes: SQLite looks them up") {
    assertEquals(
      ids(Comments, "people author:dang"),
      List(Sql(
        "SELECT id FROM comment WHERE id IN (SELECT rowid FROM comment_fts WHERE comment_fts MATCH ?)" +
          " AND (author_lc = ?) ORDER BY id DESC LIMIT ?",
        List("(\"people\")", "dang")
      ))
    )
    // Also when the index matches many rows, e.g. type:show, and for alternatives that each have an index
    for (q <- List("zstd type:show", "people host:github.com", "people author:dang | type:show")) {
      assert(ids(Stories, q).map(_.text.take(32)) == List("SELECT id FROM story WHERE id IN"), q)
    }
    // A group without an index doesn't matter
    assert(ids(Stories, "rust author:pg -author:x score>10").map(_.text.take(32)) == List("SELECT id FROM story WHERE id IN"))
  }

  test("plan: no words, SQLite plans it") {
    assertEquals(
      ids(Stories, "author:pg | -lisp score>10"),
      List(Sql(
        "SELECT id FROM story WHERE ((author_lc = ? OR NOT (id IN (SELECT rowid FROM story_fts WHERE story_fts MATCH ?))) AND score > ?)" +
          " ORDER BY id DESC LIMIT ?",
        List("pg", "\"lisp\"", 10)
      ))
    )
    assertEquals(
      ids(Stories, "score>100 -host:github.com"),
      List(Sql("SELECT id FROM story WHERE (score > ? AND NOT (domain = ?)) ORDER BY id DESC LIMIT ?", List(100, "github.com")))
    )
  }

  test("plan: a group that mixes words with other terms is split into a query with the words and one with the rest") {
    assertEquals(
      ids(Comments, "ai author:dang | zstd"),
      List(
        Sql(
          "SELECT rowid FROM comment_fts WHERE comment_fts MATCH ? ORDER BY rowid DESC LIMIT ?",
          List("(\"ai\") AND (\"zstd\")")
        ),
        Sql(
          "SELECT id FROM comment WHERE id IN (SELECT rowid FROM comment_fts WHERE comment_fts MATCH ?)" +
            " AND (author_lc = ?) ORDER BY id DESC LIMIT ?",
          List("(\"ai\")", "dang")
        )
      )
    )
    // Without other words; with negated words, which don't go into the FTS5 query with the positive ones
    assertEquals(
      ids(Stories, "author:pg | lisp score>10").map(_.text.take(32)),
      List("SELECT story_fts.rowid FROM stor", "SELECT id FROM story WHERE (auth")
    )
    // Not with conditions that can't be found with an index
    assertEquals(ids(Stories, "score>2000 | ai").size, 1)
    assertEquals(ids(Stories, "ai author:dang | -author:x | zstd").size, 1)
    assertEquals(
      ids(Stories, "rust | -go ai").map(_.params),
      List(List("(\"rust\") AND (\"ai\")"), List("((\"ai\")) NOT \"go\""))
    )
    // On comments, host:x can't match, so nothing is mixed
    assertEquals(ids(Comments, "ai host:x | zstd").size, 1)
    // Each mixed group doubles the queries, up to 64
    assertEquals(ids(Stories, "rust | author:pg lisp | type:show").size, 4)
    assertEquals(ids(Stories, "rust | author:pg lisp | type:show go | score>5").size, 4)
    val groups = (1 to 7).map(i => s"word$i | author:a$i")
    assertEquals(ids(Stories, groups.take(6).mkString(" ")).size, 64)
    assertEquals(ids(Stories, groups.mkString(" ")).size, 64)
  }
}
