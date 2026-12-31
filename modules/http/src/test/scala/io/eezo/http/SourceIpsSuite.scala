package io.eezo.http

import java.net.Inet6Address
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

  private def networkOf(address: String): InetAddress =
    SourceIps.direct(InetAddress.getByName(address)).clientNetwork

  test("two IPv6 addresses of one /64 have one Client network, the prefix with its end at zero") {
    val network = InetAddress.getByName("2001:db8:1:2::")
    assertEquals(networkOf("2001:db8:1:2::1"), network)
    assertEquals(networkOf("2001:db8:1:2:ffff:ffff:ffff:ffff"), network)
  }

  test("two IPv6 addresses of different /64 prefixes have different Client networks") {
    assertNotEquals(networkOf("2001:db8:1:2::1"), networkOf("2001:db8:1:3::1"))
  }

  test("the Client network of an IPv4 address is that address") {
    assertEquals(networkOf("192.0.2.1"), InetAddress.getByName("192.0.2.1"))
    assertNotEquals(networkOf("192.0.2.1"), networkOf("192.0.2.2"))
  }

  test("the scope id of an IPv6 address is not in the Client network") {
    val bytes  = InetAddress.getByName("fe80::1").getAddress
    val scoped = Inet6Address.getByAddress("", bytes, 7)
    assertEquals(scoped.getHostAddress, "fe80:0:0:0:0:0:0:1%7")
    assertEquals(SourceIps.direct(scoped).clientNetwork.getHostAddress, "fe80:0:0:0:0:0:0:0")
  }
}
