package io.eezo.auth

import java.time.Duration
import java.util.Locale
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

import io.eezo.core.Id
import io.eezo.core.html.Url
import io.eezo.http.*

class GuardThrottlingSuite extends LoginThrottleFixtures {

  import GuardSuite.*
  import LoginThrottle.Limits

  case class User(id: Id[User])

  private val someone  = User(Id.gen())
  private val defaults = Limits.defaults(inProgress = 2)
  private val office   = from("192.0.2.1")

  private def known(email: String): Option[(Id[User], Password)] =
    Option.when(email.trim.toLowerCase(Locale.ROOT).endsWith("@example.com"))((someone.id, cheap))

  private type Credentials = String => Option[(Id[User], Password)]

  private val find: Id[User] => Option[User] = id => Option.when(id == someone.id)(someone)

  private def guardOn(throttle: LoginThrottle)(credentials: Credentials): Guard[User] =
    guardAsking(throttle)(credentials)

  private def guardAsking(throttle: => LoginThrottle)(credentials: Credentials): Guard[User] =
    new Guard[User](
      find = find,
      credentials = credentials,
      tokens = None,
      login = Url.Mounted("/login"),
      home = Url.Mounted("/"),
      lifetime = Guard.DefaultLifetime,
      clock = SignInFixtures.clock,
      throttle = throttle
    )

  private final class Site(guard: Credentials => Guard[User], holding: () => Unit = () => ()) {

    private val emails = new ConcurrentLinkedQueue[String]
    private val routes = RouteTable(
      guard { email =>
        val _ = emails.add(email)
        holding()
        known(email)
      }.required[Any].carries
    )

    def asked: List[String] = emails.asScala.toList

    def answers(request: Request): Response = routes.dispatch(request)

    def signIn(email: String, password: String, ips: SourceIps = office): Response =
      answers(attempt(email, password, ips))

    def fails(email: String, times: Int, ips: SourceIps = office): Unit =
      (1 to times).foreach { _ =>
        assertEquals(signIn(email, "not it", ips).status, 422, clue(email))
      }
  }

  private def attempt(email: String, password: String, ips: SourceIps): Request =
    submits("/login", Csrf.Token.gen(), "email" -> email, "password" -> password)
      .copy(sourceIps = ips)

  private def site(limits: Limits = defaults, time: Time = new Time): Site =
    new Site(guardOn(new LoginThrottle(limits, time.now)))

  private def named(response: Response): Option[String] =
    response.session.flatMap(_.reserved(Guard.UserEntry))

  test("a pair key at its limit refuses the correct password and asks for no credentials") {
    val login = site()
    login.fails("ann@example.com", times = 5)
    val refused = login.signIn("ann@example.com", "secret")
    assertEquals(refused.status, 429)
    assertEquals(named(refused), None)
    assertEquals(login.asked, List.fill(5)("ann@example.com"))
  }

  private def messageOf(response: Response): Option[String] =
    """<p class="error">([^<]*)</p>""".r.findFirstMatchIn(htmlOf(response)).map(_.group(1))

