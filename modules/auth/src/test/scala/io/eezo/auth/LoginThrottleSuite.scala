package io.eezo.auth

import java.time.Duration
import java.util.Locale
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.concurrent.{
  ConcurrentLinkedQueue,
  CountDownLatch,
  CyclicBarrier,
  ExecutionException,
  FutureTask,
  TimeUnit
}
import java.util.logging.Level

import scala.jdk.CollectionConverters.*

import io.eezo.http.SourceIps

class LoginThrottleSuite extends LoginThrottleFixtures {

  import LoginThrottle.{Limits, Result}

  private val limits = Limits(
    pair = 3,
    network = 8,
    window = Duration.ofSeconds(60),
    inProgress = 2,
    waiting = 64,
    entries = 100
  )

  private val office = from("192.0.2.1")

  private def throttle(limits: Limits = limits, time: Time = new Time): LoginThrottle =
    new LoginThrottle(limits, time.now)

  private def admittedOf(attempts: Int, admitted: Int, limits: Limits)(
      email: Int => String
  ): Unit = {
    val login   = throttle(limits)
    val checks  = new AtomicInteger
    val refused = new CountDownLatch(attempts - admitted)
    val release = new CountDownLatch(1)
    val results = List.tabulate(attempts) { n =>
      onVirtualThread {
        val result = login.attempt(office, email(n)) {
          val _ = checks.incrementAndGet()
          release.await()
          false
        }
        if (result != Result.Rejected) refused.countDown()
        result
      }
    }
    reached(refused)
    assertEquals(checks.get, admitted)
    release.countDown()
    val counts = results.map(settled).groupMapReduce(identity)(_ => 1)(_ + _)
    assertEquals(
      counts,
      Map[Result, Int](
        Result.Rejected    -> admitted,
        Result.Limited(60) -> (attempts - admitted)
      )
    )
    assertEquals(checks.get, admitted)
  }

  test("parallel wrong passwords on one pair key pay for exactly the pair limit of checks") {
    admittedOf(
      200,
      admitted = 5,
      limits.copy(pair = 5, network = 25, inProgress = 8, waiting = 200)
    ) { _ =>
      "ann@example.com"
    }
  }

  test("parallel invented emails of one Client network pay for exactly the network limit") {
    admittedOf(
      200,
      admitted = 25,
      limits.copy(pair = 5, network = 25, inProgress = 32, waiting = 200)
    ) { n => s"invented$n@example.com" }
  }

  private def tried(
      login: LoginThrottle,
      email: String,
      matched: Boolean,
      ips: SourceIps = office
  ): Result = settled(onVirtualThread(login.attempt(ips, email)(matched)))

  private def fails(login: LoginThrottle, email: String, times: Int): Unit =
    (1 to times).foreach { _ =>
      assertEquals(tried(login, email, matched = false), Result.Rejected, clue(email))
    }

  test("an entry dies at the end of its window, wherever the monotonic time starts") {
    val half = limits.window.dividedBy(2).toNanos
    List(0L, -1L, -half, Long.MinValue, Long.MaxValue, Long.MaxValue - half).foreach { start =>
      val time  = new Time(start)
      val login = throttle(time = time)
      fails(login, "ann@example.com", times = 3)
      time.advance(limits.window.minusNanos(1))
      assertEquals(correct(login, "ann@example.com"), Result.Limited(1), clue(start))
      time.advance(Duration.ofNanos(1))
      fails(login, "ann@example.com", times = 3)
      assertEquals(correct(login, "ann@example.com"), Result.Limited(60), clue(start))
    }
  }

  private final class Held(login: LoginThrottle, email: String, matched: Boolean) {
    private val entered = new CountDownLatch(1)
    private val release = new CountDownLatch(1)
    private val result  = onVirtualThread {
      login.attempt(office, email) {
        entered.countDown()
        release.await()
        matched
      }
    }
    reached(entered)

    def ends(): Unit = {
      release.countDown()
      assertEquals(settled(result), if (matched) Result.Matched else Result.Rejected)
    }
  }

  private def correct(login: LoginThrottle, email: String): Result =
    tried(login, email, matched = true)

