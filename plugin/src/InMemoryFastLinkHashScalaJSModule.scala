package io.github.quafadas.sjsls

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

import scala.jdk.CollectionConverters.*

import org.scalajs.linker.interface.OutputDirectory

import mill.*
import mill.api.Task.Simple
import mill.api.TaskCtx.Log
import mill.scalajslib.api
import mill.scalajslib.api.ModuleKind
import mill.scalajslib.api.Report
import mill.scalajslib.config.LinkerOutputDigest
import mill.scalajslib.config.SjslsScalaJSConfigModule

/** A Mill module trait that adds content hashing to Scala.js linked output, using an in-memory linker output directory.
  *
  * Mix this trait into a `ScalaJSModule` to produce JS (or WASM) files whose names include a SHA-256 content hash, e.g.
  * `main.a1b2c3d4.js`. Internal references between modules are automatically rewritten to use the hashed names,
  * enabling long-lived HTTP caching with automatic cache busting on content changes.
  *
  * When `scalaJSExperimentalUseWebAssembly` is enabled, `fullLinkJS` additionally runs `wasm-opt` on the emitted
  * `.wasm` binary before computing the content hash, so the stored hash always reflects the production-optimised
  * artifact. Override [[wasmOptFlags]] to customise the optimisation level. The `-all` flag is mandatory for Scala.js
  * WASM output — `wasm-opt` must be present on `$$PATH`.
  *
  * @example
  *   {{{
  * object app extends ScalaJSModule with InMemoryFastLinkHashScalaJSModule {
  *   def scalaVersion   = "3.3.6"
  *   def scalaJSVersion = "1.19.0"
  * }
  *   }}}
  *
  * Running `mill app.fastLinkJS` (or `fullLinkJS`) will produce hashed files in the task output directory, e.g.
  * `out/app/fastLinkJS.dest/main.a1b2c3d4.js`.
  */
