package hnapp.web

import hnapp.TestItems
import hnapp.search.SearchResults
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class FeedsSpec extends munit.FunSuite {

  private val story = TestItems.story(1, "Tom & Jerry <b>\"q\"</b>", domain = "a.com", numComments = 2).copy(url = Some("https://a.com/?x=1&y=2"))

  private val comment = TestItems.comment(2, """<p>a &lt;b&gt; <a href="https://x.com/?a=1&amp;b=2">x</a></p>""", storyTitle = "S & \"T\"")

  private def parse(xml: String): Element = {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setNamespaceAware(true)
    factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))).getDocumentElement
  }

  private def texts(el: Element, path: String*): List[String] = {
    val nodes = el.getElementsByTagName(path.last)
    (0 until nodes.getLength).map(nodes.item(_).getTextContent).toList
  }

  test("atom feed is valid XML with the original text") {
    val query = "q <&> \"x\" \u0001"
    val xml = Feeds.atom(s"$query – hnapp", "https://h/?q=a&b", "https://h/rss?q=a&b", "https://h", SearchResults(List(story, comment), false))
    val feed = parse(xml)
    assertEquals(feed.getNamespaceURI, "http://www.w3.org/2005/Atom")
    assertEquals(
      texts(feed, "title"),
      List("q <&> \"x\"  – hnapp", "1 – Tom & Jerry <b>\"q\"</b>", "dang comments on \"S & \"T\"\"")
    )
    assertEquals(
      texts(feed, "content"),
      List(
        """<p>1 point, <a href="https://news.ycombinator.com/item?id=1">2 comments</a></p>""",
        """<p>a &lt;b&gt; <a href="https://x.com/?a=1&amp;b=2">x</a></p> <hr /><p><a href="https://news.ycombinator.com/item?id=2">link</a></p>"""
      )
    )
    val links = feed.getElementsByTagName("link")
    assertEquals((0 until links.getLength).map(i => links.item(i).asInstanceOf[Element].getAttribute("href")).toList,
      List("https://h/?q=a&b", "https://h/rss?q=a&b", "https://a.com/?x=1&y=2", "https://news.ycombinator.com/item?id=2"))
  }
}
