package hnapp.model

class TextSpec extends munit.FunSuite {

  test("domain parsing") {
    assertEquals(Text.domainOf("https://www.GitHub.com/foo"), Some("github.com"))
    assertEquals(Text.domainOf("http://user@example.com:8080/x"), Some("example.com"))
    assertEquals(Text.domainOf("not a url"), None)
  }

  test("invalid XML characters are removed") {
    assertEquals(Text.removeInvalidChars("a\u0000b\u0001\tc\nd\uD800e\uDFFFf\uFFFEg 😀"), "ab\tc\ndefg 😀")
  }
}
