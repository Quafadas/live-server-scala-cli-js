package io.github.quafadas.sjsls

import com.monovore.decline.Command

import munit.FunSuite

class BuildToolOptSuite extends FunSuite:

  private def parse(args: String*) =
    Command("LiveServer", "test")(LiveServer.parseOpts).parse(args)

  private def errors(args: String*) = parse(args*).fold(_.errors, _ => Nil)

  test("scala-cli is the default build tool") {
    assert(parse().exists(_.buildTool.isInstanceOf[ScalaCli]))
    assert(parse("--build-tool", "none").exists(_.buildTool.isInstanceOf[NoBuildTool]))
  }

  test("--build-tool mill points to the Mill plugin") {
    assertEquals(errors("--build-tool", "mill"), List(CliOps.useMillPlugin))
  }

  test("--mill-module-name, which went with it, points there too") {
    assertEquals(errors("--mill-module-name", "frontend"), List(CliOps.useMillPlugin))
    assertEquals(errors("--build-tool", "mill", "--mill-module-name", "frontend").distinct, List(CliOps.useMillPlugin))
  }

  test("an unknown build tool is rejected") {
    assert(errors("--build-tool", "sbt").exists(_.contains("sbt")))
  }
end BuildToolOptSuite
