package io.github.quafadas.sjsls

import scalatags.Text.all.*

import com.comcast.ip4s.Host

import fs2.concurrent.Topic

import cats.effect.IO
import cats.effect.unsafe.implicits.global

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
import mill.scalajslib.config.SignedPathRef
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

  /** The assets [[siteGen]] last copied into the site, with their modification times and sizes. `None` until it has
    * done so in this process.
    */
  private lazy val copiedAssets =
    new java.util.concurrent.atomic.AtomicReference(Option.empty[Map[os.SubPath, (Long, Long)]])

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
      tag("title")(titleString),
      externalStylesheets().map {
        hrefLink =>
          link(href := hrefLink, rel := "stylesheet")
      },
      link(rel := "icon", href := "data:image/png;base64,iVBORw0KGgo="), // avoid favicon error
      // The link before the script, which looks for the page's stylesheets as soon as it runs
      if hasLess then link(rel := "stylesheet/less", href := "/index.less", `type` := "text/css") else frag(),
      if hasLess then script(src := lessScriptUrl) else frag(),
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

  /** Packages the linker splits into one module per class (`SmallModulesFor`), so an edit relinks little. With none,
    * the default, the output is `FewestModules`: the linker rejects `SmallModulesFor` without a package.
    */
  def smallModulesFor = Task(Seq.empty[String])

  override def moduleSplitStyle: Simple[ModuleSplitStyle] = Task {
    val packages = smallModulesFor()
    if packages.isEmpty then ModuleSplitStyle.FewestModules else ModuleSplitStyle.SmallModulesFor(packages*)
    end if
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
    // From the root, as the same page is served on every client route: "./main.js" on "/app/orders/42" isn't "/main.js"
    bodyHtmlFromReport(fastLinkJS(), basePath = "/", includeRefresh = true)
  }

  /** Browser-side SSE client used by generated development HTML.
    *
    * `PageRefresh` triggers a full reload. `AssetRefresh` forces stylesheet cache-busting so CSS and LESS changes can
    * be applied without navigating away from the page.
    */
  def refreshScript: String = io.github.quafadas.sjsls.refreshScript.render

  /** Your own page, `index.html` in [[assetsDir]], when there is one. It is served in place of the generated page; see
    * [[userPageHtml]] for what is changed in it.
    */
  def userIndexHtml: Simple[Option[PathRef]] = Task {
    val page = assets().path / "index.html"
    Option.when(os.isFile(page))(PathRef(page))
  }

  /** Prepare a user supplied `index.html` to be served with the output in `report`.
    *
    *   - Script and link references to a linked module by its unhashed name (`src="main.js"`, `"./main.js"` or
    *     `"/main.js"`) are pointed at its content-hashed name, if it has one.
    *   - When the modules import each other through an import map (in-memory hashing), the map is added straight after
    *     `<head>`, unless the page already has one.
    *   - With `includeRefresh`, the live-reload script is added before `</body>`, unless the page already listens on
    *     `/refresh/v1/sse` itself.
    *
    * Everything else is served exactly as written.
    */
  def userPageHtml(page: String, report: Report, basePath: String = "./", includeRefresh: Boolean = false): String =
    val importMapPath = report.dest.path / InMemoryFastLinkHashScalaJSModule.importMapFile
    val importMap =
      if os.exists(importMapPath) then upickle.default.read[Map[String, String]](os.read(importMapPath))
      else Map.empty[String, String]
    val hashedNames = importMap ++ report
      .publicModules
      .map(m => FileBasedContentHashScalaJSModule.stripContentHash(m.jsFileName) -> m.jsFileName)
    val withModules = ScalaJsRefreshModule.rewriteModuleReferences(page, hashedNames.filter(_ != _))
    val withImportMap =
      if importMap.isEmpty || page.contains("importmap") then withModules
      else ScalaJsRefreshModule.insertAfterHeadOpen(withModules, importMapScript(importMap, basePath))
    if includeRefresh && !page.contains("/refresh/v1/sse") then
      ScalaJsRefreshModule.insertBeforeBodyClose(withImportMap, refreshScript)
    else withImportMap
    end if
  end userPageHtml

  /** Materialise `index.html` into this task's destination directory: [[userIndexHtml]] prepared by [[userPageHtml]]
    * when there is one, otherwise a page generated from [[indexHtmlHead]] and [[indexHtmlBody]].
    */
  def indexHtml = Task {
    val doc = userIndexHtml() match
      case Some(page) => userPageHtml(os.read(page.path), fastLinkJS(), basePath = "/", includeRefresh = true)
      case None       => fullDocHtml(indexHtmlHead(), indexHtmlBody())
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

  /** Whether the page should also look for changes to its LESS every second (`less.watch()`). It doesn't need to in
    * development, where an edit to a stylesheet is applied without a page reload either way.
    */
  def stylesAutoRefresh = Task(false)

  /** Assets, from [[assetsDir]]. An `index.html` in it is used as the page: see [[userIndexHtml]].
    *
    * Changes are recognised by the files' modification times and sizes, see [[assetsState]]. A `Task.Source` would read
    * all of every file on every edit, to the code too.
    */
  def assets: Simple[PathRef] = Task {
    SignedPathRef(assetsDir, assetsState())
  }

  /** Changes when a file in [[assetsDir]] does. */
  def assetsState: Simple[Int] = Task.Input {
    ScalaJsRefreshModule.fileStates(assetsDir).hashCode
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

  /** Path prefix of client-side (SPA) routes, e.g. `Some("/app")`. The server answers any request under it with
    * `index.html`, so a deep link or a reload on a client route works.
    */
  def clientRoutesPrefix: Simple[Option[String]] = Task(None)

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
    * A page refresh is published when there is a new link, or when `index.html` or an asset other than a style changed.
    * It is published only after the site is written, as this directory is what the server serves `index.html` from.
    *
    * The directory is kept between runs, and only assets which changed are copied, so that an edit to the code takes no
    * longer with large assets.
    */
  def siteGen = Task(persistent = true) {
    val linkReport = pulseOnRefresh()
    val changedAssets = copyAssets(assets().path, Task.dest)
    val page = os.read(indexHtml().path)
    val pageFile = Task.dest / "index.html"
    val pageChanged = !os.exists(pageFile) || os.read(pageFile) != page
    if pageChanged then os.write.over(pageFile, page)
    end if

    val (changedStyles, otherChanges) = changedAssets.partition(ScalaJsRefreshModule.isStyle)
    if changedStyles.nonEmpty then
      // All of them, as the one the page links to may import the one that changed
      os.walk(Task.dest)
        .filter(p => os.isFile(p) && ScalaJsRefreshModule.isStyle(p.subRelativeTo(Task.dest)))
        .map(_.relativeTo(Task.dest).toString())
        .foreach {
          p =>
            Task.log.debug(s"Publishing asset refresh for $p")
            updateAsset.publish1(p).unsafeRunSync()
        }
    end if
    if refreshPending.getAndSet(false) || pageChanged || otherChanges.nonEmpty then
      Task.log.debug("publish update")
      updateServer.publish1(()).unsafeRunSync()
    end if
    (Task.dest.toString(), linkReport.dest.path.toString())
  }

  /** Make `site` hold the files in [[assets]], apart from an `index.html`, which isn't served as it is. Returns the
    * ones which were added, changed or removed.
    */
  private def copyAssets(from: os.Path, site: os.Path): Set[os.SubPath] =
    val before = copiedAssets.getAndSet(None) // so that everything is copied again, should this fail
    if before.isEmpty then os.list(site).foreach(os.remove.all)
    end if
    val copied = before.getOrElse(Map.empty)
    val now = ScalaJsRefreshModule.fileStates(from).removed(os.sub / "index.html")
    val removed = copied.keySet -- now.keySet
    removed.foreach(p => os.remove.all(site / p))
    val changed = now.collect { case (p, state) if !copied.get(p).contains(state) || !os.exists(site / p) => p }
    changed.foreach(p => os.copy.over(from / p, site / p, createFolders = true))
    copiedAssets.set(Some(now))
    removed ++ changed
  end copyAssets

  /** Build the live-server configuration used by [[serve]].
    *
    * An anonymous task rather than a cached one: the configuration holds the refresh topics, which can't be serialised,
    * and only [[serve]] uses it.
    */
  def lcs: Task[LiveServerConfig] = Task.Anon {
    val (site, js) = siteGen()
    Task.log.info("Gen lsc")
    LiveServerConfig(
      baseDir = None,
      outDir = Some(js),
      clientRoutingPrefix = clientRoutesPrefix(),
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

object ScalaJsRefreshModule:

  /** The files in `dir` and below it, with their modification times and sizes. */
  private[sjsls] def fileStates(dir: os.Path): Map[os.SubPath, (Long, Long)] =
    if !os.exists(dir) then Map.empty
    else
      os.walk(dir)
        .filter(os.isFile(_))
        .map {
          p =>
            val stat = os.stat(p)
            p.subRelativeTo(dir) -> (stat.mtime.to(java.util.concurrent.TimeUnit.NANOSECONDS), stat.size)
        }
        .toMap

  /** Whether browsers can apply a change to `file` without reloading the page. */
  private[sjsls] def isStyle(file: os.SubPath): Boolean = file.ext == "css" || file.ext == "less"

  /** Point `src`/`href` references to the modules in `renames` (original name -> new name) at their new names. */
  def rewriteModuleReferences(html: String, renames: Map[String, String]): String =
    renames.foldLeft(html) {
      case (acc, (original, renamed)) =>
        val reference =
          ("""((?:src|href)\s*=\s*["'])((?:\.?/)?)""" + java.util.regex.Pattern.quote(original) + """(["'])""").r
        reference.replaceAllIn(
          acc,
          m => java.util.regex.Matcher.quoteReplacement(m.group(1) + m.group(2) + renamed + m.group(3))
        )
    }

  /** Insert `fragment` straight after the opening `<head>` tag, or at the start when there isn't one. */
  def insertAfterHeadOpen(html: String, fragment: String): String =
    "(?i)<head(\\s[^>]*)?>".r.findFirstMatchIn(html) match
      case Some(m) => html.patch(m.end, fragment, 0)
      case None    => fragment + html

  /** Insert `fragment` before the closing `</body>` tag, or at the end when there isn't one. */
  def insertBeforeBodyClose(html: String, fragment: String): String =
    val close = html.toLowerCase.lastIndexOf("</body>")
    if close < 0 then html + fragment else html.patch(close, fragment, 0)
    end if
  end insertBeforeBodyClose
end ScalaJsRefreshModule
