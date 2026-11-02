package hnapp.search

class QuerySpec extends munit.FunSuite {

  private def w(v: String, neg: Boolean = false) = Term(Prefix.Word, v, neg)

  test("plain words are ANDed") {
    assertEquals(Query.parse("rust  async").groups, List(List(w("rust")), List(w("async"))))
  }

  test("| binds tighter than AND") {
    assertEquals(
      Query.parse("meteor type:show | host:github.com").groups,
      List(List(w("meteor")), List(Term(Prefix.Type, "show", false), Term(Prefix.Host, "github.com", false)))
    )
  }

  test("OR chains of 3+ terms after the first group") {
    // The old version got this wrong, see Query.groupTokens
    assertEquals(
      Query.parse("x foo | bar | baz").groups,
      List(List(w("x")), List(w("foo"), w("bar"), w("baz")))
    )
  }

  test("bad | operators are removed") {
    assertEquals(Query.parse("| foo | | bar |").groups, List(List(w("foo"), w("bar"))))
  }

  test("negation") {
    assertEquals(
      Query.parse("-host:pravda.ru -apple").groups,
      List(List(Term(Prefix.Host, "pravda.ru", true)), List(w("apple", neg = true)))
    )
  }

  test("prefixes are case insensitive, values keep case") {
    assertEquals(Query.parse("Author:PG").groups, List(List(Term(Prefix.Author, "PG", false))))
  }

  test("invalid terms are dropped") {
    assertEquals(Query.parse("the type:foo score>abc author: -| foo").groups, List(List(w("foo"))))
    assertEquals(Query.parse("foo | the").groups, List(List(w("foo"))))
    assertEquals(Query.parse("a ... foo").groups, List(List(w("foo"))))
    assert(Query.parse("").isEmpty)
    assert(Query.parse("   ").isEmpty)
  }

  test("terms are counted after dropping invalid ones") {
    assertEquals(Query.parse("foo | the bar -baz type:foo").numTerms, 3)
  }
}