  test("correct logins of one Client network, more than C and than its limit, are all admitted") {
    val login    = throttle(limits.copy(inProgress = 4, network = 5, waiting = 60))
    val together = new CyclicBarrier(4)
    val running  = new AtomicInteger
    val most     = new AtomicInteger
    val results  = List.tabulate(64) { n =>
      onVirtualThread {
        login.attempt(office, s"student$n@example.com") {
          val _ = most.accumulateAndGet(running.incrementAndGet(), math.max)
          val _ = together.await(10, TimeUnit.SECONDS)
          val _ = running.decrementAndGet()
          true
        }
      }
    }
    assertEquals(results.map(settled).toSet, Set(Result.Matched))
    assertEquals(most.get, 4)
  }

  test("only C logins and the waiting places are inside, and every other attempt is busy") {
    val login   = throttle(limits.copy(inProgress = 2, waiting = 3))
    val busy    = new CountDownLatch(40 - 5)
    val release = new CountDownLatch(1)
    val results = List.tabulate(40) { n =>
      onVirtualThread {
        val result = login.attempt(office, s"student$n@example.com") {
          release.await()
          true
        }
        if (result == Result.Busy) busy.countDown()
        result
      }
    }
    reached(busy)
    assertEquals(correct(login, "late@example.com"), Result.Busy)
    release.countDown()
    val counts = results.map(settled).groupMapReduce(identity)(_ => 1)(_ + _)
    assertEquals(counts, Map[Result, Int](Result.Matched -> 5, Result.Busy -> 35))
    assertEquals(correct(login, "late@example.com"), Result.Matched)
  }

  test("a key at its limit by recorded failures is refused with no waiting place taken") {
    val login = throttle(limits.copy(inProgress = 1, waiting = 0))
    fails(login, "ann@example.com", times = 3)
    val held = new Held(login, "bob@example.com", matched = true)
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
    assertEquals(correct(login, "cid@example.com"), Result.Busy)
    held.ends()
  }

  test("a key full of logins in progress passes the check before the wait") {
    val login = throttle(limits.copy(pair = 1, network = 2, inProgress = 1, waiting = 0))
    val held  = new Held(login, "ann@example.com", matched = true)
    assertEquals(correct(login, "ann@example.com"), Result.Busy)
    held.ends()
    assertEquals(correct(login, "ann@example.com"), Result.Matched)
  }

  test("an exception of the password check gives back place and turn and stays counted") {
    val time   = new Time
    val login  = throttle(limits.copy(pair = 1, inProgress = 1, waiting = 0), time)
    val broken = new IllegalStateException("broken")
    val thrown = intercept[IllegalStateException] {
      login.attempt(office, "ann@example.com")(throw broken)
    }
    assert(thrown eq broken)
    val held = new Held(login, "bob@example.com", matched = true)
    assertEquals(correct(login, "ann@example.com"), Result.Busy)
    held.ends()
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
    time.advance(limits.window)
    assertEquals(correct(login, "ann@example.com"), Result.Matched)
  }

  private def untilWaiting(thread: Thread): Unit =
    while (!Set(Thread.State.WAITING, Thread.State.TERMINATED).contains(thread.getState))
      Thread.onSpinWait()

  test("an interrupt during the wait gives the waiting place back and counts nothing") {
    val login   = throttle(limits.copy(pair = 1, network = 2, inProgress = 1, waiting = 1))
    val held    = new Held(login, "ann@example.com", matched = true)
    val waiting = new FutureTask(() => login.attempt(office, "bob@example.com")(true))
    val thread  = Thread.ofVirtual().start(waiting)
    untilWaiting(thread)
    assertEquals(correct(login, "bob@example.com"), Result.Busy)
    thread.interrupt()
    val thrown = intercept[ExecutionException](settled(waiting)).getCause
    assertEquals(thrown.getClass.getName, classOf[InterruptedException].getName)
    val next = onVirtualThread(login.attempt(office, "bob@example.com")(false))
    held.ends()
    assertEquals(settled(next), Result.Rejected)
  }

