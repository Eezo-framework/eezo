package io.eezo.auth

import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, FutureTask, Semaphore, TimeUnit}

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.util.{Success, Try}

import io.eezo.core.Id
import io.eezo.http.*

class PasswordVerifierSuite extends munit.FunSuite {

  import GuardSuite.{cheap, submits}
  import SignInFixtures.clock

  case class User(id: Id[User], email: String, password: Password)

  private val ann     = User(Id.gen(), "ann@example.com", cheap)
  private val mangled = User(Id.gen(), "mangled@example.com", Password.stored("not a bcrypt hash"))
  private val rows    = List(ann, mangled)
  private val plain   = Password.Plain("secret")

  private def lookup(email: String): Option[(Id[User], Password)] =
    rows.find(_.email == email).map(user => (user.id, user.password))

  private def loginOf(credentials: String => Option[(Id[User], Password)]): RouteTable =
    RouteTable(
      Guard[User](id => rows.find(_.id == id), credentials, clock = clock).required[Any].carries
    )

  private def onVirtualThread[A](body: => A): (Thread, FutureTask[Try[A]]) = {
    val task = new FutureTask(() => Try(body))
    (Thread.ofVirtual().start(task), task)
  }

  private def settled[A](task: FutureTask[A]): A = task.get(30, TimeUnit.SECONDS)

  private def signingIn(
      login: RouteTable,
      email: String,
      password: String
  ): (Thread, FutureTask[Try[Response]]) =
    onVirtualThread(
      login.dispatch(
        submits("/login", Csrf.Token.gen(), "email" -> email, "password" -> password)
      )
    )

  private def signIn(login: RouteTable, email: String, password: String): Try[Response] =
    settled(signingIn(login, email, password)._2)

  private def untilWaiting(thread: Thread): Unit =
    while (!Set(Thread.State.WAITING, Thread.State.TERMINATED).contains(thread.getState))
      Thread.onSpinWait()

  private final class Held {
    val entered                        = new Semaphore(0)
    val release                        = new CountDownLatch(1)
    val threads: java.util.Set[Thread] = ConcurrentHashMap.newKeySet()

    def check(stored: Option[Password], plain: Password.Plain): Boolean = {
      val _ = threads.add(Thread.currentThread())
      entered.release()
      release.await()
      true
    }
  }

  private def verifying(): Set[Thread] =
    Thread.getAllStackTraces.keySet.asScala.toSet.filter(_.getName.startsWith("eezo-password-"))

  private def startedBy(body: => Unit): Set[Thread] = {
    val group = new ThreadGroup("starting")
    val task  = new FutureTask(() => {
      body
      val alive = new Array[Thread](16)
      alive.take(group.enumerate(alive)).toSet - Thread.currentThread()
    })
    new Thread(group, task).start()
    settled(task)
  }

  test("constructing a guard before any sign in starts no thread") {
    assertEquals(startedBy { val _ = loginOf(lookup) }, Set.empty[Thread])
  }

  test("a verifier starts its thread at the first check, not when it is constructed") {
    lazy val verifier = new PasswordVerifier(1, (_, _) => true)
    assertEquals(startedBy { val _ = verifier }, Set.empty[Thread])
    assertEquals(startedBy { val _ = verifier.matches(None, plain) }.size, 1)
  }

  test("the bcrypt of a sign in runs on a platform thread, not on the request's virtual thread") {
    val thrown = signIn(loginOf(lookup), mangled.email, "secret").failed.get
    val frames = thrown.getStackTrace.toList.map(_.getClassName)
    assert(clue(frames).exists(_.endsWith("BCrypt")))
    assertEquals(frames.last, "java.lang.Thread")
  }

  test("an unknown email waits for the same verifier and hashes nothing on the request's thread") {
    val (request, refused) = signingIn(loginOf(lookup), "nobody@example.com", "secret")
    val seen               = Iterator
      .continually {
        Thread.sleep(1)
        request.getStackTrace.toSet.map(_.getClassName)
      }
      .takeWhile(_ => !refused.isDone)
      .foldLeft(Set.empty[String])(_ ++ _)
    assertEquals(settled(refused).map(_.status), Success(422))
    assert(clue(seen).contains(classOf[PasswordVerifier].getName))
    assert(!seen.exists(_.endsWith("BCrypt")))
  }

  test("credentials runs on the request's own thread, so a slow lookup holds no verifier thread") {
    val asked   = new AtomicReference[Thread]
    val login   = loginOf { email => asked.set(Thread.currentThread()); lookup(email) }
    val attempt = signingIn(login, ann.email, "secret")
    assertEquals(settled(attempt._2).map(_.status), Success(303))
    assert(asked.get eq attempt._1)
  }