  test("the 429 is the login page with the email, the seconds to wait and never the password") {
    val time  = new Time
    val login = site(time = time)
    login.fails("ann@example.com", times = 5)
    List(
      Duration.ZERO           -> 60,
      Duration.ofMillis(1500) -> 59,
      Duration.ofSeconds(57)  -> 2,
      Duration.ofSeconds(1)   -> 1
    ).foreach { case (elapsed, seconds) =>
      time.advance(elapsed)
      val refused = login.signIn("ann@example.com", "swordfish99")
      val html    = htmlOf(refused)
      assertEquals(refused.status, 429)
      assertEquals(
        messageOf(refused),
        Some(
          s"there are too many sign in attempts; seconds to wait before the next one: $seconds"
        )
      )
      assertEquals(refused.headers.filter(_._1 == "Retry-After").map(_._2), Seq(seconds.toString))
      assert(html.contains("""name="email" value="ann@example.com""""), html)
      assert(html.contains("""name="password" value=""""), html)
      assert(!html.contains("swordfish99"), html)
      assertEquals(tokenValueInPage(refused), tokenOf(refused).value)
    }
  }

  private final class HeldPlace(limits: Limits, counting: Boolean = true) {
    private val entered = new CountDownLatch(1)
    private val release = new CountDownLatch(1)
    val throttle        = new LoginThrottle(limits, (new Time).now, counting)
    private val holder  = new Site(
      guardOn(throttle),
      () => {
        entered.countDown()
        release.await()
      }
    )
    private val held = onVirtualThread(holder.signIn("held@example.com", "secret"))
    reached(entered)

    def ends(): Unit = {
      release.countDown()
      assertEquals(settled(held).status, 303)
    }
  }

  private val alone = defaults.copy(inProgress = 1, waiting = 0)

  test("the 503 is the login page with the email, no time to wait and no change of a count") {
    val held   = new HeldPlace(alone.copy(pair = 1))
    val login  = new Site(guardOn(held.throttle))
    val before = held.throttle.keys
    val busy   = login.signIn("ann@example.com", "swordfish99")
    val html   = htmlOf(busy)
    assertEquals(busy.status, 503)
    assertEquals(messageOf(busy), Some("the server is busy; try again in some seconds"))
    assertEquals(busy.header("Retry-After"), None)
    assert(html.contains("""name="email" value="ann@example.com""""), html)
    assert(!html.contains("swordfish99"), html)
    assertEquals(tokenValueInPage(busy), tokenOf(busy).value)
    assertEquals(login.asked, Nil)
    assertEquals(held.throttle.keys, before)
    held.ends()
    login.fails("ann@example.com", times = 1)
  }

  test("a pair key and a network key at their limits get the same status and the same message") {
    val pair    = site()
    val network = site(defaults.copy(network = 5))
    pair.fails("ann@example.com", times = 5)
    (1 to 5).foreach(n => network.fails(s"student$n@example.com", times = 1))
    val refused = List(pair, network).map(_.signIn("ann@example.com", "secret"))
    assertEquals(refused.map(_.status), List(429, 429))
    assertEquals(refused.map(messageOf).distinct.size, 1)
    assertEquals(refused.map(_.header("Retry-After")), List(Some("60"), Some("60")))
    assertEquals(network.asked.size, 5)
  }

  test("failures on an unknown email and on a known one lead to the same response") {
    val login   = site()
    val token   = Csrf.Token.gen()
    val refused = List("ann@example.com", "ann@unknown.org").map { email =>
      login.fails(email, times = 5)
      val response = login.answers(
        submits("/login", token, "email" -> email, "password" -> "secret").copy(sourceIps = office)
      )
      (response.status, response.headers, htmlOf(response).replace(email, "the email"))
    }
    assertEquals(refused.head._1, 429)
    assertEquals(refused.head, refused.last)
    assertEquals(login.asked.size, 10)
  }

  test("the correct password signs in at the end of the window, and not one nanosecond before") {
    val time  = new Time
    val login = site(time = time)
    login.fails("ann@example.com", times = 5)
    time.advance(defaults.window.minusNanos(1))
    assertEquals(login.signIn("ann@example.com", "secret").status, 429)
    time.advance(Duration.ofNanos(1))
    val signedIn = login.signIn("ann@example.com", "secret")
    assertEquals(signedIn.status, 303)
    assertEquals(named(signedIn), Some(someone.id.show))
  }

  test("correct sign ins between failures neither add to the count nor set it back") {
    val login = site()
    (1 to 5).foreach { _ =>
      (1 to 3).foreach { _ =>
        assertEquals(login.signIn("ann@example.com", "secret").status, 303)
      }
      login.fails("ann@example.com", times = 1)
    }
    assertEquals(login.signIn("ann@example.com", "secret").status, 429)
  }

  test("a sign in keeps no entry of the session that came with it") {
    val token   = Csrf.Token.gen()
    val planted = Csrf.carrying(Session.empty.set("cart", "two books"), token)
    val request =
      submits("/login", token, "email" -> "ann@example.com", "password" -> "secret")
        .copy(session = planted)
    val signedIn = site().answers(request)
    assertEquals(signedIn.status, 303)
    assertEquals(signedIn.session.flatMap(_.get("cart")), None)
  }

  test("a body that does not decode stays a 422 at the limit, and changes no count") {
    val throttle = new LoginThrottle(defaults.copy(network = 3), (new Time).now)
    val login    = new Site(guardOn(throttle))
    def unread() = login.answers(
      submits("/login", Csrf.Token.gen(), "email" -> "ann@example.com").copy(sourceIps = office)
    )
    val responses = List.fill(10)(unread())
    assertEquals(throttle.keys, Nil)
    login.fails("ann@example.com", times = 3)
    assertEquals(login.signIn("bob@example.com", "secret").status, 429)
    (unread() :: responses).foreach { response =>
      assertEquals(response.status, 422)
      assertEquals(messageOf(response), Some("that email and password do not match"))
    }
    assertEquals(login.asked.size, 3)
  }

  test("credentials gets the email as typed, and the count takes it trimmed and in lower case") {
    val login = site()
    val typed = List(
      "ann@example.com",
      " ann@example.com",
      "Ann@Example.com ",
      "ANN@EXAMPLE.COM",
      " Ann@example.com "
    )
    typed.foreach(login.fails(_, times = 1))
    assertEquals(login.asked, typed)
    assertEquals(login.signIn("ann@example.com", "secret").status, 429)
  }

  test("the email signs in from another Client network while its first pair key is at its limit") {
    val login = site()
    login.fails("ann@example.com", times = 5)
    assertEquals(login.signIn("ann@example.com", "secret").status, 429)
    assertEquals(login.signIn("ann@example.com", "secret", from("192.0.2.2")).status, 303)
  }

  test("an X-Forwarded-For header, another one each time, does not stop the count") {
    val login    = site()
    val statuses = (1 to 6).toList.map { n =>
      val request = attempt("ann@example.com", "not it", office)
      login
        .answers(
          request.copy(headers = request.headers + ("X-Forwarded-For" -> Seq(s"198.51.100.$n")))
        )
        .status
    }
    assertEquals(statuses, List(422, 422, 422, 422, 422, 429))
  }

  test("the login page is the same for a Client network at its limit") {
    val login   = site(defaults.copy(network = 2))
    val session = Csrf.carrying(Session.empty, Csrf.Token.gen())
    def page()  =
      login.answers(browser(Method.GET, "/login").copy(session = session, sourceIps = office))
    val before = page()
    login.fails("ann@example.com", times = 2)
    assertEquals(login.signIn("bob@example.com", "secret").status, 429)
    val after = page()
    assertEquals(after.status, 200)
    assertEquals(after.headers, before.headers)
    assertEquals(htmlOf(after), htmlOf(before))
  }

  test("with the counters off no failure gives a 429, and the correct password signs in") {
    val off   = new LoginThrottle(defaults, (new Time).now, counting = false)
    val login = new Site(guardOn(off))
    login.fails("ann@example.com", times = defaults.network + 1)
    val signedIn = login.signIn("ann@example.com", "secret")
    assertEquals(signedIn.status, 303)
    assertEquals(named(signedIn), Some(someone.id.show))
  }

  test("with the counters off a login that finds no waiting place still gets the 503") {
    val held  = new HeldPlace(alone, counting = false)
    val login = new Site(guardOn(held.throttle))
    assertEquals(login.signIn("ann@example.com", "secret").status, 503)
    held.ends()
    assertEquals(login.signIn("ann@example.com", "secret").status, 303)
  }

  test("a guard asks for the login throttling at a login, so its routes exist without one") {
    val login = new Site(guardAsking(throw new IllegalStateException("a wrong variable")))
    assertEquals(login.answers(browser(Method.GET, "/login")).status, 200)
    val thrown = intercept[IllegalStateException](login.signIn("ann@example.com", "secret"))
    assertEquals(thrown.getMessage, "a wrong variable")
  }

  test("two guards an application builds share the counts of the process") {
    val ips    = newClientNetwork()
    val guards = List.fill(2)(new Site(Guard[User](find, _, clock = SignInFixtures.clock)))
    guards.head.fails("ann@example.com", times = 3, ips)
    guards.last.fails("ann@example.com", times = 2, ips)
    assertEquals(guards.map(_.signIn("ann@example.com", "secret", ips).status), List(429, 429))
  }

  test("the test of the shared counts passes two times in one JVM") {
    (1 to 2).foreach { _ =>
      val again = (new GuardThrottlingSuite)
        .munitTests()
        .filter(_.name == "two guards an application builds share the counts of the process")
      assertEquals(again.size, 1)
      again.foreach(test => Await.result(test.body(), 30.seconds))
    }
  }

  test("failed logins of the requests GuardSuite builds share no count of the process") {
    val login    = new Site(Guard[User](find, _, clock = SignInFixtures.clock))
    val statuses = List.fill(6) {
      login
        .answers(
          submits(
            "/login",
            Csrf.Token.gen(),
            "email"    -> "repeated@example.com",
            "password" -> "not it"
          )
        )
        .status
    }
    assertEquals(statuses, List.fill(6)(422))
  }

  test("two guards on one login throttling share its queue") {
    val held  = new HeldPlace(alone)
    val other = new Site(guardOn(held.throttle))
    assertEquals(other.signIn("ann@example.com", "secret").status, 503)
    held.ends()
    assertEquals(other.signIn("ann@example.com", "secret").status, 303)
  }

  test("an email with a line break is in no log line, whatever the login answers") {
    val email = "ann\r\nWARNING forged@example.com"
    val held  = new HeldPlace(alone)
    val login = site(defaults.copy(pair = 2, network = 2))
    val lines = logged {
      login.fails(email, times = 2)
      assertEquals(login.signIn(email, "secret").status, 429)
      assertEquals(new Site(guardOn(held.throttle)).signIn(email, "secret").status, 503)
    }
    held.ends()
    assertEquals(lines.size, 3)
    lines.foreach { case (_, line) =>
      assert(!clue(line).contains("forged"))
      assert(!clue(line).exists(_.isControl))
    }
  }
}
