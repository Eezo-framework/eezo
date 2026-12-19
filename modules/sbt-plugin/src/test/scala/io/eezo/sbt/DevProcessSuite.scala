package io.eezo.sbt

import java.io.{BufferedReader, File, InputStreamReader}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.TimeUnit

import scala.concurrent.duration.*

class DevProcessSuite extends munit.FunSuite {

  test("an EEZO_SECRET already in sbt's environment wins, and the child inherits it") {
    assertEquals(DevProcess.secretFor(inherited = Some("set by the developer")), None)
  }

  test("an unset EEZO_SECRET gets the session's generated value") {
    assert(DevProcess.secretFor(inherited = None).isDefined)
  }

  test("the generated value is the same on every restart of one session") {
    assertEquals(DevProcess.secretFor(inherited = None), DevProcess.secretFor(inherited = None))
  }

  test("the generated value is 32 random bytes and parses as at least 32 UTF-8 bytes") {
    val generated = DevProcess.secretFor(inherited = None).getOrElse(fail("no generated secret"))
    assertEquals(Base64.getDecoder.decode(generated).length, 32)
    assert(generated.getBytes(StandardCharsets.UTF_8).length >= 32, generated.length)
  }

  /** What a fork's environment holds, from sbt's own `inherited` and the console's `supplied`. */
  private def environment(
      inherited: Map[String, String],
      supplied: Map[String, String]
  ): Map[String, String] = {
    val env = new java.util.HashMap[String, String]
    inherited.foreach { case (k, v) => env.put(k, v) }
    DevProcess.environment(env, piped = true, supplied)
    val out = Map.newBuilder[String, String]
    env.forEach((k, v) => out += k -> v)
    out.result()
  }

  test("the values the console took reach the child, over an inherited variable of the same name") {
    val env = environment(
      Map("SHOP_PORT" -> "eighty", "HOME"     -> "/home/dev"),
      Map("SHOP_PORT" -> "8080", "STRIPE_KEY" -> "sk_test")
    )
    assertEquals(env.get("SHOP_PORT"), Some("8080"))
    assertEquals(env.get("STRIPE_KEY"), Some("sk_test"))
    assertEquals(env.get("HOME"), Some("/home/dev"))
    assertEquals(env.get(DevProcess.MarkersVar), Some("1"))
    assertEquals(env.get(DevProcess.SecretVar), DevProcess.secretFor(inherited = None))
  }

  test("a supplied value never sets a variable of the framework's") {
    val env = environment(
      Map(DevProcess.SecretVar -> "inherited secret"),
      Map(DevProcess.SecretVar -> "typed", DevProcess.MarkersVar -> "", "EEZO_PORT" -> "1")
    )
    assertEquals(env.get(DevProcess.SecretVar), Some("inherited secret"))
    assertEquals(env.get(DevProcess.MarkersVar), Some("1"))
    assertEquals(env.get("EEZO_PORT"), None)
  }

  test("the variable is the one the http layer reads") {
    assertEquals(DevProcess.SecretVar, "EEZO_SECRET")
  }

  test("the building marker is the line the launcher reads") {
    assertEquals(DevProcess.Building, "eezo dev: building")
  }

  test("the application starts with the dev command") {
    assertEquals(DevProcess.Arguments, Seq("dev"))
  }

  test("the main class of the build is the entry, and a build with none says what to define") {
    assertEquals(DevProcess.entry(Some("shop.Main")), "shop.Main")
    val error = intercept[RuntimeException](DevProcess.entry(None))
    assertEquals(
      error.getMessage,
      "eezoRestart: no main class. Define an `object Main` extending `EezoApp`, `HttpApp` or `DbApp`."
    )
  }

  override val munitTimeout: Duration = 2.minutes

  private val directory: File = Files.createTempDirectory("eezo-dev-process").toFile

