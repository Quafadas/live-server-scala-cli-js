package io.github.quafadas.sjsls
import org.http4s
import org.http4s.HttpRoutes
import org.http4s.Request
import org.http4s.Response
import org.http4s.StaticFile
import org.http4s.dsl.io.*
import org.http4s.server.Router

import cats.Monad
import cats.data.Kleisli
import cats.data.OptionT
import cats.effect.IO
import cats.syntax.all.*

/** This is a helper function which would allow you to construct a Router which mimics the behaviour of the "live
  * server".
  *
  * The idea is that you .combineK() with the other routes in your backend. These routes mimic the routing behaviour of
  * the live server - i.e. make the frontend work - but without any messy middleware. This should provide a transparent
  * pathway to deployment. The routes have the following preference order;
  *
  *   - appRoutes
  *   - SPA
  *   - staticAssetRoutes
  *
  * A script, WASM or source map at the root which the appRoutes don't have can be a static asset, such as a service
  * worker. It is never a client side route, so if it isn't there either it is not found.
  *
  * @param clientSpaRoutes
  *   \- The frontend will be served below this route. It will normally return your index.html. For example, if you
  *   provide "spa" here, then all these requests; "/spa", "/spa/", "/spa/something", "/spa/something?query=string" will
  *   all return index.html.
  *
  * The browser relies on this behaviour to enable client side routing. Typically then, this parameter is something like
  *
  * Option(("ui", spaRoute[IO]("path/to/index.html")))
  *
  * @param staticAssetRoutes
  *   This will serve any static assets you have, at the root of the app. Typically, this is a simple http4s
  *   fileService. The fileRoute helper makes this simpler.
  *
  * e.g. ```fileRoute[IO]("path/to/static/assets")``` where that path includes something like `index.html` and
  * `main.css`.
  *
  * @param appRoutes
  *   This serves the javascript you have, at the root of the app. The entrpoint will normall be "main.js". Typically,
  *   this will be the output of your bundler. There is a helper function in the app.routes.scala.
  *
  * e.g. ```appRoute[IO]("path/to/javascript")```
  *
  * Where that path includes something like `main.js` and `main.js.map`. Usually, the outcome of the scala js linker.
  *
  * @param f
  * @return
  */
def frontendRoutes[F[_]](
    clientSpaRoutes: Option[(String, HttpRoutes[F])],
    staticAssetRoutes: Option[(HttpRoutes[F])],
    appRoutes: Option[HttpRoutes[F]]
)(using f: Monad[F]): HttpRoutes[F] =

  val spaRoutes2: HttpRoutes[F] = clientSpaRoutes.fold(HttpRoutes.empty[F]) {
    s =>
      val spa = Router(s)
      Kleisli(req => if isAppFile(req) then OptionT.none else spa(req))
  }
  val staticAssetRoutes2: HttpRoutes[F] = staticAssetRoutes.getOrElse(HttpRoutes.empty[F])
  val appRoutes2: HttpRoutes[F] = appRoutes.getOrElse(HttpRoutes.empty[F])

  appRoutes2.combineK(spaRoutes2).combineK(staticAssetRoutes2)

end frontendRoutes

/** File extensions [[defaultFrontendRoutes]] serves from the classpath, unless told otherwise. */
val frontendExtensions: Set[String] =
  val app = "js mjs wasm map html css less webmanifest"
  val images = "svg png jpg jpeg gif webp avif ico"
  val fonts = "woff woff2 ttf otf eot"
  val media = "mp3 mp4 webm"
  List(app, images, fonts, media).flatMap(_.split(' ')).toSet
end frontendExtensions

/** Serves a frontend which is packaged at the root of the classpath, as the deployment docs describe.
  *
  * The rest of your backend is on the classpath too: its configuration, its classes. So only files with an extension in
  * `extensions` are served.
  *
  * Files with a content hash in their name are cached by the browser for good. It checks for a new version of anything
  * else, including `index.html`, before using it again.
  *
  * @param spaPrefix
  *   \- configure the route you want the SPA to be served under
  * @param extensions
  *   the file extensions to serve. Add to the default with e.g. `frontendExtensions + "json"`, or give your own set to
  *   serve less. Every file on the classpath with one of these extensions is public, including those of your backend
  *   and its dependencies.
  * @return
  */
def defaultFrontendRoutes(spaPrefix: String = "ui", extensions: Set[String] = frontendExtensions) =
  val served = extensions.map(_.stripPrefix(".").toLowerCase)
  val resources = org.http4s.server.staticcontent.resourceServiceBuilder[IO]("").toRoutes
  val frontendJs = Kleisli {
    (req: Request[IO]) =>
      val file = req.uri.path.segments.lastOption.fold("")(_.decoded())
      val extension = file.drop(file.lastIndexOf('.') + 1).toLowerCase
      if file.contains('.') && served.contains(extension) then resources(req).map(cacheHeaders(file))
      else OptionT.none[IO, Response[IO]]
      end if
  }
  val serveIndexHtmlBelowSpaPrefix = HttpRoutes.of[IO] {
    case req @ GET -> _ =>
      StaticFile.fromResource("index.html", req.some).map(cacheHeaders("index.html")).getOrElseF(NotFound())
  }
  frontendRoutes(
    Some(spaPrefix, serveIndexHtmlBelowSpaPrefix),
    None,
    Some(frontendJs)
  )
end defaultFrontendRoutes
