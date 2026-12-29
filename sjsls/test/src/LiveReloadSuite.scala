package io.github.quafadas.sjsls

import java.net.ServerSocket

import scala.concurrent.duration.*

import org.http4s.HttpRoutes
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.implicits.*

import com.comcast.ip4s.Host
import com.comcast.ip4s.Port
import com.comcast.ip4s.host
import com.comcast.ip4s.ipv6
import com.comcast.ip4s.port

import fs2.concurrent.Topic
import fs2.io.file.Files
import fs2.io.file.Path

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.Ref
import cats.effect.Resource
import cats.syntax.all.*

import munit.CatsEffectSuite

/** Things that used to stop the browser from being told about a change, or from being opened in the right place. */
class LiveReloadSuite extends CatsEffectSuite:

  given Files[IO] = Files.forAsync[IO]

  private val logger = scribe.cats[IO]

  private def write(file: Path, content: String): IO[Unit] =
    IO.blocking(os.write.over(os.Path(file.absolute.toString), content))

  test("a build which can't be read doesn't stop the ones after it") {
    val setup = for
      dir <- Files[IO].tempDirectory
      linking <- Topic[IO, Unit].toResource
      refresh <- Topic[IO, Unit].toResource
      modules <- Ref[IO].of(Map.empty[String, String]).toResource
      refreshes <- refresh.subscribeAwait(10)
      out = dir / "out"
      _ <- refreshAfterBuild(updateMapRef(out, modules)(logger), linking, refresh)(logger)
    yield (out, linking, modules, refreshes)

    setup.use {
      (out, linking, modules, refreshes) =>
        for
          _ <- linking.publish1(()) // `out` doesn't exist yet
          _ <- Files[IO].createDirectory(out)
          _ <- write(out / "main.js", "1")
          _ <- linking.publish1(())
          _ <- refreshes.head.compile.drain.timeout(5.seconds)
          _ <- assertIO(modules.get.map(_.keySet), Set("main.js"))
        yield ()
    }
  }

  test("with no build tool, a build into --out-dir refreshes the page, but not for every file") {
    val setup = for
      out <- Files[IO].tempDirectory
      _ <- write(out / "main.js", "1").toResource
      config = LiveServerConfig(
        baseDir = None,
        outDir = Some(out.toString),
        port = port"3459",
        buildTool = NoBuildTool(),
        openBrowserAt = "/",
        preventBrowserOpen = true,
        dezombify = false
      )
      _ <- LiveServer.main(config)
      client <- EmberClientBuilder.default[IO].build
    yield (out, client)

    setup.use {
      (out, client) =>
        val build = (1 to 30).toList.traverse_(i => write(out / s"module$i.js", "2"))
        for
          refreshed <- Deferred[IO, Unit]
          refreshes <- client
            .stream(Request[IO](uri = uri"http://localhost:3459/refresh/v1/sse"))
            // Only build once the page is connected, however long that takes: it isn't told about earlier builds
            .flatMap(_.bodyText.concurrently(fs2.Stream.exec(IO.sleep(1.second) >> build)))
            .filter(_.contains("PageRefresh"))
            .evalTap(_ => refreshed.complete(()))
            .interruptWhen((refreshed.get >> IO.sleep(2.seconds)).attempt) // time for any more to arrive
            .compile
            .count
            .timeout(20.seconds)
        // Normally 1. A slow machine can pause between writes for long enough to look like the end of a build.
        yield assert(refreshes >= 1 && refreshes <= 10, s"$refreshes refreshes for one build of 30 files")
        end for
    }
  }

  test("a missing index.html is a 404") {
    val app = for
      dir <- Files[IO].tempDirectory
      refresh <- Topic[IO, Unit].toResource
      assets <- Topic[IO, String].toResource
      modules <- Ref[IO].of(Map.empty[String, String]).toResource
      app <- routes[IO](
        dir.toString,
        refresh,
        assets,
        Some(IndexHtmlConfig.IndexHtmlPath(dir)),
        HttpRoutes.empty[IO],
        modules,
        Some("/app"),
        false
      )(logger)
    yield app.orNotFound

    app.use {
      app =>
        def status(path: Uri) = app(Request[IO](uri = path)).map(_.status)
        assertIO(status(uri"/"), Status.NotFound) >> assertIO(status(uri"/app/orders"), Status.NotFound)
    }
  }

  test("the browser is opened where the server is listening") {
    def opened(host: Host) = browserUri(host, port"3000", "/ui").toString
    assertEquals(opened(host"localhost"), "http://localhost:3000/ui")
    assertEquals(opened(host"192.168.1.5"), "http://192.168.1.5:3000/ui")
    assertEquals(opened(host"0.0.0.0"), "http://localhost:3000/ui")
    assertEquals(opened(ipv6"::"), "http://localhost:3000/ui")
    assertEquals(opened(ipv6"::1"), "http://[::1]:3000/ui")
    assertEquals(browserUri(host"localhost", port"3000", "ui").toString, "http://localhost:3000/ui")
  }

  for tool <- List("lsof", "fuser") do
    test(s"what is listening on a port is found with $tool") {
      val found = os.proc("sh", "-c", s"command -v $tool").call(check = false).out.trim()
      assume(found.nonEmpty, s"$tool isn't installed")

      Resource
        .fromAutoCloseable(IO.blocking(new ServerSocket(0)))
        .both(Files[IO].tempDirectory)
        .use {
          (socket, bin) =>
            IO.blocking {
              os.symlink(os.Path(bin.toString) / tool, os.Path(found)) // a PATH with only this tool on it
              val command = listeningPids(Port.fromInt(socket.getLocalPort).get)
              val pids = os.proc("/bin/sh", "-c", command).call(env = Map("PATH" -> bin.toString)).out.lines()
              assertEquals(pids.map(_.trim.toLong), Vector(ProcessHandle.current().pid()))
            }
        }
    }
  end for

  private val external = LiveServerConfig(
    baseDir = None,
    port = port"3459",
    buildTool = NoBuildTool(),
    openBrowserAt = "/",
    preventBrowserOpen = true,
    dezombify = false
  )

  private val address = uri"http://localhost:3459"

  /** Runs a server with `config`, connects a page, and collects what it is told until a second after `edits`. */
  private def eventsDuring(config: LiveServerConfig)(edits: IO[Unit]): IO[List[String]] =
    LiveServer
      .main(config)
      .product(EmberClientBuilder.default[IO].build)
      .use {
        (_, client) =>
          Deferred[IO, Unit].flatMap {
            done =>
              client
                .stream(Request[IO](uri = address / "refresh" / "v1" / "sse"))
                .flatMap {
                  _.bodyText
                    .concurrently(
                      fs2.Stream.exec(IO.sleep(500.millis) >> edits >> IO.sleep(1.second) >> done.complete(()).void)
                    )
                }
                .interruptWhen(done.get.attempt)
                .filterNot(_.contains("KeepAlive"))
                .compile
                .toList
                .timeout(20.seconds)
          }
      }

  private val pause = IO.sleep(1500.millis)

  test("with no build tool, a build which deletes and makes --out-dir again still refreshes the page, every time") {
    Files[IO]
      .tempDirectory
      .use {
        dir =>
          val out = os.Path((dir / "out").toString)
          def build(i: Int) = IO.blocking {
            os.remove.all(out)
            os.write(out / "main.js", s"$i", createFolders = true)
          }
          build(0) >> eventsDuring(external.copy(outDir = Some(out.toString)))(
            (1 to 3).toList.traverse_(i => build(i) >> pause)
          )
      }
      .map(events => assertEquals(events.count(_.contains("PageRefresh")), 3, events))
  }

  test("changing many static files at once refreshes the page once, and stylesheets don't reload it") {
    Files[IO]
      .tempDirectory
      .use {
        dir =>
          val html = write(dir / "index.html", "<html><head></head></html>") >> write(dir / "style.css", "a {}")
          html >> eventsDuring(external.copy(indexHtmlTemplate = Some(dir.toString))) {
            (1 to 40).toList.traverse_(i => write(dir / s"$i.svg", "<svg/>")) >> pause >>
              write(dir / "style.css", "b { color: red }")
          }
      }
      .map {
        events =>
          assertEquals(events.map(_.contains("PageRefresh")), List(true, false), events)
          assert(events.last.contains("AssetRefresh") && events.last.contains("style.css"), events)
      }
  }

  test("an edit to the stylesheet in --styles-dir reaches the page") {
    Files[IO]
      .tempDirectory
      .use {
        dir =>
          write(dir / "index.css", "a {}") >> eventsDuring(external.copy(stylesDir = Some(dir.toString)))(
            write(dir / "index.css", "a { color: red }") >> write(dir / "notes.txt", "not a style")
          )
      }
      .map {
        events =>
          assertEquals(events.size, 1, events)
          assert(events.head.contains("AssetRefresh") && events.head.contains("index.css"), events)
      }
  }

  test("a script beside index.html is served, and one which is nowhere is a 404 even below the client routes") {
    val setup = for
      dir <- Files[IO].tempDirectory
      _ <- write(dir / "index.html", "<html><head></head></html>").toResource
      _ <- write(dir / "sw.js", "// service worker").toResource
      out <- Files[IO].tempDirectory
      _ <- write(out / "main.js", "// app").toResource
      _ <- LiveServer.main(
        external.copy(
          outDir = Some(out.toString),
          indexHtmlTemplate = Some(dir.toString),
          clientRoutingPrefix = Some("/")
        )
      )
      client <- EmberClientBuilder.default[IO].build
    yield client

    setup.use {
      client =>
        assertIO(client.expect[String](address / "sw.js"), "// service worker") >>
          assertIO(client.expect[String](address / "main.js"), "// app") >>
          assertIO(client.statusFromUri(address / "nope.js"), Status.NotFound)
    }
  }

  test("when something else builds the app, the hashes are up to date before anyone is told, or even listening") {
    val setup = for
      out <- Files[IO].tempDirectory
      _ <- write(out / "internal-a.js", "1").toResource
      refresh <- Topic[IO, Unit].toResource
      _ <- LiveServer.main(
        external.copy(outDir = Some(out.toString), customRefresh = Some(refresh), injectPreloads = true)
      )
      client <- EmberClientBuilder.default[IO].build
    yield (out, refresh, client)

    setup.use {
      (out, refresh, client) =>
        val hash = client.expect[String](address).map("internal-a.js\\?h=(\\w+)".r.findFirstMatchIn(_).map(_.group(1)))
        for
          before <- hash
          _ <- write(out / "internal-a.js", "2")
          _ <- refresh.publish1(())
          _ <- IO.sleep(500.millis)
          after <- hash
          expected <- fileHash(out / "internal-a.js")
        yield
          assertEquals(after, Some(expected))
          assertNotEquals(before, after)
        end for
    }
  }
end LiveReloadSuite
