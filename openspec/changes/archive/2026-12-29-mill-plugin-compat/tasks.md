## 1. Loadable by current Mill

- [x] 1.1 Compile the plugin with `V.scalaLts`
- [x] 1.2 Make `mill-libs` compile-only; keep `mill-libs-scalajslib-config-1` at the build's Mill version
- [x] 1.3 Fail links early, with the fix, when `mill-libs-scalajslib-config-1` doesn't match the running Mill
- [x] 1.4 Integration test loading the published plugin in real Mill builds (this build's Mill, and 1.4.2 with and without the pin)

## 2. Features

- [x] 2.1 Use `assets/index.html` as the page in `siteGen` and `assembleSite`
- [x] 2.2 `clientRoutesPrefix`; `lcs` as an anonymous task
- [x] 2.3 `fullLinkModuleSplitStyle`
- [x] 2.4 Empty `smallModulesFor` means `FewestModules`
- [x] 2.5 Link `fastLinkJS` once in each new Mill process

## 3. Docs and verification

- [x] 3.1 `site/docs/plugin.md`: artifact suffix, Mill versions, config-1 pin, Scala.js version, settings, own index.html
- [x] 3.2 `./mill plugin.test` and `./mill plugin.integration.testForked`
