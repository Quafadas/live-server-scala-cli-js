package io.github.quafadas.sjsls

import scalatags.Text.all.*

import fs2.concurrent.Topic

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import com.comcast.ip4s.Host

import io.github.quafadas.sjsls.LiveServerConfig
import mill.PathRef
import mill.Task
import mill.api.BuildCtx
import mill.api.Task.Simple
import mill.scalajslib.*
import mill.scalajslib.api.ESModuleImportMapping
import mill.scalajslib.api.ModuleKind
import mill.scalajslib.api.ModuleSplitStyle
import mill.scalajslib.api.Report
import mill.scalajslib.config.SjslsScalaJSConfigModule

/** Base Mill plugin trait for Scala.js applications served by sjsls during development.
  *
  * Mix this into a `ScalaJSModule` to get:
  *
  *   - an `index.html` generated from the Scala.js linker report
  *   - a live-reload SSE channel for page refreshes
  *   - optional stylesheet refresh notifications for copied CSS and LESS assets
  *   - a `serve` worker that runs the local development server
  *
  * This trait is intentionally development-oriented. It assumes `fastLinkJS` output, injects the browser refresh script
  * into the generated HTML, and coordinates with the live server through `fs2.Topic` instances.
  *
  * Traits such as [[ScalaJsWebAppModule]] extend this base with content-hashed site assembly for deployment.
  */
