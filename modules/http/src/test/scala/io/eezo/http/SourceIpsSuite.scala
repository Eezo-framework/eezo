package io.eezo.http

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress

class SourceIpsSuite extends munit.FunSuite {

  test("direct gives the same address to the peer and to the client") {
    val address = InetAddress.getByName("192.0.2.1")
    val ips     = SourceIps.direct(address)
    assertEquals(ips.peer, address)
    assertEquals(ips.client, address)
  }

  test("loopback is direct with the loopback address of the machine") {
    assertEquals(SourceIps.loopback, SourceIps.direct(InetAddress.getLoopbackAddress))
  }

  test("a request built by hand has the loopback source IPs") {
    val byHand =
      Request(Method.GET, "/", Map.empty, Map.empty, Array.emptyByteArray, Map.empty)
    assertEquals(byHand.sourceIps, SourceIps.loopback)
  }

  test("the far end of a connection gives the peer, whatever its port") {
    val address = InetAddress.getByName("192.0.2.1")
    assertEquals(
      HttpServer.sourceIpsOf(new InetSocketAddress(address, 50123)),
      SourceIps.direct(address)
    )
  }

  test("a connection with no IP address is refused as a 400, never taken for the loopback") {
    val farEnds = Seq[SocketAddress](null, InetSocketAddress.createUnresolved("far.invalid", 80))
    farEnds.foreach { farEnd =>
      val refusal = intercept[BadRequest](HttpServer.sourceIpsOf(farEnd))
      assertEquals(refusal.detail, "the connection has no peer IP address", clue(farEnd))
    }
  }
}