  test("a stored text that is not a bcrypt hash throws at a sign in what verify throws") {
    val direct = intercept[IllegalArgumentException](mangled.password.verify(plain))
    val thrown = signIn(loginOf(lookup), mangled.email, "secret").failed.get
    assertEquals(thrown.getClass.getName, direct.getClass.getName)
    assertEquals(thrown.getMessage, direct.getMessage)
  }

  test("the caller is handed the very throwable the check threw, a fatal one included") {
    List(new IllegalStateException("broken"), new LinkageError("broken")).foreach { broken =>
      val verifier = new PasswordVerifier(1, (_, _) => throw broken)
      val caught   =
        try Right(verifier.matches(None, plain))
        catch { case thrown: Throwable => Left(thrown) }
      assert(clue(caught).left.exists(_ eq broken))
    }
  }

  test("sign ins still succeed and are still refused after more failed checks than threads") {
    val login = loginOf(lookup)
    (0 to PasswordVerifier.process.threads).foreach { _ =>
      assert(signIn(login, mangled.email, "secret").isFailure)
    }
    assertEquals(signIn(login, ann.email, "secret").map(_.status), Success(303))
    assertEquals(signIn(login, ann.email, "not it").map(_.status), Success(422))
  }

  test("the sign ins after failed checks pass six times in one JVM") {
    (1 to 6).foreach { _ =>
      val again = (new PasswordVerifierSuite)
        .munitTests()
        .filter(_.name.startsWith("sign ins still succeed and are still refused"))
      assertEquals(again.size, 1)
      again.foreach(test => Await.result(test.body(), 30.seconds))
    }
  }

  test("one processor gives one thread, sixty four give eight, and between them one is left free") {
    val expected = List(1 -> 1, 2 -> 1, 3 -> 2, 8 -> 7, 9 -> 8, 10 -> 8, 64 -> 8)
    assertEquals(
      expected.map { case (cores, _) => cores -> PasswordVerifier.threadsFor(cores) },
      expected
    )
  }

  test("the verifier of the process has the threads this machine's processors give") {
    assertEquals(
      PasswordVerifier.process.threads,
      PasswordVerifier.threadsFor(Runtime.getRuntime.availableProcessors())
    )
  }

  test("six checks at one time share the two platform threads of a verifier") {
    val held     = new Held
    val verifier = new PasswordVerifier(2, held.check)
    val attempts = List.fill(6)(onVirtualThread(verifier.matches(None, plain)))
    held.entered.acquire(2)
    attempts.foreach { case (request, _) => untilWaiting(request) }
    held.release.countDown()
    attempts.foreach { case (_, answer) => assertEquals(settled(answer), Success(true)) }

    val threads = held.threads.asScala.toList
    assertEquals(threads.size, 2)
    assert(threads.forall(!_.isVirtual))
  }

  test("a verifier numbers its threads after the name eezo-password") {
    val name     = new AtomicReference[String]
    val verifier =
      new PasswordVerifier(1, (_, _) => { name.set(Thread.currentThread().getName); true })
    assert(verifier.matches(None, plain))
    assertEquals(name.get, "eezo-password-0")
  }

  test("a verifier thread is a daemon even when a thread that is not one starts it") {
    val verifier = new PasswordVerifier(1, (_, _) => Thread.currentThread().isDaemon)
    val daemon   = new FutureTask(() => verifier.matches(None, plain))
    val _        = Thread.ofPlatform().daemon(false).start(daemon)
    assert(settled(daemon))
  }

  test("a verifier thread inherits nothing from the request that starts it") {
    val scope       = new InheritableThreadLocal[String]
    val verifier    = new PasswordVerifier(1, (_, _) => scope.get == null)
    val (_, answer) = onVirtualThread {
      scope.set("the scope of a request")
      verifier.matches(None, plain)
    }
    assertEquals(settled(answer), Success(true))
  }

  test("an interrupted request still waits for its check, and stays interrupted") {
    val held              = new Held
    val verifier          = new PasswordVerifier(1, held.check)
    val (request, answer) = onVirtualThread {
      (verifier.matches(None, plain), Thread.currentThread().isInterrupted)
    }
    held.entered.acquire()
    request.interrupt()
    untilWaiting(request)
    assert(!answer.isDone)
    held.release.countDown()
    assertEquals(settled(answer), Success((true, true)))
  }

  test("two guards share the threads of the process") {
    val first = loginOf(lookup)
    (1 to PasswordVerifier.process.threads).foreach { _ =>
      assertEquals(signIn(first, ann.email, "secret").map(_.status), Success(303))
    }
    val before = verifying()
    assert(before.size >= PasswordVerifier.process.threads)
    val second = loginOf(lookup)
    assertEquals(signIn(second, ann.email, "secret").map(_.status), Success(303))
    assertEquals(verifying() -- before, Set.empty[Thread])
  }
}
