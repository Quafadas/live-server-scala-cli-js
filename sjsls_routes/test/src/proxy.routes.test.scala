package io.github.quafadas.sjsls

import org.http4s.HttpApp
import org.http4s.Request
import org.http4s.Response
import org.http4s.Uri
import org.http4s.client.Client
import org.http4s.headers.Host

import com.comcast.ip4s.Port

import cats.effect.IO
import cats.effect.Ref

import munit.CatsEffectSuite

class ProxyRoutesSuite extends CatsEffectSuite:

  given scribe.Scribe[IO] = scribe.cats[IO]

  /** A backend that answers with the path and query it received. */
  private def echoBackend(seen: Ref[IO, List[String]]): Client[IO] = Client.fromHttpApp(HttpApp[IO] {
    req =>
      val target =
        req.uri.path.renderString + req.uri.query.renderString.prependedAll(if req.uri.query.isEmpty then "" else "?")
      seen.update(_ :+ target).as(Response[IO]().withEntity(target))
  })

  private def forwarded(prefix: String, requestUri: String): IO[List[String]] =
    for
      seen <- Ref.of[IO, List[String]](Nil)
      routes <- proxyConf(Port.fromInt(8999), Some(prefix)).use(
        conf => IO.pure(makeProxyRoutes(echoBackend(seen), conf)(summon))
      )
      request = Request[IO](uri = Uri.unsafeFromString(requestUri)).putHeaders(Host("localhost", Some(3000)))
      _ <- routes(request).value
      paths <- seen.get
    yield paths

  test("the proxy forwards the path unchanged, prefix included") {
    assertIO(forwarded("/api", "/api/hello"), List("/api/hello"))
  }

  test("a deeper prefix is not doubled") {
    assertIO(forwarded("/portfolio", "/portfolio/api/me"), List("/portfolio/api/me"))
  }

  test("the query string is forwarded") {
    assertIO(forwarded("/api", "/api/search?q=bond&page=2"), List("/api/search?q=bond&page=2"))
  }

end ProxyRoutesSuite
