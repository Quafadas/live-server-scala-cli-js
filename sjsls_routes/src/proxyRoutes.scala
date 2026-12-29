package io.github.quafadas.sjsls

import org.http4s.HttpRoutes
import org.http4s.client.Client
import org.http4s.server.Router
import org.http4s.server.middleware.Logger

import com.comcast.ip4s.Host
import com.comcast.ip4s.Port

import scribe.Scribe

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.kernel.Resource
import cats.effect.std.Random
import cats.syntax.all.*

import io.github.quafadas.sjsls.ProxyConfig.Equilibrium
import io.github.quafadas.sjsls.ProxyConfig.LocationMatcher
import io.github.quafadas.sjsls.ProxyConfig.Server

/** @param traceRequests
  *   log every request and response, bodies included, at trace level. Expensive, whether or not the logger shows them.
  */
def makeProxyRoutes(
    client: Client[IO],
    proxyConfig: Option[(Equilibrium, String)],
    traceRequests: Boolean = false
)(logger: Scribe[IO]): HttpRoutes[IO] =
  proxyConfig match
    case Some((pc, pathPrefix)) =>
      given R: Random[IO] = Random.javaUtilConcurrentThreadLocalRandom[IO]
      val proxy = Router(pathPrefix -> HttpProxy.servers[IO](pc, client, pathPrefix).head._2)
      if traceRequests then
        Logger.httpRoutes[IO](
          logHeaders = true,
          logBody = true,
          redactHeadersWhen = _ => false,
          logAction = Some((msg: String) => logger.trace(msg))
        )(proxy)
      else proxy
      end if

    case None =>
      HttpRoutes.empty[IO]

end makeProxyRoutes

/** @param anyHostName
  *   Accept requests whatever host name they were sent to. Meant for a server reachable from the network, which has
  *   names we can't know. Otherwise only `localhost` and IP addresses are accepted, so that a web page can't reach the
  *   backend through a DNS name of its own that it points at this machine (DNS rebinding).
  */
def proxyConf(
    proxyTarget: Option[Port],
    pathPrefix: Option[String],
    anyHostName: Boolean = false
): Resource[IO, Option[(Equilibrium, String)]] =
  proxyTarget
    .zip(pathPrefix)
    .traverse {
      (pt, prfx) =>
        IO(
          (
            Equilibrium(
              ProxyConfig.HttpProxyConfig(
                servers = NonEmptyList(
                  Server(
                    listen = pt,
                    serverNames = if anyHostName then List.empty else List("localhost"),
                    locations = List(
                      ProxyConfig.Location(
                        matcher = LocationMatcher.Prefix(prfx),
                        proxyPass = "http://$backend"
                      )
                    )
                  ),
                  List()
                ),
                upstreams = List(
                  ProxyConfig.Upstream(
                    name = "backend",
                    servers = NonEmptyList(
                      ProxyConfig.UpstreamServer(
                        host = Host.fromString("localhost").get,
                        port = pt,
                        weight = 5
                      ),
                      List()
                    )
                  )
                )
              )
            ),
            prfx
          )
        )

    }
    .toResource
