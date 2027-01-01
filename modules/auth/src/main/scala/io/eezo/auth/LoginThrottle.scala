package io.eezo.auth

import java.time.Duration
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.ReentrantLock

import scala.collection.mutable

import io.eezo.http.SourceIps

private[auth] final class LoginThrottle(
    val limits: LoginThrottle.Limits,
    val now: () => Long,
    counting: Boolean = true
) {

  import LoginThrottle.{Admission, Entry, Keys, Result}

  require(
    limits.entries >= 2,
    s"the login throttling needs a maximum of 2 entries or more, and got ${limits.entries}: " +
      "each attempt counts on two"
  )

  private val lock    = new ReentrantLock()
  private val entries = mutable.LinkedHashMap.empty[String, Entry]
  private val window  = limits.window.toNanos
  private val places  = new Semaphore(limits.places)
  private val turns   = new Semaphore(limits.inProgress, true)
  private var warned  = false
  private var busyAt  = Option.empty[Long]

  def attempt(ips: SourceIps, email: String)(matches: => Boolean): Result =
    if (counting) counted(Keys.of(ips, email), matches)
    else queued(resultOf(matches))

  def keys: List[String] = locked(entries.keysIterator.toList)

  private def counted(keys: Keys, matches: => Boolean): Result =
    limitedByFailures(keys).getOrElse(
      queued(admit(keys).fold(identity, checked(keys, _, matches)))
    )

  private def limitedByFailures(keys: Keys): Option[Result] =
    atOnce(limited(keys, _, _.failures))

  private def queued(result: => Result): Result =
    if (places.tryAcquire())
      try inTurn(result)
      finally places.release()
    else busy()

  private def busy(): Result = {
    if (atOnce(opensBusyWindow)) LoginThrottle.warn(LoginThrottle.queueFull(limits))
    Result.Busy
  }

  private def opensBusyWindow(at: Long): Boolean = {
    val opens = busyAt.forall(at - _ >= window)
    if (opens) busyAt = Some(at)
    opens
  }

  private def inTurn(result: => Result): Result = {
    turns.acquire()
    try result
    finally turns.release()
  }

  private def checked(keys: Keys, admission: Admission, matches: => Boolean): Result = {
    val matched =
      try matches
      catch {
        case broken: Throwable =>
          locked(admission.giveBack())
          throw broken
      }
    settle(keys, admission, matched)
    resultOf(matched)
  }

  private def resultOf(matched: Boolean): Result =
    if (matched) Result.Matched else Result.Rejected

  private def admit(keys: Keys): Either[Result, Admission] = atOnce { at =>
    limited(keys, at, entry => entry.failures + entry.inProgress).toLeft {
      val admission = entriesOf(keys, at)
      admission.both.foreach(_.inProgress += 1)
      admission
    }
  }

  private def settle(keys: Keys, admission: Admission, matched: Boolean): Unit =
    atOnce { at =>
      admission.giveBack()
      if (matched) Nil else failed(entriesOf(keys, at), keys.clientNetwork)
    }.foreach(LoginThrottle.warn)

  private def failed(entries: Admission, clientNetwork: String): List[String] = {
    entries.both.foreach(_.failures += 1)
    List(
      Option.when(entries.pair.failures == limits.pair)(
        LoginThrottle.pairAtLimit(clientNetwork, limits.pair)
      ),
      Option.when(entries.network.failures == limits.network)(
        LoginThrottle.networkAtLimit(clientNetwork, limits.network)
      )
    ).flatten
  }

  private def limited(keys: Keys, at: Long, count: Entry => Int): Option[Result] =
    List(keys.pair -> limits.pair, keys.network -> limits.network)
      .flatMap { case (key, limit) => entries.get(key).filter(count(_) >= limit) }
      .map(entry => window - (at - entry.openedAt))
      .maxOption
      .map(nanos => Result.Limited(Math.ceilDiv(nanos, 1_000_000_000L)))

  private def entriesOf(keys: Keys, at: Long): Admission = {
    def entryOf(key: String): Entry = entries.getOrElse(key, open(key, keys, at))
    Admission(entryOf(keys.pair), entryOf(keys.network))
  }

  private def open(key: String, attempt: Keys, at: Long): Entry = {
    if (entries.size == limits.entries) removeOldest(attempt)
    val entry = new Entry(at)
    entries.update(key, entry)
    entry
  }

  private def removeOldest(attempt: Keys): Unit =
    entries.keysIterator
      .find(key => key != attempt.pair && key != attempt.network)
      .foreach { oldest =>
        val _ = entries.remove(oldest)
        warnOnce()
      }

  private def warnOnce(): Unit =
    if (!warned) {
      warned = true
      LoginThrottle.warn(LoginThrottle.atMaximum(limits.entries))
    }

  private def sweep(at: Long): Unit =
    entries.iterator
      .takeWhile { case (_, entry) => at - entry.openedAt >= window }
      .map { case (key, _) => key }
      .toList
      .foreach(entries.remove)

  private def atOnce[A](body: Long => A): A = locked {
    val at = now()
    sweep(at)
    body(at)
  }

  private def locked[A](body: => A): A = {
    lock.lock()
    try body
    finally lock.unlock()
  }
}

