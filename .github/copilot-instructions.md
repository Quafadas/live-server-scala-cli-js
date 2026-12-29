# Copilot Instructions

## Project Overview

`live-server-scala-cli-js` (published as `io.github.quafadas::sjsls`) is a Scala JS live development server that aims to replicate the Vite.js experience without Vite. It provides:
- Live reload on file changes via Server-Sent Events (SSE)
- Hot CSS/LESS application without page reload
- HTTP proxy server support
- Auto-open browser on startup
- Support for Scala CLI and no-build-tool modes in the CLI, and for Mill through the Mill plugin (`plugin/`)

## Build System: Mill

This project uses **Mill** as its build tool; the version is in the header of `build.mill`. The Mill wrapper script (`./mill`) is checked in. JVM 21 is required.

CI will fail poorly formatted files. Make sure to run formatting before pushing.

## Discovery

To discover things about symbols in the codebase, use the scalex skill. e.g. `scalex search ContentHashScalaJSModule --kind trait` to find the location of the `ContentHashScalaJSModule` trait.

Or use metals MCP server.

ALWAYS prefer these two options _before_ using grep or manually inspecting JAR files.

### Mill Fundamentals

- `build.mill` is the root build file (header directives declare Mill version and JVM)
- Module dependencies and versions are centralised in the `V` object in `build.mill`
- Shared behaviour is expressed via traits: `FormatFix`, `FormatFixPublish`, `Testy`
- Individual modules define their own `package.mill` files
- Run `./mill resolve __` to list all available tasks
- Run `./mill <module>.<task>` to invoke a specific task, e.g. `./mill sjsls.jvm.compile`
- Use `./mill -w <task>` for watch mode (reruns on source change)

### Key Mill Commands

```bash
# IDE / setup
./mill mill.bsp.BSP/install          # Install BSP for Metals/IntelliJ

# Compilation
./mill __.compile                    # Compile all modules
./mill sjsls.jvm.compile             # Compile main module only

# Testing
./mill __.test                       # Unit and browser tests (native ones need clang)
./mill plugin.integration.testForked # Plugin integration tests (need terser and wasm-opt)
./mill sjsls.jvm.test.testOnly io.github.quafadas.sjsls.RoutesSuite
./mill sjsls.jvm.test.testOnly io.github.quafadas.sjsls.ChromeSuite
./mill sjsls.jvm.test.testOnly io.github.quafadas.sjsls.UtilityFcs

# Formatting (Scalafmt)
./mill mill.scalalib.scalafmt.ScalafmtModule/reformatAll __.sources

# Linting (Scalafix)
./mill __.fix

```

## Module Structure

```
live-server-scala-cli-js/
├── build.mill              # Root Mill build; V object with all versions; shared traits
├── playwrightVersion.mill  # Playwright version constant (imported into build.mill)
├── justfile                # Task runner shortcuts
├── mill                    # Mill wrapper script
├── sjsls/                  # The dev server and its CLI: sjsls.jvm and sjsls.native
│   ├── src/                # Shared sources; src-jvm/ and src-native/ hold the platform specific parts
│   └── test/src/           # Munit + Playwright tests (sjsls.jvm.test)
├── sjsls_routes/           # HTTP routes and proxy that sjsls depends on: sjsls_routes.jvm and sjsls_routes.native
├── plugin/                 # Mill plugin: dev server, content hashing and site assembly for user projects
│   ├── src/
│   ├── test/               # Unit tests (plugin.test)
│   └── integration/        # Runs the plugin in real builds (plugin.integration)
├── openspec/               # Specs, and changes in progress
└── site/                   # Documentation site (Laika + SiteModule)
    └── docs/
```


## Technology Stack

The typelevel stack.

## Testing

_ALWAYS_ add tests for each change.

Tests use **Munit** with **Cats Effect** and **Playwright** for browser integration tests.

Before running tests, you'll probably need to make sure that playwright is installed and ready. It should be installed as part of the `copilot-setup-steps` workflow.

```bash
# Run individual suites
./mill sjsls.jvm.test.testOnly io.github.quafadas.sjsls.ChromeSuite
./mill sjsls.jvm.test.testOnly io.github.quafadas.sjsls.RoutesSuite
./mill sjsls.jvm.test.testOnly io.github.quafadas.sjsls.UtilityFcs

# Run all tests
./mill __.test
```

Tests that start a real server use `CatsEffectSuite` from munit-cats-effect and allocate an `http4s` client as a resource. Playwright tests launch a headless browser to verify live reload behaviour.

## CI/CD

The CI pipeline (`.github/workflows/ci.yml`) runs on PRs and pushes to main:

1. **Format and Scalafix**: `./mill mill.scalalib.scalafmt.ScalafmtModule/checkFormatAll __.sources` and `./mill __.fix --check`
2. **Test CLI**: `./mill __.test`
3. **Test Plugin**: the `plugin.integration` suites, split over several jobs

These run in parallel. To fix the first, run `./mill __.fix` and then the formatter.

Publishing to Maven Central is triggered automatically when a `v*` tag is pushed. The Copilot agent setup workflow (`.github/workflows/copilot-setup-steps.yml`) pre-compiles semantic DB files for IDE support.
