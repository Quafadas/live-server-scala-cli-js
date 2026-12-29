package io.github.quafadas.sjsls

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import fs2.*
import fs2.concurrent.Topic
import fs2.io.Watcher
import fs2.io.Watcher.Event
import fs2.io.Watcher.Event.Created
import fs2.io.Watcher.Event.Deleted
import fs2.io.Watcher.Event.Modified
import fs2.io.Watcher.Event.NonStandard
import fs2.io.Watcher.Event.Overflow
import fs2.io.file.Files
import fs2.io.file.Path

import scribe.Scribe

import cats.effect.*
import cats.syntax.all.*

def staticWatcher(
    refreshTopic: Topic[IO, Unit],
    assetRefreshTopic: Topic[IO, String],
    staticDir: fs2.io.file.Path
)(
    logger: Scribe[IO]
): ResourceIO[IO[OutcomeIO[Unit]]] =
  val nioPath = staticDir.toNioPath

  def refreshAsset(path: java.nio.file.Path, op: String): IO[Unit] =
    for
      _ <- logger.trace(s"$path was $op ")
      _ <- fs2
        .io
        .file
        .Files[IO]
        .isRegularFile(Path(path.toString()))
        .map(b => b && !path.toString().endsWith(".less")) // don't force a refrseh if we're editing a .less file
        .ifM(
          if path.toString().endsWith(".css") then
            logger.debug(s"[staticWatcher] publishing to assetRefreshTopic — CSS file $op: $path") >>
              assetRefreshTopic.publish1(path.getFileName().toString()).void
          else
            logger.debug(s"[staticWatcher] publishing to refreshTopic — file $op: $path") >> refreshTopic.publish1(())
          ,
          logger.trace(s"[staticWatcher] skipping refresh for $path (not a regular file, or .less)")
        )
    yield ()

  fs2
    .Stream
    .resource(Watcher.default[IO].evalTap(_.watch(nioPath)))
    .flatMap {
      _.events(500.millis)
        .evalTap {
          (e: Event) =>
            e match
              case Created(path, count) =>
                refreshAsset(path, "modified")
              case Deleted(path, count) =>
                logger.trace(s"$path was deleted, not requesting refresh")
              case Modified(path, count) =>
                refreshAsset(path, "modified")
              case Overflow(count)                         => logger.trace("overflow")
              case NonStandard(event, registeredDirectory) => logger.trace("non-standard")

        }
    }
    .compile
    .drain
    .background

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

private def fileWatcher(
    stringPath: fs2.io.file.Path,
    mr: Ref[IO, Map[String, String]],
    linkingTopic: Topic[IO, Unit],
    refreshTopic: Topic[IO, Unit],
    inMemoryFiles: Option[ConcurrentHashMap[String, Array[Byte]]] = None
)(logger: Scribe[IO]): ResourceIO[Unit] =
  linkingTopic
    .subscribe(10)
    .evalMap {
      _ =>
        val update =
          logger.debug("[fileWatcher] linkingTopic fired — updating hash map then publishing to refreshTopic") >>
            (inMemoryFiles match
              case Some(files) =>
                logger.debug("[fileWatcher] Rebuilding in-memory content-hashed files from disk") >>
                  ContentHasher
                    .buildInMemoryHashedFiles(stringPath)(logger)
                    .flatMap {
                      hashed =>
                        // Add the new files before dropping stale ones, so requests never see an empty map
                        IO {
                          files.putAll(hashed.files.asJava)
                          files.keySet.retainAll(hashed.files.keySet.asJava)
                        } >> mr.set(hashed.importMap)
                    }
              case None =>
                updateMapRef(stringPath, mr)(logger)) >>
            logger.debug("[fileWatcher] hash map updated — publishing to refreshTopic") >>
            refreshTopic.publish1(()).void
        // The build tool can still be moving files around. Carry on: an error here would end the stream, and with it live
        // reload for the rest of the session.
        update.handleErrorWith(
          e =>
            logger.error(s"[fileWatcher] couldn't read the build output in $stringPath, waiting for the next build: $e")
        )
    }
    .compile
    .drain
    .background
    .void
end fileWatcher

/** Publishes to `linkingTopic` when something else has built the app into `outDir`. A build writes many files, so this
  * waits until they have stopped changing.
  */
private[sjsls] def outDirWatcher(outDir: Path, linkingTopic: Topic[IO, Unit])(logger: Scribe[IO]): ResourceIO[Unit] =
  Watcher
    .default[IO]
    .evalTap(_.watch(outDir.toNioPath))
    .flatMap(
      _.events(100.millis)
        .debounce(300.millis)
        .evalMap(e => logger.debug(s"[outDirWatcher] build output changed: $e") >> linkingTopic.publish1(()))
        .compile
        .drain
        .background
        .void
    )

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
