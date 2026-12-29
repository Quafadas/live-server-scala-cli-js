package io.github.quafadas.sjsls
import java.net.URI

import com.comcast.ip4s.Host
import com.comcast.ip4s.IpAddress
import com.comcast.ip4s.Ipv6Address
import com.comcast.ip4s.Port
import com.comcast.ip4s.host

import scribe.Scribe

import cats.effect.IO

/** Where to open the browser for a server bound to `host`. The "any interface" addresses aren't ones you can visit. */
private[sjsls] def browserUri(host: Host, port: Port, path: String): URI =
  // An IP address can also come as a Hostname, depending on how the Host was made
  val visit = IpAddress.fromString(host.toString) match
    case Some(ip) if ip.toString == "0.0.0.0" || ip.toString == "::" => "localhost"
    case Some(ip: Ipv6Address)                                       => s"[$ip]"
    case _                                                           => host.toString
  URI(s"http://$visit:$port/${path.stripPrefix("/")}")
end browserUri

def openBrowser(openBrowserAt: Option[String], port: Port, host: Host = host"localhost")(
    logger: Scribe[IO]
): IO[Unit] =
  openBrowserAt match
    case None        => logger.trace("No openBrowserAt flag set, so no browser will be opened")
    case Some(value) => platformBrowse(browserUri(host, port, value))(logger)