trait InMemoryFastLinkHashScalaJSModule
    extends FileBasedContentHashScalaJSModule
    with SjslsScalaJSConfigModule
    with LinkerOutputDigest:
  val inMemoryOutputDirectory: MemOutputDirectory = MemOutputDirectory()
  val hashedOutputFiles: ConcurrentHashMap[String, Array[Byte]] = new ConcurrentHashMap()

  override def customLinkerOutputDir: Option[OutputDirectory] =
    Some(inMemoryOutputDirectory)
  end customLinkerOutputDir

  /** The linker output lives in memory, where Mill can't see it. Without this digest the link task's result never
    * changes, so Mill would skip `fastLinkJS`, `fullLinkJS` and everything after them on every build but the first.
    */
  override protected def linkerOutputDigest: Option[String] =
    val digest = MessageDigest.getInstance("SHA-256")
    inMemoryOutputDirectory
      .fileNames()
      .sorted
      .foreach {
        name =>
          digest.update(name.getBytes("UTF-8"))
          inMemoryOutputDirectory.content(name).foreach(digest.update)
      }
    Some(digest.digest().map("%02x".format(_)).mkString)
  end linkerOutputDigest

  override def moduleKind: Simple[ModuleKind] = ModuleKind.ESModule

  /** */
  def processWasm(report: Report)(using logCtx: Log): Report =

    val allFiles = inMemoryOutputDirectory.fileNames()
    val wasmFiles = allFiles.filter(_.endsWith(".wasm"))
    val digest = MessageDigest.getInstance("SHA-256")

    val jsRenames = wasmFiles.map {
      name =>
        val buf = inMemoryOutputDirectory.content(name).get
        val bytes = new Array[Byte](buf.remaining())
        buf.get(bytes)
        val hash = digest.digest(bytes).take(8).map("%02x".format(_)).mkString
        val baseName = name.stripSuffix(".wasm")
        val hashedName = s"$baseName.$hash.wasm"
        (name, hashedName, bytes)
    }

    jsRenames.foreach {
      case (origName, hashedName, bytes) =>
        inMemoryOutputDirectory.remove(origName)
        inMemoryOutputDirectory.put(hashedName, ByteBuffer.wrap(bytes))
    }

    val renameMap = jsRenames.map { case (orig, hashed, _) => orig -> hashed }.toMap

    // Patch wasm references in JS loader files so they point to the hashed wasm filename.
    inMemoryOutputDirectory
      .fileNames()
      .filter(_.endsWith(".js"))
      .foreach {
        jsName =>
          val buf = inMemoryOutputDirectory.content(jsName).get
          val bytes = new Array[Byte](buf.remaining())
          buf.get(bytes)
          val patched = FileBasedContentHashScalaJSModule.rewriteJsReferences(new String(bytes, "UTF-8"), renameMap)
          inMemoryOutputDirectory.remove(jsName)
          inMemoryOutputDirectory.put(jsName, ByteBuffer.wrap(patched.getBytes("UTF-8")))
      }

    val updatedModules = report
      .publicModules
      .map {
        m =>
          renameMap.get(m.jsFileName) match
            case Some(hashed) =>
              Report.Module(
                moduleID = m.moduleID,
                jsFileName = hashed,
                sourceMapName = m.sourceMapName,
                moduleKind = m.moduleKind
              )
            case None => m
      }
    Task
      .log
      .debug(s"Renamed WASM files: ${jsRenames.map { case (orig, hashed, _) => s"$orig -> $hashed" }.mkString(", ")}")
    api.Report(updatedModules, report.dest)
  end processWasm

  override def fullLinkJS: Simple[Report] = Task {
    val report = super[SjslsScalaJSConfigModule].fullLinkJS()
    val tmpDir = os.temp.dir(deleteOnExit = false)
    try
      Task.log.debug(s"Full link JS: dumping in-memory files to $tmpDir")
      for f <- inMemoryOutputDirectory.fileNames() do os.write.over(tmpDir / f, inMemoryOutputDirectory.content(f).get)
      end for

      val syntheticReport = Report(report.publicModules, PathRef(tmpDir))
      val minify = scalaJSMinify()
      val sourceMap = scalaJSSourceMap()

      if scalaJSExperimentalUseWebAssembly() then
        FileBasedContentHashScalaJSModule.processWasmFullLink(
          syntheticReport,
          Task.dest,
          wasmOptFlags(),
          minify,
          sourceMap
        )
      else if minify then
        FileBasedContentHashScalaJSModule.processTerserFullLink(
          syntheticReport,
          Task.dest,
          terserConfig().path,
          sourceMap
        )
      else FileBasedContentHashScalaJSModule.applyContentHash(syntheticReport, Task.dest)
      end if
    finally os.remove.all(tmpDir)
    end try
  }

  /** Avoids disk IO by keeping everything in memory.
    */
  override def fastLinkJS = Task {
    val report = super.fastLinkJS()

    def linkedFiles(): Map[String, Array[Byte]] =
      inMemoryOutputDirectory
        .fileNames()
        .map {
          name =>
            val buf = inMemoryOutputDirectory.content(name).get
            val bytes = new Array[Byte](buf.remaining())
            buf.get(bytes)
            name -> bytes
        }
        .toMap

    // The live server reads hashedOutputFiles while we update it. Add the new files before dropping stale ones, so
    // requests never see an empty map.
    def publish(files: Map[String, Array[Byte]]): Unit =
      hashedOutputFiles.putAll(files.asJava)
      hashedOutputFiles.keySet.retainAll(files.keySet.asJava)
    end publish

    if scalaJSExperimentalUseWebAssembly() then
      val wasmReport = processWasm(report)
      val files = linkedFiles()
      Task.log.debug(s"In-memory files for hashedOutputFiles: ${files.keys.mkString(", ")}")
      publish(files)
      wasmReport
    else
      // Hash each JS module on its own content; the generated index.html carries an import map from the original
      // module names to the hashed ones (see `bodyHtmlFromReport`), so imports between modules are left as-is.
      val hashed =
        ContentHasher.hashWithImportMap(linkedFiles(), FileBasedContentHashScalaJSModule.sanitiseHashedBaseName)
      publish(hashed.files)
      os.write
        .over(Task.dest / InMemoryFastLinkHashScalaJSModule.importMapFile, upickle.default.write(hashed.importMap))

      val updatedModules = report
        .publicModules
        .map {
          m =>
            Report.Module(
              moduleID = m.moduleID,
              jsFileName = hashed.importMap.getOrElse(m.jsFileName, m.jsFileName),
              sourceMapName =
                m.sourceMapName.map(sm => hashed.importMap.get(sm.stripSuffix(".map")).fold(sm)(_ + ".map")),
              moduleKind = m.moduleKind
            )
        }

      api.Report(updatedModules, PathRef(Task.dest))
    end if
  }

end InMemoryFastLinkHashScalaJSModule

object InMemoryFastLinkHashScalaJSModule:
  /** Written alongside `fastLinkJS` output: a JSON object of original -> content-hashed JS module names. */
  val importMapFile = "importmap.json"
end InMemoryFastLinkHashScalaJSModule
