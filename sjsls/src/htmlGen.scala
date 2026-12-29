package io.github.quafadas.sjsls

import java.time.ZonedDateTime

import scalatags.Text.TypedTag
import scalatags.Text.all.*

import org.http4s.HttpRoutes
import org.http4s.Response
import org.http4s.Status
import org.http4s.dsl.io.*
import org.http4s.scalatags.*

import scribe.Scribe

import cats.effect.IO
import cats.effect.kernel.Ref
import cats.syntax.all.*

import _root_.io.circe.Json

private def generatedIndexHtml(
    injectStyles: Boolean,
    injectCssFile: Option[String],
    modules: Ref[IO, Map[String, String]],
    zdt: ZonedDateTime,
    attemptPreload: Boolean,
    pageBuild: Option[PageBuild]
)(
    logger: Scribe[IO]
) =
  StaticHtmlMiddleware(
    HttpRoutes.of[IO] {
      case GET -> Root =>
        logger.trace("Generated index.html") >>
          vanillaTemplate(
            injectStyles,
            modules,
            attemptPreload,
            injectStyles,
            Some("/main.js"),
            injectCssFile,
            pageBuild
          ).flatMap: html =>
            userBrowserCacheHeaders(Response[IO]().withEntity(html).withStatus(Status.Ok), zdt, injectStyles)

    },
    injectStyles,
    zdt
  )(logger).combineK(
    StaticHtmlMiddleware(
      HttpRoutes.of[IO] {
        case GET -> Root / "index.html" =>
          vanillaTemplate(
            injectStyles,
            modules,
            attemptPreload,
            injectStyles,
            Some("/main.js"),
            injectCssFile,
            pageBuild
          ).flatMap: html =>
            userBrowserCacheHeaders(Response[IO]().withEntity(html).withStatus(Status.Ok), zdt, injectStyles)

      },
      injectStyles,
      zdt
    )(logger)
  )

/** Compiles the page's LESS in the browser. The browser tests serve the same version from a WebJar: see
  * `sjsls/package.mill`.
  */
val lessScriptUrl = "https://cdn.jsdelivr.net/npm/less@4.6.3/dist/less.min.js"

private def lessStyle(withStyles: Boolean, stylesRefresh: Boolean): Seq[Modifier] =
  if withStyles then
    Seq(
      link(
        rel := "stylesheet/less",
        `type` := "text/css",
        href := "/index.less"
      ),
      script(
        raw(
          """less = {env: "development",async: true,fileAsync: true,dumpLineNumbers: "comments",relativeUrls: false};"""
        )
      ),
      script(src := lessScriptUrl),
      if stylesRefresh then script("less.watch();") else frag()
    )
  else Seq.empty

val refreshScript = script(raw("""const build = document.querySelector('meta[name="sjsls-build"]')?.content;
const sse = new EventSource('/refresh/v1/sse' + (build ? '?build=' + encodeURIComponent(build) : ''));
let lessRefresh;
sse.addEventListener('message', (e) => {
  const msg = JSON.parse(e.data)

  if ('KeepAlive' in msg)
      console.log("KeepAlive")

  if ('PageRefresh' in msg)
      location.reload()

  if ('AssetRefresh' in msg) {
    const path = msg.AssetRefresh.path;
    if (path.endsWith('.less')) {
      // Every LESS file is announced, as one can import another. Compile them again once.
      clearTimeout(lessRefresh);
      lessRefresh = setTimeout(() => window.less?.refresh?.(true)?.catch(() => {}), 50);
    }
    const links = document.querySelectorAll('link[rel="stylesheet"]');
    links.forEach(link => {
      if (link.href.includes(path)) {
        const url = new URL(link.href);
        url.searchParams.set('t', Date.now());
        link.href = url.toString();
      }
    });
  }
});"""))

private def injectModulePreloads(ref: Ref[IO, Map[String, String]], template: String) =
  val preloads = makeInternalPreloads(ref)
  preloads.map: modules =>
    val modulesStringsInject = modules.mkString("\n", "\n", "\n")
    val headCloseTag = "</head>"
    val insertionPoint = template.indexOf(headCloseTag)

    if insertionPoint < 0 then template
    else template.substring(0, insertionPoint) + modulesStringsInject + template.substring(insertionPoint)
    end if

end injectModulePreloads

