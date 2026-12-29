package io.github.quafadas.sjsls

import scala.concurrent.duration.DurationInt

import org.http4s.HttpRoutes
import org.http4s.Request
import org.http4s.ServerSentEvent
import org.http4s.dsl.io.*

import fs2.concurrent.Topic

import scribe.Scribe

import cats.effect.IO

import _root_.io.circe.syntax.EncoderOps

def refreshRoutes(
    refreshTopic: Topic[IO, Unit],
    assetRefreshTopic: Topic[IO, String],
    logger: Scribe[IO],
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

  {
    case req @ GET -> Root / "refresh" / "v1" / "sse" =>
      Ok(
        keepAlive
          .merge(refresh(req).as(PageRefresh()))
          .merge(assetRefresh)
          .evalTap(msg => logger.debug(s"Publishing refresh event: $msg"))
          .map(msg => ServerSentEvent(Some(msg.asJson.noSpaces)))
      )
  }
}
