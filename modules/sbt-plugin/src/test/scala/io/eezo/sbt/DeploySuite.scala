package io.eezo.sbt

import java.io.File
import java.nio.file.Files

import munit.FunSuite

/** The Dockerfile is a contract with the platform, so its load-bearing lines are pinned: the
  * entrypoint shape (Fly's `release_command` replaces CMD and keeps ENTRYPOINT, so `migrate
  * --apply` must arrive as arguments to `main`), the workdir (`db/` resolves against it), and the
  * migrations COPY (without it, migrate reports "up to date" against an empty database).
  */
class DeploySuite extends FunSuite {

  private val rendered = Deploy.dockerfile("Main", "25")

  test("the entrypoint is the application's own dispatch, exec-form, wildcard classpath") {
    assert(
      rendered.contains(
        """ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-cp", "lib/*", "Main"]"""
      )
    )
    assert(!rendered.contains("CMD"), "release_command must not fight a default CMD")
  }

  test("workdir and the two copies: jars and migrations") {
    assert(rendered.contains("WORKDIR /app"))
    assert(rendered.contains("COPY lib lib"))
    assert(rendered.contains("COPY db db"))
  }

  test("the base image is a JRE at the configured version, and nothing build-shaped") {
    assert(rendered.contains("FROM eclipse-temurin:25-jre-noble"))
    assert(!rendered.toLowerCase.contains("sbt"))
  }

  test("the stage is target/eezo/stage under the base directory of the application") {
    assertEquals(
      Deploy.stageDirectory(new File("/srv/shop")),
      new File("/srv/shop/target/eezo/stage")
    )
  }

  private def jarAt(directory: String, name: String): File = {
    val parent = Files.createDirectories(root.resolve(directory))
    Files.write(parent.resolve(name), Array[Byte](1)).toFile
  }

  private lazy val root = Files.createTempDirectory("eezo-stage")

  test("the application jar that sbt 2 already has on the classpath is staged one time") {
    val library  = jarAt("cache", "eezo_3.jar")
    val packaged = jarAt("out", "shop_3-0.1.0.jar")
    assertEquals(Deploy.jars(Seq(packaged, library), packaged), Seq(packaged, library))
  }

  test("the application jar is added when the classpath has the classes directory in its place") {
    val library  = jarAt("cache", "eezo_3.jar")
    val packaged = jarAt("out", "shop_3-0.1.0.jar")
    val classes  = Files.createDirectories(root.resolve("out/classes")).toFile
    assertEquals(Deploy.jars(Seq(classes, library), packaged), Seq(library, packaged))
  }

  test("a classpath entry that is not a jar file is not staged") {
    val packaged = jarAt("out", "shop_3-0.1.0.jar")
    val notes    = jarAt("cache", "notes.txt")
    val absent   = new File(root.toFile, "cache/absent.jar")
    assertEquals(Deploy.jars(Seq(notes, absent), packaged), Seq(packaged))
  }

  test("every staged jar keeps its own file name when no two names are the same") {
    val jars = Seq(new File("/cache/eezo_3.jar"), new File("/out/shop_3-0.1.0.jar"))
    assertEquals(Deploy.libNames(jars), jars.map(jar => jar -> jar.getName))
  }

  test("two different jars with the same file name are both staged, the later with a number") {
    val first  = new File("/cache/a/util.jar")
    val second = new File("/cache/b/util.jar")
    val third  = new File("/cache/c/util.jar")
    assertEquals(
      Deploy.libNames(Seq(first, second, third)),
      Seq(first -> "util.jar", second -> "1-util.jar", third -> "2-util.jar")
    )
  }

  test("a number is not given to a jar when another jar already has that name") {
    val numbered = new File("/cache/a/1-util.jar")
    val first    = new File("/cache/b/util.jar")
    val second   = new File("/cache/c/util.jar")
    assertEquals(
      Deploy.libNames(Seq(numbered, first, second)),
      Seq(numbered -> "1-util.jar", first -> "util.jar", second -> "2-util.jar")
    )
  }
}
