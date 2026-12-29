package io.github.quafadas.sjsls

import com.comcast.ip4s.Host
import com.comcast.ip4s.Port
import com.monovore.decline.Opts

import cats.syntax.option.*
import cats.syntax.validated.*

private[sjsls] object CliOps:
  val defaultWorkspaceRoot: String = sys.props.getOrElse("user.dir", ".")

  val logLevelOpt: Opts[String] = Opts
    .option[String]("log-level", help = "The log level. info, debug, error, trace)")
    .withDefault("info")
    .validate("Invalid log level") {
      case "info"  => true
      case "debug" => true
      case "error" => true
      case "warn"  => true
      case "trace" => true
      case _       => false
    }

  val openBrowserAtOpt =
    Opts
      .option[String](
        "browse-on-open-at",
        "A suffix to localhost where we'll open a browser window on server start - e.g. /ui/greatPage OR just `/` for root "
      )
      .withDefault("/")

  val baseDirOpt =
    Opts
      .option[String]("project-dir", "The fully qualified location of your project - e.g. c:/temp/helloScalaJS")
      .orNone

  val outDirOpt = Opts
    .option[String](
      "out-dir",
      "Where the compiled JS will be compiled to - e.g. c:/temp/helloScalaJS/.out. If no file is given, a temporary directory is created."
    )
    .orNone

  val portOpt = Opts
    .option[Int]("port", "The port you want to run the server on - e.g. 3000")
    .withDefault(3000)
    .validate("Port must be between 1 and 65535")(i => i > 0 && i <= 65535)
    .map(i => Port.fromInt(i).get)

  val hostOpt: Opts[Host] = Opts
    .option[String](
      "host",
      "The interface to bind the server to - e.g. 0.0.0.0 to make it reachable from your network. Default: localhost"
    )
    .withDefault("localhost")
    .mapValidated(h => Host.fromString(h).toValidNel(s"Invalid host: $h"))

  val proxyPortTargetOpt = Opts
    .option[Int]("proxy-target-port", "The port you want to forward api requests to - e.g. 8080")
    .orNone
    .validate("Proxy Port must be between 1 and 65535")(iOpt => iOpt.fold(true)(i => i > 0 && i <= 65535))
    .map(i => i.flatMap(Port.fromInt))

  val proxyPathMatchPrefixOpt = Opts
    .option[String]("proxy-prefix-path", "Match routes starting with this prefix - e.g. /api")
    .orNone

  val clientRoutingPrefixOpt = Opts
    .option[String](
      "client-routes-prefix",
      "Routes starting with this prefix  e.g. /app will return index.html. This enables client side routing via e.g. waypoint"
    )
    .orNone

  /** The CLI used to run Mill itself. The Mill plugin replaces that: it knows when a link has finished, rather than
    * having to recognise it in Mill's output.
    */
  val useMillPlugin: String =
    "sjsls no longer runs Mill for you. Use the sjsls Mill plugin instead, which serves and live reloads your app with " +
      "`mill -w yourModule.serve`: https://quafadas.github.io/live-server-scala-cli-js/plugin.html"

  val buildToolOpt: Opts[BuildTool] = Opts
    .option[String]("build-tool", "scala-cli, or none if something else builds your app. For Mill, use the Mill plugin")
    .withDefault("scala-cli")
    .mapValidated {
      case "scala-cli" => ScalaCli().validNel
      case "none"      => NoBuildTool().validNel
      case "mill"      => useMillPlugin.invalidNel
      case other       => s"Invalid build tool: $other. Use scala-cli or none".invalidNel
    }

  val injectPreloadsOpt = Opts
    .flag(
      "inject-preloads",
      "Whether or not to attempt injecting module preloads into the index.html, potentially speeds up page load, but may not work with all servers and or cause instability in the refresh process."
    )
    .orFalse

  val extraBuildArgsOpt: Opts[List[String]] = Opts
    .options[String](
      "extra-build-args",
      "Extra arguments to pass to the build tool"
    )
    .orEmpty

  val stylesDirOpt: Opts[Option[String]] = Opts
    .option[String](
      "styles-dir",
      "A fully qualified path to your styles directory with LESS files in - e.g. c:/temp/helloScalaJS/styles"
    )
    .orNone

  val indexHtmlTemplateOpt: Opts[Option[String]] = Opts
    .option[String](
      "path-to-index-html",
      "a path to a directory which contains index.html. The entire directory will be served as static assets"
    )
    .orNone

  val preventBrowserOpenOpt = Opts
    .flag(
      "prevent-browser-open",
      "prevent the browser from opening on server start"
    )
    .orFalse

  /** Gone, along with `--build-tool mill`. Still recognised, so that an old command says what to do instead. */
  val millModuleNameOpt: Opts[Unit] = Opts
    .option[String]("mill-module-name", "No longer supported. Use the Mill plugin")
    .mapValidated(_ => useMillPlugin.invalidNel[Unit])
    .withDefault(())

  val buildToolInvocation: Opts[Option[String]] = Opts
    .option[String](
      "build-tool-invocation",
      "This string will be passed to an fs2 process which invokes the build tool. By default it's 'scala-cli', " +
        "which is assumed to be on the path"
    )
    .orNone

  /** Dezombify is on by default; the flag opts out. */
  val dezombifyOpt: Opts[Boolean] = Opts
    .flag(
      "no-dezombify",
      "Don't attempt to kill processes already using the specified port on startup. By default, they are killed."
    )
    .orFalse
    .map(!_)

  val logFileOpt: Opts[Option[String]] = Opts
    .option[String](
      "log-file",
      "Write server logs to this file path instead of (or in addition to) the console. Useful when running under Mill watch mode where stdout/stderr is managed per-task."
    )
    .orNone

  val workspaceRootOpt: Opts[Option[String]] = Opts
    .option[String](
      "workspace-root",
      "Absolute path to the project source root for Chrome DevTools automatic workspace folder integration. Defaults to the project directory (--project-dir, or the current working directory). Pass `none` to disable."
    )
    .orNone

  val workspaceUuidOpt: Opts[Option[String]] = Opts
    .option[String](
      "workspace-uuid",
      "UUID to use in the Chrome DevTools workspace descriptor. If omitted a random UUID is generated at startup and reused for the lifetime of this CLI session."
    )
    .orNone

  val initOpt: Opts[String] = Opts.option[String](
    "init",
    "Scaffold a new ScalaJS starter project in a subfolder with the given name, then exit."
  )
end CliOps
