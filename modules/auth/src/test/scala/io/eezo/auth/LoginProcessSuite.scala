package io.eezo.auth

import java.io.File
import java.net.{URI, URLClassLoader}
import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*

import io.eezo.core.Id
import io.eezo.http.*

class LoginProcessSuite extends munit.FunSuite {

  private final case class Ended(code: Int, out: List[String], err: List[String])

  private def classpath: String = {
    val loaders = Iterator.iterate(getClass.getClassLoader)(_.getParent).takeWhile(_ != null)
    val urls    = loaders.collect { case loader: URLClassLoader => loader.getURLs }.flatten
    val paths   = urls.map(url => Path.of(URI.create(url.toString)).toString).toList
    (paths :+ System.getProperty("java.class.path")).mkString(File.pathSeparator)
  }

  private def launched(args: String*)(env: (String, String)*): Ended = {
    val out     = Files.createTempFile("login-process", ".out")
    val err     = Files.createTempFile("login-process", ".err")
    val java    = Path.of(System.getProperty("java.home"), "bin", "java").toString
    val command = List(java, "-cp", classpath, "io.eezo.auth.LoginProcessApp") ++ args
    val builder = new ProcessBuilder(command.asJava)
      .redirectOutput(out.toFile)
      .redirectError(err.toFile)
    builder.environment.keySet.removeIf(_.startsWith("EEZO_"))
    env.foreach { case (name, value) => builder.environment.put(name, value) }
    val child = builder.start()
    try {
      assert(child.waitFor(60, TimeUnit.SECONDS), "the application did not end")
      val refusals = Files.readAllLines(err).asScala.toList
      Ended(
        child.exitValue,
        Files.readAllLines(out).asScala.toList,
        refusals.filterNot(line => line.startsWith("WARNING: ") || line.startsWith("Picked up "))
      )
    } finally {
      val _ = child.destroyForcibly()
      List(out, err).foreach(Files.delete)
    }
  }

  test("the login throttling and the verifier of the process take the numbers of its environment") {
    assertEquals(
      launched()(
        "EEZO_LOGIN_CONCURRENCY"      -> "3",
        "EEZO_LOGIN_NETWORK_ATTEMPTS" -> "30",
        "EEZO_LOGIN_THROTTLING"       -> "on"
      ),
      Ended(
        code = 0,
        out = List(
          "[eezo] login throttling: 5 per pair, 30 per network, window 60s, 3 in progress, " +
            "48 waiting, 100000 entries",
          "network 30, in progress 3, waiting 48, threads 3"
        ),
        err = Nil
      )
    )
  }

  test("a process with a wrong value ends with exit code 1, its line and no stack trace") {
    assertEquals(
      launched()("EEZO_LOGIN_WINDOW" -> "-1"),
      Ended(
        code = 1,
        out = Nil,
        err = List("""[eezo] EEZO_LOGIN_WINDOW is "-1": it must be a whole number of 1 or more""")
      )
    )
  }

  test("a process with 1 entry ends with exit code 1, its line and no stack trace, on or off") {
    List("on", "off").foreach { switch =>
      assertEquals(
        launched()("EEZO_LOGIN_THROTTLING" -> switch, "EEZO_LOGIN_ENTRIES" -> "1"),
        Ended(
          code = 1,
          out = Nil,
          err = List("""[eezo] EEZO_LOGIN_ENTRIES is "1": it must be a whole number of 2 or more""")
        ),
        clue(switch)
      )
    }
  }

  test("a process with 2 entries builds its login throttling, on or off") {
    List("on", "off").foreach { switch =>
      val ended = launched()(
        "EEZO_LOGIN_THROTTLING"  -> switch,
        "EEZO_LOGIN_CONCURRENCY" -> "1",
        "EEZO_LOGIN_ENTRIES"     -> "2"
      )
      assertEquals(ended.code, 0, clue(ended))
      assertEquals(
        ended.out.filterNot(_.startsWith("[eezo] ")),
        List("network 25, in progress 1, waiting 16, threads 1"),
        clue(ended)
      )
      assert(!ended.err.exists(_.contains("Exception")), clue(ended))
    }
  }

  test("routes lists the login of a guard in a process with a wrong value") {
    val listed = launched("routes")("EEZO_LOGIN_WINDOW" -> "-1")
    assertEquals(listed.code, 0, clue(listed))
    assertEquals(listed.err, Nil)
    assert(clue(listed.out).exists(_.contains("POST /login")))
  }
}

object LoginProcessApp extends HttpApp {

  private final case class User(id: Id[User])

  override def routes: RouteTable =
    RouteTable(Guard[User](_ => None, _ => None).required[Any].carries)

  override def boot(): Unit = {
    val limits = LoginThrottle.process.limits
    println(
      s"network ${limits.network}, in progress ${limits.inProgress}, waiting ${limits.waiting}, " +
        s"threads ${PasswordVerifier.process.threads}"
    )
  }
}