  private def withNoFreeCarrier[A](body: => A): A = {
    val cores    = Runtime.getRuntime.availableProcessors()
    val occupied = new CountDownLatch(cores)
    val free     = new AtomicBoolean
    (1 to cores).foreach { _ =>
      onVirtualThread {
        occupied.countDown()
        while (!free.get) Thread.onSpinWait()
      }
    }
    try {
      reached(occupied)
      body
    } finally free.set(true)
  }

  test("a person who waits gets the turn before an attempt that comes later") {
    val login   = throttle(limits.copy(inProgress = 1, waiting = 2))
    val order   = new ConcurrentLinkedQueue[String]
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    def task(email: String)(matches: => Boolean) =
      new FutureTask(() => login.attempt(office, email)(matches))
    val first = task("first@example.com") {
      entered.countDown()
      release.await()
      true
    }
    val waits = task("waits@example.com")(order.add("waits"))
    val later = task("later@example.com")(order.add("later"))
    val _     = Thread.ofPlatform().start(first)
    reached(entered)
    untilWaiting(Thread.ofVirtual().start(waits))
    withNoFreeCarrier {
      release.countDown()
      assertEquals(settled(first), Result.Matched)
      untilWaiting(Thread.ofPlatform().start(later))
    }
    assertEquals(List(waits, later).map(settled), List(Result.Matched, Result.Matched))
    assertEquals(order.asScala.toList, List("waits", "later"))
  }

  private def keysOf(email: String, ips: SourceIps = office): List[String] = {
    val login = throttle()
    assertEquals(tried(login, email, matched = false, ips), Result.Rejected)
    login.keys
  }

  test("an email of 1 MiB makes a key of the size of a short one, a digest that holds no email") {
    val long  = keysOf("a" * (1024 * 1024))
    val short = keysOf("ann@example.com")
    assertEquals(long.size, 2)
    assertEquals((long ++ short).map(_.length), List.fill(4)(64))
    assert((long ++ short).forall(_.forall("0123456789abcdef".contains(_))))
    assertNotEquals(long.head, short.head)
    assertEquals(long.last, short.last)
  }

  test("the spaces around an email and its case do not change the pair key") {
    val expected = keysOf("admin@x")
    List("Admin@x", " admin@x ", "ADMIN@X").foreach { typed =>
      assertEquals(keysOf(typed), expected, clue(typed))
    }
  }

  test("the suites of auth have a JVM of their own, so a default locale reaches no other module") {
    intercept[ClassNotFoundException](ClassLoader.getSystemClassLoader.loadClass("xsbt.boot.Boot"))
  }

  test("the default locale does not change the pair key of an email that holds the letter I") {
    val expected = keysOf("admin@x")
    val before   = Locale.getDefault
    try {
      Locale.setDefault(Locale.forLanguageTag("tr"))
      assertEquals("ADMIN".toLowerCase, "adm\u0131n")
      List("ADMIN@x", "admin@x", " Admin@x ").foreach { typed =>
        assertEquals(keysOf(typed), expected, clue(typed))
      }
    } finally Locale.setDefault(before)
  }

  test("an empty email does not make the pair key equal to the network key") {
    assertEquals(keysOf("").distinct.size, 2)
  }

  test("an IPv4 address and a chosen email do not make the key of an IPv6 network") {
    val inside = "abcd" + "\u0000" * 8
    val ipv4   = from("32.1.13.184")
    val ipv6   = from("2001:db8:6162:6364::1")
    assertNotEquals(keysOf(inside + "ann@x", ipv4).head, keysOf("ann@x", ipv6).head)
    assertNotEquals(keysOf(inside + "ann@x", ipv4).last, keysOf("ann@x", ipv6).last)
  }

  test("two addresses of one IPv6 /64 make one network key") {
    assertEquals(keysOf("ann@x", from("2001:db8::1")), keysOf("ann@x", from("2001:db8::2")))
  }

  test("the window starts at the first attempt of a key, a correct one included") {
    val time  = new Time
    val login = throttle(time = time)
    assertEquals(correct(login, "ann@example.com"), Result.Matched)
    time.advance(Duration.ofSeconds(20))
    fails(login, "ann@example.com", times = 3)
    assertEquals(correct(login, "ann@example.com"), Result.Limited(40))
  }

  test("a correct login changes no count of failures") {
    val login = throttle()
    fails(login, "ann@example.com", times = 2)
    assertEquals(correct(login, "ann@example.com"), Result.Matched)
    fails(login, "ann@example.com", times = 1)
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
  }

