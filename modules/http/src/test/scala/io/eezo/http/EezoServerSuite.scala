package io.eezo.http

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.ServerSocketChannel
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import io.eezo.core.html.Html
import io.eezo.core.html.Tags.*
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.util.thread.VirtualThreadPool
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler

/** The server, booted for real on an ephemeral port and driven over the loopback.
  *
  * This is the suite that retires the risk `research/http-server.md` section 12 names: four
  * configuration knobs whose Jetty defaults the research calls defects.
  */
class EezoServerSuite extends munit.FunSuite with ServerFixtures {

  private val hello: RouteTable =
    RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/hello"),
          _ => Response.Ok(html(body(h1("hello, eezo"))))
        )
      )
    )

  private def listener(
      server: HttpServer
  ): (bound: InetSocketAddress, host: Option[String], port: Int) = {
    val connector = server.jetty.getConnectors.head.asInstanceOf[ServerConnector]
    val channel   = connector.getTransport.asInstanceOf[ServerSocketChannel]
    val bound     = channel.getLocalAddress.asInstanceOf[InetSocketAddress]
    (bound = bound, host = Option(connector.getHost), port = server.port)
  }

  private def withBoundAddress(config: HttpConfig)(
      use: ((bound: InetSocketAddress, host: Option[String], port: Int)) => Unit
  ): Unit = {
    val server = HttpServer.start(0, hello, config)
    try use(listener(server))
    finally server.stop()
  }

  private def assertReachable(bound: InetSocketAddress, port: Int, target: String): Unit = {
    assert(port > 0)
    assertEquals(bound.getPort, port)
    val uri     = new URI("http", null, target, port, "/hello", null, null)
    val request = HttpRequest.newBuilder(uri).timeout(requestTimeout).build()
    assertEquals(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), 200)
  }

  test("the default listener binds all interfaces") {
    assertEquals(HttpConfig().host, None)
    serving(hello) { (server, port) =>
      val (bound, host, _) = listener(server)
      assertEquals(host, None)
      assert(bound.getAddress.isAnyLocalAddress)
      assertReachable(bound, port, target = "127.0.0.1")
    }
  }

  test("dev also binds all interfaces by default") {
    serving(hello, dev = true) { (server, port) =>
      val (bound, host, _) = listener(server)
      assertEquals(host, None)
      assert(bound.getAddress.isAnyLocalAddress)
      assertReachable(bound, port, target = "127.0.0.1")
    }
  }

  test("dev binds only the requested IPv4 loopback on an ephemeral port") {
    val config = HttpConfig(dev = true, host = Some("127.0.0.1"))
    withBoundAddress(config) { case (bound, host, port) =>
      assertEquals(host, config.host)
      assertEquals(bound.getAddress, InetAddress.getByName("127.0.0.1"))
      assertReachable(bound, port, target = "127.0.0.1")
    }
  }

  test("the listener binds IPv6 loopback when available") {
    val available = try {
      new ServerSocket(0, 1, InetAddress.getByName("::1")).close()
      true
    } catch { case _: java.net.SocketException => false }
    assume(available)
    val config = HttpConfig(host = Some("::1"))
    withBoundAddress(config) { case (bound, host, port) =>
      assertEquals(host, config.host)
      assertEquals(bound.getAddress, InetAddress.getByName("::1"))
      assertReachable(bound, port, target = "::1")
    }
  }

  test("localhost binds a loopback address") {
    withBoundAddress(HttpConfig(host = Some("localhost"))) { case (bound, host, port) =>
      assertEquals(host, Some("localhost"))
      assert(bound.getAddress.isLoopbackAddress)
      assertReachable(bound, port, target = bound.getAddress.getHostAddress)
    }
  }

  test("an unavailable address fails startup") {
    val failure = intercept[java.io.IOException] {
      HttpServer.start(0, hello, HttpConfig(host = Some("192.0.2.1"))).stop()
    }
    assertEquals(failure.getMessage, "Failed to bind to /192.0.2.1:0")
  }

  test("a blank host override fails startup") {
    List("", "  ").foreach { host =>
      val failure = intercept[IllegalArgumentException] {
        HttpServer.start(0, hello, HttpConfig(host = Some(host))).stop()
      }
      assertEquals(
        failure.getMessage,
        "HttpApp.host cannot be blank. Use None to listen on all interfaces."
      )
    }
  }

  test("the dev serving line brackets IPv6 addresses exactly once") {
    assertEquals(HttpServer.servingLine(None, 8080), "serving on http://localhost:8080")
    assertEquals(
      HttpServer.servingLine(Some("127.0.0.1"), 9000),
      "serving on http://127.0.0.1:9000"
    )
    assertEquals(HttpServer.servingLine(Some("::1"), 8080), "serving on http://[::1]:8080")
    assertEquals(HttpServer.servingLine(Some("[::1]"), 8080), "serving on http://[::1]:8080")
  }

  List("production" -> Nil, "dev" -> List("dev")).foreach { case (mode, args) =>
    test(s"HttpApp binds to the configured IPv4 loopback in $mode") {
      val chosenPort = freePort()
      val app        = new HttpApp {
        override def routes: RouteTable   = hello
        override def port: Int            = chosenPort
        override def host: Option[String] = Some(Loopback)
        override def secret: Secret       = EezoServerSuite.this.secret
      }
      val runner = new Thread(() => { val _ = app.run(args) }, "eezo-host-run")
      runner.setDaemon(true)
      runner.start()
      try {
        assertEquals(awaiting(chosenPort, "/hello").statusCode(), 200)
        val server        = HttpServer.current.getOrElse(fail("HttpApp has no running server"))
        val (bound, _, _) = listener(server)
        assertEquals(bound, new InetSocketAddress(Loopback, chosenPort))
      } finally {
        HttpServer.stop()
        runner.join(5000)
      }
    }
  }

  test("a malformed IPv6 literal fails startup without a wildcard fallback") {
    intercept[java.io.IOException] {
      HttpServer.start(0, hello, HttpConfig(host = Some("[::invalid]"))).stop()
    }
  }

  test("run blocks until stop brings the server down, then returns and frees the port") {
    // `run` hands back no handle, so it goes on its own thread and `stop` is the way back. That
    // thread ends normally, not by interrupt: the same unwinding a SIGTERM causes through the
    // shutdown hook, which is what lets whatever wrapped `run` reach its `finally`.
    val port     = freePort()
    var returned = false
    val runner   = new Thread(
      () => {
        HttpServer.run(port, hello)
        returned = true
      },
      "eezo-run"
    )
    runner.setDaemon(true)
    runner.start()
    try assertEquals(awaiting(port, "/hello").statusCode(), 200)
    finally {
      HttpServer.stop()
      runner.join(5000)
    }
    assert(returned, "run did not return after stop")
    intercept[java.io.IOException](get(port, "/hello"))
  }

  // Here rather than with the other drain tests: `run` and `stop` share one slot for the whole
  // process, and suites run side by side, so every test that uses them lives in this one suite,
  // where they run one after the other.
  test("stop on a server run is holding goes through the same drain and returns without throwing") {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val held    = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/held"),
          _ => {
            entered.countDown()
            release.await()
            Response.Ok(Html.text("finished"))
          }
        )
      )
    )
    val port     = freePort()
    var returned = false
    val runner   = new Thread(
      () => {
        HttpServer.run(port, held, HttpConfig(secret = secret))
        returned = true
      },
      "eezo-drain-run"
    )
    runner.setDaemon(true)
    runner.start()
    try {
      assertEquals(awaiting(port, HttpServer.HealthPath).statusCode(), 200)
      val _ = client.sendAsync(
        HttpRequest.newBuilder(URI.create(s"http://$Loopback:$port/held")).GET().build(),
        HttpResponse.BodyHandlers.ofString()
      )
      assert(entered.await(5, TimeUnit.SECONDS), "the held handler never started")
      val began = System.nanoTime()
      HttpServer.stop()
      val took = Duration.ofNanos(System.nanoTime() - began)
      assert(clue(took).compareTo(HttpServer.StopTimeout) >= 0, "stop did not wait on the drain")
      assert(clue(took).compareTo(HttpServer.StopTimeout.plusSeconds(1)) < 0, "stop overran")
    } finally {
      release.countDown()
      HttpServer.stop()
      runner.join(5000)
    }
    assert(returned, "run did not return after stop")
  }

  // Here for the same reason: `serve` ends in `run`, and `run` owns the one slot.
  test("the layout an application names is the one its server frames content in") {
    val chosen = freePort()
    val app    = new HttpApp {
      override def routes: RouteTable =
        RouteTable(Seq(Route.Http(Method.GET, PathPattern.parse("/"), _ => Response.Ok(p("hi")))))
      override def port: Int      = chosen
      override def layout: Layout = (_, _, content) => html(body(div(content)))
    }
    val runner = new Thread(() => { val _ = app.run(Nil) }, "eezo-layout-run")
    runner.setDaemon(true)
    runner.start()
    try
      assertEquals(
        awaiting(chosen, "/").body(),
        "<!DOCTYPE html><html><body><div><p>hi</p></div></body></html>"
      )
    finally {
      HttpServer.stop()
      runner.join(5000)
    }
  }

  test("stop with nothing running is a no-op") {
    HttpServer.stop()
  }

  test("a handwritten route renders HTML produced by the core DSL") {
    serving(hello) { (_, port) =>
      val response = get(port, "/hello")
      assertEquals(response.statusCode(), 200)
      assertEquals(
        response.headers().firstValue("Content-Type").orElse(""),
        "text/html; charset=utf-8"
      )
      assertEquals(response.body(), "<html><body><h1>hello, eezo</h1></body></html>")
    }
  }

  test("the handler runs on a virtual thread") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/thread"),
          _ => Response.Ok(Html.text(s"virtual=${Thread.currentThread().isVirtual}"))
        )
      )
    )
    serving(routes) { (_, port) =>
      assertEquals(get(port, "/thread").body(), plainly("virtual=true"))
    }
  }

  test("the thread pool is a VirtualThreadPool with no semaphore ceiling") {
    serving(hello) { (server, _) =>
      val pool = server.jetty.getThreadPool match {
        case p: VirtualThreadPool => p
        case other => fail(s"expected a VirtualThreadPool, got ${other.getClass.getName}")
      }
      assertEquals(pool.getMaxConcurrentTasks, 0)
    }
  }

  test("the WebSocket container overrides the three defaults the research calls defects") {
    serving(hello) { (server, _) =>
      val upgrade = Option(server.jetty.getDescendant(classOf[WebSocketUpgradeHandler]))
        .getOrElse(fail("the handler tree has no WebSocketUpgradeHandler"))
      val container = upgrade.getServerWebSocketContainer
      assertEquals(container.getIdleTimeout, Duration.ofMinutes(5))
      assertEquals(container.getMaxTextMessageSize, 1L * 1024 * 1024)
      assertEquals(container.getMaxOutgoingFrames, 64)
    }
  }

  test("an unmatched path is eezo's own 404 page, not Jetty's") {
    serving(hello) { (_, port) =>
      val response = getPage(port, "/nope")
      assertEquals(response.statusCode(), 404)
      assert(clue(response.body()).contains("404 Not Found"))
      assert(clue(response.body()).contains("/nope"))
    }
  }

  test("a matched path with the wrong method is a 405 carrying Allow") {
    serving(hello) { (_, port) =>
      val response = client.send(
        HttpRequest.newBuilder(URI.create(s"http://$Loopback:$port/hello")).DELETE().build(),
        HttpResponse.BodyHandlers.ofString()
      )
      assertEquals(response.statusCode(), 405)
      assertEquals(response.headers().firstValue("Allow").orElse(""), "GET")
    }
  }

  test("a body over the cap is a 413, and the handler never runs") {
    @volatile var ran = false
    val routes        = RouteTable(
      Seq(
        Route.Http(
          Method.POST,
          PathPattern.parse("/upload"),
          _ => { ran = true; Response.Ok(Html.text("ok")) }
        )
      )
    )
    serving(routes, maxBodySize = 16) { (_, port) =>
      val response = client.send(
        HttpRequest
          .newBuilder(URI.create(s"http://$Loopback:$port/upload"))
          .POST(HttpRequest.BodyPublishers.ofString("x" * 64))
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
      assertEquals(response.statusCode(), 413)
      assert(!ran)
    }
  }

  test("a handler reads the query string, the form body and the path parameters") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.POST,
          PathPattern.parse("/widgets/:id"),
          req =>
            Response.Ok(
              Html.text(
                s"${req.param[Int]("id")}|${req.queryParam("q").getOrElse("")}|${req.form.getOrElse("name", Nil).mkString}"
              )
            )
        )
      )
    )
    serving(routes) { (_, port) =>
      val response = submit(port, "/widgets/7?q=hi", handed(), "name=Tom+%26+Jerry")
      assertEquals(response.body(), plainly("7|hi|Tom &amp; Jerry"))
    }
  }

  test("a malformed percent escape in the query string or the form body is a 400, not a 500") {
    @volatile var ran = false
    val routes        = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/search"),
          _ => { ran = true; Response.Ok(Html.text("ok")) }
        ),
        Route.Http(
          Method.POST,
          PathPattern.parse("/widgets"),
          req => { ran = true; Response.Ok(Html.text(req.form.toString)) }
        )
      )
    )
    serving(routes) { (_, port) =>
      // `%FF` and `%C3` are well formed escapes, but the bytes they name are not UTF-8.
      for (query <- Seq("q=%", "q=%zz", "%=1", "q=%FF", "q=%C3")) {
        val reply = rawGet(port, s"/search?$query", Seq("Accept: text/html"))
        assert(clue(reply).startsWith("HTTP/1.1 400 "), clue(query))
        assert(
          reply.contains("<p>the query string is not valid percent encoded UTF-8</p>"),
          clue(query)
        )
      }
      // The form body is held to the same rule as the query string.
      for (
        body <- Seq("name=%", "name=50%", "%zz=1", "name=%FF", "name=%C3", "name=a%C3b", "%C3%28=1")
      ) {
        val response = submit(port, "/widgets", handed(), body, Seq(NamesHtml))
        assertEquals(response.statusCode(), 400, clue(body))
        assert(
          clue(response.body()).contains(
            "<p>the form body is not valid percent encoded UTF-8</p>"
          ),
          clue(body)
        )
      }
      assert(!ran)
    }
  }

  test("the query string and the form body agree on the edge sequences of UTF-8") {
    val routes = RouteTable(
      Seq(
        Route.Http(Method.GET, PathPattern.parse("/search"), _ => Response.Ok(Html.text("ok"))),
        Route.Http(
          Method.POST,
          PathPattern.parse("/widgets"),
          req => Response.Ok(Html.text(req.form.toString))
        )
      )
    )
    serving(routes) { (_, port) =>
      for (escape <- Seq("%C0%AF", "%ED%A0%80", "%F4%90%80%80", "%EF%BF%BE", "%c3%a9")) {
        val query = rawGet(port, s"/search?q=$escape").startsWith("HTTP/1.1 400 ")
        val form  = submit(port, "/widgets", handed(), s"name=$escape").statusCode() == 400
        assertEquals(form, query, clue(escape))
      }
    }
  }

  test("a byte body is written as it stands, with the headers the handler set") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/bytes"),
          _ =>
            Response(
              200,
              Seq("Content-Type" -> "text/plain; charset=utf-8"),
              Body.Bytes("hi".getBytes("UTF-8"))
            )
        )
      )
    )
    serving(routes) { (_, port) =>
      val response = get(port, "/bytes")
      assertEquals(response.body(), "hi")
      assertEquals(
        response.headers().firstValue("Content-Type").orElse(""),
        "text/plain; charset=utf-8"
      )
    }
  }

  test("an exception a handler throws is a redacted 500 in production and the message in dev") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.GET,
          PathPattern.parse("/boom"),
          _ => throw new IllegalStateException("connection refused")
        )
      )
    )
    serving(routes) { (_, port) =>
      val response = get(port, "/boom")
      assertEquals(response.statusCode(), 500)
      assert(!clue(response.body()).contains("connection refused"))
    }
    serving(routes, dev = true) { (_, port) =>
      assert(clue(get(port, "/boom").body()).contains("connection refused"))
    }
  }

  test("a form POST carrying _method=DELETE is dispatched to the DELETE route") {
    val routes = RouteTable(
      Seq(
        Route.Http(
          Method.POST,
          PathPattern.parse("/widgets/:id"),
          _ => Response.Ok(Html.text("posted"))
        ),
        Route.Http(
          Method.DELETE,
          PathPattern.parse("/widgets/:id"),
          req => Response.Ok(Html.text(s"destroyed ${req.param[String]("id")}"))
        )
      )
    )
    serving(routes) { (_, port) =>
      val response = submit(port, "/widgets/7", handed(), "_method=DELETE")
      assertEquals(response.body(), plainly("destroyed 7"))
    }
  }

  test("the dev server appends the reload client inside body, and production serves none") {
    serving(hello, dev = true) { (_, port) =>
      val page = get(port, "/hello").body()
      assert(clue(page).startsWith("<html><body><h1>hello, eezo</h1><script>"))
      assert(clue(page).endsWith("</script></body></html>"))
    }
    serving(hello) { (_, port) =>
      assertEquals(get(port, "/hello").body(), "<html><body><h1>hello, eezo</h1></body></html>")
    }
  }

  test("the dev server's own 404 page carries the reload client too") {
    serving(hello, dev = true) { (_, port) =>
      val response = getPage(port, "/nope")
      assertEquals(response.statusCode(), 404)
      assert(clue(response.body()).contains("<script>"))
    }
  }

  test("an HTTP GET on the reload path is an ordinary 404 on the dev server") {
    serving(hello, dev = true) { (_, port) =>
      assertEquals(get(port, Reload.path).statusCode(), 404)
    }
  }

  /** The whole reply, status line, headers and body, to a `GET` sent over a bare socket, for a
    * target the JDK's client refuses to send, such as a query string with a malformed percent
    * escape.
    */
  private def rawGet(port: Int, target: String, headers: Seq[String] = Nil): String = {
    val socket = new java.net.Socket(Loopback, port)
    try {
      socket.setSoTimeout(5000)
      socket.getOutputStream.write(
        (s"GET $target HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" +
          headers.map(_ + "\r\n").mkString + "\r\n")
          .getBytes(StandardCharsets.US_ASCII)
      )
      new String(socket.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    } finally socket.close()
  }
}
