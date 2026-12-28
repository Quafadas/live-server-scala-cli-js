package io.github.quafadas.sjsls

import mill.testkit.IntegrationTester
import utest.*

/** Loads the published plugin into real Mill builds, the way users get it: from the `//| mvnDeps:` header, compiled by
  * Mill's own Scala and resolved together with Mill's own libraries.
  *
  * The other suites run the plugin in-process against the Mill this build uses, so they can't see a plugin that Mill
  * can't load (built with a newer Scala than Mill's) or one that drags its own Mill libraries onto the build classpath.
  *
  * Runs against the Mill this build uses, which needs nothing else, and each version in `SJSLS_EXTRA_MILL_VERSIONS`
  * (comma separated, default `1.4.2`), which need `mill-libs-scalajslib-config-1` at their own version.
  */
object MillPluginTests extends TestSuite:

  private def env(name: String) = sys
    .env
    .getOrElse(name, throw new Exception(s"$name is not set: see plugin.integration.forkEnv"))

  private val buildMillVersion = env("SJSLS_BUILD_MILL_VERSION")
  private val extraMillVersions =
    sys
      .env
      .getOrElse("SJSLS_EXTRA_MILL_VERSIONS", "1.4.2")
      .split(",")
      .map(_.trim)
      .filter(_.nonEmpty)
      .toSeq
      .filter(_ != buildMillVersion)

  private val resourceFolder = os.Path(sys.env("MILL_TEST_RESOURCE_DIR"))

  private val configPin = "com.lihaoyi::mill-libs-scalajslib-config-1:$MILL_VERSION"

  /** A one-module Scala.js app using the plugin, on `millVersion`, with `extraDeps` beside the plugin. */
  private def project(millVersion: String, extraDeps: Seq[String]): os.Path =
    val dir = os.temp.dir(os.pwd, prefix = s"project-$millVersion-")
    val deps = (env("SJSLS_PLUGIN_DEP") +: extraDeps).map(d => s"//| - $d").mkString("\n")
    os.write(
      dir / "build.mill",
      s"""//| mill-version: $millVersion
         |//| mill-jvm-version: system
         |//| mvnDeps:
         |$deps
         |package build
         |
         |import mill.*, scalalib.*, scalajslib.*
         |import io.github.quafadas.sjsls.ScalaJsWebAppModule
         |
         |object app extends ScalaJsWebAppModule:
         |  def scalaVersion = "${V2.scalaVersion}"
         |  def mvnDeps = Seq(mvn"com.raquo::laminar::${V2.laminarVersion}")
         |  override def smallModulesFor = Seq("webapp")
         |  override def scalaJSMinify = false
         |""".stripMargin
    )
    os.copy(resourceFolder / "simple" / "src", dir / "app" / "src", createFolders = true)
    dir
  end project

  private def tester(workspace: os.Path) =
    new IntegrationTester(
      daemonMode = false,
      workspaceSourcePath = workspace,
      millExecutable = os.Path(env("SJSLS_MILL_LAUNCHER")),
      baseWorkspacePath = os.temp.dir(os.pwd, prefix = "run-")
    )

  /** The repositories this build published the plugin to, then the usual ones. */
  private val repositoriesEnv = Map(
    "COURSIER_REPOSITORIES" -> (env("SJSLS_PLUGIN_REPOSITORIES") + "|ivy2Local|central")
  )

  /** Build and assemble the app; fail with Mill's output if either step fails. */
  private def assertBuilds(millVersion: String, extraDeps: Seq[String]): Unit =
    val t = tester(project(millVersion, extraDeps))
    try
      val siteGen = t.eval(("show", "app.siteGen"), env = repositoriesEnv)
      assert(siteGen.isSuccess || { println(siteGen.debugString); false })
      val site = t.eval(("show", "app.assembleSite"), env = repositoriesEnv)
      assert(site.isSuccess || { println(site.debugString); false })
      val siteDir = t.workspacePath / "out" / "app" / "assembleSite.dest"
      assert(os.exists(siteDir / "index.html"))
      assert(os.list(siteDir).exists(_.ext == "js"))
    finally t.close()
    end try
  end assertBuilds

  def tests: Tests = Tests {
    test("loads and links on the Mill this plugin is built with, with no other dependency") {
      assertBuilds(buildMillVersion, Nil)
    }

    test("loads and links on newer Mill versions, given their own mill-libs-scalajslib-config-1") {
      extraMillVersions.foreach(v => assertBuilds(v, Seq(configPin)))
    }

    test("on a newer Mill without its own mill-libs-scalajslib-config-1, linking fails and says how to fix it") {
      extraMillVersions.foreach {
        v =>
          val t = tester(project(v, Nil))
          try
            val res = t.eval(("show", "app.fastLinkJS"), env = repositoriesEnv)
            assert(!res.isSuccess)
            assert(res.err.contains(configPin) || { println(res.debugString); false })
          finally t.close()
          end try
      }
    }

    test("a new Mill process links fastLinkJS again, so the in-memory output and the linker's state are there") {
      val t = tester(project(buildMillVersion, Nil))
      try
        def link() =
          val res = t.eval(("show", "app.fastLinkJS"), env = repositoriesEnv, mergeErrIntoOut = true)
          assert(res.isSuccess || { println(res.debugString); false })
          res.out
        end link
        assert(link().contains("total modules"))
        val second = link()
        assert(second.contains("total modules") || { println(second); false })
      finally t.close()
      end try
    }
  }
end MillPluginTests
