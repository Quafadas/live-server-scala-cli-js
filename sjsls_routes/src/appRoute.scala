package io.github.quafadas.sjsls

import org.http4s.Header
import org.http4s.HttpRoutes
import org.http4s.MediaType
import org.http4s.Request
import org.http4s.Response
import org.http4s.StaticFile
import org.http4s.Status
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.http4s.server.staticcontent.FileService
import org.http4s.server.staticcontent.fileService
import org.typelevel.ci.CIStringSyntax

import fs2.io.file.Files

import scribe.Scribe

import cats.data.Kleisli
import cats.data.OptionT
import cats.effect.kernel.Async
import cats.syntax.all.*

// A `.<hash>.` segment in the file name, e.g. `main.0123abcd.js`. The hash must mix letters and digits, so names like
// `photo.20240101.jpg` aren't mistaken for content-hashed (and so immutable) files. Checked by hand rather than with a
// lookahead regex, because Scala Native's RE2-based regex doesn't support lookaheads.
private def isHashSegment(s: String): Boolean =
  s.length >= 8 && s.forall(c => (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) && s.exists(_.isDigit) &&
    s.exists(_.isLetter)

/** Whether the last segment of `path` carries a content hash, so it can be served as immutable. */
private[sjsls] def isHashedFileName(path: String): Boolean =
  val segments = path.substring(path.lastIndexOf('/') + 1).split("\\.", -1)
  segments.slice(1, segments.length - 1).exists(isHashSegment)
end isHashedFileName

private[sjsls] def cacheHeaders[F[_]](key: String)(resp: Response[F]): Response[F] =
  if isHashedFileName(key) then resp.putHeaders(Header.Raw(ci"Cache-Control", "public, max-age=31536000, immutable"))
  else resp.putHeaders(Header.Raw(ci"Cache-Control", "no-cache, must-revalidate"))

/** A script, WASM or source map at the root, where the linker's output is served. */
private[sjsls] def isAppFile[F[_]](req: Request[F]): Boolean =
  req.uri.path.segments match
    case Vector(file) => List(".js", ".wasm", ".map").exists(file.decoded().endsWith)
    case _            => false

/** Serves the linker output in `stringPath`. Leaves files it doesn't have to the routes after it. */
def appRoute[F[_]: Files](stringPath: String)(using f: Async[F]): HttpRoutes[F] = Kleisli {
  req =>
    if req.method == GET && isAppFile(req) then
      val key = req.uri.path.renderString
      StaticFile.fromPath(fs2.io.file.Path(stringPath) / key, Some(req)).map(cacheHeaders(key))
    else OptionT.none
}

/** Serves the linker output which `lookup` finds by name. Leaves files it doesn't have to the routes after it. */
def appRouteInMemory[F[_]](lookup: String => Option[Array[Byte]])(using
    f: Async[F],
    logger: Scribe[F]
): HttpRoutes[F] =
  def contentTypeFor(ext: String): `Content-Type` =
    MediaType.forExtension(ext).fold(`Content-Type`(MediaType.application.`octet-stream`))(m => `Content-Type`(m))

  Kleisli {
    req =>
      if req.method == GET && isAppFile(req) then
        val key = req.uri.path.renderString.stripPrefix("/")
        val ext = key.substring(key.lastIndexOf('.') + 1)
        lookup(key) match
          case Some(bytes) =>
            val resp = cacheHeaders(key)(Response[F](Status.Ok).withEntity(bytes).withContentType(contentTypeFor(ext)))
            OptionT.liftF(
              logger
                .debug(s"[appRouteInMemory] HIT  '$key' ${bytes.length} bytes hashed=${isHashedFileName(key)}")
                .as(resp)
            )
          case None => OptionT(logger.debug(s"[appRouteInMemory] MISS '$key'").as(None))
        end match
      else OptionT.none
  }
end appRouteInMemory

def fileRoute[F[_]: Async](stringPath: String) = fileService[F](FileService.Config(stringPath))

def spaRoute[F[_]: Async](stringPath: String) = HttpRoutes.of[F] {
  case req @ GET -> _ =>
    StaticFile.fromPath(fs2.io.file.Path(stringPath), Some(req)).getOrElseF(Async[F].pure(Response[F](Status.NotFound)))
}