  test("a sweep at an attempt on one key removes the dead entries of the others") {
    val time  = new Time
    val login = throttle(time = time)
    fails(login, "ann@example.com", times = 1)
    time.advance(Duration.ofSeconds(1))
    fails(login, "bob@example.com", times = 1)
    time.advance(limits.window.minusSeconds(1))
    assertEquals(login.keys.size, 3)
    fails(login, "cid@example.com", times = 1)
    assertEquals(
      login.keys.toSet,
      (keysOf("bob@example.com").take(1) ++ keysOf("cid@example.com")).toSet
    )
  }

  test("a refused attempt opens no entry, changes no count and does not move the window") {
    val time  = new Time
    val login = throttle(limits.copy(pair = 2, network = 4), time)
    fails(login, "ann@example.com", times = 2)
    val before = login.keys
    time.advance(Duration.ofSeconds(30))
    (1 to 10).foreach { _ =>
      assertEquals(correct(login, "ann@example.com"), Result.Limited(30))
    }
    assertEquals(login.keys, before)
    fails(login, "bob@example.com", times = 2)
    (1 to 10).foreach { n =>
      assertEquals(correct(login, s"invented$n@example.com"), Result.Limited(30))
    }
    assertEquals(login.keys, before ++ keysOf("bob@example.com").take(1))
    time.advance(Duration.ofSeconds(30))
    fails(login, "ann@example.com", times = 2)
  }

  test("an admission refused by the network key leaves nothing on the pair key") {
    val login = throttle(limits.copy(pair = 1, network = 2, inProgress = 3))
    val held  = List("ann@example.com", "bob@example.com").map(new Held(login, _, matched = true))
    val keys  = login.keys
    assertEquals(correct(login, "cid@example.com"), Result.Limited(60))
    assertEquals(login.keys, keys)
    held.foreach(_.ends())
    fails(login, "cid@example.com", times = 1)
  }

  test("an admission refused by the pair key leaves nothing on the network key") {
    val login = throttle(limits.copy(pair = 1, network = 2, inProgress = 3))
    val held  = new Held(login, "ann@example.com", matched = true)
    (1 to 10).foreach { _ =>
      assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
    }
    held.ends()
    fails(login, "ann@example.com", times = 1)
    fails(login, "bob@example.com", times = 1)
    assertEquals(correct(login, "cid@example.com"), Result.Limited(60))
  }

  test("a busy attempt opens no entry and changes no count") {
    val login = throttle(limits.copy(pair = 2, inProgress = 1, waiting = 0))
    fails(login, "ann@example.com", times = 1)
    val held = new Held(login, "bob@example.com", matched = true)
    val keys = login.keys
    List("ann@example.com", "ann@example.com", "cid@example.com").foreach { email =>
      assertEquals(tried(login, email, matched = false), Result.Busy)
    }
    assertEquals(login.keys, keys)
    held.ends()
    fails(login, "ann@example.com", times = 1)
  }

  test("the seconds are the time to the end of the window, rounded up") {
    val time  = new Time
    val login = throttle(time = time)
    fails(login, "ann@example.com", times = 3)
    List(
      Duration.ZERO           -> 60L,
      Duration.ofNanos(1)     -> 60L,
      Duration.ofSeconds(1)   -> 59L,
      Duration.ofMillis(1500) -> 59L,
      Duration.ofSeconds(59)  -> 1L
    ).foldLeft(Duration.ZERO) { case (passed, (elapsed, seconds)) =>
      time.advance(elapsed.minus(passed))
      assertEquals(correct(login, "ann@example.com"), Result.Limited(seconds), clue(elapsed))
      elapsed
    }
  }

  test("with the two keys at the limit the seconds go to the later of the two ends") {
    val time  = new Time
    val login = throttle(limits.copy(pair = 2, network = 3), time)
    fails(login, "cid@example.com", times = 1)
    time.advance(Duration.ofSeconds(30))
    fails(login, "ann@example.com", times = 2)
    assertEquals(correct(login, "bob@example.com"), Result.Limited(30))
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
  }

