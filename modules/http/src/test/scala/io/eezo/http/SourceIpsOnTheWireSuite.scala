package io.eezo.http

import java.net.InetAddress
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

import org.eclipse.jetty.websocket.api.Session as ClientSession
import org.eclipse.jetty.websocket.client.ClientUpgradeRequest
import org.eclipse.jetty.websocket.client.WebSocketClient

object SourceIpsOnTheWire {
  val Ipv4 = "127.0.0.1"
  val Ipv6 = "[::1]"
}

abstract class SourceIpsOnTheWire(override protected val Loopback: String)
    extends munit.FunSuite
    with ServerFixtures {

  private val connectedFrom: InetAddress = InetAddress.getByName(Loopback)

  private val forged = Seq("X-Forwarded-For" -> "192.0.2.1", "Fly-Client-IP" -> "192.0.2.2")

  private val declared = Some("Fly-Client-IP")

  private def seenByEach(
      requests: Seq[Seq[(String, String)]],
      clientIpHeader: Option[String]
  ): Seq[SourceIps] = {
    val seen  = new LinkedBlockingQueue[SourceIps]()
    val route = Route.Http(
      Method.GET,
      PathPattern.parse("/whence"),
      request => {
        seen.put(request.sourceIps)
        Response.status(204)
      }
    )
    val answers = Seq.newBuilder[SourceIps]
    serving(RouteTable(Seq(route)), clientIpHeader = clientIpHeader) { (_, port) =>
      requests.foreach { headers =>
        assertEquals(send(port, "GET", "/whence", None, headers).statusCode(), 204, clue(headers))
        answers += Option(seen.poll()).getOrElse(fail("the handler never ran"))
      }
    }
    answers.result()
  }

  private def seenBy(headers: Seq[(String, String)]): SourceIps =
    seenByEach(Seq(headers), clientIpHeader = None).head

  test("a handler reads the address of its connection as the peer and as the client") {
    assertEquals(seenBy(Nil), SourceIps.direct(connectedFrom))
  }

  test("a header that names another address changes neither the peer nor the client") {
    assertEquals(seenBy(forged), SourceIps.direct(connectedFrom))
  }

  private def seenByEndpoint(
      headers: Seq[(String, String)],
      clientIpHeader: Option[String] = None
  ): SourceIps = {
    val seen  = new LinkedBlockingQueue[SourceIps]()
    val route = Route.Ws(
      PathPattern.parse("/live"),
      request => {
        seen.put(request.sourceIps)
        new WsListener {}
      }
    )
    serving(RouteTable(Seq(route)), clientIpHeader = clientIpHeader) { (_, port) =>
      val sockets = new WebSocketClient()
      sockets.start()
      try {
        val upgrade = new ClientUpgradeRequest(URI.create(s"ws://$Loopback:$port/live"))
        headers.foreach(upgrade.setHeader(_, _))
        sockets
          .connect(new ClientSession.Listener.AbstractAutoDemanding {}, upgrade)
          .get(10, TimeUnit.SECONDS)
          .close()
      } finally sockets.stop()
    }
    Option(seen.poll()).getOrElse(fail("the endpoint was never built"))
  }

  test("a WebSocket endpoint reads the address of its connection as the peer and as the client") {
    assertEquals(seenByEndpoint(Nil), SourceIps.direct(connectedFrom))
  }

  test("a handler reads the literal in the declared header as the client") {
    val literals = Seq("198.51.100.4", "2001:db8::1")
    assertEquals(
      seenByEach(literals.map(literal => Seq("Fly-Client-IP" -> literal)), declared),
      literals.map(each => SourceIps.behindProxy(connectedFrom, InetAddress.ofLiteral(each)))
    )
  }

  test("a WebSocket endpoint reads the literal in the declared header as the client") {
    for (literal <- Seq("198.51.100.4", "2001:db8::1"))
      assertEquals(
        seenByEndpoint(Seq("Fly-Client-IP" -> literal), declared),
        SourceIps.behindProxy(connectedFrom, InetAddress.ofLiteral(literal)),
        clue(literal)
      )
  }

  test("a request with no single literal in the declared header is served, as from its peer") {
    val fallbacks = Seq(
      Nil,
      Seq("Fly-Client-IP" -> "unknown"),
      Seq("Fly-Client-IP" -> ""),
      Seq("Fly-Client-IP" -> "localhost"),
      Seq("Fly-Client-IP" -> "192.0.2.1:80"),
      Seq("Fly-Client-IP" -> "192.0.2.1, 192.0.2.2"),
      Seq("Fly-Client-IP" -> "192.0.2.1", "Fly-Client-IP" -> "192.0.2.1"),
      Seq("Fly-Client-IP" -> "192.0.2.1", "Fly-Client-IP" -> "192.0.2.2")
    )
    assertEquals(
      seenByEach(fallbacks, declared),
      fallbacks.map(_ => SourceIps.direct(connectedFrom))
    )
  }
}

class SourceIpsOverIpv4Suite extends SourceIpsOnTheWire(SourceIpsOnTheWire.Ipv4)

class SourceIpsOverIpv6Suite extends SourceIpsOnTheWire(SourceIpsOnTheWire.Ipv6) {

  test(
    "one of the two suites connects from an address that a request built by hand does not have"
  ) {
    val connected = Seq(SourceIpsOnTheWire.Ipv4, SourceIpsOnTheWire.Ipv6).map(InetAddress.getByName)
    assert(connected.exists(_ != SourceIps.loopback.peer))
  }
}
