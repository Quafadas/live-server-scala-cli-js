## Why

A consumer on Mill 1.4.2 needed three pins and three overrides to use the plugin:

- The newest plugin (`sjsls_plugin_mill1_3.10`) is compiled with Scala 3.10, so no released Mill (all compile build files with Scala 3.9) can load it.
- The plugin depends on Mill's own libraries at the version it was built with, and `mill-libs-scalajslib-config-1` must match the running Mill exactly, or linking fails with `NoSuchMethodError`.
- The Scala.js version is the linker on the build classpath (`ScalaJSConfigModule` makes `scalaJSVersion` final), which is not documented.
- An `assets/index.html` makes `siteGen` fail with `FileAlreadyExistsException`, so a project can't bring its own page.
- Setting the client routes prefix means overriding the `lcs` worker, which Mill warns about (not `AutoCloseable`).
- The release link can't use a different module split from the dev link without a second module.

## What Changes

- Compile the plugin with `V.scalaLts` (3.9.0): artifact `sjsls_plugin_mill1_3.9`.
- `mill-libs` becomes compile-only. `mill-libs-scalajslib-config-1` stays a dependency at the Mill version the plugin is built with (1.3.1); a link fails early, with the fix, when it doesn't match the running Mill.
- `assets/index.html`, when present, is the page in `siteGen`/`serve` and `assembleSite`. Live reload is injected only if the page doesn't already listen on `/refresh/v1/sse`; with content hashing, module references are pointed at hashed names.
- New settings: `clientRoutesPrefix`, `fullLinkModuleSplitStyle`. `lcs` becomes an anonymous task.
- `smallModulesFor` empty (the default) means `FewestModules` rather than a linker error.
- `fastLinkJS` links once in each new Mill process, so the first edit under `serve` is incremental, and in-memory output is there after a restart.
- A new integration test loads the published plugin into real Mill builds.

## Capabilities

### Modified Capabilities

- `plugin`

## Impact

- **Code**: `plugin/package.mill`, `plugin/src/refresh_plugin.scala`, `plugin/src/ScalaJsWebAppModule.scala`, new `plugin/src/SjslsScalaJSConfigModule.scala`.
- **Artifact**: published as `sjsls_plugin_mill1_3.9`.
- **Behaviour**: overrides of `lcs` with `Task.Worker` still compile. Projects with an `assets/index.html` now get that page instead of the generated one.
