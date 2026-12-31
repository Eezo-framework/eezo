package io.eezo.auth

import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.{Clock, Duration, Instant}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import io.eezo.core.Id
import io.eezo.core.html.Attrs
import io.eezo.core.html.Html
import io.eezo.core.html.Tags
import io.eezo.core.html.Url
import io.eezo.http.*
import org.eclipse.jetty.client.Request as HandshakeRequest
import org.eclipse.jetty.client.Response as HandshakeResponse
import org.eclipse.jetty.websocket.api.Session.Listener.AbstractAutoDemanding
import org.eclipse.jetty.websocket.client.ClientUpgradeRequest
import org.eclipse.jetty.websocket.client.JettyUpgradeListener
import org.eclipse.jetty.websocket.client.WebSocketClient

/** The password guard: who it says is behind a request, what it does to a route, and the three
  * routes it carries.
  *
  * Every user here is seeded with [[GuardSuite.cheap]], a precomputed strength 4 hash, rather than
  * through `Password.hash`. Hashing at the shipped strength 12 costs a quarter of a second, and a
  * suite that pays it per user is a suite somebody later marks as ignored. The one exception is the
  * test that compares a miss against a hit: what it measures is one bcrypt against another, so it
  * seeds its own user at the shipped strength, and it keeps that user to itself so that making the
  * rest of the suite cheaper can never quietly make it meaningless.
  */
class GuardSuite extends munit.FunSuite {

  import GuardSuite.*
  import SignInFixtures.*

  ServerFixtures.quietAccessLog()

  case class User(id: Id[User], email: String, password: Password)

  private val ann  = User(Id.gen(), "ann@example.com", cheap)
  private val rows = Map(ann.id -> ann)

  /** The counterpart to the shared `stale`: a second inside the default lifetime, which makes it
    * the oldest sign in still valid.
    */
  private val almostStale: Instant = now.minus(Guard.DefaultLifetime).plusSeconds(1)

  private val find: Id[User] => Option[User] = id => rows.get(id)

  private val credentials: String => Option[(Id[User], Password)] =
    email => rows.values.find(_.email == email).map(user => (user.id, user.password))

  /** Names no lifetime, so every test that uses it runs on `Guard.apply`'s own default. */
  private def guard: Guard[User] = Guard[User](find, credentials, clock = clock)

  /** A page behind the guard, so a test can tell "the handler ran" from "the wrapper answered". */
  private def page(method: Method = Method.GET, path: String = "/posts"): Route =
    Route.Http(method, PathPattern.parse(path), _ => Response.Ok(Html.text("the posts")))

  /** One guarded page and nothing else, for a test that only asks who gets through. */
  private def posts(g: Guard[User] = guard): RouteTable =
    RouteTable(Seq(g.required[Any].through(page())))

  /** What the guard answers `request` with, and whether the handler behind it ran. */
  private def watching(request: Request): (Response, Boolean) = {
    var ran     = false
    val watched = Route.Http(
      Method.GET,
      PathPattern.parse("/posts"),
      _ => { ran = true; Response.Ok(Html.text("the posts")) }
    )
    val response = RouteTable(Seq(guard.required[Any].through(watched))).dispatch(request)
    (response, ran)
  }

  /** The whole application a guard implies: its three routes, and one guarded page. */
  private def app(guarded: Guarded[Any], behind: Route = page()): RouteTable =
    RouteTable((guarded.carries :+ guarded.through(behind)).distinct)

  /** A browser whose session names `who`, signed in at `since`, which defaults to the reading every
    * guard here is fixed at, so a test with nothing to say about time reads as signed in just now.
    */
  private def signedIn(
      who: Id[User],
      method: Method = Method.GET,
      path: String = "/posts",
      since: Instant = now
  ) =
    browser(method, path).copy(session = signedInSession(who, since))

  /** A browser whose session names `who` and carries no stamp beside it: the shape every session
    * signed before the lifetime shipped has, and the one a forged escalation would most like.
    */
  private def stampless(who: Id[User], path: String = "/posts") =
    browser(Method.GET, path).copy(session = stamplessSession(who))

  /** A public page that offers the way out, the way a handwritten page or an application's layout
    * puts one on every screen it frames.
    */
  private def frontPage(g: Guard[User]): Route =
    Route.Http(
      Method.GET,
      PathPattern.parse("/"),
      request => Response.Ok(Html.text("the blog") ++ g.logoutForm(request))
    )

  private def whom(session: Session): Option[String] = session.reserved(Guard.UserEntry)

  /** A route nobody guarded whose handler asks who is there: the mistake itself, as a route. */
  private def unguarded: Route =
    Route.Http(
      Method.GET,
      PathPattern.parse("/posts"),
      request => Response.Ok(Html.text(guard.current(request).email))
    )

  /** The status and the page a booted server hands a browser that reaches [[unguarded]].
    *
    * Over the wire rather than through a route table, because the boundary that turns the mistake
    * into a response is private to `io.eezo.http` and a real request is the only thing that runs
    * it. The server takes an ephemeral port and comes down with the test.
    */
  private def visiting(dev: Boolean): (Int, String) = {
    val server = HttpServer.start(
      port = 0,
      routes = RouteTable(Seq(unguarded)),
      config = HttpConfig(dev = dev)
    )
    try {
      val port     = server.port
      val response = HttpClient
        .newHttpClient()
        .send(
          HttpRequest.newBuilder(URI.create(s"http://localhost:$port/posts")).GET().build(),
          HttpResponse.BodyHandlers.ofString()
        )
      (response.statusCode, response.body)
    } finally server.stop()
  }

  /** A client that demands its own events, since this side is not eezo's runtime. The abstract
    * class rather than the `AutoDemanding` interface, for the reason `WebSocketSuite` gives: Scala
    * emits a mixin forwarder for every default method of an interface, and Jetty binds its events
    * by reflecting over the methods a listener declares, so it would see two for one event.
    */
  private class ClientListener extends AbstractAutoDemanding

  /** A page that hands a browser the session it names, so that a handshake can carry a cookie eezo
    * itself signed. The signing is private to `modules/http`, so the server mints the cookie on the
    * way out of this page rather than the test writing one by hand.
    */
  private def handing(session: Session): Route =
    Route.Http(
      Method.GET,
      PathPattern.parse("/plant"),
      _ => Response.Ok(Html.text("planted")).withSession(session)
    )

  /** The session cookie a booted server set on the way out of [[handing]], ready to be sent back.
    */
  private def planted(port: Int): String =
    HttpClient
      .newHttpClient()
      .send(
        HttpRequest.newBuilder(URI.create(s"http://localhost:$port/plant")).GET().build(),
        HttpResponse.BodyHandlers.ofString()
      )
      .headers()
      .firstValue("Set-Cookie")
      .orElseThrow(() => new NoSuchElementException("the page handed back no session cookie"))
      .takeWhile(_ != ';')

