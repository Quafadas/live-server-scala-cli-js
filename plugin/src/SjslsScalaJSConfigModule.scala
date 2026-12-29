package mill.scalajslib.config

import org.scalajs.linker.interface as sjs

import mill.*
import mill.api.Task.Simple
import mill.scalajslib.api

/** The parts of the plugin that need Mill's `private[scalajslib]` linker API, which is why this lives in Mill's
  * package.
  *
  *   - [[fullLinkModuleSplitStyle]] lets `fullLinkJS` split modules differently from `fastLinkJS`.
  *   - `fullLinkJS` always writes to disk, even with a `customLinkerOutputDir`.
  *   - Every link first checks that `mill-libs-scalajslib-config-1` on the build classpath matches the running Mill,
  *     and fails with the fix if it doesn't, rather than with a `NoSuchMethodError` from inside the linker.
  *   - `fastLinkJS` runs once in each new Mill process, even when its inputs haven't changed: see [[linkerSession]].
  */
trait SjslsScalaJSConfigModule extends ScalaJSConfigModule:

  /** Module split style for `fullLinkJS` only, e.g. `Some(ModuleSplitStyle.FewestModules)` for a release built as one
    * module while dev links keep [[moduleSplitStyle]]. `None` (the default) uses [[moduleSplitStyle]] for both.
    */
  def fullLinkModuleSplitStyle: Simple[Option[api.ModuleSplitStyle]] = Task(None)

  /** Different in each Mill process, and an input of `fastLinkJS`, so that the first `fastLinkJS` in a process links
    * rather than reusing the result cached on disk.
    *
    * The linker is incremental, but its state lives in memory. When a new process (e.g. `mill -w serve`) restores
    * `fastLinkJS` from the cache, the linker has no state, and the first edit relinks every module from scratch: the
    * cost moves to the start, where it is paid once, before anyone is waiting on a reload. An in-memory linker output
    * (see `InMemoryFastLinkHashScalaJSModule`) is also empty in a new process, so without this the app's modules aren't
    * served until the first edit.
    */
  def linkerSession: T[String] = Task.Input(SjslsScalaJSConfigModule.processId)

  override protected def linkTask(isFullLinkJS: Boolean, forceOutJs: Boolean): Task[api.Report] =
    val checked = Task.Anon(SjslsScalaJSConfigModule.checkConfigVersion())
    if isFullLinkJS then
      Task.Anon {
        checked()
        val base = scalaJSConfig().fullOptimized
        val config = fullLinkModuleSplitStyle().fold(base)(s => base.withModuleSplitStyle(toSjs(s)))
        // Not `linkJs`, which writes to `customLinkerOutputDir` when there is one. Mill keeps this task's result between
        // processes, so its files must be in `Task.dest`: a link that only exists in memory is gone in the next process,
        // and a release built from it would have no JS in it.
        worker
          .ScalaJSConfigWorkerExternalModule
          .scalaJSWorker()
          .rawLink(
            toolsClasspath = scalaJSToolsClasspath(),
            runClasspath = runClasspath(),
            dest = Left(Task.dest.toIO),
            moduleInitializers = moduleInitializers(),
            forceOutJs = forceOutJs,
            testBridgeInit = false,
            importMap = scalaJSImportMap(),
            config = config
          )
          .map {
            linked =>
              val modules = linked
                .publicModules
                .map(m => api.Report.Module(m.moduleID, m.jsFileName, m.sourceMapName, moduleKind()))
              api.Report(modules, PathRef(Task.dest))
          }
      }
    else
      val linked = super.linkTask(isFullLinkJS, forceOutJs)
      Task.Anon {
        checked()
        linkerSession()
        linked()
      }
    end if
  end linkTask

  private def toSjs(style: api.ModuleSplitStyle): sjs.ModuleSplitStyle = style match
    case api.ModuleSplitStyle.FewestModules              => sjs.ModuleSplitStyle.FewestModules
    case api.ModuleSplitStyle.SmallestModules            => sjs.ModuleSplitStyle.SmallestModules
    case api.ModuleSplitStyle.SmallModulesFor(packages*) => sjs.ModuleSplitStyle.SmallModulesFor(packages.toList)

end SjslsScalaJSConfigModule

object SjslsScalaJSConfigModule:

  /** Identifies this Mill process: the build's classes, and so this value, are loaded once per process. */
  val processId: String = java.util.UUID.randomUUID().toString

  /** The version of `mill-libs-scalajslib-config-1` on the classpath, read from its jar's file name as Maven and
    * coursier lay it out (`mill-libs-scalajslib-config-1_3-<version>.jar`); `None`, and no check, when it can't be
    * told. The jar carries no version inside it.
    */
  def configVersion: Option[String] =
    val jarName = """.*/mill-libs-scalajslib-config-1_3-([^/]+)\.jar!/.*""".r
    Option(classOf[ScalaJSConfigModule].getResource("ScalaJSConfigModule.class"))
      .map(_.toString)
      .collect {
        case jarName(version) => version
      }
  end configVersion

  /** Mill's linker worker calls into `mill-libs-scalajslib-config-1`, so the two must come from the same Mill release.
    * Mill doesn't put that library on the build classpath itself: the plugin brings the version it was built against,
    * and a build on any other Mill has to ask for its own.
    */
  def checkConfigVersion(): Unit =
    val running = mill.util.BuildInfo.millVersion
    configVersion
      .filter(_ != running)
      .foreach {
        config =>
          throw new Exception(
            s"""mill-libs-scalajslib-config-1 $config is on the build classpath, but this is Mill $running. They must be
             |the same version, or linking fails. Add this line to the `//| mvnDeps:` header of build.mill:
             |  - com.lihaoyi::mill-libs-scalajslib-config-1:$$MILL_VERSION""".stripMargin
          )
      }
  end checkConfigVersion
end SjslsScalaJSConfigModule
