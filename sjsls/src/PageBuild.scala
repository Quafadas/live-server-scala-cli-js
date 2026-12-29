package io.github.quafadas.sjsls

import fs2.concurrent.Topic

import cats.effect.IO
import cats.effect.kernel.Ref
import cats.effect.kernel.Resource

/** Which build a page was served from, so that a browser which missed a refresh can be told about it.
  *
  * Refreshes are only sent to browsers that are already listening. A build that lands after a page was served, but
  * before its script connects to `/refresh/v1/sse`, would otherwise go unnoticed: the page stays on the old build, or
  * blank if there wasn't one yet. So pages carry the id of the build they were served from (see [[PageBuild.meta]]) and
  * send it back when they connect, and are refreshed at once if it is no longer [[current]].
  */
final class PageBuild private (session: String, refreshes: Ref[IO, Long]):
  /** Read this before rendering a page. If a build lands in between, the page is refreshed once more than needed,
    * rather than once too few.
    */
  val current: IO[String] = refreshes.get.map(n => s"$session-$n")
end PageBuild

object PageBuild:
  /** Name of the `<meta>` tag which carries the id. The refresh script reads it. */
  val metaName = "sjsls-build"

  def meta(id: String): String = s"""<meta name="$metaName" content="$id">"""

  /** A new id for every refresh published to `refreshTopic`, for as long as the resource is in use. */
  def track(refreshTopic: Topic[IO, Unit]): Resource[IO, PageBuild] =
    for
      session <- IO(java.util.UUID.randomUUID().toString).toResource
      refreshes <- Ref[IO].of(0L).toResource
      events <- refreshTopic.subscribeAwaitUnbounded
      _ <- events.evalMap(_ => refreshes.update(_ + 1)).compile.drain.background
    yield PageBuild(session, refreshes)
end PageBuild