  /** The status and the `WWW-Authenticate` a real upgrade at `/live` is answered with, for a
    * browser carrying `cookie` and, when there is none, for one carrying nothing at all.
    *
    * Read off the handshake through an upgrade listener, which Jetty calls with the response
    * whatever its status, because the `UpgradeException` the client throws carries the status code
    * but none of the headers.
    */
  private def upgrading(
      client: WebSocketClient,
      port: Int,
      cookie: Option[String]
  ): (Int, Option[String]) = {
    val answered = new AtomicReference[(Int, Option[String])](null)
    val reading  = new JettyUpgradeListener {
      override def onHandshakeResponse(
          request: HandshakeRequest,
          response: HandshakeResponse
      ): Unit =
        answered.set((response.getStatus, Option(response.getHeaders.get("WWW-Authenticate"))))
    }
    val upgrade = new ClientUpgradeRequest(URI.create(s"ws://localhost:$port/live"))
    cookie.foreach(value => upgrade.setHeader("Cookie", value))
    val failure = intercept[java.util.concurrent.ExecutionException](
      client.connect(new ClientListener, upgrade, reading).get()
    )
    Option(answered.get)
      .getOrElse(fail(s"the upgrade never reached the listener, failing with $failure"))
  }

  // ------------------------------------------------------------ the current user

  test("the current user is the row the session names") {
    assertEquals(guard.current(signedIn(ann.id)).email, "ann@example.com")
  }

  test("asking who is there on an unguarded route is a programming mistake, not a redirect") {
    // Driven through a route table rather than by calling the guard directly, because the mistake
    // is what a request to a route nobody guarded does: the handler runs, and the failure leaves
    // the table instead of becoming a refusal. Not an HTTP failure, which is why it comes out as a
    // plain `IllegalStateException` rather than as anything `modules/http` maps to a status. What a
    // browser is handed for it is the test below.
    val table  = RouteTable(Seq(unguarded))
    val thrown = intercept[IllegalStateException](table.dispatch(browser(Method.GET, "/posts")))
    assert(thrown.getMessage.contains("this route is not guarded"), thrown.getMessage)
    intercept[IllegalStateException](table.dispatch(signedIn(Id.gen[User]())))
  }

  test("the browser that made the mistake is handed a 500, told why in dev and nothing more") {
    val (told, page) = visiting(dev = true)
    assertEquals(told, 500)
    assert(page.contains("this route is not guarded"), page)

    val (shipped, redacted) = visiting(dev = false)
    assertEquals(shipped, 500)
    assert(!redacted.contains("this route is not guarded"), redacted)
    assert(redacted.contains("The server encountered an unexpected error."), redacted)
  }

  // ------------------------------------------------------- the current user, on the request

  /** A page that answers with whoever the request says is there, so the naming is visible in the
    * response rather than in a flag a passing test could leave unset.
    */
  private def naming: Route =
    Route.Http(
      Method.GET,
      PathPattern.parse("/posts"),
      request => Response.Ok(Html.text(request.currentUser.getOrElse("nobody")))
    )

  /** What the endpoint of an upgrade reads, which is `HttpServer`'s WebSocket creator in one line:
    * the route looked up on the table, the handshake request named by the table before anything is
    * built, and the endpoint run on what came back.
    *
    * It reads inside the endpoint rather than off the named request, because the endpoint is the
    * one place an application ever sees this: a naming the table performed and then dropped on the
    * floor would pass an assertion made on the request and still leave every live page anonymous.
    *
    * `guarded` says which of the two sockets an application mounts this is. Beside the guard's own
    * pages, which is the default, is the case only a table can answer: an upgrade nobody guarded is
    * still named, and it is the only one that can read all four sessions, since a guarded socket
    * refuses an anonymous handshake before its endpoint runs and would leave three of the four with
    * no endpoint to read anything. Behind the wrapper is the shape an application that guards its
    * live pages actually mounts, and the naming still has to reach the endpoint through it.
    */
  private def onUpgrade(request: Request, guarded: Boolean = false): Option[String] = {
    val seen     = new AtomicReference[Option[String]](Some("the endpoint never ran"))
    val declared = guard.required[Any]
    val socket   = Route.Ws(
      PathPattern.parse("/live"),
      upgrade => { seen.set(upgrade.currentUser); new WsListener {} }
    )
    val mounted = if (guarded) declared.through(socket) else socket
    val table   = RouteTable(declared.carries :+ mounted, declared.identify)
    table.dispatchWs(request.path) match {
      case Some((route, _)) => route.endpoint(table.identify(request)): Unit
      case None             => fail(s"no WebSocket route matched ${request.path}")
    }
    seen.get
  }

  test("the page the guard let through is handed a request that names the user") {
    val response = RouteTable(Seq(guard.required[Any].through(naming))).dispatch(signedIn(ann.id))
    assertEquals(response.status, 200)
    // The key as the session spells it, which is what an owner field holds and what a live page
    // compares its socket against.
    assertEquals(htmlOf(response), ann.id.show)
  }

  test("a page nobody guarded names nobody, however the visitor signed in") {
    assertEquals(htmlOf(RouteTable(Seq(naming)).dispatch(signedIn(ann.id))), "nobody")
  }

  test("the wrapper names nobody on an upgrade, which is the table's job and not its own") {
    val seen = new AtomicReference[Option[String]](Some("never ran"))
    val ws   = Route.Ws(
      PathPattern.parse("/live"),
      request => { seen.set(request.currentUser); new WsListener {} }
    )
    guard.required[Any].through(ws) match {
      case Route.Ws(_, endpoint, _) => endpoint(signedIn(ann.id, path = "/live")): Unit
      case other                    => fail(s"a Ws route came back as $other")
    }
    assertEquals(seen.get, None)
  }

  test(
    "an upgrade the table named carries the key of a sign in that is still good, and nobody else's"
  ) {
    assertEquals(onUpgrade(signedIn(ann.id, path = "/live")), Some(ann.id.show))
    assertEquals(onUpgrade(browser(Method.GET, "/live")), None)
    assertEquals(onUpgrade(signedIn(ann.id, since = stale, path = "/live")), None)
    assertEquals(onUpgrade(stampless(ann.id, path = "/live")), None)
  }

  test("a guarded upgrade reads the key off the request the table named, inside its endpoint") {
    // The shape an application that guards a live page mounts: the socket behind the guard's own
    // wrapper, in a table that names the handshake. The wrapper names nobody on an upgrade, so the
    // endpoint reads what the table wrote, and it has to survive being wrapped.
    assertEquals(
      onUpgrade(signedIn(ann.id, path = "/live"), guarded = true),
      Some(ann.id.show)
    )
  }

  test(
    "two guards' naming composes without the one that finds nobody erasing the one that found somebody"
  ) {
    // An application with two guards, one shorter lived than the other, exactly the shape
    // `Guard.apply`'s own `lifetime` parameter exists for. A sign in three hours old is still good
    // under the long guard's fortnight and already stale under the short guard's hour, so the two
    // disagree, the way an admin guard and a user guard would.
    val threeHoursAgo = now.minusSeconds(3 * 3600)
    val request       = signedIn(ann.id, since = threeHoursAgo)

    val long  = guard.required[Any]
    val short = Guard[User](find, credentials, lifetime = Duration.ofHours(1), clock = clock)
      .required[Any]

    assertEquals(long.identify(request).currentUser, Some(ann.id.show))
    assertEquals(short.identify(request).currentUser, None)

    // The table composes every declaration's `identify` with `andThen`, in whatever order the
    // declarations were mounted, so the fresh sign in one guard found has to survive a second
    // guard's `None` either way round.
    Seq(long -> short, short -> long).foreach { (first, second) =>
      assertEquals(
        first.identify.andThen(second.identify)(request).currentUser,
        Some(ann.id.show),
        "the guard that found nobody erased the sign in the other guard found"
      )
    }
  }

  // ------------------------------------------------------------ refusing