trait ScalaJsRefreshModule extends SjslsScalaJSConfigModule:

  lazy val updateServer = Topic[IO, Unit].unsafeRunSync()
  lazy val updateAsset = Topic[IO, String].unsafeRunSync()

  /** Set by [[pulseOnRefresh]] when there is a new link, and cleared by [[siteGen]] once it has told browsers. */
  private lazy val refreshPending = new java.util.concurrent.atomic.AtomicBoolean(false)

  override def moduleKind: Simple[ModuleKind] = ModuleKind.ESModule

  /** Render the `<head>` section used by generated HTML.
    *
    * Override the smaller extension points such as [[titleString]] or [[externalStylesheets]] instead of replacing this
    * whole task unless you need full control over the generated markup.
    */
  def indexHtmlHead = Task {
    // Read through `assets` so that adding or removing index.less re-renders the head
    val hasLess = os.exists(assets().path / "index.less")
    head(
      meta(charset := "utf-8"),
      meta(name := "viewport", content := "width=device-width, initial-scale=1"),
      title := titleString,
      externalStylesheets().map {
        hrefLink =>
          link(href := hrefLink, rel := "stylesheet")
      },
      link(rel := "icon", href := "data:image/png;base64,iVBORw0KGgo="), // avoid favicon error
      if hasLess then script(src := "https://cdn.jsdelivr.net/npm/less@4.6.3/dist/less.min.js") else frag(),
      if hasLess then link(rel := "stylesheet/less", href := "/index.less", `type` := "text/css") else frag(),
      if stylesAutoRefresh() && hasLess then script("less.watch();") else frag()
    ).render
  }

  /** Extra stylesheet URLs to include in the generated page head. */
  def externalStylesheets = Task(Seq.empty[String])

  def importMap = Task(Map.empty[String, String])

  override def scalaJSImportMap: Simple[Seq[ESModuleImportMapping]] =
    importMap()
      .map {
        case (k, v) => ESModuleImportMapping.Prefix(k, v)
      }
      .toSeq
  end scalaJSImportMap

  def smallModulesFor = Task(Seq.empty[String])

  override def moduleSplitStyle: Simple[ModuleSplitStyle] = Task {
    ModuleSplitStyle.SmallModulesFor(smallModulesFor()*)
  }

  /** DOM id of the root node your application will mount into. */
  def appRoot: String = "app"

  /** `<title>` content for generated HTML. */
  def titleString: String = "App"

  /** Build the HTML body from a Scala.js linker report.
    *
    * Every public module in `report` becomes a `<script type="module">` tag. `includeRefresh` controls whether the SSE
    * live-reload client script is appended after the application root node.
    */
  def bodyHtmlFromReport(report: Report, basePath: String = "./", includeRefresh: Boolean = false): String =
    val scriptTags = report.publicModules.map(m => script(src := s"$basePath${m.jsFileName}", `type` := "module"))
    // Present when the output was hashed module-by-module; it must come before the module scripts.
    val importMapPath = report.dest.path / InMemoryFastLinkHashScalaJSModule.importMapFile
    val importMap =
      if os.exists(importMapPath) then
        raw(importMapScript(upickle.default.read[Map[String, String]](os.read(importMapPath)), basePath))
      else frag()
    body(
      importMap,
      frag(scriptTags.toSeq*),
      div(id := appRoot),
      if includeRefresh then raw(refreshScript) else frag()
    ).render
  end bodyHtmlFromReport

  /** Combine pre-rendered head and body fragments into a complete HTML document. */
  def fullDocHtml(headHtml: String, bodyHtml: String): String =
    "<!doctype html>\n" +
      html(
        raw(headHtml),
        raw(bodyHtml)
      ).render

  /** Development HTML body built from the current `fastLinkJS` report, including the refresh client script. */
  def indexHtmlBody = Task {
    bodyHtmlFromReport(fastLinkJS(), includeRefresh = true)
  }

  /** Browser-side SSE client used by generated development HTML.
    *
    * `PageRefresh` triggers a full reload. `AssetRefresh` forces stylesheet cache-busting so CSS and LESS changes can
    * be applied without navigating away from the page.
    */
  def refreshScript: String =
    script(
      raw("""
        |const sse = new EventSource('/refresh/v1/sse');
        |sse.addEventListener('message', (e) => {
        |  const msg = JSON.parse(e.data)
        |  if ('KeepAlive' in msg)
        |      console.log("KeepAlive")
        |
        |  if ('PageRefresh' in msg) {
        |    console.log("PageRefresh @ " + new Date().toISOString());
        |    location.reload();
        |  }
        |
        |  if ('AssetRefresh' in msg) {
        |    const path = msg.AssetRefresh.path;
        |    const links = document.querySelectorAll('link[rel="stylesheet"]');
        |    links.forEach(link => {
        |      if (link.href.includes(path)) {
        |        const url = new URL(link.href);
        |        url.searchParams.set('t', Date.now());
        |        link.href = url.toString();
        |      }
        |    });
        |  }
        |
        |});
        |""".stripMargin)
    ).render

  /** Materialise the generated `index.html` into this task's destination directory. */
  def indexHtml = Task {
    val doc = fullDocHtml(indexHtmlHead(), indexHtmlBody())
    os.write.over(Task.dest / "index.html", doc)
    PathRef(Task.dest / "index.html")
  }

  /** Directory containing static assets to copy alongside generated HTML when present. */
  def assetsDir =
    super.moduleDir / "assets"

  /** Whether style handling is enabled for this module.
    *
    * Reserved as a higher-level extension point for callers that want to disable the plugin's stylesheet behaviour.
    */
  def withStyles = Task(true)

  /** Whether LESS assets should auto-refresh in the browser without a full page reload. */
  def stylesAutoRefresh = Task(false)

  /** Asset source rooted at [[assetsDir]]. */
  def assets = Task.Source {
    assetsDir
  }

  /** Port used by the development server. */
  def port = Task {
    8080
  }

  /** Interface the development server binds to. Override with e.g. `"0.0.0.0"` to make it reachable from your network.
    */
  def host = Task {
    "localhost"
  }

  /** Whether the browser should be opened automatically when the server starts. */
  def openBrowser = Task {
    true
  }

  /** Log verbosity passed through to the live server. */
  def logLevel = Task {
    "warn"
  }

  def serverLog = Task {
    false
  }

  /** Path to write server logs to. When set, logs go to this file instead of the console — useful because Mill watch
    * mode captures stdout/stderr per-task, making background server output invisible between evaluations. Example
    * ```override def logFile = Task { Some(PathRef(Task.dest / "sjsls.log")) }```
    */
  def logFile: Task.Simple[Option[PathRef]] = Task {
    if serverLog() then Some(PathRef(Task.dest / "sjsls.log")) else None
  }

  /** Whether the server should kill any process already listening on [[port]] before it starts. */
  def dezombify = Task {
    true
  }

  /** Stable workspace identifier exposed to Chrome DevTools workspace integration for the lifetime of Mill outputs. */
  def devToolsUuid = Task {
    java.util.UUID.randomUUID().toString
  }

  /** Run `fastLinkJS` and mark that connected browsers should reload. [[siteGen]] sends the refresh once the site
    * reflects the new build.
    */
  def pulseOnRefresh = Task {
    val report = fastLinkJS()
    refreshPending.set(true)
    report
  }

  /** Generate the development site directory.
    *
    * This task writes `index.html`, copies assets when available, publishes CSS/LESS asset refresh events, and returns
    * a tuple of `(siteDir, jsOutputDir)` for consumption by [[lcs]].
    *
    * A page refresh is published only after the site is written, as this directory is what the server serves
    * `index.html` from. Mill clears it before this task runs, so refreshing any earlier can reload a missing page.
    */
  def siteGen = Task {
    val linkReport = pulseOnRefresh()
    os.copy.over(indexHtml().path, Task.dest / "index.html")
    if os.exists(assetsDir) then
      os.copy(assets().path, Task.dest, mergeFolders = true)
      // Publish CSS asset paths for hot reload
      val cssPaths = os
        .walk(Task.dest)
        .filter(p => (p.ext == "css" || p.ext == "less") && os.isFile(p))
        .map(_.relativeTo(Task.dest).toString())

      cssPaths.foreach {
        p =>
          Task.log.debug(s"Publishing asset refresh for $p")
          updateAsset.publish1(p).unsafeRunSync()
      }
    end if
    if refreshPending.getAndSet(false) then
      Task.log.debug("publish update")
      updateServer.publish1(()).unsafeRunSync()
    end if
    (Task.dest.toString(), linkReport.dest.path.toString())
  }

  // def siteGenFull = Task {
  //   val path = fullLinkJS().dest.path
  //   os.copy.over(indexHtml().path, Task.dest / "index.html")
  //   if os.exists(assetsDir) then os.copy(assets().path, Task.dest, mergeFolders = true)
  //   end if
  //   (Task.dest.toString(), path.toString())
  // }

  /** Build the live-server configuration used by [[serve]]. */
  def lcs = Task.Worker {
    val (site, js) = siteGen()
    Task.log.info("Gen lsc")
    LiveServerConfig(
      baseDir = None,
      outDir = Some(js),
      port =
        com.comcast.ip4s.Port.fromInt(port()).getOrElse(throw new IllegalArgumentException(s"invalid port: ${port()}")),
      host = Host.fromString(host()).getOrElse(throw new IllegalArgumentException(s"invalid host: ${host()}")),
      indexHtmlTemplate = Some(site),
      buildTool = io.github.quafadas.sjsls.NoBuildTool(), // Here we are a slave to the build tool
      openBrowserAt = "/index.html",
      preventBrowserOpen = !openBrowser(),
      dezombify = dezombify(),
      logLevel = logLevel(),
      logFile = logFile().fold[Option[String]](None)(p => Some(p.path.toString)),
      customRefresh = Some(updateServer),
      customAssetRefresh = Some(updateAsset),
      devToolsWorkspaceRoot = Some(moduleDir.toString()),
      devToolsWorkspaceUuid = Some(devToolsUuid())
    )
  }

  /** Start the development server as a Mill worker.
    *
    * The returned worker is `AutoCloseable`, so Mill can shut the server down cleanly when the task is invalidated or
    * re-run.
    */
  def serve = Task.Worker {

    Task.log.info(lcs().toString)
    BuildCtx.withFilesystemCheckerDisabled {

      new RefreshServer(lcs())
    }
  }

  /** Runtime wrapper around the allocated live server resource. */
  class RefreshServer(lcs: LiveServerConfig) extends AutoCloseable:
    // Allocate exactly once: run the IO and hold on to both the server and its
    // release action.  The original code stored the IO description and
    // re-evaluated it on close(), which started a second server instance and
    // released that one instead of the original.
    private val (_, release) =
      io.github.quafadas.sjsls.LiveServer.main(lcs).allocated.unsafeRunSync()

    override def close(): Unit =
      println("Shutting down server...")
      release.unsafeRunSync()
    end close
  end RefreshServer
end ScalaJsRefreshModule
