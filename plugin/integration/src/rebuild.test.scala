package io.github.quafadas.sjsls

import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import mill.api.Discover
import mill.api.Task.Simple
import mill.testkit.TestRootModule
import mill.testkit.UnitTester
import mill.util.TokenReaders.*
import mill.javalib.DepSyntax
import mill.scalajslib.api.ModuleSplitStyle
import utest.*

/** A second build, after a source edit, must reach the server and the browser.
  *
  * The linker writes into memory, which Mill can't see. If the link task's result doesn't reflect that output, Mill
  * treats everything after the link as cached, and the server keeps serving the first build.
  */
object RebuildTests extends TestSuite:

  private val resourceFolder = os.Path(sys.env("MILL_TEST_RESOURCE_DIR"))

  private def fail(msg: String): Nothing = throw new java.lang.AssertionError(msg)

  /** Change the text the `simple` app renders, from "Hello " to "Bye ". */
  private def editSource(moduleDir: os.Path): Unit =
    val src = moduleDir / "src" / "hi.scala"
    val before = os.read(src)
    val after = before.replace("s\"Hello \"", "s\"Bye \"")
    if after == before then fail(s"$src doesn't contain the text this test edits")
    end if
    os.write.over(src, after)
  end editSource

  private def importMapOf(html: String): Map[String, String] =
    val json = """<script type="importmap">(.*?)</script>"""
      .r
      .findFirstMatchIn(html)
      .getOrElse(fail(s"no import map in index.html:\n$html"))
      .group(1)
    val parsed = upickle.default.read[Map[String, Map[String, String]]](json)
    parsed("imports")
  end importMapOf

  def tests: Tests = Tests {
    test("ScalaJsWebAppModule serves the new code, a new import map and a page refresh after a source edit") {
      object build extends TestRootModule with ScalaJsWebAppModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def moduleSplitStyle: Simple[ModuleSplitStyle] = ModuleSplitStyle.SmallModulesFor("webapp")
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        lazy val millDiscover = Discover[this.type]
      end build

      UnitTester(build, resourceFolder / "simple").scoped {
        eval =>
          def siteHtml(): String =
            val Right(result) = eval(build.siteGen).runtimeChecked
            os.read(os.Path(result.value._1) / "index.html")
          end siteHtml

          def servedJs(): Map[String, String] =
            build
              .hashedOutputFiles
              .asScala
              .collect { case (name, bytes) if name.endsWith(".js") => name -> new String(bytes, "UTF-8") }
              .toMap

          val firstHtml = siteHtml()
          if !servedJs().values.exists(_.contains("Hello ")) then fail("the first build doesn't serve the app's text")
          end if

          // Count the page refreshes the second build sends to connected browsers.
          val refreshes = new AtomicInteger(0)
          val (events, unsubscribe) = build.updateServer.subscribeAwait(10).allocated.unsafeRunSync()
          val stopCounting = events.evalMap(_ => IO(refreshes.incrementAndGet())).compile.drain.unsafeRunCancelable()

          try
            editSource(build.moduleDir)
            val secondHtml = siteHtml()
            val served = servedJs()

            if !served.values.exists(_.contains("Bye ")) then
              fail("after the edit the server still doesn't serve the new code")
            end if
            if served.values.exists(_.contains("Hello ")) then
              fail("after the edit the server still serves the old code")
            end if

            val firstMap = importMapOf(firstHtml)
            val secondMap = importMapOf(secondHtml)
            if secondMap == firstMap then fail(s"index.html kept the first build's import map: $firstMap")
            end if
            secondMap
              .values
              .map(_.stripPrefix("/"))
              .foreach {
                target =>
                  if !served.contains(target) then
                    fail(s"import map points at $target, which isn't served. Served: ${served.keys.mkString(", ")}")
              }

            val deadline = System.nanoTime() + 5_000_000_000L
            while refreshes.get() == 0 && System.nanoTime() < deadline do Thread.sleep(50)
            end while
            if refreshes.get() == 0 then fail("the second build didn't send a page refresh")
            end if
          finally
            stopCounting()
            unsubscribe.unsafeRunSync()
          end try
      }
    }

    test("editing index.html or an asset refreshes the page, editing a stylesheet doesn't") {
      val assetsTempDir = os.temp.dir()
      os.write(assetsTempDir / "index.html", "<html><head><title>one</title></head><body></body></html>")
      os.write(assetsTempDir / "data.json", "1")
      os.write(assetsTempDir / "style.css", "body {}")
      os.write(assetsTempDir / "old.svg", "<svg/>")

      object build extends TestRootModule with ScalaJsWebAppModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        override def assetsDir = assetsTempDir
        lazy val millDiscover = Discover[this.type]
      end build

      try
        UnitTester(build, resourceFolder / "simple").scoped {
          eval =>
            val Right(_) = eval(build.siteGen).runtimeChecked
            val (events, unsubscribe) = build.updateServer.subscribeAwaitUnbounded.allocated.unsafeRunSync()
            val refreshes = new AtomicInteger(0)
            val stopCounting = events.evalMap(_ => IO(refreshes.incrementAndGet())).compile.drain.unsafeRunCancelable()

            /** How many page refreshes building the site again sends. */
            def refreshesAfter(edit: => Unit): Int =
              val before = refreshes.get()
              edit
              val Right(_) = eval(build.siteGen).runtimeChecked
              Thread.sleep(500)
              refreshes.get() - before
            end refreshesAfter

            try
              val none = refreshesAfter(())
              val css = refreshesAfter(os.write.over(assetsTempDir / "style.css", "body { color: red }"))
              val page = refreshesAfter(
                os.write.over(assetsTempDir / "index.html", "<html><head><title>two</title></head><body></body></html>")
              )
              val asset = refreshesAfter(os.write.over(assetsTempDir / "data.json", "2"))
              val removed = refreshesAfter(os.remove(assetsTempDir / "old.svg"))
              if (none, css, page, asset, removed) != (0, 0, 1, 1, 1) then
                fail(
                  s"refreshes after no edit: $none, stylesheet: $css, index.html: $page, other asset: $asset, " +
                    s"removed asset: $removed"
                )
              end if

              val Right(site) = eval(build.siteGen).runtimeChecked
              val siteDir = os.Path(site.value._1)
              val files = os.walk(siteDir).map(_.subRelativeTo(siteDir).toString).toSet
              if files != Set("index.html", "data.json", "style.css") then fail(s"the site has $files")
              end if
              if os.read(siteDir / "data.json") != "2" || !os.read(siteDir / "index.html").contains("two") then
                fail("the site should have the edited files")
              end if

              // An edit to the code leaves the assets where they are
              os.write.over(siteDir / "data.json", "the copy")
              editSource(build.moduleDir)
              val Right(_) = eval(build.siteGen).runtimeChecked
              if os.read(siteDir / "data.json") != "the copy" then fail("the assets were copied again")
              end if
            finally
              stopCounting()
              unsubscribe.unsafeRunSync()
            end try
        }
      finally os.remove.all(assetsTempDir)
      end try
    }

    test("the generated page loads its LESS before less.js, and is told when any LESS file changes") {
      val assetsTempDir = os.temp.dir()
      os.write(assetsTempDir / "index.less", "@import \"colours.less\";")
      os.write(assetsTempDir / "colours.less", "body { color: red }")

      object build extends TestRootModule with ScalaJsWebAppModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        override def assetsDir = assetsTempDir
        lazy val millDiscover = Discover[this.type]
      end build

      try
        UnitTester(build, resourceFolder / "simple").scoped {
          eval =>
            val Right(site) = eval(build.siteGen).runtimeChecked
            val html = os.read(os.Path(site.value._1) / "index.html")
            val (link, script) = (html.indexOf("stylesheet/less"), html.indexOf(lessScriptUrl))
            if link < 0 || script < link then fail(s"less.js only finds the stylesheets before it:\n$html")
            end if

            val told = new java.util.concurrent.ConcurrentLinkedQueue[String]()
            val (events, unsubscribe) = build.updateAsset.subscribeAwaitUnbounded.allocated.unsafeRunSync()
            val stop = events.evalMap(p => IO(told.add(p))).compile.drain.unsafeRunCancelable()
            try
              os.write.over(assetsTempDir / "colours.less", "body { color: blue }")
              val Right(_) = eval(build.siteGen).runtimeChecked
              Thread.sleep(500)
              if told.asScala.toSet != Set("index.less", "colours.less") then fail(s"told about $told")
              end if
            finally
              stop()
              unsubscribe.unsafeRunSync()
            end try
        }
      finally os.remove.all(assetsTempDir)
      end try
    }

    test("assembleSite reflects a source edit") {
      object build extends TestRootModule with ScalaJsWebAppModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def moduleSplitStyle: Simple[ModuleSplitStyle] = ModuleSplitStyle.SmallModulesFor("webapp")
        // Keep the app's text readable in the output, and don't depend on terser being installed
        override def scalaJSMinify = false
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        lazy val millDiscover = Discover[this.type]
      end build

      UnitTester(build, resourceFolder / "simple").scoped {
        eval =>
          def siteJs(): Seq[String] =
            val Right(result) = eval(build.assembleSite).runtimeChecked
            os.list(result.value.path).filter(_.ext == "js").map(os.read(_))
          end siteJs

          if !siteJs().exists(_.contains("Hello ")) then fail("the first site doesn't contain the app's text")
          end if

          editSource(build.moduleDir)
          val js = siteJs()
          if !js.exists(_.contains("Bye ")) then fail("after the edit the site still doesn't contain the new code")
          end if
          if js.exists(_.contains("Hello ")) then fail("after the edit the site still contains the old code")
          end if
      }
    }

    test("a release doesn't depend on output held in memory by an earlier process") {
      object build extends TestRootModule with InMemoryFastLinkHashScalaJSModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion
        override def scalaJSMinify = false
        override def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
        lazy val millDiscover = Discover[this.type]
      end build

      UnitTester(build, resourceFolder / "simple").scoped {
        eval =>
          def releaseFiles(): Set[String] =
            val Right(result) = eval(build.fullLinkJS).runtimeChecked
            os.list(result.value.dest.path).map(_.last).toSet
          end releaseFiles

          val Right(_) = eval(build.fastLinkJS).runtimeChecked
          val devFiles = build
            .inMemoryOutputDirectory
            .fileNames()
            .map(n => n -> build.inMemoryOutputDirectory.content(n))
          val first = releaseFiles()
          if !first.exists(_.endsWith(".js")) then fail(s"no JS in the release: $first")
          end if
          if devFiles != build
              .inMemoryOutputDirectory
              .fileNames()
              .map(n => n -> build.inMemoryOutputDirectory.content(n))
          then fail("the release link changed the dev server's files")
          end if

          // What a new process sees when the link is cached but hashing it isn't, e.g. because terser failed last time
          build.inMemoryOutputDirectory.fileNames().foreach(build.inMemoryOutputDirectory.remove)
          os.remove(eval.outPath / "fullLinkJS.json")
          val second = releaseFiles()
          if second != first then fail(s"the same release should have the same files. First: $first, then: $second")
          end if
      }
    }
  }
end RebuildTests