private def makeInternalPreloads(ref: Ref[IO, Map[String, String]]) =
  val keys = ref.get.map(_.toSeq)
  keys.map {
    modules =>
      for
        m <- modules
        if m._1.toString.endsWith(".js") && m._1.toString.startsWith("internal")
      // A preload must use the URL the import map resolves to, or the browser fetches the module twice.
      yield
        if isHashedFileName(m._2) then link(rel := "modulepreload", href := s"/${m._2}")
        else link(rel := "modulepreload", href := s"${m._1}?h=${m._2}")
      end for
  }

end makeInternalPreloads

/** The original -> hashed JS module names in `ref`. Only populated when serving content-hashed output from memory. */
private def importMapEntries(ref: Ref[IO, Map[String, String]]): IO[Map[String, String]] =
  ref.get.map(_.filter((name, hashed) => name.endsWith(".js") && isHashedFileName(hashed)))

/** An import map which points each JS module at its content-hashed file, e.g.
  * `{"imports":{"./internal-foo.js":"./internal_foo.0123456789abcdef.js"}}`.
  *
  * Scala.js modules import each other by their original names, so with this map in the page they can be hashed
  * independently: a change to one module changes only that module's URL. It must appear before any module script.
  *
  * @param basePath
  *   prefix for both sides of the map, e.g. `/` or `./`, matching how the page refers to its scripts
  */
def importMapScript(entries: Map[String, String], basePath: String): String =
  val imports = entries.toSeq.sorted.map((name, hashed) => s"$basePath$name" -> Json.fromString(s"$basePath$hashed"))
  s"""<script type="importmap">${Json.obj("imports" -> Json.obj(imports*)).noSpaces}</script>"""
end importMapScript

/** Adds the import map to a user supplied index.html, straight after `<head>`. A page which already has an import map
  * is left alone, as merging maps isn't supported; it still works, via the unhashed module names.
  */
private def injectImportMap(ref: Ref[IO, Map[String, String]], template: String): IO[String] =
  importMapEntries(ref).map {
    entries =>
      if entries.isEmpty || template.contains("importmap") then template
      else insertAfterHeadOpen(template, importMapScript(entries, "/"))
  }

/** Insert `fragment` straight after the opening `<head>` tag. A page without one is left alone. */
private def insertAfterHeadOpen(template: String, fragment: String): String =
  """(?i)<head(\s[^>]*)?>""".r.findFirstMatchIn(template).fold(template)(m => template.patch(m.end, fragment, 0))

def vanillaTemplate(
    styles: Boolean,
    stylesRefresh: Boolean,
    injectMain: Option[String] = None,
    injectStyleSheet: Option[String] = None
): String =
  val r = Ref.of[IO, Map[String, String]](Map.empty)
  r.flatMap(rf => vanillaTemplate(styles, rf, false, stylesRefresh, injectMain, injectStyleSheet, None).map(_.render))
    .unsafeRunSync()(using cats.effect.unsafe.implicits.global)
end vanillaTemplate

def vanillaTemplate(
    withStyles: Boolean,
    ref: Ref[IO, Map[String, String]],
    attemptPreload: Boolean,
    stylesRefresh: Boolean,
    injectMain: Option[String],
    injectStyleSheet: Option[String],
    pageBuild: Option[PageBuild]
): IO[TypedTag[String]] =

  // The build id first: see PageBuild.current
  (pageBuild.traverse(_.current), makeInternalPreloads(ref), importMapEntries(ref)).mapN: (buildId, modules, entries) =>
    html(
      head(
        meta(
          httpEquiv := "Cache-control",
          content := "no-cache, no-store, must-revalidate"
        ),
        buildId.map(id => raw(PageBuild.meta(id))),
        if entries.nonEmpty then raw(importMapScript(entries, "/")) else (),
        if attemptPreload then modules else ()
      ),
      body(
        lessStyle(withStyles, stylesRefresh),
        injectMain match
          case Some(main) =>
            // A script src isn't resolved through the import map, so point it at the hashed entry module directly
            val mainSrc = entries.get(main.stripPrefix("/")).fold(main)(hashed => s"/$hashed")
            script(src := mainSrc, `type` := "module")
          case None => frag(),
        injectStyleSheet match
          case Some(sheet) => link(rel := "stylesheet", href := sheet)
          case None        => frag(),
        div(id := "app"),
        refreshScript
      )
    )
end vanillaTemplate
