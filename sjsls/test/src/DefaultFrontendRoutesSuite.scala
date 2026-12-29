package io.github.quafadas.sjsls

import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.implicits.*

import cats.effect.IO

import munit.CatsEffectSuite

/** The frontend shares the classpath with the backend, whose files must stay private. */
class DefaultFrontendRoutesSuite extends CatsEffectSuite:

  private def status(path: String, extensions: Set[String] = frontendExtensions): IO[Status] =
    defaultFrontendRoutes("ui", extensions).orNotFound(Request[IO](uri = Uri.unsafeFromString(path))).map(_.status)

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

  test("the extensions can be added to, or replaced") {
    assertIO(status(clazz, frontendExtensions + ".class"), Status.Ok) >>
      assertIO(status(script, frontendExtensions + ".class"), Status.Ok) >>
      assertIO(status(script, Set("css")), Status.NotFound)
  }
end DefaultFrontendRoutesSuite
