# Config

The CLI launches an http server. It has a number of flags that can be used to configure it. Here is the current list of flags and what they do. You can see these flags by running ` --help` in your terminal.

```sh
cs launch io.github.quafadas::sjsls:latest.version -- --help

```


```
Usage:
    LiveServer --init <string>
    LiveServer [--project-dir <string>] [--out-dir <string>] [--port <integer>] [--proxy-target-port <integer>] [--proxy-prefix-path <string>] [--client-routes-prefix <string>] [--log-level <string>] [--build-tool <string>] [--browse-on-open-at <string>] [--prevent-browser-open] [--extra-build-args <string>]... [--styles-dir <string>] [--path-to-index-html <string>] [--build-tool-invocation <string>] [--inject-preloads] [--no-dezombify] [--log-file <string>] [--workspace-root <string>] [--workspace-uuid <string>] [--host <string>]

Scala JS live server

Options and flags:
    --help
        Display this help text.
    --version, -v
        Print the version number and exit.
    --init <string>
        Scaffold a new ScalaJS starter project in a subfolder with the given name, then exit.
    --project-dir <string>
        The fully qualified location of your project - e.g. c:/temp/helloScalaJS
    --out-dir <string>
        Where the compiled JS will be compiled to - e.g. c:/temp/helloScalaJS/.out. If no file is given, a temporary directory is created.
    --port <integer>
        The port you want to run the server on - e.g. 3000
    --proxy-target-port <integer>
        The port you want to forward api requests to - e.g. 8080
    --proxy-prefix-path <string>
        Match routes starting with this prefix - e.g. /api
    --client-routes-prefix <string>
        Routes starting with this prefix  e.g. /app will return index.html. This enables client side routing via e.g. waypoint
    --log-level <string>
        The log level. info, debug, error, trace)
    --build-tool <string>
        scala-cli, or none if something else builds your app. For Mill, use the Mill plugin
    --browse-on-open-at <string>
        A suffix to localhost where we'll open a browser window on server start - e.g. /ui/greatPage OR just `/` for root
    --prevent-browser-open
        prevent the browser from opening on server start
    --extra-build-args <string>
        Extra arguments to pass to the build tool
    --styles-dir <string>
        A fully qualified path to your styles directory with LESS files in - e.g. c:/temp/helloScalaJS/styles
    --path-to-index-html <string>
        a path to a directory which contains index.html. The entire directory will be served as static assets
    --build-tool-invocation <string>
        This string will be passed to an fs2 process which invokes the build tool. By default it's 'scala-cli', which is assumed to be on the path
    --inject-preloads
        Whether or not to attempt injecting module preloads into the index.html, potentially speeds up page load, but may not work with all servers and or cause instability in the refresh process.
    --no-dezombify
        Don't attempt to kill processes already using the specified port on startup. By default, they are killed.
    --log-file <string>
        Write server logs to this file path instead of (or in addition to) the console. Useful when running under Mill watch mode where stdout/stderr is managed per-task.
    --workspace-root <string>
        Absolute path to the project source root for Chrome DevTools automatic workspace folder integration. Defaults to the project directory (--project-dir, or the current working directory). Pass `none` to disable.
    --workspace-uuid <string>
        UUID to use in the Chrome DevTools workspace descriptor. If omitted a random UUID is generated at startup and reused for the lifetime of this CLI session.
    --host <string>
        The interface to bind the server to - e.g. 0.0.0.0 to make it reachable from your network. Default: localhost
```

# Examples;

## Scala-cli single module

Fire up a terminal in projectDir

```
| projectDir
├── hello.scala
```

```sh
cs launch io.github.quafadas::sjsls:@VERSION@
```
This is the classic [viteless](https://github.com/Quafadas/viteless/tree/main) example

## Styles baby, make it look good!

With styles.

```
| projectDir
├── hello.scala
├── styles
├── ├── index.less
```
Run

```sh
cs launch io.github.quafadas::sjsls:@VERSION@ -- --styles-dir styles
```

## Did I mention I want a full blown SPA?

With client side routing under `/app`?

```
| projectDir
├── hello.scala
├── styles
├── ├── index.less
```
Run

```sh
cs launch io.github.quafadas::sjsls:@VERSION@ -- --client-routes-prefix app
```

## Stop generating my HTML. I want to bring my own.

Okay.

```
| projectDir
├── hello.scala
├── assets
├── ├── index.less
├── ├── index.html
```
With
```sh
cs launch io.github.quafadas::sjsls:@VERSION@ -- --path-to-index-html fully/qualified/path/to/assets
```

Note: if you're brining your own html, drop the `--styles-dir` flag - reference `index.less` from your html and read [docs](https://lesscss.org) to get it working in browser.

***
You need to include this javascript script tag in the body html - otherwise neither the page nor its CSS is refreshed.

```html
<script>
    const build = document.querySelector('meta[name="sjsls-build"]')?.content;
    const sse = new EventSource("/refresh/v1/sse" + (build ? "?build=" + encodeURIComponent(build) : ""));
    sse.addEventListener("message", (e) => {
        const msg = JSON.parse(e.data);

        if ("PageRefresh" in msg) location.reload();

        // A stylesheet changed: load it again without reloading the page
        if ("AssetRefresh" in msg) {
            document.querySelectorAll('link[rel="stylesheet"]').forEach((link) => {
                if (link.href.includes(msg.AssetRefresh.path)) {
                    const url = new URL(link.href);
                    url.searchParams.set("t", Date.now());
                    link.href = url.toString();
                }
            });
        }
    });
</script>
```
***

## Full stack - need proxy to backend

With a backend running on `8080` and a frontend on `3000`, it is configured that requests beginning with `api` are proxied to localhost:8080.

```sh
cs launch io.github.quafadas::sjsls:@VERSION@ -- \
    --project-dir /Users/simon/Code/full-stack/frontend \
    --port 3000 \
    --proxy-prefix-path /api \
    --proxy-target-port 8080
```

## Mill

The command line doesn't run Mill. Use the [Mill plugin](../plugin.md), which serves your app and reloads the browser with `mill -w yourModule.serve`.

## Reach the dev server from another device

By default the server only listens on `localhost`. To open it from a phone or another machine on your network, bind to all interfaces:

```sh
cs launch io.github.quafadas::sjsls:@VERSION@ -- --host 0.0.0.0
```

Then browse to `http://<your-machine-ip>:<port>`. Live reload works for those browsers too. Only do this on a network you trust, because anyone who can reach the port can read the files being served.

## Static site, no build tool.

This would serve the static site build with the `docJar` tool.

```sh
C:\temp\live-server-scala-cli-js> cs launch io.github.quafadas::sjsls:@VERSION@ -- --path-to-index-html C:\\temp\\live-server-scala-cli-js\\out\\site\\live.dest\\site --build-tool none --browse-on-open-at /docs/index.html
```

If your build tool writes the JS to a different directory than the page, add `--out-dir path/to/its/output`. The page is refreshed when something in either directory changes.

Your pages need the script from [above](#stop-generating-my-html-i-want-to-bring-my-own) - otherwise no page refresh.
