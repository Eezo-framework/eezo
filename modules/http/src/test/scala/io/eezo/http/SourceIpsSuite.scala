package io.eezo.http

import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress

class SourceIpsSuite extends munit.FunSuite {

  private val peer = InetAddress.ofLiteral("192.0.2.7")

  test("direct gives the same address to the peer and to the client") {
    val address = InetAddress.getByName("192.0.2.1")
    val ips     = SourceIps.direct(address)
    assertEquals(ips.peer, address)
    assertEquals(ips.client, address)
  }

  test("loopback is direct with the loopback address of the machine") {
    assertEquals(SourceIps.loopback, SourceIps.direct(InetAddress.getLoopbackAddress))
  }

  test("behindProxy keeps the peer and takes the client that the proxy names") {
    val ips = SourceIps.behindProxy(peer, InetAddress.ofLiteral("2001:db8::1"))
    assertEquals(ips.peer, peer)
    assertEquals(ips.client, InetAddress.ofLiteral("2001:db8::1"))
  }

  private def flyDeclared(headers: (String, Seq[String])*): SourceIps =
    SourceIps.of(peer, headers.toMap, Some("Fly-Client-IP"))

  test("the one literal in the declared header is the client, and the peer stays the peer") {
    for (literal <- Seq("198.51.100.4", "2001:db8::1"))
      assertEquals(
        flyDeclared("Fly-Client-IP" -> Seq(literal)),
        SourceIps.behindProxy(peer, InetAddress.ofLiteral(literal)),
        clue(literal)
      )
  }

  test("a bracketed, a short and an IPv4 mapped literal give the address that they stand for") {
    val clients = Seq(
      "[2001:db8::1]"    -> "2001:db8::1",
      "127.1"            -> "127.0.0.1",
      "::ffff:192.0.2.1" -> "192.0.2.1"
    )
    for ((sent, client) <- clients)
      assertEquals(
        flyDeclared("Fly-Client-IP" -> Seq(sent)),
        SourceIps.behindProxy(peer, InetAddress.ofLiteral(client)),
        clue(sent)
      )
  }

  test("the lookup of the declared header ignores case, on both sides") {
    val client = InetAddress.ofLiteral("198.51.100.4")
    for (
      (sent, declared) <- Seq(
        "Fly-Client-IP" -> "fly-client-ip",
        "fly-client-ip" -> "Fly-Client-IP"
      )
    )
      assertEquals(
        SourceIps.of(peer, Map(sent -> Seq("198.51.100.4")), Some(declared)),
        SourceIps.behindProxy(peer, client),
        clue(declared)
      )
  }

  test("a request without the declared header has the peer as its client") {
    assertEquals(
      flyDeclared("X-Forwarded-For" -> Seq("198.51.100.4"), "X-Real-IP" -> Seq("198.51.100.4")),
      SourceIps.direct(peer)
    )
  }

  test("a declared header that holds no IP literal leaves the peer as the client") {
    val values = Seq(
      "unknown",
      "",
      " ",
      "192.0.2.1:80",
      "[2001:db8::1]:80",
      "192.0.2.1, 192.0.2.2",
      "192.0.2.256",
      "2001:db8::1::2",
      "fe80::1%no-such-scope"
    )
    for (value <- values)
      assertEquals(
        flyDeclared("Fly-Client-IP" -> Seq(value)),
        SourceIps.direct(peer),
        clue(value)
      )
  }

  test("a declared header that is there more than one time leaves the peer as the client") {
    val repeated = Seq(
      Seq("Fly-Client-IP" -> Seq("198.51.100.4", "198.51.100.5")),
      Seq("Fly-Client-IP" -> Seq("198.51.100.4", "198.51.100.4")),
      Seq("Fly-Client-IP" -> Seq("198.51.100.4"), "fly-client-ip" -> Seq("198.51.100.4"))
    )
    for (headers <- repeated)
      assertEquals(flyDeclared(headers*), SourceIps.direct(peer), clue(headers))
  }

  test("a host name in the declared header is never resolved, also when it does resolve") {
    assert(InetAddress.getAllByName("localhost").nonEmpty)
    assertEquals(flyDeclared("Fly-Client-IP" -> Seq("localhost")), SourceIps.direct(peer))
  }

  test("with no declared header, no header changes the client") {
    val forged = Map(
      "Fly-Client-IP"   -> Seq("198.51.100.4"),
      "X-Forwarded-For" -> Seq("198.51.100.4"),
      "X-Real-IP"       -> Seq("198.51.100.4")
    )
    assertEquals(SourceIps.of(peer, forged, None), SourceIps.direct(peer))
  }

  test("a request built by hand has the loopback source IPs") {
    val byHand =
      Request(Method.GET, "/", Map.empty, Map.empty, Array.emptyByteArray, Map.empty)
    assertEquals(byHand.sourceIps, SourceIps.loopback)
  }

  test("the far end of a connection gives the peer, whatever its port") {
    val address = InetAddress.getByName("192.0.2.1")
    assertEquals(
      HttpServer.sourceIpsOf(new InetSocketAddress(address, 50123), Map.empty, None),
      SourceIps.direct(address)
    )
  }

  test("a connection with no IP address is refused as a 400, never taken for the loopback") {
    val farEnds = Seq[SocketAddress](null, InetSocketAddress.createUnresolved("far.invalid", 80))
    farEnds.foreach { farEnd =>
      val refusal = intercept[BadRequest](
        HttpServer.sourceIpsOf(
          farEnd,
          Map("Fly-Client-IP" -> Seq("192.0.2.1")),
          Some("Fly-Client-IP")
        )
      )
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
