package io.github.quafadas.sjsls

import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.implicits.*

import cats.effect.IO

import munit.CatsEffectSuite

/** The frontend shares the classpath with the backend, whose files must stay private. */
class DefaultFrontendRoutesSuite extends CatsEffectSuite:

  private def status(path: String, extraExtensions: Set[String] = Set.empty): IO[Status] =
    defaultFrontendRoutes("ui", extraExtensions).orNotFound(Request[IO](uri = Uri.unsafeFromString(path))).map(_.status)

  // Both are on the test classpath
  private val script = "/META-INF/resources/webjars/less/4.6.3/dist/less.min.js"
  private val clazz = "/io/github/quafadas/sjsls/HttpProxy.class"

  test("web files are served") {
    assertIO(status(script), Status.Ok)
  }

  test("other files on the classpath are not") {
    assertIO(status(clazz), Status.NotFound) >>
      assertIO(status("/META-INF/MANIFEST.MF"), Status.NotFound) >>
      assertIO(status(s"/x.js/..$clazz"), Status.NotFound) >>
      assertIO(status(s"$clazz/"), Status.NotFound) >>
      assertIO(status(s"$clazz%2F.js").map(_.isSuccess), false)
  }

  test("unless their extension is asked for") {
    assertIO(status(clazz, Set(".class")), Status.Ok)
  }
end DefaultFrontendRoutesSuite