  test("the later of the two ends can be the end of the network key") {
    val time  = new Time
    val login = throttle(limits.copy(pair = 2, network = 3), time)
    fails(login, "cid@example.com", times = 1)
    time.advance(Duration.ofSeconds(30))
    fails(login, "ann@example.com", times = 1)
    time.advance(Duration.ofSeconds(30))
    fails(login, "bob@example.com", times = 2)
    fails(login, "ann@example.com", times = 1)
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
  }

  test("a failed login that ends after its window opens a new entry with one failure") {
    val time  = new Time
    val login = throttle(limits.copy(pair = 2), time)
    val late  = new Held(login, "ann@example.com", matched = false)
    time.advance(limits.window)
    late.ends()
    assertEquals(login.keys, keysOf("ann@example.com"))
    fails(login, "ann@example.com", times = 1)
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
  }

  test("a correct login that ends after its window opens no entry") {
    val time  = new Time
    val login = throttle(time = time)
    val late  = new Held(login, "ann@example.com", matched = true)
    time.advance(limits.window)
    late.ends()
    assertEquals(login.keys, Nil)
    fails(login, "ann@example.com", times = 3)
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
  }

  test("a late login gives back its own place, not that of a login on the newer entry") {
    val time  = new Time
    val login = throttle(limits.copy(pair = 2, network = 2), time)
    val late  = new Held(login, "ann@example.com", matched = true)
    time.advance(limits.window)
    val newer = new Held(login, "ann@example.com", matched = true)
    late.ends()
    fails(login, "ann@example.com", times = 1)
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
    assertEquals(correct(login, "bob@example.com"), Result.Limited(60))
    newer.ends()
  }

  test("a late failed login adds its failure to the newer entry") {
    val time  = new Time
    val login = throttle(limits.copy(pair = 2), time)
    val late  = new Held(login, "ann@example.com", matched = false)
    time.advance(limits.window)
    fails(login, "ann@example.com", times = 1)
    late.ends()
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
  }

  test("a late failed login that puts a key above its limit leaves the key refused") {
    val time  = new Time
    val login = throttle(limits.copy(pair = 1), time)
    val late  = new Held(login, "ann@example.com", matched = false)
    time.advance(limits.window)
    fails(login, "ann@example.com", times = 1)
    late.ends()
    assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
  }

  test("an entry is dead at the first attempt after its window, however late that attempt is") {
    val time  = new Time
    val login = throttle(time = time)
    fails(login, "ann@example.com", times = 3)
    time.advance(limits.window.plusSeconds(1))
    assertEquals(correct(login, "ann@example.com"), Result.Matched)
    assertEquals(login.keys, keysOf("ann@example.com"))
  }

  test("a maximum of one entry keeps the two entries of the last attempt and no other") {
    val login = throttle(limits.copy(entries = 1))
    fails(login, "ann@x", times = 1)
    assertEquals(login.keys, keysOf("ann@x"))
    assertEquals(tried(login, "bob@x", matched = false, from("192.0.2.2")), Result.Rejected)
    assertEquals(login.keys, keysOf("bob@x", from("192.0.2.2")))
  }

  test("at the maximum the oldest entry goes and the new one is counted") {
    val login = throttle(limits.copy(pair = 2, entries = 4))
    List("ann@x", "bob@x", "cid@x").foreach(fails(login, _, times = 1))
    val network = keysOf("ann@x").last
    val pairs   = List("ann@x", "bob@x", "cid@x", "dan@x").map(keysOf(_).head)
    assertEquals(login.keys, pairs.head :: network :: pairs.slice(1, 3))
    fails(login, "dan@x", times = 1)
    assertEquals(login.keys, network :: pairs.tail)
    fails(login, "dan@x", times = 1)
    assertEquals(correct(login, "dan@x"), Result.Limited(60))
  }

  test("an attempt at the maximum does not remove the entry of its own network") {
    val login = throttle(limits.copy(network = 5, entries = 3))
    List("ann@x", "bob@x", "cid@x", "dan@x", "eve@x").foreach(fails(login, _, times = 1))
    assertEquals(correct(login, "fay@x"), Result.Limited(60))
  }