  test("an anonymous browser is sent to the login page and the handler never runs") {
    val (response, ran) = watching(browser(Method.GET, "/posts"))
    assertEquals(response.status, 303)
    assertEquals(response.header("Location"), Some("/login"))
    assert(!ran, "the handler behind the guard ran anyway")
  }

  test("a login url passed by position still redirects there, as it did before tokens existed") {
    // Pins the parameter order of a released signature: a third positional argument is `login`.
    val g       = Guard[User](find, credentials, Url.Mounted("/signin"))
    val refused = posts(g).dispatch(browser(Method.GET, "/posts"))
    assertEquals(refused.status, 303)
    assertEquals(refused.header("Location"), Some("/signin"))
  }

  test("a session naming a row that is gone is refused, and loses that entry on the way out") {
    val response = posts().dispatch(signedIn(Id.gen[User]()))
    assertEquals(response.status, 303)
    val session = response.session.getOrElse(fail("no session on the refusal"))
    assertEquals(whom(session), None, "the stale entry survived the refusal")
  }

  test("a signed in browser reaches the page") {
    val response = posts().dispatch(signedIn(ann.id))
    assertEquals(response.status, 200)
  }

  test("a WebSocket route refuses rather than redirecting, having no page to send anyone to") {
    val ws = Route.Ws(PathPattern.parse("/live"), _ => fail("the endpoint was built"))
    guard.required[Any].through(ws) match {
      case Route.Ws(_, endpoint, _) =>
        intercept[Forbidden](endpoint(browser(Method.GET, "/live")))
      case other => fail(s"a Ws route came back as $other")
    }
  }

  // ------------------------------------------------------------ how long a sign in lasts

  test("a sign in younger than the lifetime reaches the guarded handler") {
    val (response, ran) = watching(signedIn(ann.id, since = almostStale))
    assertEquals(response.status, 200)
    assert(ran, "a sign in still inside the lifetime never reached the handler")
    // A guarded read that ever rewrote the stamp would turn the absolute lifetime into a sliding
    // one, and every page merely reading the session would start costing a `Set-Cookie`.
    assertEquals(
      response.session.flatMap(_.reserved(Guard.StampEntry)),
      Some(Guard.stamped(almostStale)),
      "a guarded request that let the handler run touched the stamp on the way through"
    )
  }

  test("a stamp ahead of the clock is honoured, not refused as though it were stale") {
    assertEquals(posts().dispatch(signedIn(ann.id, since = now.plusSeconds(60))).status, 200)
  }

  test("a sign in older than the lifetime is refused, and the handler never runs") {
    val (response, ran) = watching(signedIn(ann.id, since = stale))
    assertEquals(response.status, 303)
    assertEquals(response.header("Location"), Some("/login"))
    assert(!ran, "an expired sign in reached the handler behind the guard")
  }

  test("a guard naming no lifetime lasts exactly a fortnight; a millisecond older does not count") {
    // `guard` names no lifetime and the fortnight is spelled as a literal, so a change to
    // `Guard.apply`'s real default shows up here rather than moving with the constant.
    val t = posts()
    assertEquals(t.dispatch(signedIn(ann.id, since = now.minus(Duration.ofDays(14)))).status, 200)
    assertEquals(
      t.dispatch(signedIn(ann.id, since = now.minus(Duration.ofDays(14)).minusMillis(1))).status,
      303
    )
  }

  test("the lifetime is the one the application named, not the default") {
    val t = posts(Guard[User](find, credentials, lifetime = Duration.ofMinutes(30), clock = clock))
    assertEquals(t.dispatch(signedIn(ann.id, since = now.minusSeconds(29 * 60))).status, 200)
    assertEquals(t.dispatch(signedIn(ann.id, since = now.minusSeconds(31 * 60))).status, 303)
  }

  test("an expired sign in is remembered the way an anonymous one is, path and query together") {
    val g       = guard
    val t       = app(g.required[Any])
    val refused = t.dispatch(
      signedIn(ann.id, since = stale).copy(query = Map("page" -> Seq("3")))
    )
    assertEquals(refused.status, 303)
    val marked = refused.session.getOrElse(fail("the refusal named no session"))
    assertEquals(marked.reserved(Guard.ReturnEntry), Some("/posts?page=3"))
  }

  test("a refusal takes the stamp out along with the user, leaving nothing stale behind") {
    val t = posts()

    val lapsed = t
      .dispatch(signedIn(ann.id, since = stale))
      .session
      .getOrElse(fail("the refusal named no session"))
    assertEquals(whom(lapsed), None, "the expired user entry survived the refusal")
    assertEquals(lapsed.reserved(Guard.StampEntry), None, "the expired stamp survived the refusal")

    val gone = t
      .dispatch(signedIn(Id.gen[User]()))
      .session
      .getOrElse(fail("the refusal named no session"))
    assertEquals(whom(gone), None)
    assertEquals(gone.reserved(Guard.StampEntry), None, "the stamp of a vanished user survived")
  }

  test("the current user of a request whose sign in has expired is an error, not a stale row") {
    intercept[IllegalStateException](guard.current(signedIn(ann.id, since = stale)))
  }

  test("a session naming nobody is anonymous whatever its stamp says, and never an error") {
    val t = posts()
    List(Instant.EPOCH, stale, almostStale, now, now.plusSeconds(60)).foreach { since =>
      val orphan = browser(Method.GET, "/posts").copy(
        session = Session.empty.withReserved(Guard.StampEntry, Guard.stamped(since))
      )
      val refused = t.dispatch(orphan)
      assertEquals(refused.status, 303, since.toString)
      assertEquals(refused.header("Location"), Some("/login"), since.toString)
      intercept[IllegalStateException](guard.current(orphan))
    }
  }

  test("a session naming no user is untouched by age: its entries and its token come back whole") {
    // What an anonymous browser really carries: an entry the application put there, a flash, and
    // the token dispatch minted into it. No `_user` and no stamp, so none of it is a sign in, and
    // that is the point: the lifetime is a property of the sign in, not of the session, so one
    // holding only these is worth nothing to a thief and is never worth expiring.
    //
    // The flash is a pending one, because the delivered map a request really arrives with is
    // `modules/http`'s own to build and is consumed by the response that follows either way. What
    // it pins here is the thing the guard decides, that it amends the session it was handed rather
    // than building a new one.
    val token     = Csrf.Token.gen()
    val anonymous =
      Csrf.carrying(Session.empty, token).set("cart", "two books").flash("notice", "saved")
    val visiting = browser(Method.GET, "/").copy(session = anonymous)
    val going    = browser(Method.GET, "/posts").copy(session = anonymous)

    // The second guard reads a clock ten years past every stamp this suite writes, so an age check
    // that ever started discarding sessions naming nobody would have fired by then.
    val ageless =
      Guard[User](find, credentials, clock = Clock.offset(clock, Duration.ofDays(3650)))

    List("on the hour" -> guard, "ten years on" -> ageless).foreach { case (when, g) =>
      val seen = RouteTable(Seq(frontPage(g))).dispatch(visiting)
      assertEquals(htmlOf(seen), "the blog", s"an anonymous browser was offered a way out, $when")
      assertEquals(seen.session, Some(anonymous), s"an open page rewrote the session, $when")
      intercept[IllegalStateException](g.current(visiting))

      val refused = posts(g).dispatch(going)
      assertEquals(refused.status, 303, when)
      assertEquals(refused.header("Location"), Some("/login"), when)
      assertEquals(
        refused.session,
        Some(anonymous.withReserved(Guard.ReturnEntry, "/posts")),
        s"the refusal did more than remember where the browser was going, $when"
      )
    }
  }