  private def application(name: String, body: String): String = {
    val source = new File(directory, s"$name.java")
    Files.write(
      source.toPath,
      s"""public class $name {
         |  public static void main(String[] args) throws Exception {
         |    $body
         |    System.out.println("ready");
         |    Thread.sleep(600000);
         |  }
         |}
         |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    source.getAbsolutePath
  }

  private lazy val sleeper: String = application("Sleeper", "")

  private lazy val deaf: String = application(
    "Deaf",
    """Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      |      try { Thread.sleep(600000); } catch (InterruptedException e) { }
      |    }));""".stripMargin
  )

  private lazy val reader: String =
    application("Reader", "if (System.in.read() == -1) System.exit(42);")

  private val forked = List.newBuilder[Process]

  private def launched(source: String, base: File = directory): Process = {
    val process =
      DevProcess.launch(None, Seq.empty, Seq(directory), source, Seq.empty, base, piped = true)
    forked += process
    process
  }

  private def started(source: String, base: File = directory): Process = {
    val process = launched(source, base)
    val out     = new BufferedReader(new InputStreamReader(process.getInputStream))
    assertEquals(out.readLine(), "ready")
    process
  }

  private def killed[A](body: => A): A =
    try body
    finally {
      DevProcess.stop()
      forked.result().foreach(process => process.destroyForcibly(): Unit)
    }

  test(
    "a restart kills the running application before it starts the next, so the two never race for the port"
  ) {
    killed {
      val first  = launched(sleeper)
      val second = started(sleeper)
      assert(!first.isAlive)
      assert(second.isAlive)
      assert(DevProcess.alive)
      DevProcess.stop()
      assert(!second.isAlive)
      assert(!DevProcess.alive)
    }
  }

  test("restarting and stopping one project leave the sibling running, and the reaper stops both") {
    killed {
      val siblingBase = Files.createTempDirectory("eezo-sibling").toFile
      val first       = started(sleeper)
      val sibling     = started(sleeper, siblingBase)
      val restarted   = started(sleeper)
      assert(!first.isAlive)
      assert(sibling.isAlive)
      assert(restarted.isAlive)

      DevProcess.stop(siblingBase)
      assert(!sibling.isAlive)
      assert(restarted.isAlive)

      val secondSibling = started(sleeper, siblingBase)
      DevProcess.stop()
      assert(!restarted.isAlive)
      assert(!secondSibling.isAlive)
    }
  }

  test("an application that ignores the polite signal is killed after ten seconds") {
    killed {
      val process = started(deaf)
      val before  = System.nanoTime()
      DevProcess.stop()
      assert(!process.isAlive)
      assert(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - before) >= 10L)
    }
  }

  test(
    "the first launch registers the reaper with the JVM, so sbt strands no application when it exits"
  ) {
    killed {
      started(sleeper)
      val registered = Runtime.getRuntime.removeShutdownHook(DevProcess.reaper)
      if (registered) Runtime.getRuntime.addShutdownHook(DevProcess.reaper)
      assert(registered)
    }
  }

  test("the application the console forks reads the end of its input at once") {
    killed {
      val process = launched(reader)
      assert(process.waitFor(20, TimeUnit.SECONDS))
      assertEquals(process.exitValue(), 42)
    }
  }

  test("an application forked without pipes writes to the console of sbt, not to the plugin") {
    killed {
      val process =
        DevProcess.launch(
          None,
          Seq.empty,
          Seq(directory),
          sleeper,
          Seq.empty,
          directory,
          piped = false
        )
      forked += process
      assertEquals(process.getInputStream.read(), -1)
      assertEquals(process.getErrorStream.read(), -1)
    }
  }

  test("the restart by hand says which main class it started, and never the secret") {
    killed {
      val said = List.newBuilder[String]
      DevProcess.restart(
        None,
        Seq.empty,
        Seq(directory),
        sleeper,
        Seq.empty,
        directory,
        line => said += line
      )
      assertEquals(said.result(), List(s"eezo dev: started $sleeper"))
    }
  }

  test("stop ends the running application and says so") {
    killed {
      started(sleeper)
      val said = List.newBuilder[String]
      DevProcess.stop(directory, log = line => said += line)
      assert(!DevProcess.alive)
      assertEquals(said.result(), List("eezo dev: stopped"))
    }
  }

  test("a quiet stop ends the running application and says nothing") {
    killed {
      started(sleeper)
      val said = List.newBuilder[String]
      DevProcess.stop(directory, quiet = true, log = line => said += line)
      assert(!DevProcess.alive)
      assertEquals(said.result(), List.empty[String])
    }
  }

  test("stop with no running application says nothing") {
    killed {
      val said = List.newBuilder[String]
      DevProcess.stop(directory, log = line => said += line)
      assertEquals(said.result(), List.empty[String])
    }
  }
}