  test("an attempt at the maximum does not remove the entry of its own pair key") {
    val login = throttle(limits.copy(pair = 2, entries = 3))
    List("cid@x", "ann@x").foreach(fails(login, _, times = 1))
    assertEquals(tried(login, "bob@x", matched = false, from("192.0.2.2")), Result.Rejected)
    assertEquals(login.keys.head, keysOf("ann@x").head)
    fails(login, "ann@x", times = 1)
    assertEquals(correct(login, "ann@x"), Result.Limited(60))
  }

  test("the number of entries never exceeds the maximum, also when an attempt opens two") {
    val login = throttle(limits.copy(entries = 5))
    (1 to 40).foreach { n =>
      val ips = from(s"192.0.2.$n")
      assertEquals(tried(login, "ann@x", matched = false, ips), Result.Rejected)
      assertEquals(login.keys.size, math.min(2 * n, 5))
      assertEquals(login.keys.takeRight(2), keysOf("ann@x", ips))
    }
  }

  test("a failed login that ends after its entries were removed at the maximum counts again") {
    val login = throttle(limits.copy(pair = 2, entries = 2))
    val late  = new Held(login, "ann@x", matched = false)
    assertEquals(tried(login, "bob@x", matched = true, from("192.0.2.2")), Result.Matched)
    late.ends()
    assertEquals(login.keys, keysOf("ann@x"))
    fails(login, "ann@x", times = 1)
    assertEquals(correct(login, "ann@x"), Result.Limited(60))
  }

  test("a correct login that ends after its entries were removed at the maximum opens none") {
    val login = throttle(limits.copy(entries = 2))
    val late  = new Held(login, "ann@x", matched = true)
    assertEquals(tried(login, "bob@x", matched = false, from("192.0.2.2")), Result.Rejected)
    late.ends()
    assertEquals(login.keys, keysOf("bob@x", from("192.0.2.2")))
  }

  test("an instance writes one warning for all the entries it removes at the maximum") {
    val login = throttle(limits.copy(network = 100, entries = 4))
    val full  = logged(List("ann@x", "bob@x", "cid@x").foreach(fails(login, _, times = 1)))
    assertEquals(full, Nil)
    val removals = logged((1 to 50).foreach(n => fails(login, s"invented$n@x", times = 1)))
    assertEquals(
      removals,
      List(
        Level.WARNING ->
          ("login throttling is at its maximum of 4 entries, so it removes the oldest ones and " +
            "forgets the failed logins they count; limit the requests to the login in the " +
            "reverse proxy")
      )
    )
  }

  test("a sweep makes room at the maximum with no warning") {
    val time  = new Time
    val login = throttle(limits.copy(entries = 2), time)
    fails(login, "ann@x", times = 1)
    time.advance(limits.window)
    assertEquals(logged(fails(login, "bob@x", times = 1)), Nil)
  }

  private def pairAtLimit(network: String): (Level, String) =
    Level.WARNING ->
      (s"the pair key of one email and the Client network $network is at its limit of 3 failed " +
        "logins, so the login refuses that key until its window ends")

  private def networkAtLimit(network: String): (Level, String) =
    Level.WARNING ->
      (s"the network key of the Client network $network is at its limit of 8 failed logins, so " +
        "the login refuses that key until its window ends")

  test("a pair key that gets to its limit writes one warning, and its refusals write none") {
    val login = throttle()
    assertEquals(logged(fails(login, "ann@example.com", times = 2)), Nil)
    assertEquals(
      logged(fails(login, "ann@example.com", times = 1)),
      List(pairAtLimit("192.0.2.1"))
    )
    val refusals = logged {
      (1 to 1000).foreach { _ =>
        assertEquals(login.attempt(office, "ann@example.com")(false), Result.Limited(60))
      }
    }
    assertEquals(refusals, Nil)
  }

  test("a network key that gets to its limit writes one warning, and its refusals write none") {
    val login                   = throttle()
    val ips                     = from("2001:db8:1:2:3:4:5:6")
    def failsOnce(n: Int): Unit =
      assertEquals(tried(login, s"student$n@example.com", matched = false, ips), Result.Rejected)
    assertEquals(logged((1 to 7).foreach(failsOnce)), Nil)
    assertEquals(logged(failsOnce(8)), List(networkAtLimit("2001:db8:1:2:0:0:0:0")))
    val refusals = logged {
      (1 to 1000).foreach { n =>
        assertEquals(login.attempt(ips, s"invented$n@example.com")(false), Result.Limited(60))
      }
    }
    assertEquals(refusals, Nil)
  }

