# Plugin

sjsls also has a mill plugin. This plugin aims to make it very simple to develop and deploy a scala-js project.

## build.mill

```scala
//| mill-version: 1.3.1
//| mvnDeps:
//| - io.github.quafadas:sjsls_plugin_mill1_3.9:@VERSION@
```

### Which artifact, and which Mill

The artifact name ends in the Mill platform (`_mill1`) and the Scala version the plugin is compiled with (`_3.9`).
Mill compiles `build.mill` with its own Scala version, and can only load a plugin compiled with the same or an older
one:

| Mill | Scala for build files | Artifact |
| --- | --- | --- |
| 1.3.1 to 1.5.x | 3.9 | `sjsls_plugin_mill1_3.9` |

Older releases were published as `sjsls_plugin_mill1_3.8` (Mill 1.1 and 1.2) and `sjsls_plugin_mill1_3.10`, which no
released Mill can load (`Forward incompatible TASTy file has version 28.10`).

### On Mill newer than 1.3.1

The plugin is built against Mill 1.3.1. It uses Mill's `ScalaJSConfigModule` from
`mill-libs-scalajslib-config-1`, a library Mill does not put on the build classpath itself, and whose version must
match the running Mill exactly. The plugin brings the 1.3.1 version; on any later Mill, add Mill's own:

```scala
//| mill-version: 1.4.2
//| mvnDeps:
//| - io.github.quafadas:sjsls_plugin_mill1_3.9:@VERSION@
//| - com.lihaoyi::mill-libs-scalajslib-config-1:$MILL_VERSION
```

Without it, linking fails, and the plugin's link tasks say so with this fix. (Mill's other libraries, `mill-libs`,
are left to the running Mill: the plugin only compiles against them.) Note this affects every Scala.js module in the
build, not only those using the plugin.

### The Scala.js version

`ScalaJSConfigModule` makes `scalaJSVersion` final: it is the version of the Scala.js linker on the build classpath,
which the plugin brings (currently 1.23.0). A module using the plugin can't set it, and libraries built with a newer
Scala.js than the linker can't be linked. To use a newer Scala.js, put its linker in the build's `mvnDeps`; the newest
version on the classpath wins:

```scala
//| mvnDeps:
//| - io.github.quafadas:sjsls_plugin_mill1_3.9:@VERSION@
//| - org.scala-js:scalajs-linker_2.13:1.24.0
```

Other `ScalaJSModule`s in the build that want the same version can use
`def scalaJSVersion = build.myModule.scalaJSVersion()`.
## package.mill

```scala
package build.example

import mill.*, scalalib.*, scalajslib.*
import mill.scalajslib.api.*
import io.github.quafadas.sjsls.ScalaJsWebAppModule

object `package` extends ScalaJsWebAppModule:
  def scalaVersion = "3.8.2"

  def mvnDeps = Seq(
    mvn"io.github.nguyenyou::webawesome-laminar::3.0.0"
  )

  override def moduleSplitStyle = ModuleSplitStyle.SmallModulesFor(
    "mathlify",
    "mathlify.example"
  )

  override def scalaJSImportMap = Seq(
    ESModuleImportMapping.Prefix("@awesome.me/webawesome/dist/", "https://cdn.jsdelivr.net/npm/@awesome.me/webawesome@3.4.0/dist-cdn/")
  )

  override def externalStylesheets = Seq(
    "https://cdn.jsdelivr.net/npm/@awesome.me/webawesome@3.4.0/dist-cdn/styles/webawesome.css"
  )
end `package`
```
This build encapsulates the standard `ScalaJsWebAppModule` workflow:

- `mill -w example.serve` - reload on change
- `mill example.assembleSite` - build a self-contained static site directory
- `mill show example.serveCommand` - print a simple command to smoke-test the assembled site

## What `ScalaJsWebAppModule` provides

`ScalaJsWebAppModule` combines the live-reload server from `ScalaJsRefreshModule` with the in-memory content hashing
support from `InMemoryFastLinkHashScalaJSModule`.

In practice that means:

