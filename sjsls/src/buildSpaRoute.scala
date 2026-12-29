package io.github.quafadas.sjsls
import java.time.ZonedDateTime

import org.http4s.HttpRoutes
import org.http4s.Response
import org.http4s.dsl.io.*
import org.http4s.scalatags.*

import scribe.Scribe

import cats.effect.IO
import cats.effect.kernel.Async
import cats.effect.kernel.Ref

/** This is expected to be hidden behind a route with the SPA prefix. It will serve the index.html file from all routes.
  *
  * @param indexOpts
  * @param modules
  * @param zdt
  * @param logger
  * @return
  */
def buildSpaRoute(
    indexOpts: Option[IndexHtmlConfig],
    modules: Ref[IO, Map[String, String]],
    zdt: ZonedDateTime,
    injectPreloads: Boolean,
    pageBuild: Option[PageBuild] = None
)(
    logger: Scribe[IO]
)(using
    Async[IO]
) =
  indexOpts match
    case None =>
      // Root / spaRoute
      StaticHtmlMiddleware(
        HttpRoutes.of[IO] {
          case req @ GET -> _ =>
            vanillaTemplate(false, modules, injectPreloads, false, Some("/main.js"), None, pageBuild).map: html =>
              Response[IO]().withEntity(html)

        },
        false,
        zdt
      )(logger)

    case Some(IndexHtmlConfig.StylesOnly(dir, styleFile)) =>
      val isLess = styleFile.endsWith(".less")
      StaticHtmlMiddleware(
        HttpRoutes.of[IO] {
          case GET -> _ =>
            vanillaTemplate(
              isLess,
              modules,
              injectPreloads,
              isLess,
              Some("/main.js"),
              if isLess then None else Some(s"/$styleFile"),
              pageBuild
            ).map: html =>
              Response[IO]().withEntity(html)
        },
        isLess,
        zdt
      )(logger)

    case Some(IndexHtmlConfig.IndexHtmlPath(dir)) =>
      // Served as `/` is. The import map in this page changes on every link, and the template's mtime doesn't, so
      // validating against the template would 304 a reload onto the previous build's modules.
      HttpRoutes.of[IO] {
        case GET -> _ => serveIndexHtml(dir, modules, injectPreloads, pageBuild)
      }
end buildSpaRoute
