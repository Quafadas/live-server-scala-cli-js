package io.github.quafadas.sjsls

import mill.scalajslib.config.SjslsScalaJSConfigModule
import munit.FunSuite

/** The helpers that prepare a user supplied `index.html`, and the Mill version check. */
class UserPageSuite extends FunSuite:

  private val R = ScalaJsRefreshModule

  test("rewriteModuleReferences points src references at the renamed module, in every relative form") {
    val html =
      """<script src="main.js" type="module"></script>
        |<script type="module" src='./main.js'></script>
        |<script type="module" src="/main.js"></script>""".stripMargin
    val out = R.rewriteModuleReferences(html, Map("main.js" -> "main.0123456789abcdef.js"))
    assertEquals(
      out,
      """<script src="main.0123456789abcdef.js" type="module"></script>
        |<script type="module" src='./main.0123456789abcdef.js'></script>
        |<script type="module" src="/main.0123456789abcdef.js"></script>""".stripMargin
    )
  }

  test("rewriteModuleReferences leaves other files and text alone") {
    val html = """<script src="vendor/main.js"></script><script src="notmain.js"></script><p>main.js</p>"""
    assertEquals(R.rewriteModuleReferences(html, Map("main.js" -> "main.abc.js")), html)
  }

  test("insertAfterHeadOpen inserts straight after <head>, attributes and case notwithstanding") {
    assertEquals(
      R.insertAfterHeadOpen("<html><HEAD lang=\"en\"><title/></HEAD>", "X"),
      "<html><HEAD lang=\"en\">X<title/></HEAD>"
    )
    assertEquals(R.insertAfterHeadOpen("<header></header>", "X"), "X<header></header>")
  }

  test("insertBeforeBodyClose inserts before the last </body>, or appends") {
    assertEquals(R.insertBeforeBodyClose("<body><p/></BODY>", "X"), "<body><p/>X</BODY>")
    assertEquals(R.insertBeforeBodyClose("<p/>", "X"), "<p/>X")
  }

  test("the config-1 version is read from its jar, and matches the Mill the tests run on") {
    assertEquals(SjslsScalaJSConfigModule.configVersion, Some(mill.util.BuildInfo.millVersion))
    SjslsScalaJSConfigModule.checkConfigVersion()
  }

end UserPageSuite