- development HTML is generated from the Scala.js linker report. `<script type="module">` tags point at the real hashed filenames.
- Hashed files are served with immutable caching headers, so the browser can reuse them across edits when they don't change.
- style changes hot reload
- split-module output works without hard-coding `/main.js`
- the dev server serves hashed linker output from memory for fast reload cycles
- `assembleSite` emits a static directory containing `index.html`, the hashed JS artifacts, and any assets

## Settings

| Task | Default | |
| --- | --- | --- |
| `port`, `host` | `8080`, `"localhost"` | where the dev server listens |
| `openBrowser` | `true` | open a browser when the server starts |
| `assetsDir` | `moduleDir / "assets"` | static files served beside the app; see [Your own index page](#your-own-index-page) |
| `clientRoutesPrefix` | `None` | e.g. `Some("/app")`: the server answers every path under it with `index.html`, so deep links and reloads on client-side routes work |
| `siteBasePath` | `"./"`, or `"/"` with a `clientRoutesPrefix` | where the site from `assembleSite` is hosted. Relative by default, so it works in any folder. For a site with client-side routes in a folder, such as a GitHub project page, set the folder: `"/my-project/"` |
| `smallModulesFor` | `Seq()` | packages linked one module per class (`SmallModulesFor`), so an edit relinks little. Empty means `FewestModules` |
| `fullLinkModuleSplitStyle` | `None` | split style for `fullLinkJS` only, e.g. `Some(ModuleSplitStyle.FewestModules)` to release one module while dev links stay small. `None` uses `moduleSplitStyle` |
| `externalStylesheets`, `importMap`, `titleString`, `appRoot` | | shape the generated `index.html` |

## Your own index page

If `assetsDir` contains an `index.html`, it is the page, served in place of the generated one (by `serve` and in
`assembleSite`). It is used as written, except:

- the live-reload script is added before `</body>` in development, unless the page already listens on
  `/refresh/v1/sse` itself. It is never added by `assembleSite`.
- with `ScalaJsWebAppModule`, `src`/`href` references to a linked module by its plain name (`main.js`, `./main.js`,
  `/main.js`) are pointed at its content-hashed name, and in development the import map between modules is added
  straight after `<head>` (unless the page has an import map of its own).

So the page must load the app itself, e.g. `<script src="main.js" type="module"></script>`, and contain the element it
mounts into. The rest of `assetsDir` is copied beside it as usual.

## Lower-level plugin: `ScalaJsRefreshModule`

If you only want the development server and generated `index.html`, `ScalaJsRefreshModule` is the smaller building
block.

It provides:

- `serve` for live development against `fastLinkJS`
- generated HTML with `<script type="module">` tags derived from the linker report
- the browser refresh script and SSE wiring
- optional copying of an `assets` directory into the generated site

`ScalaJsWebAppModule` builds on top of it by adding in-memory content hashing and `assembleSite` for a static output
directory.

### Development Workflow

`mill -w example.serve`

- mill watches for file change. It emits a pulse (into an `fs2.Topic`) after `fastLinkJS` is successful ...
- to the live server. Live server emits a server side event to the client.
- Client has a js script in it's html listening for these events which triggers a page refresh
- browser sends back it's page request and gets `index.html`
- index.html contains references to the hashed JS modules (or wasm companion files) reported by Scala.js.
- Browser resolves the ESModule graph...
- The output has already been processed so intra-module imports reference the content-hashed filenames.
- Many Scala.js modules do not change between edits. They are served with immutable caching, so the browser can reuse them without re-downloading everything.
- In the example above, we reference a concrete version of webawesome by rewriting the import to a CDN URL. That dependency is also cacheable independently of the local app bundle.

Page reload is _very_ fast.

The Scala.js linker is incremental, but keeps its state in memory. So `fastLinkJS` always links once when a Mill
process starts, even if its result is cached on disk: `mill -w example.serve` takes a few seconds longer to start, and
the first edit is then as quick as the rest, rather than relinking every module.

### Production Workflow

The `assembleSite` command:
- runs fullLinkJS
- generates an index.html with the correct content-hashed references to the linked JS files
- copies the linked JS files into the task destination directory
- copies index.html into the task destination directory
- copies assets into the task destination directory when `assetsDir` exists

You can then serve that output locally with the command printed by `mill show example.serveCommand`.



