package mill.scalajslib.config

import mill.*
import mill.scalajslib.api

/** Every link first checks that `mill-libs-scalajslib-config-1` on the build classpath matches the running Mill, and
  * fails with the fix if it doesn't, rather than with a `NoSuchMethodError` from inside the linker.
  */
trait SjslsScalaJSConfigModule extends ScalaJSConfigModule:

  override protected def linkTask(isFullLinkJS: Boolean, forceOutJs: Boolean): Task[api.Report] =
    val checked = Task.Anon(SjslsScalaJSConfigModule.checkConfigVersion())
    val linked = super.linkTask(isFullLinkJS, forceOutJs)
    Task.Anon {
      checked()
      linked()
    }
  end linkTask

end SjslsScalaJSConfigModule

object SjslsScalaJSConfigModule:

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
