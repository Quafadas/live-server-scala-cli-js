## Decisions

**Scala version.** The plugin is compiled with `V.scalaLts`, as `sjsls` and `sjsls_routes` already are, so everything the plugin puts on the build classpath is readable by Mill 1.3 to 1.5.

**Mill's libraries.** Mill puts `mill-libs` on the build classpath at its own version, so the plugin only compiles against it. `mill-libs-scalajslib-config-1` is not on Mill's classpath, and Mill's linker worker calls into it, so it must match the running Mill exactly. There is no way for a published POM to say "the running Mill's version", so the plugin depends on the version it was built with, and the repo builds with the oldest supported Mill (1.3.1). On later Mills, users add `com.lihaoyi::mill-libs-scalajslib-config-1:$MILL_VERSION`, which wins because it is newer. The jar has no version in its manifest, so the check reads it from the jar's file name and is skipped when that can't be done.

**User page.** `userIndexHtml` is `assets/index.html` when it exists. Assets are copied before the page is written, with `replaceExisting`, so the page always wins. The refresh script is not injected when the page already refers to `/refresh/v1/sse`.

**`lcs`.** It holds `fs2.Topic`s, so it can't be a cached task. Only `serve` uses it, so it is a `Task.Anon`, which needs neither serialisation nor `AutoCloseable`.

**Full-link split style.** `linkTask` is overridden, in Mill's package as `LinkerOutputDigest` already is, to replace the split style of the full-link config only.

**Cold first link.** A new Mill process restores `fastLinkJS` from the disk cache, so the in-memory incremental linker has no state and the first edit relinks every module (measured on a 163-module app: 10.8 s to the page refresh, all 163 re-written; with the link done at startup instead, the first edit re-wrote 2 modules and took 6.2 s, the remainder being a cold compiler). With `InMemoryFastLinkHashScalaJSModule` it is worse: the in-memory output is empty in a new process, so the page's modules 404 until the first edit. `linkerSession`, a `Task.Input` whose value is fixed per process, is an input of `fastLinkJS`, so the first `fastLinkJS` in each process links.
