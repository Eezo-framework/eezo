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

  private final class Recorded extends sbt.util.Logger {
    val lines = scala.collection.mutable.Buffer.empty[(sbt.util.Level.Value, String)]

    def trace(t: => Throwable): Unit                               = ()
    def success(message: => String): Unit                          = ()
    def log(level: sbt.util.Level.Value, message: => String): Unit =
      lines += (level -> message)
  }

  private def application(name: String): File =
    Files.createDirectories(root.resolve(name)).toFile

  private def names(directory: File): Set[String] =
    Option(directory.list()).toSeq.flatten.toSet

  test("the stage holds the jars in lib, the Dockerfile and an empty db, and says what it did") {
    val base     = application("plain")
    val library  = jarAt("plain-cache", "eezo_3.jar")
    val packaged = jarAt("plain-out", "shop_3-0.1.0.jar")
    val log      = new Recorded

    val stage = Deploy.stage(base, Seq(library), packaged, Some("shop.Main"), "25", log)

    assertEquals(stage, new File(base, "target/eezo/stage"))
    assertEquals(names(stage), Set("lib", "db", "Dockerfile"))
    assertEquals(names(new File(stage, "lib")), Set("eezo_3.jar", "shop_3-0.1.0.jar"))
    assertEquals(names(new File(stage, "db")), Set.empty[String])
    assertEquals(
      new String(Files.readAllBytes(new File(stage, "Dockerfile").toPath), "UTF-8"),
      Deploy.dockerfile("shop.Main", "25")
    )
    assertEquals(
      log.lines.toList,
      List(sbt.util.Level.Info -> s"eezoStage: 2 jars staged at $stage")
    )
  }

  test("the migrations of the application are staged under db, and nothing else of it") {
    val base     = application("migrated")
    val packaged = jarAt("migrated-out", "shop_3-0.1.0.jar")
    Files.createDirectories(base.toPath.resolve("db/migrations"))
    Files.write(base.toPath.resolve("db/migrations/0001_init.sql"), Array[Byte](1))
    Files.write(base.toPath.resolve("build.sbt"), Array[Byte](1))

    val stage = Deploy.stage(base, Seq.empty, packaged, Some("Main"), "25", new Recorded)

    assertEquals(names(new File(stage, "db")), Set("migrations"))
    assertEquals(names(new File(stage, "db/migrations")), Set("0001_init.sql"))
  }

  test("a stage made again holds nothing of the stage before it") {
    val base     = application("again")
    val packaged = jarAt("again-out", "shop_3-0.1.0.jar")
    val stale    = Files.createDirectories(base.toPath.resolve("target/eezo/stage/lib"))
    Files.write(stale.resolve("old.jar"), Array[Byte](1))

    val stage = Deploy.stage(base, Seq.empty, packaged, Some("Main"), "25", new Recorded)

    assertEquals(names(new File(stage, "lib")), Set("shop_3-0.1.0.jar"))
  }

  test("a directory on the classpath is not staged, and the debug log names it") {
    val base     = application("multi")
    val packaged = jarAt("multi-out", "shop_3-0.1.0.jar")
    val classes  = Files.createDirectories(root.resolve("multi-out/classes")).toFile
    val log      = new Recorded

    val stage = Deploy.stage(base, Seq(classes, packaged), packaged, Some("Main"), "25", log)

    assertEquals(names(new File(stage, "lib")), Set("shop_3-0.1.0.jar"))
    assertEquals(
      log.lines.toList.filter(_._1 == sbt.util.Level.Debug),
      List(sbt.util.Level.Debug -> s"eezoStage: skipping directory classpath entry $classes")
    )
    assertEquals(Deploy.skipped(Seq(packaged)), Seq.empty[String])
  }

  test("an application with no main class is not staged, and the error says what to define") {
    val base     = application("no-main")
    val packaged = jarAt("no-main-out", "shop_3-0.1.0.jar")
    val error    = intercept[RuntimeException] {
      Deploy.stage(base, Seq.empty, packaged, None, "25", new Recorded)
    }
    assertEquals(
      error.getMessage,
      "eezoStage: no main class. Define an `object Main extends EezoApp`."
    )
    assert(!new File(base, "target/eezo/stage/Dockerfile").exists)
  }
}
