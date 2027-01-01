package io.eezo

import java.io.{ByteArrayOutputStream, IOException, PrintStream}
import java.net.{ServerSocket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

import io.eezo.config.Config
import io.eezo.config.support.ConfigFileLoader
import io.eezo.core.{Id, Redacted}
import io.eezo.core.html.Tags.{body, html, p}
import io.eezo.core.support.Captured.captured
import io.eezo.db.{DbApp, Schema, SchemaError, Table}
import io.eezo.db.engine.{ConnectionUnavailable, Database, Installed}
import io.eezo.http.{Handler, HttpServer, Method, PathPattern, Response, Route, RouteTable}

/** The umbrella's entry trait: both layers stacked, `EezoApp extends HttpApp with DbApp`.
  *
  * What this suite pins: `sbt run` on an `EezoApp` answers `Nil` through the database layer, which
  * installs a `Database` around the http layer's `boot`, and `dev` is the one override, the drift
  * check under that same `Database` and then the http layer's dev server. Both are overrides of a
  * hook each layer implements (`program`, `devServer`), and the compiler refuses a trait that
  * stacks the two layers without overriding `program`, so the suite also pins that a hand stacking
  * in either order does not compile. No Postgres is needed: `Database.connect` never waits on the
  * network, since the pool fills in the background, so a bogus URL installs and closes without a
  * query, and the drift check skips an empty schema and warns about a database it cannot reach.
  */
class EezoAppSuite extends munit.FunSuite {

  io.eezo.http.ServerFixtures.quietAccessLog()

  private val client = HttpClient.newHttpClient()

  /** An application that records, instead of serving, whether a `Database` was installed. Under
    * `dev` it does serve, on a port picked by [[freePort]], and its one page records the same thing
    * at request time.
    */
  private class Recording extends EezoApp {
    var booted                                   = false
    var bootedUnderDb                            = false
    @volatile var servedUnderDb: Option[Boolean] = None

    private val page: Handler = _ => {
      servedUnderDb = Some(Installed.installed)
      Response.Ok(html(body(p("ok"))))
    }

    override def schema: Schema     = Schema.empty
    override def routes: RouteTable =
      RouteTable(Seq(Route.Http(Method.GET, PathPattern.parse("/"), page)))

    override lazy val port: Int = freePort()

    override def databaseUrl: String = "jdbc:postgresql://nowhere:1/none"

    override def boot(): Unit = {
      booted = true
      bootedUnderDb = Installed.installed
    }
  }

  /** A port nobody is listening on right now. `HttpServer.run` binds the application's `port` and
    * hands back no handle, so a test cannot ask the server which ephemeral port it took and picks
    * one up front instead.
    */
  private def freePort(): Int = {
    val socket = new ServerSocket(0)
    try socket.getLocalPort
    finally socket.close()
  }

  /** Runs `dev` on `app` for real and hands `body` the answer to `GET /` once the server is up.
    *
    * `serve` is final and `HttpServer.run` blocks until the server stops, so the command runs on
    * its own thread and `HttpServer.stop` brings the server down afterwards: `run` returns, `serve`
    * returns, and `withDatabase` uninstalls and closes on the way out, the same unwinding a SIGTERM
    * causes through the shutdown hook. The thread ends normally, which is what the callers'
    * "uninstalled once the dev server stops" assertions are about.
    *
    * The join waits 15 s because closing a pool whose database is down is not quick: HikariCP's
    * shutdown waits for its connection adder, whose retry backoff sleeps up to its 5 s login
    * timeout and cannot be interrupted. A drift check against a dead database has already spent the
    * 5 s acquire timeout before the page is served, so a 5 s join leaves no margin at all.
    */
  private def developing(app: Recording)(body: HttpResponse[String] => Unit): Unit = {
    val thread = new Thread(() => { app.run(List("dev")); () }, "eezo-dev")
    thread.setDaemon(true)
    thread.start()
    try body(awaitPage(app.port))
    finally {
      HttpServer.stop()
      thread.join(15000)
      assert(!thread.isAlive, "dev did not return once the server was stopped")
    }
  }

  /** `GET /` on `port`, retried while the server is still coming up. */
  private def awaitPage(port: Int): HttpResponse[String] = {
    val request  = HttpRequest.newBuilder(URI.create(s"http://localhost:$port/")).GET().build()
    val deadline = System.nanoTime() + 10_000_000_000L
    def attempt(): HttpResponse[String] =
      try client.send(request, HttpResponse.BodyHandlers.ofString())
      catch {
        case _: IOException if System.nanoTime() < deadline =>
          Thread.sleep(50)
          attempt()
      }
    attempt()
  }

  test("no arguments runs boot with a Database installed, and uninstalls it after") {
    val app = new Recording
    assertEquals(app.run(Nil), 0)
    assert(app.booted)
    assert(app.bootedUnderDb, "boot on an EezoApp must see the installed Database")
    assert(!Installed.installed, "the Database is uninstalled once boot returns")
  }

  test("dev serves the app with the reload client on, under a Database, and never boots") {
    val app = new Recording
    developing(app) { page =>
      assertEquals(page.statusCode(), 200)
      assert(page.body().contains("/eezo/reload"), page.body())
      assertEquals(app.servedUnderDb, Some(true), "dev on an EezoApp serves under the Database")
    }
    assert(!app.booted, "dev is the dev server, not the program")
    assert(!Installed.installed, "the Database is uninstalled once the dev server stops")
  }

  test("dev runs the drift check before serving, and serves anyway when the database is down") {
    val app = new Recording {
      override def schema: Schema      = Widgets
      override def databaseUrl: String = "jdbc:postgresql://localhost:1/none"
    }
    val err   = new ByteArrayOutputStream()
    val saved = System.err
    System.setErr(new PrintStream(err))
    try
      developing(app) { page =>
        assert(err.toString.contains("drift check skipped, database unreachable"), err.toString)
        assertEquals(page.statusCode(), 200)
        assert(page.body().contains("/eezo/reload"), page.body())
      }
    finally System.setErr(saved)
    assert(!app.booted)
  }

  test("a ConnectionUnavailable out of a handler is a 500 at the request boundary") {
    // The database layer's environment failure is not in the http layer's sealed set, and http cannot
    // name it; only here, where both layers meet, can a test show it lands in the 500 arm.
    val app = new Recording {
      private val starved: Handler = _ =>
        throw new ConnectionUnavailable(
          "no database connection within 250 ms from the pool of size 1",
          new java.sql.SQLTransientConnectionException("timed out")
        )
      override def routes: RouteTable =
        RouteTable(Seq(Route.Http(Method.GET, PathPattern.parse("/"), starved)))
    }
    developing(app) { page =>
      assertEquals(page.statusCode(), 500)
      assert(page.body().contains("no database connection within 250 ms"), page.body())
    }
  }

  test("both layers' commands are known: routes needs no database, help lists both") {
    val app                     = new Recording
    val (routesCode, routes, _) = captured(app.run(List("routes")))
    assertEquals(routesCode, 0)
    assert(routes.contains("GET /"), routes)

    val (helpCode, help, _) = captured(app.run(List("help")))
    assertEquals(helpCode, 0)
    List("dev", "routes", "db status", "db sync", "db freeze", "db migrate").foreach { c =>
      assert(help.linesIterator.exists(_.trim.startsWith(c)), s"$c missing from:\n$help")
    }
    assert(!app.booted)
  }

  /** An application whose build names [[Storefront]] and whose environment sets nothing, so its
    * read is refused. It records whether a `Database` was asked for, which a refused read must
    * never do: not for the program, not for the drift check `dev` runs first.
    */
  private class Refused extends Recording {
    var built = false

    override private[eezo] def environment: Map[String, String] = Map.empty

    override protected def database: Database = {
      built = true
      super.database
    }
  }

  private def refused(app: Refused, args: List[String]) =
    ConfigFileLoader.generating(classOf[StorefrontFile.type], Some("storefront.conf"))(
      captured(app.run(args))
    )

  private val missingKey =
    "[eezo] stripe.secretKey is missing: set STRIPE_SECRET_KEY, which application.conf names for it"

  test("a refused Config stops the program before withDatabase: exit 1, no Database built") {
    val app              = new Refused
    val (code, out, err) = refused(app, Nil)
    assertEquals(code, 1)
    assertEquals(out, "")
    assertEquals(err.linesIterator.toList, List(missingKey))
    assert(!app.built, "a Database was built for an application that cannot start")
    assert(!app.booted)
  }

  test("a refused Config stops dev before the drift check, with the same line") {
    val app            = new Refused
    val (code, _, err) = refused(app, List("dev"))
    assertEquals(code, 1)
    assertEquals(err.linesIterator.toList, List(missingKey))
    assert(!app.built, "dev built a Database, so the drift check ran, before the Config was read")
  }

  private class WrongLogin extends Refused {
    override private[eezo] def environment: Map[String, String] =
      Map("EEZO_LOGIN_ATTEMPTS" -> "0", "EEZO_LOGIN_THROTTLING" -> "of")
  }

  private val wrongLogin = List(
    """[eezo] EEZO_LOGIN_THROTTLING is "of": it must be on or off""",
    """[eezo] EEZO_LOGIN_ATTEMPTS is "0": it must be a whole number of 1 or more"""
  )

  test("a wrong variable of the login throttling stops run and dev with no Database built") {
    List(Nil, List("dev")).foreach { args =>
      val app              = new WrongLogin
      val (code, out, err) = captured(app.run(args))
      assertEquals(code, 1)
      assertEquals(out, "")
      assertEquals(err.linesIterator.toList, wrongLogin)
      assert(!app.built, "a Database was built for an application that cannot start")
      assert(!app.booted)
    }
  }

  test("a refused Config and a wrong variable of the login throttling are one refusal") {
    val (code, _, err) = refused(new WrongLogin, Nil)
    assertEquals(code, 1)
    assertEquals(err.linesIterator.toList, missingKey :: wrongLogin)
  }

  test("a db command and a job on DbApp alone work with a wrong variable of the login throttling") {
    val (listed, _, usage) = captured(new WrongLogin().run(List("db", "ddl")))
    assertEquals(listed, 0, usage)
    var ran = false
    val job = new DbApp {
      override private[eezo] def environment: Map[String, String] = (new WrongLogin).environment
      override def schema: Schema                                 = Schema.empty
      override def databaseUrl: String = "jdbc:postgresql://nowhere:1/none"
      override def boot(): Unit        = ran = true
    }
    assertEquals(captured(job.run(Nil)), (0, "", ""))
    assert(ran)
  }

  test("a good boot writes the numbers of the login throttling once, on run and on dev") {
    val app = new Recording {
      override private[eezo] def environment: Map[String, String] =
        Map("EEZO_LOGIN_CONCURRENCY" -> "1")
      override protected def devServer(): Unit = ()
    }
    List(Nil, List("dev")).foreach { args =>
      val (code, out, _) = captured(app.run(args))
      assertEquals(code, 0)
      assertEquals(
        out.linesIterator.toList,
        List(
          "[eezo] login throttling: 5 per pair, 25 per network, window 60s, 1 in progress, " +
            "16 waiting, 100000 entries"
        )
      )
    }
  }

  test("help lists config once on the umbrella, though both layers bring it") {
    val (code, out, _) = captured(new Recording().run(List("help")))
    assertEquals(code, 0)
    assertEquals(out.linesIterator.count(_.trim.startsWith("config")), 1, out)
  }

  test("an unknown first argument is exit 2 on the umbrella too") {
    val (code, _, err) = captured(new Recording().run(List("deploy")))
    assertEquals(code, 2)
    assert(err.contains("unknown command: deploy"), err)
  }

  test(
    "a SchemaError out of the program is exit 1 with the line, and the Database is uninstalled"
  ) {
    // On `main` the whole dispatch sat under one `SchemaError` catch; the database layer's guard now
    // covers the chain after its own arms too, so the program keeps that answer.
    val app = new Recording {
      override def boot(): Unit = throw SchemaError("boom")
    }
    val (code, _, err) = captured(app.run(Nil))
    assertEquals(code, 1)
    assert(err.contains("boom"), err)
    assert(!Installed.installed, "the Database is uninstalled even when boot throws")
  }

  test("stacking the two layers by hand does not compile, in either order") {
    // `program` is concrete in both layers, so a trait that inherits both must override it and say
    // which; `EezoApp` says the database layer's. Without that override the compiler refuses the
    // stacking, and with it a user's own `Main` cannot boot with no `Database` installed by
    // writing the supertypes in the wrong order.
    val dbFirst = compileErrors("""
      object Wrong extends io.eezo.db.DbApp with io.eezo.http.HttpApp {
        override def schema: io.eezo.db.Schema       = io.eezo.db.Schema.empty
        override def routes: io.eezo.http.RouteTable = io.eezo.http.RouteTable.empty
      }
    """)
    val httpFirst = compileErrors("""
      object Wrong extends io.eezo.http.HttpApp with io.eezo.db.DbApp {
        override def schema: io.eezo.db.Schema       = io.eezo.db.Schema.empty
        override def routes: io.eezo.http.RouteTable = io.eezo.http.RouteTable.empty
      }
    """)
    List(dbFirst, httpFirst).foreach { e =>
      assert(!e.contains("Not found"), s"the snippet did not resolve, so it proves nothing: $e")
      assert(e.contains("conflicting members"), e)
      assert(e.contains("program"), e)
    }
  }
}

/** One table, so `dev`'s drift check has something to ask the database about. */
private case class Widget(id: Id[Widget], name: String) derives Table

private object Widgets extends Schema { val widgets = table[Widget] }

/** Read by this suite alone, since the installed value is global to the JVM. */
private final case class Payments(secretKey: Redacted) derives Config

private final case class Storefront(stripe: Payments) derives Config

private object StorefrontFile extends Config.Root.Generated {
  val root: Config.Root[Storefront] = Config.root[Storefront]
}
