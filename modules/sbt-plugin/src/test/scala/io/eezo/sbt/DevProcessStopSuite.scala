package io.eezo.sbt

import java.io.File
import java.nio.file.Files

class DevProcessStopSuite extends munit.FunSuite {

  private val classes = new File(
    classOf[Sleeper].getProtectionDomain.getCodeSource.getLocation.toURI
  )

  private val directory = Files.createTempDirectory("eezo-stop").toFile

  private def start(): Unit = {
    val main = classOf[Sleeper].getName
    DevProcess.launch(None, Nil, Seq(classes), main, Nil, directory, piped = true): Unit
  }

  override def afterEach(context: AfterEach): Unit = DevProcess.stop(quiet = true)

  test("stop ends the running application and says so") {
    val lines = scala.collection.mutable.Buffer.empty[String]
    start()
    assert(DevProcess.alive)

    DevProcess.stop(log = line => lines += line)

    assert(!DevProcess.alive)
    assertEquals(lines.toList, List("eezo dev: stopped"))
  }

  test("a quiet stop ends the running application and says nothing") {
    val lines = scala.collection.mutable.Buffer.empty[String]
    start()

    DevProcess.stop(quiet = true, log = line => lines += line)

    assert(!DevProcess.alive)
    assertEquals(lines.toList, List.empty[String])
  }

  test("stop with no running application says nothing") {
    val lines = scala.collection.mutable.Buffer.empty[String]
    DevProcess.stop(log = line => lines += line)
    assertEquals(lines.toList, List.empty[String])
  }
}
