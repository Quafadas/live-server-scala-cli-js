package io.github.quafadas.sjsls

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import fs2.concurrent.Topic
import fs2.io.file.Files
import fs2.io.file.Path

import scribe.Scribe

import cats.effect.*
import cats.syntax.all.*

/** Tells browsers about changes in a directory of static files. A changed stylesheet is swapped into the page; anything
  * else reloads it, once for files which change together.
  *
  * LESS is ignored, as `less.watch()` in the page looks for changes itself.
  *
  * @param onlyStyles
  *   ignore everything but stylesheets
  */
def staticWatcher(
    refreshTopic: Topic[IO, Unit],
    assetRefreshTopic: Topic[IO, String],
    staticDir: fs2.io.file.Path,
    onlyStyles: Boolean = false
)(
    logger: Scribe[IO]
): ResourceIO[Unit] =
  watchDirectory(staticDir, quiet = 100.millis) {
    changed =>
      val (styles, others) = changed.toList.map(_.getFileName.toString).partition(_.endsWith(".css"))
      val reload = !onlyStyles && others.exists(!_.endsWith(".less"))
      logger.debug(s"[staticWatcher] changed in $staticDir: ${changed.mkString(", ")}") >>
        styles.distinct.traverse_(assetRefreshTopic.publish1) >>
        refreshTopic.publish1(()).whenA(reload)
  }(logger)

end staticWatcher

val formatter = DateTimeFormatter.RFC_1123_DATE_TIME

def httpCacheFormat(zdt: ZonedDateTime): String =
  formatter.format(zdt)

def updateMapRef(stringPath: fs2.io.file.Path, mr: Ref[IO, Map[String, String]])(logger: Scribe[IO]) =
  Files[IO]
    .walk(stringPath)
    .evalFilter(Files[IO].isRegularFile)
    .parEvalMap(maxConcurrent = 8)(path => fileHash(path).map(path -> _))
    .evalTap {
      case (path, hash) =>
        logger.debug(s"File $path has hash $hash")
    }
    .compile
    .toVector
    .flatMap(
      vector =>
        val newMap = vector
          .view
          .map(
            (path, hash) =>
              val relativizedPath = stringPath.relativize(path).toString
              relativizedPath -> hash
          )
          .toMap
        logger.trace(s"Updated hashes $newMap") *> mr.set(newMap)
    )

/** Reads the linker output in `outDir` again, and replaces `files` (see [[ContentHasher.buildInMemoryHashedFiles]]) and
  * the module names in `mr` with the result.
  */
private[sjsls] def rebuildInMemoryFiles(
    outDir: Path,
    files: ConcurrentHashMap[String, Array[Byte]],
    mr: Ref[IO, Map[String, String]]
)(logger: Scribe[IO]): IO[Unit] =
  ContentHasher
    .buildInMemoryHashedFiles(outDir)(logger)
    .flatMap {
      hashed =>
        // Add the new files before dropping stale ones, so requests never see an empty map
        IO {
          files.putAll(hashed.files.asJava)
          files.keySet.retainAll(hashed.files.keySet.asJava)
        } >> mr.set(hashed.importMap)
    }

/** After every build, brings what we know about its output up to date with `update`, and only then tells browsers. */
private[sjsls] def refreshAfterBuild(
    update: IO[Unit],
    builtTopic: Topic[IO, Unit],
    refreshTopic: Topic[IO, Unit]
)(logger: Scribe[IO]): ResourceIO[Unit] =
  builtTopic
    .subscribeAwait(10)
    .flatMap(
      _.evalMap {
          _ =>
            val refresh = logger.debug("[refreshAfterBuild] new build, updating the file hashes") >>
              update >>
              logger.debug("[refreshAfterBuild] file hashes updated, refreshing browsers") >>
              refreshTopic.publish1(()).void
            // The build tool can still be moving files around. Carry on: an error here would end the stream, and with it
            // live reload for the rest of the session.
            refresh.handleErrorWith(
              e => logger.error(s"[refreshAfterBuild] couldn't read the build output, waiting for the next build: $e")
            )
        }
        .compile
        .drain
        .background
        .void
    )
end refreshAfterBuild

/** Publishes to `builtTopic` when something else has built the app into `outDir`. */
private[sjsls] def outDirWatcher(outDir: Path, builtTopic: Topic[IO, Unit])(logger: Scribe[IO]): ResourceIO[Unit] =
  watchDirectory(outDir, quiet = 300.millis)(
    changed => logger.debug(s"[outDirWatcher] ${changed.size} files built") >> builtTopic.publish1(()).void
  )(logger)

def updateMapRefFromMemory(
    files: ConcurrentHashMap[String, Array[Byte]],
    mr: Ref[IO, Map[String, String]]
)(logger: Scribe[IO]): IO[Unit] =
  IO {
    files
      .entrySet()
      .asScala
      .iterator
      .map {
        entry =>
          val name = entry.getKey
          val hash =
            if isHashedFileName(name) then name
            else
              val md = java.security.MessageDigest.getInstance("MD5")
              md.digest(entry.getValue).map("%02x".format(_)).mkString
          name -> hash
      }
      .toMap
  }.flatMap(
    newMap =>
      logger.debug(
        s"[updateMapRefFromMemory] keys=${newMap.keys.mkString(", ")} hashes=${newMap.mkString(", ")}"
      ) *>
        logger.debug(s"Updated in-memory hashes $newMap") *> mr.set(newMap)
  )