  test("a stamp that will not read as a moment is no sign in rather than an error page") {
    val t = posts()
    List("", " ", "yesterday", "12.5", "99999999999999999999", "  17  ", "17ms").foreach {
      corrupt =>
        val request = browser(Method.GET, "/posts").copy(
          session = Session.empty
            .withReserved(Guard.UserEntry, ann.id.show)
            .withReserved(Guard.StampEntry, corrupt)
        )
        val refused = t.dispatch(request)
        assertEquals(refused.status, 303, corrupt)
        assertEquals(refused.header("Location"), Some("/login"), corrupt)
        intercept[IllegalStateException](guard.current(request))
    }
  }

  test("signing in stamps the session with the clock's own reading, beside the user and a token") {
    val g     = guard
    val t     = app(g.required[Any])
    val token = tokenOf(t.dispatch(browser(Method.GET, "/login")))

    val ok = t.dispatch(submits("/login", token, "email" -> ann.email, "password" -> "secret"))
    assertEquals(ok.status, 303)
    val after = ok.session.getOrElse(fail("login named no session"))
    assertEquals(whom(after), Some(ann.id.show))
    assertEquals(after.reserved(Guard.StampEntry), Some(Guard.stamped(now)))
    assertNotEquals(
      Csrf.read(after).map(_.value),
      Some(token.value),
      "the stamped session kept the token minted before eezo knew who this was"
    )
  }

  test("signing in again through an expired session starts the lifetime over") {
    val g = guard
    val t = app(g.required[Any])

    val refused = t.dispatch(signedIn(ann.id, since = stale))
    val marked  = refused.session.getOrElse(fail("the refusal named no session"))
    val token   = Csrf.read(marked).getOrElse(fail("the refusal kept no token"))

    val ok = t.dispatch(
      submits("/login", token, "email" -> ann.email, "password" -> "secret").copy(session = marked)
    )
    assertEquals(ok.status, 303)
    val after = ok.session.getOrElse(fail("login named no session"))
    assertEquals(after.reserved(Guard.StampEntry), Some(Guard.stamped(now)))
    assertEquals(t.dispatch(browser(Method.GET, "/posts").copy(session = after)).status, 200)
  }

  test("a guarded WebSocket refuses an expired sign in, having no page to send anyone to") {
    val ws = Route.Ws(PathPattern.parse("/live"), _ => fail("the endpoint was built"))
    guard.required[Any].through(ws) match {
      case Route.Ws(_, endpoint, _) =>
        intercept[Forbidden](endpoint(signedIn(ann.id, since = stale, path = "/live")))
      case other => fail(s"a Ws route came back as $other")
    }
  }

  test("a guarded socket answers a real handshake 403 and no challenge, anonymous or expired") {
    // The two tests above pin the `Forbidden` the wrapper throws; this one pins what a client reads
    // off the wire, the handshake being the one place that failure becomes a status. No challenge
    // comes back with it because a 403 asks for no credentials, so a `WWW-Authenticate` here would
    // be a promise the handshake cannot keep. `WebSocketSuite` reaches the same answer from a hand
    // thrown `Forbidden`, since `modules/http` never sees a guard; this is the real guard refusing.
    val socket = Route.Ws(PathPattern.parse("/live"), _ => fail("the endpoint was built"))
    val table  = RouteTable(
      Seq(handing(signedInSession(ann.id, since = stale)), guard.required[Any].through(socket))
    )
    val server = HttpServer.start(port = 0, routes = table)
    val client = new WebSocketClient()
    client.start()
    try {
      val port = server.port
      assertEquals(upgrading(client, port, None), (403, None), "an upgrade nobody signed in for")
      val expired = planted(port)
      assertEquals(upgrading(client, port, Some(expired)), (403, None), "an expired sign in")
    } finally {
      client.stop()
      server.stop()
    }
  }

  test("a session naming a user with no stamp beside it is anonymous everywhere") {
    val (response, ran) = watching(stampless(ann.id))
    assertEquals(response.status, 303)
    assertEquals(response.header("Location"), Some("/login"))
    assert(!ran, "an unstamped session reached the handler behind the guard")

    intercept[IllegalStateException](guard.current(stampless(ann.id)))
    assertEquals(
      htmlOf(RouteTable(Seq(frontPage(guard))).dispatch(stampless(ann.id, path = "/"))),
      "the blog",
      "an unstamped session was offered a way out"
    )
  }

  // ------------------------------------------------------------ what it carries

  test("a guard carries a GET login, a POST login and a POST logout, all derived") {
    val carried = guard.required[Any].carries
    assertEquals(carried.map(_.describe).toSet, Set("GET /login", "POST /login", "POST /logout"))
    assert(carried.forall(_.provenance == Provenance.Derived))
  }

  test("every declaration one guard makes carries the same instances, so distinct takes one") {
    val g   = guard
    val one = g.required[Any].carries
    val two = g.only[Any](Action.Create).carries
    assertEquals(one.size, 3)
    // Identity, not equality: two equal but separate instances would mount the login page twice,
    // and `RouteTable`'s duplicate check throws on that rather than failing a unit test.
    one.zip(two).foreach { case (a, b) =>
      assert(a eq b, s"${a.describe} is not the same instance")
    }
    // What a route table does with two guarded models: concatenate, then distinct. Without the
    // shared instances this throws, because `RouteTable` refuses the same method and path twice.
    assertEquals(RouteTable((one ++ two).distinct).httpRoutes.size, 3)
  }

  test("a declaration names the actions it was asked for, and no more") {
    val g = guard
    assertEquals(g.required[Any].actions, Action.values.toSet)
    assertEquals(
      g.only[Any](Action.Create, Action.Update).actions,
      Set(Action.Create, Action.Update)
    )
    assertEquals(g.except[Any](Action.Index).actions, Action.values.toSet - Action.Index)
  }

