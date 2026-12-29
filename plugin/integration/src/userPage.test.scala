package io.github.quafadas.sjsls

import scala.jdk.CollectionConverters.*

import mill.api.Discover
import mill.api.Task.Simple
import mill.testkit.TestRootModule
import mill.testkit.UnitTester
import mill.util.TokenReaders.*
import mill.javalib.DepSyntax
import mill.scalajslib.api.ModuleSplitStyle
import utest.*

/** A user supplied `assets/index.html`, the client routes prefix and the release split style. */
object UserPageTests extends TestSuite:

  private val resourceFolder = os.Path(sys.env("MILL_TEST_RESOURCE_DIR"))

  private def fail(msg: String): Nothing = throw new java.lang.AssertionError(msg)

  private def occurrences(text: String, of: String): Int = text.sliding(of.length).count(_ == of)

  private def page(extraBody: String) =
    s"""<!DOCTYPE html>
       |<html>
       |  <head><title>Mine</title></head>
       |  <body>
       |    <div id="app"></div>
       |    $extraBody
       |    <script src="main.js" type="module"></script>
       |  </body>
       |</html>
       |""".stripMargin

  private val ownRefresh =
    """<script>new EventSource("/refresh/v1/sse").onmessage = () => location.reload();</script>"""

  /** An assets folder holding `index.html` (with `page`) and a stylesheet. */
  private def assetsWith(page: String): os.Path =
    val dir = os.temp.dir()
    os.write(dir / "index.html", page)
    os.write(dir / "style.css", "body {}")
    dir
  end assetsWith

  def tests: Tests = Tests {
    test("ScalaJsRefreshModule serves assets/index.html, adding the live-reload script") {
      val assetsTempDir = assetsWith(page(""))
      object build extends TestRootModule with ScalaJsRefreshModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        override def assetsDir = assetsTempDir
        lazy val millDiscover = Discover[this.type]
      end build

      try
        UnitTester(build, resourceFolder / "simple").scoped {
          eval =>
            val Right(result) = eval(build.siteGen).runtimeChecked
            val siteDir = os.Path(result.value._1)
            val html = os.read(siteDir / "index.html")
            if !html.contains("<title>Mine</title>") then fail(s"the site doesn't serve the user's page:\n$html")
            end if
            if occurrences(html, "/refresh/v1/sse") != 1 then fail(s"expected the live-reload script once:\n$html")
            end if
            if html.indexOf("/refresh/v1/sse") > html.toLowerCase.lastIndexOf("</body>") then
              fail(s"the live-reload script should go before </body>:\n$html")
            end if
            if !html.contains("""src="main.js"""") then fail(s"unhashed main.js should be left alone:\n$html")
            end if
            if !os.exists(siteDir / "style.css") then fail("the other assets must still be copied")
            end if
        }
      finally os.remove.all(assetsTempDir)
      end try
    }

    test("a user page which already listens for live reload is served as is") {
      val assetsTempDir = assetsWith(page(ownRefresh))
      object build extends TestRootModule with ScalaJsRefreshModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        override def assetsDir = assetsTempDir
        lazy val millDiscover = Discover[this.type]
      end build

      try
        UnitTester(build, resourceFolder / "simple").scoped {
          eval =>
            val Right(result) = eval(build.siteGen).runtimeChecked
            val html = os.read(os.Path(result.value._1) / "index.html")
            if html != page(ownRefresh) then fail(s"expected the page unchanged, got:\n$html")
            end if
        }
      finally os.remove.all(assetsTempDir)
      end try
    }

    test("ScalaJsWebAppModule points a user page at the hashed modules, in dev and in assembleSite") {
      val assetsTempDir = assetsWith(page(""))
      object build extends TestRootModule with ScalaJsWebAppModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def moduleSplitStyle: Simple[ModuleSplitStyle] = ModuleSplitStyle.SmallModulesFor("webapp")
        override def scalaJSMinify = false
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        override def assetsDir = assetsTempDir
        lazy val millDiscover = Discover[this.type]
      end build

      val mainScript = """<script src="([^"]+)" type="module">""".r

      try
        UnitTester(build, resourceFolder / "simple").scoped {
          eval =>
            val Right(dev) = eval(build.siteGen).runtimeChecked
            val devHtml = os.read(os.Path(dev.value._1) / "index.html")
            val devMain = mainScript.findFirstMatchIn(devHtml).map(_.group(1)).getOrElse(fail(devHtml))
            if devMain == "main.js" || !build.hashedOutputFiles.keySet.asScala.contains(devMain) then
              fail(s"dev page should load the served hashed module, loads $devMain:\n$devHtml")
            end if
            if !devHtml.contains("type=\"importmap\"") then fail(s"dev page needs the import map:\n$devHtml")
            end if
            if occurrences(devHtml, "/refresh/v1/sse") != 1 then fail(s"dev page needs live reload once:\n$devHtml")
            end if

            val Right(site) = eval(build.assembleSite).runtimeChecked
            val siteDir = site.value.path
            val siteHtml = os.read(siteDir / "index.html")
            val siteMain = mainScript.findFirstMatchIn(siteHtml).map(_.group(1)).getOrElse(fail(siteHtml))
            if siteMain == "main.js" || !os.exists(siteDir / siteMain) then
              fail(s"assembled page should load a hashed module that is in the site, loads $siteMain")
            end if
            if siteHtml.contains("/refresh/v1/sse") then fail("assembled page must not get the live-reload script")
            end if
            if !siteHtml.contains("<title>Mine</title>") || !os.exists(siteDir / "style.css") then
              fail("assembled site should have the user's page and assets")
            end if
        }
      finally os.remove.all(assetsTempDir)
      end try
    }

    test("clientRoutesPrefix reaches the server, and the page works on every route under it") {
      object build extends TestRootModule with ScalaJsRefreshModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        override def clientRoutesPrefix = Some("/app")
        lazy val millDiscover = Discover[this.type]
      end build

      UnitTester(build, resourceFolder / "simple").scoped {
        eval =>
          val Right(result) = eval(build.lcs).runtimeChecked
          assert(result.value.clientRoutingPrefix == Some("/app"))

          // The same page is served on /app/a/b, where a relative URL would be looked up under /app/a
          val Right(site) = eval(build.siteGen).runtimeChecked
          val html = os.read(os.Path(site.value._1) / "index.html")
          val scripts = """src="([^"]+)" type="module"""".r.findAllMatchIn(html).map(_.group(1)).toSeq
          if scripts != Seq("/main.js") then fail(s"scripts should be loaded from the root, got $scripts:\n$html")
          end if
      }
    }

    test("with clientRoutesPrefix, the assembled page works on every route under it") {
      val assetsTempDir = os.temp.dir()
      os.write(assetsTempDir / "index.less", "body { color: red }")

      trait Site extends TestRootModule with ScalaJsWebAppModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def scalaJSMinify = false
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        override def assetsDir = assetsTempDir
      end Site
      object relative extends Site:
        lazy val millDiscover = Discover[this.type]
      end relative
      object routed extends Site:
        override def clientRoutesPrefix = Some("/app")
        lazy val millDiscover = Discover[this.type]
      end routed
      object inFolder extends Site:
        override def clientRoutesPrefix = Some("/app")
        override def siteBasePath = "/my-project"
        lazy val millDiscover = Discover[this.type]
      end inFolder

      /** What comes before the file names in the page's script and LESS references. */
      def bases(build: Site): Set[String] =
        UnitTester(build, resourceFolder / "simple").scoped {
          eval =>
            val Right(site) = eval(build.assembleSite).runtimeChecked
            val html = os.read(site.value.path / "index.html")
            val refs = """(?:src|href)="([^":]+)"""".r.findAllMatchIn(html).map(_.group(1)).toSeq
            if refs.size != 2 then fail(s"expected a script and a LESS file, got $refs:\n$html")
            end if
            refs.foreach {
              ref =>
                val file = ref.substring(ref.lastIndexOf('/') + 1)
                if !os.exists(site.value.path / file) then fail(s"$ref isn't in the site")
                end if
            }
            refs.map(ref => ref.substring(0, ref.lastIndexOf('/') + 1)).toSet
        }

      try
        val found = (bases(relative), bases(routed), bases(inFolder))
        if found != (Set("./"), Set("/"), Set("/my-project/")) then fail(s"references start with $found")
        end if
      finally os.remove.all(assetsTempDir)
      end try
    }

    test("fullLinkModuleSplitStyle changes only fullLinkJS") {
      object build extends TestRootModule with ScalaJsRefreshModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def smallModulesFor = Seq("webapp")
        override def fullLinkModuleSplitStyle = Some(ModuleSplitStyle.FewestModules)
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        lazy val millDiscover = Discover[this.type]
      end build

      UnitTester(build, resourceFolder / "simple").scoped {
        eval =>
          def jsFiles(dir: os.Path) = os.list(dir).filter(_.ext == "js")
          val Right(fast) = eval(build.fastLinkJS).runtimeChecked
          val Right(full) = eval(build.fullLinkJS).runtimeChecked
          val fastCount = jsFiles(fast.value.dest.path).size
          val fullFiles = jsFiles(full.value.dest.path).map(_.last)
          if fastCount < 2 then fail(s"fastLinkJS should keep small modules, wrote $fastCount JS files")
          end if
          if fullFiles != Seq("main.js") then fail(s"fullLinkJS should be one module, wrote $fullFiles")
          end if
      }
    }
  }
end UserPageTests
