package io.github.quafadas.sjsls

import mill.PathRef
import mill.Task
import mill.api.Task.Simple

/** Convenience trait for Scala.js browser applications that need both live reload during development and content-hashed
  * artifacts for deployment.
  *
  * Mix this into a Mill `ScalaJSModule` to get three pieces of behaviour wired together:
  *
  *   1. `serve` starts the live development server inherited from [[ScalaJsRefreshModule]].
  *   1. `fastLinkJS` output is content-hashed in memory via [[InMemoryFastLinkHashScalaJSModule]], so the generated
  *      `index.html` always references the real linker output filenames.
  *   1. [[assembleSite]] builds a static site directory containing `index.html`, all hashed linker output, and any
  *      files from `assetsDir`, ready to serve with a plain static file server.
  *
  * Compared with using [[ScalaJsRefreshModule]] on its own, this trait does not assume a fixed `/main.js` entrypoint.
  * Script tags are generated from the Scala.js linker [[mill.scalajslib.api.Report]], which means split modules and
  * content-hashed filenames work without additional configuration.
  *
  * The live server is configured to serve linker output directly from memory. On successful `fastLinkJS` runs it
  * republishes the generated HTML and emits refresh notifications through the inherited `updateServer` topic, which
  * keeps browser reloads fast while still reflecting hashed filenames.
  *
  * @example
  *   {{ object webapp extends ScalaJsWebAppModule { def scalaVersion = "3.3.6" } }}
  *
  * Typical commands:
  *
  *   - `mill -w webapp.serve` for local development with automatic reload.
  *   - `mill webapp.assembleSite` to emit a self-contained static site directory.
  *   - `mill show webapp.serveCommand` to print a simple command for serving the assembled site.
  */
trait ScalaJsWebAppModule extends InMemoryFastLinkHashScalaJSModule with ScalaJsRefreshModule:

  /** Live-server configuration for this module.
    *
    * The returned [[LiveServerConfig]] serves an `index.html` generated from the latest hashed linker report and reads
    * JS assets from the in-memory hashed output map instead of a directory on disk.
    */
  override def lcs: Task[LiveServerConfig] = Task.Anon {
    super.lcs().copy(inMemoryFiles = Some(hashedOutputFiles))
  }

  /** Where the site made by [[assembleSite]] is hosted: what its page puts in front of the names of the files it loads.
    *
    * By default they are relative to the page (`"./"`), so the site works in any folder. With [[clientRoutesPrefix]]
    * the page is also served on routes such as `/app/orders/42`, where a relative URL would be looked up under
    * `/app/orders`, so it is `"/"`. For a site with client routes in a folder, such as a GitHub project page, set that
    * folder, e.g. `"/my-project/"`.
    */
  def siteBasePath: Simple[String] = Task {
    if clientRoutesPrefix().isDefined then "/" else "./"
  }

  /** Assemble a static site directory from the production-style linker output.
    *
    * This task runs [[fullLinkJS]], renders an `index.html` whose module script tags point at the hashed filenames in
    * the linker report, copies every linked artifact into `Task.dest`, and merges `assetsDir` when it exists. When
    * `assetsDir` has its own `index.html`, that is the page instead, with references to the linked modules pointed at
    * their hashed names (see [[userPageHtml]]); the live-reload script is not added.
    *
    * The result is suitable for deployment to any static file host or for local verification with the command from
    * [[serveCommand]].
    */
  def assembleSite = Task {
    val report = fullLinkJS()
    val minifiedDir = report.dest.path
    val basePath = siteBasePath().stripSuffix("/") + "/"
    val doc = userIndexHtml() match
      case Some(page) => userPageHtml(os.read(page.path), report, basePath)
      case None       =>
        // The head is written for the dev server, which serves everything from the root
        val head = indexHtmlHead().replace("href=\"/index.less\"", s"href=\"${basePath}index.less\"")
        fullDocHtml(head, bodyHtmlFromReport(report, basePath))

    os.list(minifiedDir).foreach(f => os.copy(f, Task.dest / f.last, replaceExisting = true))
    if os.exists(assetsDir) then os.copy(assets().path, Task.dest, mergeFolders = true, replaceExisting = true)
    end if
    // After the assets, so the page wins over an `index.html` among them
    os.write.over(Task.dest / "index.html", doc)
    PathRef(Task.dest)
  }

  /** Print a `jwebserver` command that serves the output of [[assembleSite]].
    *
    * This is intended as a quick smoke-test helper for the assembled site, not as a replacement for [[serve]] during
    * active development.
    */
  def serveCommand = Task {
    val publishDir = assembleSite().path
    s"jwebserver -d \"$publishDir\" -p ${port()}"
  }
end ScalaJsWebAppModule
