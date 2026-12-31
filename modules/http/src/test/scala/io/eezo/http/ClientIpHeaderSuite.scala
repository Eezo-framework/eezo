package io.eezo.http

import io.eezo.core.html.Tags.p
import io.eezo.core.support.Captured.captured

class ClientIpHeaderSuite extends munit.FunSuite {

  private val table: RouteTable =
    RouteTable(Seq(Route.Http(Method.GET, PathPattern.parse("/"), _ => Response.Ok(p("ok")))))

  private def booted(config: HttpConfig): List[String] = {
    val (_, out, _) = captured {
      HttpServer.start(port = 0, routes = table, config = config).stop()
      0
    }
    out.linesIterator.toList
  }

  private val fromThePeer =
    "[eezo] the Client IP is the Peer IP: EEZO_CLIENT_IP_HEADER names no header"

  private val fromTheHeader =
    "[eezo] the Client IP comes from the Fly-Client-IP header, which EEZO_CLIENT_IP_HEADER names"

  test("the declared header is the value of the variable, without the spaces around it") {
    val declared = Some("Fly-Client-IP")
    assertEquals(ClientIpHeader.declaredIn(Map(ClientIpHeader.EnvVar -> "Fly-Client-IP")), declared)
    assertEquals(
      ClientIpHeader.declaredIn(Map(ClientIpHeader.EnvVar -> " Fly-Client-IP ")),
      declared
    )
  }

  test("an absent, empty or blank variable declares no header") {
    assertEquals(ClientIpHeader.declaredIn(Map("CLIENT_IP_HEADER" -> "Fly-Client-IP")), None)
    for (blank <- Seq("", "  "))
      assertEquals(ClientIpHeader.declaredIn(Map(ClientIpHeader.EnvVar -> blank)), None)
  }

  test("production boot prints one line, and it says that the Client IP is the Peer IP") {
    assertEquals(booted(HttpConfig()), List(fromThePeer))
  }

  test("production boot prints one line, and it names the declared header") {
    assertEquals(booted(HttpConfig(clientIpHeader = Some("Fly-Client-IP"))), List(fromTheHeader))
  }

  test("dev boot prints the same line one time, after the route listing") {
    assertEquals(booted(HttpConfig(dev = true)), List("1 route:", "  GET /", fromThePeer))
    assertEquals(
      booted(HttpConfig(dev = true, clientIpHeader = Some("Fly-Client-IP"))),
      List("1 route:", "  GET /", fromTheHeader)
    )
  }
}
