Deployment
---

This project targets the dev loop. When comes to deploy however, I always hit the same problem. From discord;


> Ah, yeah, the classic SPA problem. While you develop, everything works because vite/react-scripts/... takes care of it. And    when you deploy, everything seems to work fine, because navigation works via the history object and doesn't really send new   requests. Only if you reload the page are you getting the 404. At least for modern SPAs and frameworks. There also was that   brief period where most SPAs used the fragment for navigation, which didn't have that problem.
>
> The main thing complicating things is that - in most cases - you also need to serve resources, so neither "proxy /api, everything else to index.html" nor "everything /app to index html, rest proxied" work directly.
>
> What I've seen a few times is:

>     - Everything at /api gets proxied
>     - Everything else is resolved as is
>     - index.html is the fallback document that you get instead of a 404.

This project provides a tiny helper library and an opinionated strategy to get over this hurdle, following exacltly the strategy laid out above.

# Scala-cli

I don't think it's possible run client side routing out of scala CLI, as you need to have control over the backend. However, it's easily possible to deploy a static site build with scalaJS to github pages.

```sh
scala-cli --power package . -o site -f --js-mode release
cp -r assets/. site # index.html, styles, images
```

In a GitHub workflow, that becomes

```yaml
name: Deploy

on:
  push:
    branches: ['main']

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: VirtusLab/scala-cli-setup@main
        with:
          power: true
          jvm: temurin:21
      - run: scala-cli --power package . -o site -f --js-mode release
      - run: cp -r assets/. site
      - uses: actions/upload-pages-artifact@v3
        with:
          path: site
  deploy:
    needs: build
    permissions:
      pages: write
      id-token: write
    environment:
      name: github-pages
      url: ${{ steps.deployment.outputs.page_url }}
    runs-on: ubuntu-latest
    steps:
      - id: deployment
        uses: actions/deploy-pages@v4
```

# Mill

With the [Mill plugin](plugin.md), `assembleSite` makes a directory with everything the browser needs. Put it in the backend's resources, and it is packaged with the backend:

```scala
package build

import mill.*, scalalib.*
import io.github.quafadas.sjsls.ScalaJsWebAppModule

object frontend extends ScalaJsWebAppModule:
  def scalaVersion = "3.8.2"
  // The page is served on every route below this one, so it loads its files from the root
  override def clientRoutesPrefix = Some("/ui")
end frontend

object backend extends ScalaModule:
  def scalaVersion = "3.9.0" // 3.9 or later, as sjsls_routes is compiled with it
  def mvnDeps = Seq(
    mvn"io.github.quafadas::sjsls_routes:@VERSION@",
    mvn"org.http4s::http4s-ember-server:0.23.38"
  )
  override def resources = Task { super.resources() ++ Seq(frontend.assembleSite()) }
end backend
```

Then add the frontend's routes to your own:

```scala
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import org.http4s.HttpRoutes
import org.http4s.dsl.io.*
import org.http4s.ember.server.EmberServerBuilder
import io.github.quafadas.sjsls.defaultFrontendRoutes

object Main extends IOApp.Simple:
  val api = HttpRoutes.of[IO] { case GET -> Root / "api" / "hello" => Ok("hello") }

  def run = EmberServerBuilder
    .default[IO]
    .withHost(host"0.0.0.0")
    .withPort(port"8080")
    .withHttpApp((api <+> defaultFrontendRoutes("ui")).orNotFound)
    .build
    .useForever
end Main
```

`mill backend.assembly` makes one jar with both, and the app is at `/ui`.

If you bring your own `index.html`, write its references from the root too (`src="/main.js"`, not `src="main.js"`): on `/ui/orders/42` the browser looks for a relative one below `/ui/orders`.

Files with a content hash in their name are sent with a header which lets browsers keep them for good. Browsers check for a new version of anything else, including `index.html`, before using it again.

Your backend's configuration and classes are on the same classpath, so only web files are served: scripts, styles, HTML, images, fonts and media. To serve something else too, add its extension: `defaultFrontendRoutes("ui", frontendExtensions + "json")`. To serve less, pass your own set, e.g. `Set("js", "css")`. Every file on the classpath with one of these extensions is public.

It is not hard to track back through this code to see what it's doing - it serves the JS from the server root, and any time it detects a request beginning with `ui`, simply returns `index.html`.

Remember - there is no misdirection as is common with bundlers and whatnot. Use the browser tools to help you see what's happening - it's extremely transparent.