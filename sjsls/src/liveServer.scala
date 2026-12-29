package io.github.quafadas.sjsls

import scala.concurrent.duration.*

import org.http4s.*
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Server

import com.comcast.ip4s.Host
import com.comcast.ip4s.IpAddress
import com.comcast.ip4s.Port
import com.monovore.decline.*
import com.monovore.decline.effect.*

import fs2.*
import fs2.concurrent.Topic
import fs2.io.file.*

import scribe.Level

import cats.effect.*
import cats.implicits.*

object LiveServer extends IOApp:
  private val logger = scribe.cats[IO]
  given filesInstance: Files[IO] = Files.forAsync[IO]

  import CliOps.*

  private val sessionUuid: String = java.util.UUID.randomUUID().toString

  private def buildServer(httpApp: HttpApp[IO], host: Host, port: Port) = EmberServerBuilder
    .default[IO]
    .withHttp2
    .withHost(host)
    .withPort(port)
    .withHttpApp(httpApp)
    .withShutdownTimeout(Duration.Zero)
    .build

  private[sjsls] def isLoopback(host: Host): Boolean = host match
    case ip: IpAddress => ip.isLoopback
    case other         =>
      other.toString.equalsIgnoreCase("localhost") ||
      IpAddress.fromString(other.toString).exists(_.isLoopback)

  // mapN tops out at 22 elements, so further options are attached in parseOpts
  private def coreOpts = (
    baseDirOpt,
    outDirOpt,
    portOpt,
    proxyPortTargetOpt,
    proxyPathMatchPrefixOpt,
    clientRoutingPrefixOpt,
    logLevelOpt,
    buildToolOpt,
    openBrowserAtOpt,
    preventBrowserOpenOpt,
    extraBuildArgsOpt <* millModuleNameOpt,
    stylesDirOpt,
    indexHtmlTemplateOpt,
    buildToolInvocation,
    injectPreloadsOpt,
    dezombifyOpt,
    logFileOpt,
    None.pure[Opts],
    None.pure[Opts],
    workspaceRootOpt,
    workspaceUuidOpt
  ).mapN {
    (
        baseDir,
        outDir,
        port,
        proxyPortTarget,
        proxyPathMatchPrefix,
        clientRoutingPrefix,
        logLevel,
        buildTool,
        openBrowserAt,
        preventBrowserOpen,
        extraBuildArgs,
        stylesDir,
        indexHtmlTemplate,
        buildToolInvocation,
        injectPreloads,
        dezombify,
        logFile,
        customRefresh,
        customAssetRefresh,
        workspaceRoot,
        workspaceUuid
    ) =>
      LiveServerConfig(
        baseDir,
        outDir,
        port,
        proxyPortTarget,
        proxyPathMatchPrefix,
        clientRoutingPrefix,
        logLevel,
        buildTool,
        openBrowserAt,
        preventBrowserOpen,
        extraBuildArgs,
        stylesDir,
        indexHtmlTemplate,
        buildToolInvocation,
        injectPreloads,
        dezombify,
        logFile,
        customRefresh,
        customAssetRefresh,
        workspaceRoot,
        workspaceUuid
      )
  }

  def parseOpts = coreOpts.product(hostOpt).map((lsc, host) => lsc.copy(host = host))

  def main(lsc: LiveServerConfig): Resource[IO, Server] =

    val level =
      Level.get(lsc.logLevel).getOrElse(throw IllegalArgumentException(s"Invalid log level: ${lsc.logLevel}"))
    val baseLogger = scribe.Logger.root.clearHandlers().clearModifiers()
    lsc
      .logFile
      .fold(baseLogger.withHandler(minimumLevel = Some(level))) {
        filePath =>
          baseLogger.withHandler(
            writer = fileLogWriter(filePath),
            minimumLevel = Some(level)
          )
      }
      .replace()

    val traceRequests = level.value <= Level.Trace.value

    val server = for
      _ <- logger.debug("[liveServer] Starting with configuration: " + lsc.toString).toResource

      _ <- Resource
        .pure[IO, Boolean](lsc.dezombify)
        .flatMap(
          if _ then
            scribe.cats[IO].info(s"[dezombify] Attempt to kill off process on port ${lsc.port}").toResource >>
              dezombify(lsc.port)
          else scribe.cats[IO].debug(s"[dezombify] Assuming port ${lsc.port} is free").toResource
        )
      fileToHashRef <- Ref[IO].of(Map.empty[String, String]).toResource
      refreshTopic <- lsc
        .customRefresh
        .fold(Topic[IO, Unit])(
          t =>
            scribe.cats[IO].debug("[refreshTopic] Custom refresh topic supplied — wrapping with debug tap") >>
              IO(t)
        )
        .toResource
      // Tap the refreshTopic so every publication is visible in the log regardless of source.
      _ <- refreshTopic
        .subscribe(Int.MaxValue)
        .evalTap(_ => scribe.cats[IO].debug("[refreshTopic] event published (source: any publisher)"))
        .compile
        .drain
        .background
        .void
      // What browsers listen to. When something else builds the app, any refresh can mean there is a new build, so the
      // hashes of its files are updated before the refresh is passed on. scala-cli tells us through linkingTopic.
      externalBuild = lsc.buildTool.isInstanceOf[NoBuildTool]
      browserTopic <- if externalBuild then Topic[IO, Unit].toResource else Resource.pure(refreshTopic)
      pageBuild <- PageBuild.track(browserTopic)
      assetRefreshTopic <- lsc
        .customAssetRefresh
        .fold(Topic[IO, String])(
          t =>
            scribe.cats[IO].debug("Custom asset refresh topic supplied") >>
              IO(t)
        )
        .toResource
      linkingTopic <- Topic[IO, Unit].toResource
      client <- EmberClientBuilder.default[IO].build
      baseDirPath <- lsc.baseDir.fold(Files[IO].currentWorkingDirectory.toResource)(toDirectoryPath)
      outDirPath <- lsc
        .outDir
        .fold {
          // If we arent' responsible for linking and the user has specified a location for index html, we're essentially serving a static site.
          (lsc.buildTool, lsc.indexHtmlTemplate) match
            case (_: NoBuildTool, Some(indexHtml)) => toDirectoryPath(indexHtml)
            case _                                 => Files[IO].tempDirectory
        }(toDirectoryPath)
      outDirString = outDirPath.show
      indexHtmlTemplatePath <- lsc.indexHtmlTemplate.traverse(toDirectoryPath)
      stylesDirPath <- lsc.stylesDir.traverse(toDirectoryPath)

      indexOpts <- (indexHtmlTemplatePath, stylesDirPath) match
        case (Some(html), None) =>
          val indexHtmlFile = html / "index.html"
          (for
            indexHtmlExists <- Files[IO].exists(indexHtmlFile)
            _ <- IO.raiseUnless(indexHtmlExists)(CliValidationError(s"index.html doesn't exist in $html"))
            indexHtmlIsAFile <- Files[IO].isRegularFile(indexHtmlFile)
            _ <- IO.raiseUnless(indexHtmlIsAFile)(CliValidationError(s"$indexHtmlFile is not a file"))
          yield IndexHtmlConfig.IndexHtmlPath(html).some).toResource
        case (None, Some(styles)) =>
          val indexLessFile = styles / "index.less"
          val indexCssFile = styles / "index.css"
          (for
            indexLessIsFile <- Files[IO].isRegularFile(indexLessFile)
            indexCssIsFile <- Files[IO].isRegularFile(indexCssFile)
            _ <- IO.raiseUnless(indexLessIsFile || indexCssIsFile)(
              CliValidationError(s"Neither index.less nor index.css exists as a regular file in $styles")
            )
            // index.less takes precedence over index.css when both are present
            styleFile = if indexLessIsFile then "index.less" else "index.css"
          yield IndexHtmlConfig.StylesOnly(styles, styleFile).some).toResource
        case (None, None) =>
          Resource.pure(Option.empty[IndexHtmlConfig])
        case (Some(_), Some(_)) =>
          Resource.raiseError[IO, Nothing, Throwable](
            CliValidationError("path-to-index-html and styles-dir can't be defined at the same time")
          )

      _ <- IO
        .whenA(lsc.proxyPortTarget.isDefined != lsc.proxyPathMatchPrefix.isDefined)(
          logger.warn("[liveServer] No proxy: it needs both a target port and a path prefix, and only one was given")
        )
        .toResource
      proxyConf2 <- proxyConf(lsc.proxyPortTarget, lsc.proxyPathMatchPrefix, anyHostName = !isLoopback(lsc.host))
      proxyRoutes: HttpRoutes[IO] = makeProxyRoutes(client, proxyConf2, traceRequests)(logger)

      // For ScalaCli mode, keep an in-memory content-hashed file map so that
      // internal JS modules are served with immutable cache headers and cache
      // busting happens automatically on each rebuild.  Files on disk are never
      // modified. Plugin-provided inMemoryFiles take priority.
      cliInMemoryFiles = Option.when(!externalBuild && lsc.inMemoryFiles.isEmpty)(
        java.util.concurrent.ConcurrentHashMap[String, Array[Byte]]()
      )
      effectiveInMemoryFiles = lsc.inMemoryFiles.orElse(cliInMemoryFiles)

      updateHashes = (cliInMemoryFiles, lsc.inMemoryFiles) match
        case (Some(files), _)    => rebuildInMemoryFiles(outDirPath, files, fileToHashRef)(logger)
        case (None, Some(files)) => updateMapRefFromMemory(files, fileToHashRef)(logger)
        case (None, None)        => updateMapRef(outDirPath, fileToHashRef)(logger)

      // Resolve the effective devtools workspace.
      // None      → default to baseDir (the project root passed in config)
      // Some("none") → caller explicitly opted out
      // Some(root)   → use the supplied path verbatim
      effectiveDevToolsWorkspace <- lsc.devToolsWorkspaceRoot match
        case Some("none") =>
          logger.debug("[devtools] workspace-root=none — workspace integration explicitly disabled").toResource >>
            Resource.pure[IO, Option[(String, String)]](Option.empty[(String, String)])

        case Some(root) =>
          val uuid = lsc.devToolsWorkspaceUuid.getOrElse(sessionUuid)
          logger.debug(s"[devtools] Explicit workspace-root supplied. root=$root uuid=$uuid").toResource >>
            Resource.pure[IO, Option[(String, String)]](Some((root, uuid)))
        case None =>
          val root = baseDirPath.toString
          val uuid = lsc.devToolsWorkspaceUuid.getOrElse(sessionUuid)
          logger
            .debug(s"[devtools] No workspace-root supplied; defaulting to baseDir. root=$root uuid=$uuid")
            .toResource >>
            Resource.pure[IO, Option[(String, String)]](Some((root, uuid)))

      app <- routes(
        outDirString,
        browserTopic,
        assetRefreshTopic,
        indexOpts,
        proxyRoutes,
        fileToHashRef,
        lsc.clientRoutingPrefix,
        lsc.injectPreloads,
        effectiveDevToolsWorkspace,
        effectiveInMemoryFiles,
        Some(pageBuild),
        traceRequests
      )(logger)

      _ <- updateHashes.toResource
      _ <-
        if externalBuild then
          // The refresh may be for something other than the build, so pass it on even if the build can't be read
          val update = updateHashes.handleErrorWith(e => logger.error(s"[liveServer] couldn't read $outDirPath: $e"))
          refreshAfterBuild(update, refreshTopic, browserTopic)(logger)
        else refreshAfterBuild(updateHashes, linkingTopic, browserTopic)(logger)
      _ <- buildRunner(
        lsc.buildTool,
        linkingTopic,
        baseDirPath,
        outDirPath,
        lsc.extraBuildArgs,
        lsc.buildToolInvocation
      )(logger)
      // Nothing tells us when an external build tool is done, unless it publishes to customRefresh, so watch its output.
      // When that is part of the index.html directory, the staticWatcher below already does.
      watchOutDir = externalBuild && lsc.customRefresh.isEmpty && lsc.outDir.isDefined &&
        !indexHtmlTemplatePath.exists(html => outDirPath.absolute.normalize.startsWith(html.absolute.normalize))
      _ <- if watchOutDir then outDirWatcher(outDirPath, refreshTopic)(logger) else Resource.unit[IO]
      // Only watch the indexHtmlTemplate or styles dir for changes when the caller has NOT supplied a
      // customRefresh topic.  When customRefresh is present (e.g. the Mill plugin) the caller
      // already publishes explicitly at the end of each build step; the staticWatcher watching
      // the same output directory would fire a second time for the same logical change.
      _ <- (lsc.customRefresh, indexOpts) match
        case (None, Some(IndexHtmlConfig.IndexHtmlPath(indexHtmlatPath))) =>
          staticWatcher(refreshTopic, assetRefreshTopic, fs2.io.file.Path(indexHtmlatPath.toString))(logger)
        case (None, Some(IndexHtmlConfig.StylesOnly(stylesPath, _))) =>
          staticWatcher(refreshTopic, assetRefreshTopic, stylesPath, onlyStyles = true)(logger)
        case _ => Resource.unit[IO]

      _ <- logger.info(s"[liveServer] Start dev server on http://${lsc.host}:${lsc.port}").toResource
      _ <- IO
        .whenA(!isLoopback(lsc.host))(
          logger.warn(s"[liveServer] Bound to ${lsc.host} - the dev server is reachable from your network")
        )
        .toResource
      server <- buildServer(app.orNotFound, lsc.host, lsc.port)

      _ <- IO
        .whenA(!lsc.preventBrowserOpen)(openBrowser(Some(lsc.openBrowserAt), lsc.port, lsc.host)(logger))
        .toResource
    yield server

    server
  end main

  def runServerHandleErrors(lsc: LiveServerConfig): IO[ExitCode] =
    main(lsc).useForever.as(ExitCode.Success)

  def runServerHandleErrors: Opts[IO[ExitCode]] = parseOpts.map(runServerHandleErrors(_).handleErrorWith {
    case CliValidationError(message) =>
      IO.println(s"${command.showHelp} \n $message \n see help above").as(ExitCode.Error)
    case error => IO.raiseError(error)
  })

  val command =
    val versionFlag = Opts.flag(
      long = "version",
      short = "v",
      help = "Print the version number and exit.",
      visibility = Visibility.Partial
    )

    val finalOpts = versionFlag
      .as(IO.println(SjslsBuildInfo.version).as(ExitCode.Success))
      .orElse(
        initOpt.map(scaffoldProject(_))
      )
      .orElse(
        runServerHandleErrors
      )
    Command(name = "LiveServer", header = "Scala JS live server", helpFlag = true)(finalOpts)
  end command

  override def run(args: List[String]): IO[ExitCode] =
    CommandIOApp.run(command, args)

  private def toDirectoryPath(path: String) =
    val res = Path(path)
    Files[IO]
      .isDirectory(res)
      .toResource
      .flatMap:
        case true  => Resource.pure(res)
        case false => Resource.raiseError[IO, Nothing, Throwable](CliValidationError(s"$path is not a directory"))
  end toDirectoryPath

end LiveServer

/** A scribe [[scribe.writer.Writer]] that appends to a plain file using Java IO. This deliberately avoids the
  * `scribe-file` module to sidestep the `path""` string-context conflict with http4s.
  */
private[sjsls] def fileLogWriter(filePath: String): scribe.writer.Writer =
  import java.io.{FileOutputStream, PrintStream}
  val ps = new PrintStream(new FileOutputStream(filePath, /*append=*/ true), /*autoFlush=*/ true)
  new scribe.writer.Writer:
    override def write(
        record: scribe.LogRecord,
        output: scribe.output.LogOutput,
        outputFormat: scribe.output.format.OutputFormat
    ): Unit = ps.println(output.plainText)
  end new
end fileLogWriter
