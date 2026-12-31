package io.eezo.http

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.logging.Handler as LogHandler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

import scala.jdk.CollectionConverters.*

class ClientIpWarningSuite extends munit.FunSuite with ServerFixtures {

  private val declared  = Some("Fly-Client-IP")
  private val forwarded = "X-Forwarded-For" -> Seq("198.51.100.4")

  private val undeclaredText =
    "a request with an X-Forwarded-For header took the Peer IP as its Client IP: if a proxy is in " +
      "front of this application, set EEZO_CLIENT_IP_HEADER to the header in which the proxy " +
      "writes the address of the client as one value"

  private def declaredText(name: String) =
    "a request with an X-Forwarded-For header took the Peer IP as its Client IP, because it had " +
      s"no single valid address in the declared header $name: set EEZO_CLIENT_IP_HEADER to the " +
      "header in which the proxy writes the address of the client as one value"

  private final class Written {
    private val lines            = new ConcurrentLinkedQueue[String]()
    val warning: ClientIpWarning = new ClientIpWarning(line => { val _ = lines.add(line) })
    def all: List[String]        = lines.asScala.toList
  }

  test("the first fallback with an X-Forwarded-For header is told to declare a header") {
    val written = new Written
    written.warning.observe(Map(forwarded), None)
    assertEquals(written.all, List(undeclaredText))
  }

  test("a fallback under a declaration names the declared header") {
    val written = new Written
    written.warning.observe(Map(forwarded, "Fly-Client-IP" -> Seq("unknown")), declared)
    assertEquals(written.all, List(declaredText("Fly-Client-IP")))
  }

  test("more fallbacks write no more, and the name of the header is read in any case") {
    val written = new Written
    for (name <- Seq("x-forwarded-for", "X-FORWARDED-FOR", "X-Forwarded-For"))
      written.warning.observe(Map(name -> Seq("198.51.100.4")), None)
    assertEquals(written.all, List(undeclaredText))
  }

  test("a fallback with no X-Forwarded-For header writes nothing and leaves the warning unused") {
    val written = new Written
    written.warning.observe(Map.empty, None)
    written.warning.observe(Map("Fly-Client-IP" -> Seq("unknown")), declared)
    assertEquals(written.all, Nil)
    written.warning.observe(Map(forwarded), None)
    assertEquals(written.all, List(undeclaredText))
  }

  test("a request whose declared header is valid writes nothing and leaves the warning unused") {
    val written = new Written
    written.warning.observe(Map(forwarded, "Fly-Client-IP" -> Seq("198.51.100.4")), declared)
    assertEquals(written.all, Nil)
    written.warning.observe(Map(forwarded), declared)
    assertEquals(written.all, List(declaredText("Fly-Client-IP")))
  }

  test("many first requests at the same time write one warning") {
    val threads = 16
    for (_ <- 1 to 200) {
      val written = new Written
      val barrier = new CyclicBarrier(threads)
      val racing  = List.fill(threads)(Thread.ofPlatform().daemon().start { () =>
        val _ = barrier.await()
        written.warning.observe(Map(forwarded), None)
      })
      racing.foreach(_.join())
      assertEquals(written.all, List(undeclaredText))
    }
  }

  private val whence: RouteTable = RouteTable(
    Seq(Route.Http(Method.GET, PathPattern.parse("/whence"), _ => Response.status(204)))
  )

  private val anyClient = Seq("X-Forwarded-For" -> "198.51.100.4")

  test("two servers that share the warning write it one time, for a request the server answers") {
    val written = new Written
    for (_ <- 1 to 2)
      serving(whence, clientIpWarning = written.warning) { (_, port) =>
        for (_ <- 1 to 2)
          assertEquals(send(port, "GET", "/whence", None, anyClient).statusCode(), 204)
      }
    assertEquals(written.all, List(undeclaredText))
  }

  test("a server whose requests carry a valid declared header writes no warning") {
    val written = new Written
    serving(whence, clientIpHeader = declared, clientIpWarning = written.warning) { (_, port) =>
      val valid = anyClient :+ ("Fly-Client-IP" -> Loopback)
      assertEquals(send(port, "GET", "/whence", None, valid).statusCode(), 204)
    }
    assertEquals(written.all, Nil)
  }

  test("every server shares the warning of the process unless a suite gives it another") {
    assert(HttpConfig().clientIpWarning eq ClientIpWarning.ofTheProcess)
    assert(HttpConfig().clientIpWarning eq HttpConfig(dev = true).clientIpWarning)
  }

  test("the warning goes to the server's logger, at WARNING") {
    val name    = "Client-IP-Of-This-Suite"
    val records = new ConcurrentLinkedQueue[LogRecord]()
    val handler = new LogHandler {
      override def publish(record: LogRecord): Unit =
        if (record.getMessage.contains(name)) { val _ = records.add(record) }
      override def flush(): Unit = ()
      override def close(): Unit = ()
    }
    val logger = Logger.getLogger("io.eezo.http")
    logger.addHandler(handler)
    try new ClientIpWarning().observe(Map(forwarded), Some(name))
    finally logger.removeHandler(handler)
    assertEquals(
      records.asScala.toList.map(record => (record.getLevel, record.getMessage)),
      List((Level.WARNING, declaredText(name)))
    )
  }
}
