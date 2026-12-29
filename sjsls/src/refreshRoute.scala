package io.github.quafadas.sjsls

import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.duration.DurationInt

import org.http4s.HttpRoutes
import org.http4s.Request
import org.http4s.ServerSentEvent
import org.http4s.dsl.io.*

import fs2.concurrent.Topic

import scribe.Scribe

import cats.effect.IO
import cats.effect.kernel.Ref

import _root_.io.circe.syntax.EncoderOps

def refreshRoutes(
    refreshTopic: Topic[IO, Unit],
    assetRefreshTopic: Topic[IO, String],
    buildTool: BuildTool,
    stringPath: fs2.io.file.Path,
    mr: Ref[IO, Map[String, String]],
    logger: Scribe[IO],
    inMemoryFiles: Option[ConcurrentHashMap[String, Array[Byte]]] = None,
    pageBuild: Option[PageBuild] = None
) = HttpRoutes.of[IO] {

  /** Whether the page says which build it was served from, and there has been another since. */
  def isOutOfDate(req: Request[IO]): IO[Boolean] =
    (req.uri.query.params.get("build"), pageBuild) match
      case (Some(served), Some(build)) => build.current.map(_ != served)
      case _                           => IO.pure(false)

  val keepAlive = fs2.Stream.fixedRate[IO](10.seconds).as(KeepAlive())

  // Subscribe before checking whether the page is out of date, so that no build can fall between the two
  def refresh(req: Request[IO]) = fs2
    .Stream
    .resource(refreshTopic.subscribeAwait(10))
    .flatMap(events => fs2.Stream.eval(isOutOfDate(req)).filter(identity).as(()) ++ events)
    .evalTap(_ => logger.debug("[refreshRoute] raw event received from refreshTopic (pre-debounce)"))

  val assetRefresh = assetRefreshTopic
    .subscribe(10)
    .map(AssetRefresh(_))
    .evalTap(s => logger.debug(s"[assetRefreshRoute] raw event received from assetRefreshTopic (pre-debounce) $s"))

  buildTool match
    case _: NoBuildTool =>
      case req @ GET -> Root / "refresh" / "v1" / "sse" =>
        Ok(
          keepAlive
            .merge(
              refresh(req)
                .evalTap(
                  _ =>
                    // A different tool is responsible for linking, so we hash the files "on the fly" when an update is requested
                    logger.debug("Updating Map Ref") >>
                      (inMemoryFiles match
                        case Some(files) =>
                          logger.debug(
                            s"[refreshRoute] Updating from IN-MEMORY files. count=${files.size()} keys=${scala
                                .jdk
                                .CollectionConverters
                                .SetHasAsScala(files.keySet())
                                .asScala
                                .mkString(", ")}"
                          ) >> updateMapRefFromMemory(files, mr)(logger)
                        case None => updateMapRef(stringPath, mr)(logger))
                )
                .as(PageRefresh())
            )
            .merge(assetRefresh)
            .evalTap(msg => logger.debug(s"Publishing refresh event: $msg"))
            .map(msg => ServerSentEvent(Some(msg.asJson.noSpaces)))
        )
    case _ =>
      case req @ GET -> Root / "refresh" / "v1" / "sse" =>
        Ok(
          keepAlive
            .merge(refresh(req).as(PageRefresh()))
            .merge(assetRefresh)
            .map(msg => ServerSentEvent(Some(msg.asJson.noSpaces)))
        )
  end match
}
