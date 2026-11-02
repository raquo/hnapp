package hnapp.ingest

class HtmlSanitizerSpec extends munit.FunSuite {

  test("HN paragraphs are wrapped") {
    assertEquals(HtmlSanitizer.clean("one<p>two"), "<p>one</p>\n\n<p>two</p>")
  }

  test("links keep href only") {
    assertEquals(
      HtmlSanitizer.clean("""see <a href="https:&#x2F;&#x2F;example.com&#x2F;" rel="nofollow">here</a>"""),
      """<p>see <a href="https://example.com/">here</a></p>"""
    )
  }

  test("unsafe markup is stripped") {
    assertEquals(
      HtmlSanitizer.clean("""<script>alert(1)</script><b onclick="x">bold</b> <a href="javascript:alert(1)">x</a>"""),
      "<p>bold <a>x</a></p>"
    )
  }

  test("code blocks are not wrapped into a paragraph") {
    assertEquals(
      HtmlSanitizer.clean("code:<p><pre><code>  x = 1\n</code></pre>"),
      "<p>code:</p>\n\n<pre><code>  x = 1\n</code></pre>"
    )
  }
}
