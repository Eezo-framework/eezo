package elsewhere

class SourceIpsVisibilitySuite extends munit.FunSuite {

  test("an application cannot build a peer and a client that differ with the constructor") {
    val errors = compileErrors(
      "import java.net.InetAddress.getByName\n" +
        "new io.eezo.http.SourceIps(getByName(\"192.0.2.1\"), getByName(\"192.0.2.2\"))"
    )
    assert(clue(errors).contains("cannot be accessed"), errors)
  }

  test("an application cannot build a peer and a client that differ with apply") {
    val errors = compileErrors(
      "import java.net.InetAddress.getByName\n" +
        "io.eezo.http.SourceIps(getByName(\"192.0.2.1\"), getByName(\"192.0.2.2\"))"
    )
    assert(clue(errors).contains("object SourceIps"), errors)
    assert(clue(errors).contains("does not take parameters"), errors)
  }

  test("an application cannot change one address of a SourceIps with copy") {
    val errors = compileErrors(
      "import java.net.InetAddress.getByName\n" +
        "io.eezo.http.SourceIps.loopback.copy(client = getByName(\"192.0.2.2\"))"
    )
    assert(clue(errors).contains("cannot be accessed"), errors)
  }

  test("an application reads both addresses and builds a SourceIps from one address") {
    val errors = compileErrors(
      "import java.net.InetAddress.getByName\n" +
        "val ips = io.eezo.http.SourceIps.direct(getByName(\"192.0.2.1\"))\n" +
        "(ips.peer, ips.client, io.eezo.http.SourceIps.loopback)"
    )
    assertEquals(errors, "")
  }

  test("an application builds the SourceIps of a request that came through a proxy") {
    val errors = compileErrors(
      "import java.net.InetAddress.getByName\n" +
        "io.eezo.http.SourceIps.behindProxy(getByName(\"192.0.2.1\"), getByName(\"192.0.2.2\"))"
    )
    assertEquals(errors, "")
  }

  test("an application cannot read the Client network") {
    val errors = compileErrors("io.eezo.http.SourceIps.loopback.clientNetwork")
    assert(clue(errors).contains("can only be accessed from package io.eezo"), errors)
  }
}