private[auth] object LoginThrottle {

  private val log = System.getLogger("io.eezo.auth")

  lazy val process: LoginThrottle = of(LoginVariables.process)

  def of(variables: LoginVariables): LoginThrottle =
    new LoginThrottle(variables.limits, () => System.nanoTime(), variables.counting)

  final case class Limits(
      pair: Int,
      network: Int,
      window: Duration,
      inProgress: Int,
      waiting: Int,
      entries: Int
  ) {
    def places: Int = Limits.atMostMaximum(inProgress.toLong + waiting)
  }

  object Limits {
    def defaults(inProgress: Int): Limits = Limits(
      pair = 5,
      network = 25,
      window = Duration.ofSeconds(60),
      inProgress = inProgress,
      waiting = atMostMaximum(16L * inProgress),
      entries = 100_000
    )

    def atMostMaximum(number: Long): Int = math.min(number, Int.MaxValue).toInt
  }

  enum Result {
    case Matched
    case Rejected
    case Limited(seconds: Long)
    case Busy
  }

  private def atMaximum(maximum: Int): String =
    s"login throttling is at its maximum of $maximum entries, so it removes the oldest ones and " +
      "forgets the failed logins they count; limit the requests to the login in the reverse proxy"

  private def pairAtLimit(clientNetwork: String, limit: Int): String =
    s"the pair key of one email and the Client network $clientNetwork is at its limit of $limit " +
      "failed logins, so the login refuses that key until its window ends"

  private def networkAtLimit(clientNetwork: String, limit: Int): String =
    s"the network key of the Client network $clientNetwork is at its limit of $limit failed " +
      "logins, so the login refuses that key until its window ends"

  private def queueFull(limits: Limits): String =
    s"the queue of the login is full (logins in progress: ${limits.inProgress}, waiting places: " +
      s"${limits.waiting}), so the login is busy for an attempt that finds no waiting place"

  def warn(message: String): Unit = log.log(System.Logger.Level.WARNING, message)

  private final class Entry(val openedAt: Long) {
    var failures: Int   = 0
    var inProgress: Int = 0
  }

  private final case class Admission(pair: Entry, network: Entry) {
    def both: List[Entry] = List(pair, network)
    def giveBack(): Unit  = both.foreach(_.inProgress -= 1)
  }

  private final case class Keys(pair: String, network: String, clientNetwork: String)

  private object Keys {
    def of(ips: SourceIps, email: String): Keys = {
      val network = ips.clientNetwork.getHostAddress
      Keys(
        digest(s"pair $network ${email.trim.toLowerCase(Locale.ROOT)}"),
        digest(s"network $network"),
        network
      )
    }

    private def digest(text: String): String = Token.hash(text).value
  }
}
