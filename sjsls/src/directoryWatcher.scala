package io.github.quafadas.sjsls

import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files as NioFiles
import java.nio.file.Path as NioPath
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

import scala.collection.mutable
import scala.concurrent.duration.*

import fs2.io.file.Path

import scribe.Scribe

import cats.effect.IO
import cats.effect.ResourceIO
import cats.syntax.all.*

private type Snapshot = Map[NioPath, (Long, Long)]

/** Every file in `dir` and below it, with its modification time and size. Empty when there is no such directory. */
private def snapshot(dir: Path): IO[Snapshot] = IO.blocking {
  val files = mutable.Map.empty[NioPath, (Long, Long)]
  val visitor = new SimpleFileVisitor[NioPath]:
    override def visitFile(file: NioPath, attrs: BasicFileAttributes): FileVisitResult =
      files(file) = (attrs.lastModifiedTime.to(java.util.concurrent.TimeUnit.NANOSECONDS), attrs.size)
      FileVisitResult.CONTINUE
    end visitFile
    // Files and directories can disappear while we are looking
    override def visitFileFailed(file: NioPath, e: IOException): FileVisitResult = FileVisitResult.CONTINUE
    override def postVisitDirectory(dir: NioPath, e: IOException): FileVisitResult = FileVisitResult.CONTINUE
  end visitor
  NioFiles.walkFileTree(dir.toNioPath, java.util.EnumSet.of(FileVisitOption.FOLLOW_LINKS), Int.MaxValue, visitor)
  files.toMap
}

/** Calls `react` with the files which were added to or changed in `dir`, or below it. Changes which come together, such
  * as those of one build, are reported together: once nothing has changed for `quiet`, or after two seconds.
  *
  * This looks at the directory a few times a second. Java's `WatchService` isn't an option: it doesn't exist on Scala
  * Native, takes seconds to notice a change on macOS, and goes silent when `dir` itself is deleted and made again,
  * which is what some build tools do on every build.
  */
private[sjsls] def watchDirectory(dir: Path, quiet: FiniteDuration)(
    react: Set[NioPath] => IO[Unit]
)(logger: Scribe[IO]): ResourceIO[Unit] =
  val interval = 100.millis

  /** @param pending
    *   the changes to report, and how long ago the first and the last of them were seen
    */
  def loop(
      before: Snapshot,
      pending: Set[NioPath],
      first: FiniteDuration,
      last: FiniteDuration,
      pause: FiniteDuration
  ): IO[Unit] =
    IO.sleep(pause) >> snapshot(dir)
      .timed
      .flatMap {
        (took, now) =>
          // Spend at most a tenth of the time looking, however large the directory
          val nextPause = interval.max(took * 9)
          val elapsed = pause + took
          val changed = pending ++ now.collect { case (file, state) if !before.get(file).contains(state) => file }
          val sinceFirst = if pending.isEmpty then Duration.Zero else first + elapsed
          val sinceLast = if now != before then Duration.Zero else last + elapsed
          if changed.nonEmpty && (sinceLast >= quiet || sinceFirst >= 2.seconds) then
            val present = changed.filter(now.contains)
            react(present)
              .whenA(present.nonEmpty)
              .handleErrorWith(e => logger.error(s"[watchDirectory] couldn't handle changes in $dir: $e")) >>
              loop(now, Set.empty, Duration.Zero, Duration.Zero, nextPause)
          else loop(now, changed, sinceFirst, sinceLast, nextPause)
          end if
      }

  snapshot(dir).toResource.flatMap(loop(_, Set.empty, Duration.Zero, Duration.Zero, interval).background.void)
end watchDirectory