  test("the login page renders an email box and a password box") {
    val g    = guard
    val html = htmlOf(app(g.required[Any]).dispatch(browser(Method.GET, "/login")))
    assert(html.contains("""name="email""""), html)
    assert(html.contains("""type="password""""), html)
    assert(html.contains("""name="password""""), html)
    assert(html.contains(Csrf.Field), html)
  }

  test("the login page and its refusal come back in the application's layout, titled Sign in") {
    refusedInTheLayout()
  }

  private def refusedInTheLayout(): Unit = {
    // Over the wire, because the frame goes on where the server writes, and the guard never learns
    // that a layout exists.
    val framing: Layout = (_, title, content) =>
      Tags.html(
        Tags.head(title.fold(Html.empty)(Tags.title(_))),
        Tags.body(Attrs.cls := "framed", content)
      )
    val ownGuard = new Guard[User](
      find = find,
      credentials = credentials,
      tokens = None,
      login = Url.Mounted("/login"),
      home = Url.Mounted("/"),
      lifetime = Guard.DefaultLifetime,
      clock = clock,
      throttle = new LoginThrottle(
        LoginThrottle.Limits.defaults(inProgress = 1),
        () => System.nanoTime()
      )
    )
    val server = HttpServer.start(
      port = 0,
      routes = app(ownGuard.required[Any]),
      config = HttpConfig(layout = framing)
    )
    try {
      val client                                = HttpClient.newHttpClient()
      def sending(request: HttpRequest.Builder) =
        client.send(request.build(), HttpResponse.BodyHandlers.ofString())
      val address = URI.create(s"http://localhost:${server.port}/login")
      val page    = sending(HttpRequest.newBuilder(address).GET())
      assert(
        clue(page.body()).startsWith("<!DOCTYPE html><html><head><title>Sign in</title></head>")
      )
      assert(clue(page.body()).contains("""<body class="framed"><h1>Sign in</h1><form"""))

      val cookie = page.headers().firstValue("Set-Cookie").orElseThrow().takeWhile(_ != ';')
      val token  = s"""name="${Csrf.Field}"\\s+value="([^"]*)"""".r
        .findFirstMatchIn(page.body())
        .map(_.group(1))
        .getOrElse(fail("the login page carries no token"))
      val refused = sending(
        HttpRequest
          .newBuilder(address)
          .header("Cookie", cookie)
          .header("Content-Type", "application/x-www-form-urlencoded")
          .POST(
            HttpRequest.BodyPublishers.ofString(
              s"email=ann%40example.com&password=wrong&${Csrf.Field}=$token"
            )
          )
      )
      assertEquals(refused.statusCode(), 422)
      assert(
        clue(refused.body()).startsWith("<!DOCTYPE html><html><head><title>Sign in</title></head>")
      )
      assert(
        clue(refused.body()).contains("""<body class="framed"><h1>Sign in</h1><p class="error">""")
      )
    } finally server.stop()
  }

  // ------------------------------------------------------------ the round trip

  test("login, then the guarded page; a wrong password never reaches it") {
    val g = guard
    val t = app(g.required[Any])

    val form = t.dispatch(browser(Method.GET, "/login"))
    assertEquals(form.status, 200)
    val token = tokenOf(form)
    // The page's own printed value, not the session read a second way: a login form that embeds a
    // token the session does not hold would still pass every other assertion here, because both
    // `submits` and `tokenOf` reach past the page into the session for their own copy of it.
    assertEquals(
      tokenValueInPage(form),
      token.value,
      "the login page embeds a token other than the one its own session actually needs"
    )

    val wrong = t.dispatch(submits("/login", token, "email" -> ann.email, "password" -> "not it"))
    assertEquals(wrong.status, 422, "a wrong password was accepted")
    assertEquals(wrong.session.flatMap(whom), None, "a wrong password named somebody")

    val ok = t.dispatch(submits("/login", token, "email" -> ann.email, "password" -> "secret"))
    assertEquals(ok.status, 303)
    val after = ok.session.getOrElse(fail("login named no session"))
    assertEquals(whom(after), Some(ann.id.show))

    val served = t.dispatch(browser(Method.GET, "/posts").copy(session = after))
    assertEquals(served.status, 200)
  }

  test("the test of the refusal in the layout passes six times in one JVM") {
    (1 to 6).foreach(_ => refusedInTheLayout())
  }

  test("an unknown email is refused the same way a wrong password is") {
    val g  = guard
    val t  = app(g.required[Any])
    val ok = t.dispatch(
      submits("/login", Csrf.Token.gen(), "email" -> "nobody@example.com", "password" -> "secret")
    )
    assertEquals(ok.status, 422)
  }

  test("an unknown email pays the bcrypt a wrong password pays, so only the clock could tell") {
    // Seeded at the shipped strength rather than with `cheap`, because what this compares is one
    // bcrypt against another: a known row hashed at strength 4 would put the two branches at
    // different costs and the comparison would be measuring the seed instead of the guard.
    val real = User(Id.gen(), "real@example.com", Password.hash(Password.Plain("secret")))
    val g    = Guard[User](
      find = id => Option.when(id == real.id)(real),
      credentials = email => Option.when(email == real.email)((real.id, real.password)),
      clock = clock
    )
    val t = app(g.required[Any])

    def refusal(email: String): Long = {
      val started  = System.nanoTime()
      val response =
        t.dispatch(submits("/login", Csrf.Token.gen(), "email" -> email, "password" -> "not it"))
      val elapsed = System.nanoTime() - started
      assertEquals(response.status, 422)
      elapsed
    }

    // Once down each branch before anything is measured, so neither reading pays for the JIT's
    // first look at bcrypt or for a hash the guard builds lazily on the first miss.
    val _ = refusal("absent@example.com")
    val _ = refusal(real.email)

    // The smallest of three readings on each side, minimum against minimum, so a pause during any
    // one reading on either branch is thrown away rather than only on the known one. Noise only
    // ever adds time, so a lone unknown reading could be lifted by a pause and satisfy the
    // assertion even from a branch that skips the hash; three readings close that door on both
    // sides at once. A slow or loaded machine makes this pass harder rather than flake. Three and
    // no more on each side, because every reading is a quarter of a second of bcrypt when the guard
    // is correct, and the suite header argues against paying that in a test; a miss that skipped
    // the hash returns in a millisecond, so the extra readings only cost time when there is nothing
    // to catch.
    val known   = List.fill(3)(refusal(real.email)).min
    val unknown = List.fill(3)(refusal("absent@example.com")).min

    // The only thing left that fails it is an unknown email that skips the hash, which answers in
    // a millisecond against the quarter second a known one costs and is the enumeration oracle
    // this exists to hold shut.
    assert(
      unknown * 2 >= known,
      s"an unknown email took ${unknown / 1000000}ms where a wrong password on a known one took " +
        s"${known / 1000000}ms, so the clock says which emails exist"
    )
  }

  test("a refused login hands the email back, so only the password has to be retyped") {
    val g    = guard
    val t    = app(g.required[Any])
    val html = htmlOf(
      t.dispatch(submits("/login", Csrf.Token.gen(), "email" -> ann.email, "password" -> "not it"))
    )
    assert(html.contains(s"""name="email" value="${ann.email}""""), html)
  }

  test("a submission that does not decode at all still hands the email back") {
    val g = guard
    val t = app(g.required[Any])
    // No password field, so `Login` never decodes and `credentials` is never reached. The typing
    // that did arrive comes back all the same.
    val html = htmlOf(t.dispatch(submits("/login", Csrf.Token.gen(), "email" -> ann.email)))
    assert(html.contains(s"""name="email" value="${ann.email}""""), html)
  }

  test("a refused login never prints the password it was given") {
    val g     = guard
    val t     = app(g.required[Any])
    val typed = "swordfish99"
    val html  = htmlOf(
      t.dispatch(submits("/login", Csrf.Token.gen(), "email" -> ann.email, "password" -> typed))
    )
    assert(!html.contains(typed), html)
    assert(html.contains("""name="password" value=""""), html)
  }

  test("an email with markup in it comes back escaped") {
    val g     = guard
    val t     = app(g.required[Any])
    val typed = """ann"<script>alert(1)</script>@example.com"""
    val html  = htmlOf(
      t.dispatch(submits("/login", Csrf.Token.gen(), "email" -> typed, "password" -> "not it"))
    )
    assert(!html.contains("<script>"), html)
    assert(html.contains("&lt;script&gt;"), html)
    assert(html.contains("""value="ann&quot;&lt;script&gt;"""), html)
  }

  test("the refused path comes back after login") {
    val g = guard
    val t = app(g.required[Any])

    val refused = t.dispatch(browser(Method.GET, "/posts"))
    val marked  = refused.session.getOrElse(fail("the refusal named no session"))
    val token   = Csrf.read(marked).getOrElse(fail("the refusal kept no token"))

    val ok = t.dispatch(
      submits("/login", token, "email" -> ann.email, "password" -> "secret").copy(session = marked)
    )
    assertEquals(ok.header("Location"), Some("/posts"))
  }

  test("the query string comes back with the path, so a listing returns to the page it was on") {
    val g = guard
    val t = app(g.required[Any])

    val refused = t.dispatch(
      browser(Method.GET, "/posts").copy(query = Map("page" -> Seq("3"), "tag" -> Seq("scala")))
    )
    val marked = refused.session.getOrElse(fail("the refusal named no session"))
    val token  = Csrf.read(marked).getOrElse(fail("the refusal kept no token"))

    val ok = t.dispatch(
      submits("/login", token, "email" -> ann.email, "password" -> "secret").copy(session = marked)
    )
    assertEquals(ok.header("Location"), Some("/posts?page=3&tag=scala"))
  }

  test("a query value that spells another host is a value, and travels back encoded") {
    val g = guard
    val t = app(g.required[Any])

    val refused = t.dispatch(
      browser(Method.GET, "/posts").copy(query = Map("next" -> Seq("//evil.example.com")))
    )
    val marked = refused.session.getOrElse(fail("the refusal named no session"))
    val token  = Csrf.read(marked).getOrElse(fail("the refusal kept no token"))

    val ok = t.dispatch(
      submits("/login", token, "email" -> ann.email, "password" -> "secret").copy(session = marked)
    )
    assertEquals(ok.header("Location"), Some("/posts?next=%2F%2Fevil.example.com"))
  }

  test("a refusal remembers nothing when the address would not fit the session once encoded") {
    val g = guard
    val t = app(g.required[Any], page(path = "/posts/:id"))
    // 1017 commas make a path of exactly 1024 characters, the cap MaxReturn used to check the raw
    // address against. Each comma encodes to `%2C` in the value the session actually carries, so
    // the encoded address is far past what the cookie has room for.
    val long = "/posts/" + ("," * 1017)

    val refused = t.dispatch(browser(Method.GET, long))
    val marked  = refused.session.getOrElse(fail("the refusal named no session"))
    assertEquals(marked.reserved(Guard.ReturnEntry), None, "an oversized address was remembered")

    val token = Csrf.read(marked).getOrElse(fail("the refusal kept no token"))
    val ok    = t.dispatch(
      submits("/login", token, "email" -> ann.email, "password" -> "secret").copy(session = marked)
    )
    assertEquals(ok.header("Location"), Some("/"))
  }

  test("a refused POST remembers nothing, because the browser comes back with a GET") {
    val g     = guard
    val t     = app(g.required[Any], page(Method.POST, "/posts"))
    val token = Csrf.Token.gen()

    val refused = t.dispatch(submits("/posts", token, "title" -> "hi"))
    val marked  = refused.session.getOrElse(fail("the refusal named no session"))
    assertEquals(marked.reserved(Guard.ReturnEntry), None)

    val ok = t.dispatch(
      submits("/login", token, "email" -> ann.email, "password" -> "secret").copy(session = marked)
    )
    assertEquals(ok.header("Location"), Some("/"))
  }

  test("a refused POST leaves an earlier refused GET remembered, that being the page in view") {
    val g = guard
    val t = RouteTable(
      (g.required[Any].carries ++ Seq(
        g.required[Any].through(page()),
        g.required[Any].through(page(Method.POST, "/posts"))
      )).distinct
    )

    val seen  = t.dispatch(browser(Method.GET, "/posts").copy(query = Map("page" -> Seq("3"))))
    val first = seen.session.getOrElse(fail("the refusal named no session"))
    val token = Csrf.read(first).getOrElse(fail("the refusal kept no token"))

    val submitted =
      t.dispatch(submits("/posts", token, "title" -> "hi").copy(session = first))
    val marked = submitted.session.getOrElse(fail("the refusal named no session"))

    val ok = t.dispatch(
      submits("/login", token, "email" -> ann.email, "password" -> "secret").copy(session = marked)
    )
    assertEquals(ok.header("Location"), Some("/posts?page=3"))
  }

  test("a refused path that is not relative is ignored, and login lands at the mount root") {
    val g = guard
    val t = app(g.required[Any])

    List(
      "https://evil.example.com/",
      "//evil.example.com/",
      "/\\evil.example.com",
      "\\\\evil.example.com",
      "evil.example.com",
      "/ok\nLocation: https://evil.example.com",
      "//evil.example.com/?next=/posts",
      "https://evil.example.com/?next=/posts",
      "/\\evil.example.com?page=3"
    ).foreach { hostile =>
      val token   = Csrf.Token.gen()
      val planted = Csrf.carrying(Session.empty.withReserved(Guard.ReturnEntry, hostile), token)
      val ok      = t.dispatch(
        submits("/login", token, "email" -> ann.email, "password" -> "secret")
          .copy(session = planted)
      )
      assertEquals(ok.status, 303, hostile)
      assertEquals(ok.header("Location"), Some("/"), hostile)
    }
  }

  test("login rotates the token, so nothing minted before eezo knew who this was survives") {
    val g      = guard
    val t      = app(g.required[Any])
    val before = tokenOf(t.dispatch(browser(Method.GET, "/login")))
    val ok     = t.dispatch(submits("/login", before, "email" -> ann.email, "password" -> "secret"))
    val session = ok.session.getOrElse(fail("login named no session"))
    assert(Csrf.read(session).isDefined, "the rebuilt session has no token of its own")
    assertNotEquals(Csrf.read(session).map(_.value), Some(before.value))
  }

  // ------------------------------------------------------------ logout

  test("logout empties the session, and the next guarded request is refused again") {
    val g     = guard
    val t     = app(g.required[Any])
    val token = Csrf.Token.gen()
    val out   = t.dispatch(
      submits("/logout", token).copy(
        session = Csrf.carrying(signedIn(ann.id).session, token)
      )
    )
    assertEquals(out.status, 303)
    val after = out.session.getOrElse(fail("logout named no session"))
    assert(after.isEmpty, "the session survived logout")
    assertEquals(whom(after), None)
    assertEquals(Csrf.read(after), None, "logout kept a token")

    val next = t.dispatch(browser(Method.GET, "/posts").copy(session = after))
    assertEquals(next.status, 303)
    assertEquals(next.header("Location"), Some("/login"))
    assert(next.session.flatMap(Csrf.read).isDefined, "the request after logout got no fresh token")
  }

  // ------------------------------------------------------------ the sign out form

  test("a signed in browser is shown a form posting to the logout route, carrying the token") {
    val g        = guard
    val response = RouteTable(Seq(frontPage(g))).dispatch(signedIn(ann.id, path = "/"))
    val page     = htmlOf(response)
    assert(page.contains("""action="/logout""""), page)
    assert(page.contains("""method="post""""), page)
    // The page's own printed value against the session's, for the reason the login test says: a
    // form embedding a token the session does not hold is refused at the logout it posts to.
    assertEquals(tokenValueInPage(response), tokenOf(response).value)
  }

  test("an anonymous visitor is shown no way out, and the rest of the page still renders") {
    val page = htmlOf(RouteTable(Seq(frontPage(guard))).dispatch(browser(Method.GET, "/")))
    assertEquals(page, "the blog")
  }

  test("the sign out form a mounted guard renders posts inside the mount") {
    val g       = guard
    val mounted = RouteTable(Route.under("/admin")(Seq(frontPage(g))))
    val page    = htmlOf(mounted.dispatch(signedIn(ann.id, path = "/admin")))
    assert(page.contains("""action="/admin/logout""""), page)
  }

  // ------------------------------------------------------------ CSRF comes first

  test("a forged POST to a guarded route is Forbidden, never redirected to login") {
    val g = guard
    val t = RouteTable(Seq(g.required[Any].through(page(Method.POST, "/posts"))))
    // A browser with a session and a token, submitting a body that does not return it.
    val forged = browser(Method.POST, "/posts", "title" -> "hi")
      .copy(session = Csrf.carrying(Session.empty, Csrf.Token.gen()))
    intercept[Forbidden](t.dispatch(forged))
  }

  // ------------------------------------------------------------ mounting

  test("the login page a mounted guard redirects to is inside the mount") {
    val g       = guard
    val mounted = RouteTable(
      Route.under("/admin")((g.required[Any].carries :+ g.required[Any].through(page())).distinct)
    )
    val refused = mounted.dispatch(browser(Method.GET, "/admin/posts"))
    assertEquals(refused.header("Location"), Some("/admin/login"))

    val form = mounted.dispatch(browser(Method.GET, "/admin/login"))
    assertEquals(form.status, 200)

    // The path the guard remembered is already the mounted one, so the redirect after login must
    // not take the prefix a second time.
    val marked = refused.session.getOrElse(fail("the refusal named no session"))
    val token  = Csrf.read(marked).getOrElse(fail("the refusal kept no token"))
    val ok     = mounted.dispatch(
      submits("/admin/login", token, "email" -> ann.email, "password" -> "secret")
        .copy(session = marked)
    )
    assertEquals(ok.header("Location"), Some("/admin/posts"))
  }

  test(
    "a sign in with nothing remembered lands at the guard's home, not the mount root, once mounted"
  ) {
    val g       = Guard[User](find, credentials, home = Url.Mounted("/posts"))
    val mounted = RouteTable(
      Route.under("/admin")((g.required[Any].carries :+ g.required[Any].through(page())).distinct)
    )

    // No prior refusal here: this is signing in straight from `/admin/login`, which is the path
    // `CreateUser`'s printed instructions send the operator down. Without `home`, the guard falls
    // back to the mount root, `/admin`, a path nothing answers.
    val token = Csrf.Token.gen()
    val ok    = mounted.dispatch(
      submits("/admin/login", token, "email" -> ann.email, "password" -> "secret")
        .copy(session = Csrf.carrying(Session.empty, token))
    )
    assertEquals(ok.header("Location"), Some("/admin/posts"))
  }

  test("constructing a guard reads nothing, so a boot that never serves opens no connection") {
    var asked = 0
    val g     = Guard[User](
      find = id => { asked += 1; rows.get(id) },
      credentials = _ => { asked += 1; None }
    )
    val _ = g.required[Any]
    assertEquals(asked, 0)
  }

  // The token arm: an API route, where a program says who it is with a Bearer header.

  /** The token ann's program was issued, as the plain text it holds and the hash ann's row keeps.
    */
  private val (annPlain, annToken) = Token.gen()

  /** A lookup over the one issued token, recording every token it is asked about, so a test can
    * tell what the guard hashed from what the header said.
    */
  private def issued(asked: AtomicReference[List[Token]]): Token => Option[Id[User]] =
    token => {
      asked.updateAndGet(token :: _)
      Option.when(token == annToken)(ann.id)
    }

  private def tokenGuard(asked: AtomicReference[List[Token]]): Guard[User] =
    Guard[User](find, credentials, tokens = issued(asked), clock = clock)

  /** An API route behind `g`, answering with who its handler was told is there. */
  private def apiPosts(g: Guard[User]): RouteTable =
    RouteTable(
      g.required[Any]
        .mounting(
          Route.handwritten(
            Method.GET,
            "/api/posts",
            (request: api.Request) =>
              Response.Ok(Html.text(request.currentUser.getOrElse("nobody")))
          )
        )
    )

  /** A program calling the API route, with whatever Authorization header it chose to send. */
  private def program(authorization: String*): Request =
    browser(Method.GET, "/api/posts").copy(headers =
      if (authorization.isEmpty) Map.empty else Map("Authorization" -> authorization)
    )

  private def textOf(response: Response): String = response.body match {
    case Body.Html(html) => html.render
    case other           => fail(s"expected an HTML body, got $other")
  }

  test("an API token the lookup knows names its user on an API route, and writes no session") {
    val asked    = AtomicReference[List[Token]](Nil)
    val response = apiPosts(tokenGuard(asked)).dispatch(program(s"Bearer $annPlain"))
    assertEquals(response.status, 200)
    assertEquals(textOf(response), ann.id.show)
    assertEquals(response.session, None)
    assertEquals(asked.get, List(Token.hash(annPlain)))
    assert(!asked.get.exists(_.value == annPlain), "the lookup was handed the plain text")
  }

  /** What `table` answers a program with over the wire, where the boundary renders the refusal. The
    * boundary is private to `io.eezo.http`, so a real request is the only thing that runs it.
    */
  private def calling(table: RouteTable, headers: (String, String)*): HttpResponse[String] = {
    val server = HttpServer.start(port = 0, routes = table, config = HttpConfig())
    try {
      val request = headers.foldLeft(
        HttpRequest.newBuilder(URI.create(s"http://localhost:${server.port}/api/posts")).GET()
      ) { case (built, (name, value)) => built.header(name, value) }
      HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    } finally server.stop()
  }

  /** A 401 a program can act on: the Bearer challenge, problem+json, and nothing a browser keeps.
    */
  private def assertChallenged(response: HttpResponse[String]): Unit = {
    assertEquals(response.statusCode, 401)
    assertEquals(response.headers.firstValue("WWW-Authenticate").orElse(""), "Bearer")
    assertEquals(
      response.headers.firstValue("Content-Type").orElse(""),
      "application/problem+json"
    )
    assert(clue(response.body).contains("\"status\": 401"))
    assert(!response.headers.firstValue("Location").isPresent, "a program was redirected")
    assert(!response.headers.firstValue("Set-Cookie").isPresent, "a program was handed a cookie")
  }

  test(
    "a program with no Authorization header is challenged, never redirected or given a session"
  ) {
    assertChallenged(calling(apiPosts(tokenGuard(AtomicReference(Nil)))))
  }

  test("an API token the lookup does not know is challenged the same way") {
    val (stranger, _) = Token.gen()
    assertChallenged(
      calling(apiPosts(tokenGuard(AtomicReference(Nil))), "Authorization" -> s"Bearer $stranger")
    )
  }

  /** A token guard over one API handler that records, in `ran`, whether it was reached. */
  private def recording(ran: AtomicBoolean): RouteTable =
    RouteTable(
      tokenGuard(AtomicReference(Nil))
        .required[Any]
        .mounting(
          Route.handwritten(
            Method.GET,
            "/api/posts",
            (_: api.Request) => { ran.set(true); Response.status(200) }
          )
        )
    )

  /** Whether a request reached the API handler behind a token guard. */
  private def reaches(request: Request): Boolean = {
    val ran = AtomicBoolean(false)
    recording(ran).dispatch(request)
    ran.get
  }

  /** Pins the refusal itself, so a redirect or any other answer that skips the handler fails. */
  private def refused(request: Request): Unit = {
    val ran = AtomicBoolean(false)
    intercept[Unauthorized](recording(ran).dispatch(request))
    assert(!ran.get, "a refused program reached the handler")
  }

  test(
    "another scheme, an empty Bearer value or two Authorization headers are challenged before the handler"
  ) {
    refused(program(s"Basic $annPlain"))
    refused(program("Bearer"))
    refused(program("Bearer    "))
    refused(program(s"Bearer $annPlain", s"Bearer $annPlain"))
    assert(reaches(program(s"Bearer $annPlain")))
  }

  test("the Bearer scheme is read without regard to case, and the value without its padding") {
    assert(reaches(program(s"bearer $annPlain")))
    assert(reaches(program(s"  BEARER   $annPlain  ")))
  }

  private def apiRoute: Route =
    Route.handwritten(Method.GET, "/api/posts", (_: api.Request) => Response.status(200))

  test("the session is never consulted on an API route, even when the wrapper is handed one") {
    // Straight at the wrapper, past dispatch, which would have emptied the session first: what is
    // pinned here is the guard's own rule, not the table's.
    val wrapped = tokenGuard(AtomicReference(Nil)).required[Any].mounting(apiRoute) match {
      case Seq(route: Route.Http) => route
      case other                  => fail(s"expected the API route alone, got $other")
    }
    intercept[Unauthorized](wrapped.handler(program().copy(session = signedInSession(ann.id))))
  }

  test("a browser signed in by its cookie that calls a guarded API route is challenged") {
    val g     = tokenGuard(AtomicReference(Nil))
    val table = RouteTable(
      (g.required[Any].mounting(page()) ++ g.required[Any].mounting(apiRoute)).distinct
    )
    val server = HttpServer.start(port = 0, routes = table, config = HttpConfig())
    try {
      val client                                = HttpClient.newHttpClient()
      def sending(request: HttpRequest.Builder) =
        client.send(request.build(), HttpResponse.BodyHandlers.ofString())
      def at(path: String) = URI.create(s"http://localhost:${server.port}$path")

      val form   = sending(HttpRequest.newBuilder(at("/login")).GET())
      val minted = form.headers().firstValue("Set-Cookie").orElseThrow().takeWhile(_ != ';')
      val token  = s"""name="${Csrf.Field}"\\s+value="([^"]*)"""".r
        .findFirstMatchIn(form.body())
        .map(_.group(1))
        .getOrElse(fail("the login page carries no token"))
      val signedIn = sending(
        HttpRequest
          .newBuilder(at("/login"))
          .header("Cookie", minted)
          .header("Content-Type", "application/x-www-form-urlencoded")
          .POST(
            HttpRequest.BodyPublishers.ofString(
              s"email=ann%40example.com&password=secret&${Csrf.Field}=$token"
            )
          )
      )
      assertEquals(signedIn.statusCode(), 303)
      val cookie = signedIn.headers().firstValue("Set-Cookie").orElseThrow().takeWhile(_ != ';')

      // The cookie opens the browser page, so it is a live sign in and not a stale one.
      assertEquals(
        sending(HttpRequest.newBuilder(at("/posts")).header("Cookie", cookie)).statusCode,
        200
      )
      assertChallenged(sending(HttpRequest.newBuilder(at("/api/posts")).header("Cookie", cookie)))
    } finally server.stop()
  }

  // Which routes a guard brings along, and the boot it refuses.

  test("a guard brings its login and logout only beside a browser page or a socket") {
    val g       = tokenGuard(AtomicReference(Nil))
    val carried = g.required[Any].carries.map(_.describe)
    assertEquals(carried, Seq("GET /login", "POST /login", "POST /logout"))

    assertEquals(g.required[Any].mounting(apiRoute).map(_.describe), Seq("GET /api/posts"))
    assertEquals(g.required[Any].mounting(page()).map(_.describe), carried :+ "GET /posts")
    val socket = Route.Ws(PathPattern.parse("/live"), _ => new WsListener {})
    assertEquals(g.required[Any].mounting(socket).map(_.describe), carried :+ "WS /live")
  }

  test("a table of API routes alone behind a guard mounts no login page") {
    val table = RouteTable(tokenGuard(AtomicReference(Nil)).required[Any].mounting(apiRoute))
    intercept[NotFound](table.dispatch(browser(Method.GET, "/login")))
    intercept[NotFound](table.dispatch(browser(Method.POST, "/logout")))
  }

  test("a guard with no tokens lookup that wraps an API route stops the boot, naming the route") {
    val failure = intercept[IllegalStateException](
      RouteTable(guard.required[Any].mounting(apiRoute))
    )
    assert(clue(failure.getMessage).contains("GET /api/posts"))
    assert(clue(failure.getMessage).contains("no tokens lookup"))
  }

  test("the same guard over browser pages alone boots and serves") {
    val table = RouteTable(guard.required[Any].mounting(page()))
    assertEquals(table.dispatch(signedIn(ann.id)).status, 200)
  }
}

object GuardSuite {

  /** `secret`, hashed at strength 4. Precomputed, so no test but `PasswordSuite` pays for a hash.
    */
  val cheap: Password =
    Password.stored("$2b$04$6oCIgC4QzztRP0Q1ZTYV2.rK6diTucKojirfE2pCcbTXpbuFq6hju")

  def newClientNetwork(): SourceIps = {
    val prefix = UUID.randomUUID().getMostSignificantBits
    SourceIps.direct(InetAddress.getByAddress(ByteBuffer.allocate(16).putLong(prefix).array()))
  }

  def browser(method: Method, path: String, form: (String, String)*): Request = {
    val body = form
      .map { case (k, v) =>
        s"${URLEncoder.encode(k, StandardCharsets.UTF_8)}=${URLEncoder.encode(v, StandardCharsets.UTF_8)}"
      }
      .mkString("&")
    Request(
      method = method,
      path = path,
      query = Map.empty,
      headers =
        if (form.isEmpty) Map.empty
        else Map("Content-Type" -> Seq("application/x-www-form-urlencoded")),
      body = body.getBytes(StandardCharsets.UTF_8),
      pathParams = Map.empty,
      sourceIps = newClientNetwork()
    )
  }

  /** A submission that returns the token, the way a page eezo served makes a browser do. */
  def submits(path: String, token: Csrf.Token, form: (String, String)*): Request =
    browser(Method.POST, path, (form :+ (Csrf.Field -> token.value))*)
      .copy(session = Csrf.carrying(Session.empty, token))

  /** The session's own token, for a test to submit back.
    *
    * Fails rather than minting one, because a response that carries no token is not this helper's
    * business to paper over: a caller asking for the session's token when there is none has a wrong
    * assumption about the response, and inventing a fresh value would make that assumption look
    * right instead of failing the test that held it.
    */
  def tokenOf(response: Response): Csrf.Token =
    response.session
      .flatMap(Csrf.read)
      .getOrElse(throw new NoSuchElementException("the response carries no CSRF token"))

  /** The page a response served, as the browser would receive it. */
  def htmlOf(response: Response): String = response.body match {
    case Body.Html(node) => node.render
    case other           => throw new NoSuchElementException(s"expected an html body, got $other")
  }

  /** The token value the rendered page itself prints, read out of the hidden field's `value`
    * attribute rather than out of the session, so a test can tell "the page embeds the right token"
    * from "the session happens to hold one".
    */
  def tokenValueInPage(response: Response): String = {
    val html    = htmlOf(response)
    val pattern = s"""name="${Csrf.Field}"\\s+value="([^"]*)"""".r
    pattern
      .findFirstMatchIn(html)
      .map(_.group(1))
      .getOrElse(
        throw new NoSuchElementException(s"no ${Csrf.Field} field found in the page:\n$html")
      )
  }
}
