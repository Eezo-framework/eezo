package io.eezo.http

import java.net.InetAddress
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

import org.eclipse.jetty.websocket.api.Session as ClientSession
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

  private def seenBy(headers: Seq[(String, String)]): SourceIps = {
    val seen  = new LinkedBlockingQueue[SourceIps]()
    val route = Route.Http(
      Method.GET,
      PathPattern.parse("/whence"),
      request => {
        seen.put(request.sourceIps)
        Response.status(204)
      }
    )
    serving(RouteTable(Seq(route))) { (_, port) =>
      assertEquals(send(port, "GET", "/whence", None, headers).statusCode(), 204)
    }
    Option(seen.poll()).getOrElse(fail("the handler never ran"))
  }

  test("a handler reads the address of its connection as the peer and as the client") {
    assertEquals(seenBy(Nil), SourceIps.direct(connectedFrom))
  }

  test("a header that names another address changes neither the peer nor the client") {
    assertEquals(seenBy(forged), SourceIps.direct(connectedFrom))
  }

  test("a WebSocket endpoint reads the address of its connection as the peer and as the client") {
    val seen  = new LinkedBlockingQueue[SourceIps]()
    val route = Route.Ws(
      PathPattern.parse("/live"),
      request => {
        seen.put(request.sourceIps)
        new WsListener {}
      }
    )
    serving(RouteTable(Seq(route))) { (_, port) =>
      val sockets = new WebSocketClient()
      sockets.start()
      try {
        val listener = new ClientSession.Listener.AbstractAutoDemanding {}
        sockets
          .connect(listener, URI.create(s"ws://$Loopback:$port/live"))
          .get(10, TimeUnit.SECONDS)
          .close()
      } finally sockets.stop()
    }
    val ips = Option(seen.poll()).getOrElse(fail("the endpoint was never built"))
    assertEquals(ips, SourceIps.direct(connectedFrom))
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
