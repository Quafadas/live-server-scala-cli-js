package io.github.quafadas.sjsls

import java.time.ZonedDateTime

import org.http4s.Header
import org.http4s.HttpRoutes
import org.http4s.Request
import org.http4s.Response
import org.http4s.StaticFile
import org.http4s.dsl.io.*
import org.http4s.server.Router
import org.http4s.server.staticcontent.FileService
import org.http4s.server.staticcontent.fileService

import fs2.text

import scribe.Scribe

import cats.data.Kleisli
import cats.effect.IO
import cats.effect.kernel.Ref
import cats.syntax.all.*

def staticAssetRoutes(
    indexOpts: Option[IndexHtmlConfig],
    modules: Ref[IO, Map[String, String]],
    zdt: ZonedDateTime,
    injectPreloads: Boolean,
    pageBuild: Option[PageBuild] = None
)(logger: Scribe[IO]): HttpRoutes[IO] =
  indexOpts match
    case None =>
      generatedIndexHtml(injectStyles = false, injectCssFile = None, modules, zdt, injectPreloads, pageBuild)(logger)

    case Some(IndexHtmlConfig.IndexHtmlPath(path)) =>
      HttpRoutes
        .of[IO] {
          // `/index.html` too, or the file service below would serve the template without this build's import map
          case GET -> Root                => serveIndexHtml(path, modules, injectPreloads, pageBuild)
          case GET -> Root / "index.html" => serveIndexHtml(path, modules, injectPreloads, pageBuild)
        }
        .combineK(
          StaticMiddleware(
            Router(
              "" -> fileService[IO](FileService.Config(path.toString()))
            ),
            fs2.io.file.Path(path.toString())
          )(logger)
        )

    case Some(IndexHtmlConfig.StylesOnly(stylesPath, styleFile)) =>
      val isLess = styleFile.endsWith(".less")
      NoCacheMiddleware(
        Router(
          "" -> fileService[IO](FileService.Config(stylesPath.toString()))
        )
      )(logger).combineK(
        generatedIndexHtml(
          injectStyles = isLess,
          injectCssFile = if isLess then None else Some(s"/$styleFile"),
          modules,
          zdt,
          injectPreloads,
          pageBuild
        )(logger)
      )

/** The user's index.html, with the current build's import map (and preloads) and id injected.
  *
  * Marked `no-store`: the body changes on every link while the template on disk doesn't, so a cached copy would point
  * the page at the previous build's content-hashed modules.
  */
def serveIndexHtml(
    from: fs2.io.file.Path,
    modules: Ref[IO, Map[String, String]],
    injectPreloads: Boolean,
    pageBuild: Option[PageBuild] = None
) =
  pageBuild.traverse(_.current).flatMap(serveIndexHtmlFor(from, modules, injectPreloads, _))

private def serveIndexHtmlFor(
    from: fs2.io.file.Path,
    modules: Ref[IO, Map[String, String]],
    injectPreloads: Boolean,
    buildId: Option[String]
) =
  StaticFile
    .fromPath[IO](from / "index.html")
    .getOrElseF(NotFound())
    .flatMap {
      f =>
        f.body
          .through(text.utf8.decode)
          .compile
          .string
          .flatMap {
            body =>
              for
                withPreloads <- if injectPreloads then (injectModulePreloads(modules, body)) else IO.pure(body)
                withImportMap <- injectImportMap(modules, withPreloads)
                str = buildId.fold(withImportMap)(id => insertAfterHeadOpen(withImportMap, PageBuild.meta(id)))
              yield
                val bytes = str.getBytes(java.nio.charset.StandardCharsets.UTF_8)
                Response[IO]()
                  .withEntity(bytes)
                  .putHeaders("Content-Type" -> "text/html; charset=utf-8", "Cache-Control" -> "no-store")

          }
    }
