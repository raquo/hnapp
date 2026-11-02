package hnapp.search

import hnapp.db.ItemRepo
import hnapp.db.ItemRepo.{Comments, Stories}
import hnapp.db.Sql
import hnapp.search.SqlBuilder.Cond

class SqlBuilderSpec extends munit.FunSuite {

  private def where(table: ItemRepo.Table[?], q: String) = SqlBuilder.where(table, Query.parse(q))

  private def ids(table: ItemRepo.Table[?], q: String) = SqlBuilder.idsQuery(table, Query.parse(q))

  private def expr(text: String, params: (String | Int)*) = Cond.Expr(Sql(text, params.toList))

  test("empty query matches everything") {
    assertEquals(where(Stories, ""), Cond.Yes)
    assertEquals(ids(Comments, ""), Some(Sql("SELECT id FROM comment ORDER BY id DESC LIMIT ?", Nil)))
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
    assertEquals(ids(Comments, "score>100"), None)
    assertEquals(ids(Comments, "-score>100"), None)
    assertEquals(ids(Comments, "host:github.com"), None)
    assertEquals(ids(Comments, "comments>5"), None)
    assertEquals(ids(Stories, "type:comment"), None)
    assertEquals(ids(Comments, "type:show"), None)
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
      Some(List("(\"x\") AND (\"foo\" OR \"bar\" OR \"baz\")"))
    )
  }

  test("plan: words only is a single FTS query") {
    assertEquals(
      ids(Comments, "rust | golang -crypto"),
      Some(Sql(
        "SELECT rowid FROM comment_fts WHERE comment_fts MATCH ? ORDER BY rowid DESC LIMIT ?",
        List("((\"rust\" OR \"golang\")) NOT \"crypto\"")
      ))
    )
  }

  test("plan: index lookups drive the query") {
    assertEquals(
      ids(Stories, "author:pg | lisp score>10"),
      Some(Sql(
        "WITH c(cid) AS (SELECT id FROM story WHERE author_lc = ? UNION SELECT rowid FROM story_fts WHERE story_fts MATCH ?)" +
          " SELECT story.id FROM c CROSS JOIN story ON story.id = c.cid" +
          " WHERE ((author_lc = ? OR id IN (SELECT rowid FROM story_fts WHERE story_fts MATCH ?)) AND score > ?)" +
          " ORDER BY story.id DESC LIMIT ?",
        List("pg", "\"lisp\"", "pg", "\"lisp\"", 10)
      ))
    )
  }

  test("plan: otherwise scan newest first") {
    assertEquals(
      ids(Stories, "score>100 -host:github.com"),
      Some(Sql("SELECT id FROM story WHERE (score > ? AND NOT (domain = ?)) ORDER BY id DESC LIMIT ?", List(100, "github.com")))
    )
  }
}
