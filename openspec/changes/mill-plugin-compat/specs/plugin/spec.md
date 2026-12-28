## ADDED Requirements

### Requirement: Loadable by Mill

The plugin SHALL be compiled with the Scala version Mill uses for build files, and SHALL NOT bring Mill's own libraries (`mill-libs`) onto the build classpath. When `mill-libs-scalajslib-config-1` on the build classpath doesn't match the running Mill, linking SHALL fail with a message naming the dependency to add.

#### Scenario: Supported Mill
- **WHEN** a build on the Mill version the plugin is built with lists only the plugin in `mvnDeps`
- **THEN** the build compiles and `fastLinkJS`, `siteGen` and `assembleSite` succeed

#### Scenario: Newer Mill
- **WHEN** a build on a newer Mill lists the plugin and `com.lihaoyi::mill-libs-scalajslib-config-1:$MILL_VERSION`
- **THEN** the build compiles and links

### Requirement: User supplied index.html

When `assetsDir` contains `index.html`, it SHALL be the page served in development and written by `assembleSite`, instead of the generated page.

#### Scenario: Page without live reload
- **WHEN** the page doesn't refer to `/refresh/v1/sse`
- **THEN** in development the live-reload script is inserted before `</body>`

#### Scenario: Page with its own live reload
- **WHEN** the page refers to `/refresh/v1/sse`
- **THEN** in development it is served unchanged (apart from hashed module references)

#### Scenario: Content-hashed modules
- **WHEN** the module is a `ScalaJsWebAppModule`
- **THEN** references to linked modules by their plain name point at the hashed names, and in development the import map is added unless the page has one

### Requirement: Client routes prefix

`clientRoutesPrefix` SHALL set the dev server's client routing prefix.

### Requirement: Link once per process

`fastLinkJS` SHALL link in each new Mill process, even when its result is cached on disk.

#### Scenario: Restarted dev server
- **WHEN** `serve` starts in a new Mill process with `fastLinkJS` cached
- **THEN** `fastLinkJS` links at startup, the linked modules are served, and the first edit relinks incrementally

### Requirement: Release split style

`fullLinkModuleSplitStyle`, when set, SHALL be the module split style of `fullLinkJS` only.
