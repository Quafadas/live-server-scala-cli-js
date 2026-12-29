package io.github.quafadas.sjsls

import mill.api.Discover
import mill.api.Task.Simple
import mill.testkit.TestRootModule
import mill.testkit.UnitTester
import mill.util.TokenReaders.*
import mill.javalib.DepSyntax
import mill.scalajslib.api.ModuleSplitStyle
import utest.*
import io.github.quafadas.sjsls.FileBasedContentHashScalaJSModule

object BoidJsTests extends TestSuite:
  def tests: Tests = Tests {
    test("simple boid example emits content-hashed files with correct cross-module references") {
      object build extends TestRootModule with FileBasedContentHashScalaJSModule:
        override def scalaVersion: Simple[String] = V2.scalaVersion

        override def scalaJSExperimentalUseWebAssembly = true

        override def moduleSplitStyle: Simple[ModuleSplitStyle] = ModuleSplitStyle.FewestModules

        override def mvnDeps = Seq(
          mvn"org.scala-js::scalajs-dom::${V2.domVersion}",
          mvn"io.github.quafadas::vecxt::0.0.38"
        )

        lazy val millDiscover = Discover[this.type]
      end build

      val resourceFolder = os.Path(sys.env("MILL_TEST_RESOURCE_DIR"))

      UnitTester(build, resourceFolder / "boid space").scoped {
        eval =>
          val Right(resultC) = eval(build.compile).runtimeChecked

          val Right(result) = eval(build.fastLinkJS).runtimeChecked

          val Right(resultFull) = eval(build.fullLinkJS).runtimeChecked
      }
    }
  }
end BoidJsTests