  test("a failure that takes the two keys to their limits writes one warning for each") {
    val login = throttle()
    fails(login, "bob@example.com", times = 2)
    fails(login, "cid@example.com", times = 2)
    fails(login, "dan@example.com", times = 1)
    fails(login, "ann@example.com", times = 2)
    assertEquals(
      logged(fails(login, "ann@example.com", times = 1)),
      List(pairAtLimit("192.0.2.1"), networkAtLimit("192.0.2.1"))
    )
  }

  test("a key at its limit in a new window writes a new warning") {
    val time  = new Time
    val login = throttle(time = time)
    val lines = logged {
      fails(login, "ann@example.com", times = 3)
      time.advance(limits.window)
      fails(login, "ann@example.com", times = 3)
    }
    assertEquals(lines, List.fill(2)(pairAtLimit("192.0.2.1")))
  }

  test("a late failure above the limit of a key writes no warning") {
    val emails = List("ann@example.com", "bob@example.com", "cid@example.com")
    List(limits -> emails.take(1), limits.copy(network = 3, pair = 2) -> emails.drop(1)).foreach {
      case (limits, others) =>
        val time  = new Time
        val login = throttle(limits, time)
        val late  = new Held(login, "ann@example.com", matched = false)
        time.advance(limits.window)
        val atLimit = logged {
          List.fill(3)(others).flatten.take(3).foreach(fails(login, _, times = 1))
        }
        assert(clue(atLimit).nonEmpty)
        assertEquals(logged(late.ends()), Nil)
    }
  }

  test("a key that is full of logins in progress only writes no warning") {
    val login = throttle(limits.copy(pair = 1))
    val held  = new Held(login, "ann@example.com", matched = true)
    val lines = logged {
      assertEquals(correct(login, "ann@example.com"), Result.Limited(60))
      held.ends()
    }
    assertEquals(lines, Nil)
  }

  private def queueFullWith(inProgress: Int, waiting: Int): (Level, String) =
    Level.WARNING ->
      (s"the queue of the login is full (logins in progress: $inProgress, waiting places: " +
        s"$waiting), so the login is busy for an attempt that finds no waiting place")

  private val queueFull: (Level, String) = queueFullWith(inProgress = 1, waiting = 0)

  private def isBusy(login: LoginThrottle): Unit =
    assertEquals(correct(login, "ann@example.com"), Result.Busy)

  test("the busy results of one window write one warning, and the next window writes another") {
    List(0L, Long.MaxValue, Long.MaxValue - limits.window.toNanos).foreach { start =>
      val time  = new Time(start)
      val login = throttle(limits.copy(inProgress = 1, waiting = 0), time)
      val held  = new Held(login, "bob@example.com", matched = true)
      time.advance(Duration.ofSeconds(30))
      assertEquals(logged(isBusy(login)), List(queueFull), clue(start))
      assertEquals(logged(isBusy(login)), Nil, clue(start))
      time.advance(limits.window.minusNanos(1))
      assertEquals(logged((1 to 10).foreach(_ => isBusy(login))), Nil, clue(start))
      time.advance(Duration.ofNanos(1))
      assertEquals(logged((1 to 10).foreach(_ => isBusy(login))), List(queueFull), clue(start))
      time.advance(limits.window.minusNanos(1))
      assertEquals(logged(isBusy(login)), Nil, clue(start))
      held.ends()
    }
  }

  test("the first busy result writes a new warning, however late after the window it comes") {
    val time  = new Time
    val login = throttle(limits.copy(inProgress = 1, waiting = 0), time)
    val held  = new Held(login, "bob@example.com", matched = true)
    assertEquals(logged(isBusy(login)), List(queueFull))
    time.advance(limits.window.plusSeconds(1))
    assertEquals(logged(isBusy(login)), List(queueFull))
    held.ends()
  }

