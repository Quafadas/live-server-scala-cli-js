package io.github.quafadas.sjsls

import scala.concurrent.duration.*

import org.http4s.HttpRoutes
import org.http4s.Request
import org.http4s.Uri
import org.http4s.implicits.*

import fs2.concurrent.Topic
import fs2.io.file.Files

import cats.effect.IO
import cats.effect.Ref
import cats.effect.Resource

import munit.CatsEffectSuite

/** A build that lands after a page was served, but before the page listens for refreshes, must still reach it. */
class PageBuildSuite extends CatsEffectSuite:

  given Files[IO] = Files.forAsync[IO]

  private case class Server(app: HttpRoutes[IO], refresh: Topic[IO, Unit], build: PageBuild):
    /** The build id in the page at `uri`. */
    def pageId(uri: Uri): IO[String] =
      app(Request[IO](uri = uri))
        .value
        .flatMap(_.get.bodyText.compile.string)
        .map(
          html =>
            """<meta name="sjsls-build" content="([^"]+)">"""
              .r
              .findFirstMatchIn(html)
              .getOrElse(fail(s"no build id in $uri: $html"))
              .group(1)
        )

    /** Publish a refresh, and wait until it counts. */
    def rebuild: IO[Unit] =
      for
        before <- build.current
        _ <- refresh.publish1(())
        _ <- (IO.sleep(5.millis) >> build.current).iterateWhile(_ == before).timeout(5.seconds)
      yield ()

    /** Whether a browser which connects to `uri` is told to refresh, with nothing published after it connects. */
    def refreshedOnConnect(uri: Uri): IO[Boolean] =
      app(Request[IO](uri = uri))
        .value
        .flatMap(
          _.get.bodyText.filter(_.contains("PageRefresh")).head.interruptAfter(500.millis).compile.last.map(_.isDefined)
        )
  end Server

  private def server(index: Option[IndexHtmlConfig], buildTool: BuildTool): Resource[IO, Server] =
    for
      refresh <- Topic[IO, Unit].toResource
      assets <- Topic[IO, String].toResource
      modules <- Ref[IO].of(Map.empty[String, String]).toResource
      build <- PageBuild.track(refresh)
      dir <- Files[IO].tempDirectory
      app <- routes[IO](
        dir.toString,
        refresh,
        assets,
        index,
        HttpRoutes.empty[IO],
        modules,
        Some("/app"),
        false,
        buildTool,
        pageBuild = Some(build)
      )(scribe.cats[IO])
    yield Server(app, refresh, build)

  private def connect(id: String): Uri = uri"/refresh/v1/sse".withQueryParam("build", id)

  for (name, tool) <- List("scala-cli" -> ScalaCli(), "no build tool" -> NoBuildTool()) do
    test(s"$name: a page from before a build is refreshed when it connects, and the page after it isn't") {
      server(None, tool).use {
        s =>
          for
            stale <- s.pageId(uri"/")
            _ <- assertIO(s.refreshedOnConnect(connect(stale)), false, "nothing has been built since")
            _ <- s.rebuild
            _ <- assertIO(s.refreshedOnConnect(connect(stale)), true, "missed a build")
            fresh <- s.pageId(uri"/")
            _ <- assertIO(s.refreshedOnConnect(connect(fresh)), false, "a refreshed page must not refresh again")
          yield ()
      }
    }
  end for

  test("a page that doesn't say which build it is from is left alone") {
    server(None, ScalaCli()).use(s => s.rebuild >> assertIO(s.refreshedOnConnect(uri"/refresh/v1/sse"), false))
  }

  test("every page the server renders carries the id of the current build") {
    // Apart from the styles: an index.html among those is served as it is
    val stylesDir = Files[IO].tempDirectory
    val userPage = Files[IO]
      .tempDirectory
      .evalTap(
        d => IO.blocking(os.write(os.Path(d.toString) / "index.html", "<html><head></head><body></body></html>"))
      )
    userPage
      .both(stylesDir)
      .use {
        (dir, styles) =>
          List(None, Some(IndexHtmlConfig.StylesOnly(styles)), Some(IndexHtmlConfig.IndexHtmlPath(dir))).foldLeft(
            IO.unit
          ) {
            (acc, index) =>
              acc >> server(index, ScalaCli()).use {
                s =>
                  s.rebuild >> s
                    .build
                    .current
                    .flatMap {
                      id =>
                        assertIO(s.pageId(uri"/"), id) >> assertIO(s.pageId(uri"/index.html"), id) >>
                          assertIO(s.pageId(uri"/app/some/route"), id)
                    }
              }
          }
      }
  }
end PageBuildSuite