  test("busy results at one time write one warning together") {
    val login = throttle(limits.copy(inProgress = 1, waiting = 0))
    val held  = new Held(login, "bob@example.com", matched = true)
    val start = new CyclicBarrier(200)
    val lines = logged {
      List
        .fill(200)(onVirtualThread {
          val _ = start.await(10, TimeUnit.SECONDS)
          login.attempt(office, "ann@example.com")(true)
        })
        .map(settled)
        .foreach(assertEquals(_, Result.Busy))
    }
    assertEquals(lines, List(queueFull))
    held.ends()
  }

  private def uncounted(limits: Limits): LoginThrottle =
    new LoginThrottle(limits, (new Time).now, counting = false)

  test("with the counters off no failure is counted, so no attempt is limited and no key is held") {
    val login = uncounted(limits.copy(pair = 1, network = 1, entries = 1))
    val lines = logged {
      (1 to 30).foreach { _ =>
        assertEquals(login.attempt(office, "ann@example.com")(false), Result.Rejected)
      }
      assertEquals(login.attempt(office, "ann@example.com")(true), Result.Matched)
    }
    assertEquals(login.keys, Nil)
    assertEquals(lines, Nil)
  }

  test(
    "with the counters off only C logins are in progress, and one more than the places is busy"
  ) {
    val login   = uncounted(limits.copy(inProgress = 2, waiting = 3))
    val busy    = new CountDownLatch(40 - 5)
    val release = new CountDownLatch(1)
    val running = new AtomicInteger
    val most    = new AtomicInteger
    val lines   = logged {
      val results = List.tabulate(40) { n =>
        onVirtualThread {
          val result = login.attempt(office, s"student$n@example.com") {
            val _ = most.accumulateAndGet(running.incrementAndGet(), math.max)
            release.await()
            running.decrementAndGet() >= 0
          }
          if (result == Result.Busy) busy.countDown()
          result
        }
      }
      reached(busy)
      assertEquals(correct(login, "late@example.com"), Result.Busy)
      release.countDown()
      val counts = results.map(settled).groupMapReduce(identity)(_ => 1)(_ + _)
      assertEquals(counts, Map[Result, Int](Result.Matched -> 5, Result.Busy -> 35))
    }
    assertEquals(most.get, 2)
    assertEquals(lines, List(queueFullWith(inProgress = 2, waiting = 3)))
    assertEquals(correct(login, "late@example.com"), Result.Matched)
  }

  test("with the counters off an exception of the password check gives back place and turn") {
    val login = uncounted(limits.copy(inProgress = 1, waiting = 1))
    (1 to 3).foreach { _ =>
      val _ = intercept[IllegalStateException] {
        login.attempt(office, "ann@example.com")(throw new IllegalStateException("broken"))
      }
    }
    assertEquals(login.attempt(office, "ann@example.com")(true), Result.Matched)
  }

  test("the places of the largest numbers do not overflow, so a login still gets one") {
    val largest = limits.copy(inProgress = Int.MaxValue, waiting = Int.MaxValue)
    assertEquals(largest.places, Int.MaxValue)
    assertEquals(limits.copy(inProgress = 2, waiting = 3).places, 5)
    assertEquals(correct(throttle(largest), "ann@example.com"), Result.Matched)
  }

  test("an instance made from the variables has their numbers, their switch and the JVM's time") {
    val variables = LoginVariables(counting = false, limits.copy(pair = 1, network = 3))
    val off       = LoginThrottle.of(variables)
    val on        = LoginThrottle.of(variables.copy(counting = true))
    assertEquals(off.limits, variables.limits)
    val second = List(off, on).map { login =>
      assertEquals(login.attempt(office, "ann@example.com")(false), Result.Rejected)
      login.attempt(office, "ann@example.com")(true)
    }
    assertEquals(second, List(Result.Matched, Result.Limited(60)))
  }

  test("the instance of the process has the numbers in use and the monotonic time of the JVM") {
    assertEquals(LoginThrottle.process.limits, LoginVariables.process.limits)
    val before = System.nanoTime()
    val read   = LoginThrottle.process.now()
    val after  = System.nanoTime()
    assert(read - before >= 0, clue((before, read)))
    assert(after - read >= 0, clue((read, after)))
  }
}
