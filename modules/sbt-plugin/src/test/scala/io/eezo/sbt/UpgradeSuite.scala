package io.eezo.sbt

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.concurrent.TimeUnit

import munit.FunSuite

class UpgradeSuite extends FunSuite {

  import UpgradeSuite._

  test("an application on sbt 1 is moved to the sbt that the release names") {
    val app = application(sbt = Some("sbt.version=1.13.1\n"))
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(
      run.out,
      "updated build.sbt to eezo 0.5.0\n" +
        "updated project/plugins.sbt to eezo 0.5.0\n" +
        "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 1.13.1\n" +
        "eezo 0.4.2 -> 0.5.0\n"
    )
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    assertEquals(app.buildSbt, buildSbt("0.5.0"))
  }

  test("an application on sbt 2.0 is moved, because the plugin does not load there") {
    val app = application(sbt = Some("sbt.version=2.0.6\n"))
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assert(
      run.out.contains(
        "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 2.0.6\n"
      ),
      run.out
    )
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  test("an application on the sbt line of the release keeps its own sbt version") {
    val app = application(sbt = Some("sbt.version=2.1.0\n"))
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assert(!run.out.contains("build.properties"), run.out)
    assertEquals(app.buildProperties, Some("sbt.version=2.1.0\n"))
  }

  test("an application on a later sbt than the release names is never lowered") {
    val app = application(sbt = Some("sbt.version=2.2.0\n"))
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assert(!run.out.contains("build.properties"), run.out)
    assertEquals(app.buildProperties, Some("sbt.version=2.2.0\n"))
  }

  test("the other lines of build.properties stay, and spaces around the equals sign are read") {
    val app = application(sbt = Some("# pinned\nsbt.version = 1.9.9\nsbt.color=always\n"))
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(app.buildProperties, Some("# pinned\nsbt.version=2.1.2\nsbt.color=always\n"))
  }

  test("an application with no build.properties gets none, as a missing plugins.sbt gets none") {
    val app = application(sbt = None)
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(
      run.out,
      "updated build.sbt to eezo 0.5.0\n" +
        "updated project/plugins.sbt to eezo 0.5.0\n" +
        "eezo 0.4.2 -> 0.5.0\n"
    )
    assertEquals(app.buildProperties, None)
  }

  test("a build.properties with no sbt.version line is left as it is") {
    val app = application(sbt = Some("sbt.color=always\n"))
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assert(!run.out.contains("build.properties"), run.out)
    assertEquals(app.buildProperties, Some("sbt.color=always\n"))
  }

  test("an sbt.version that is not a version is left as it is") {
    val app = application(sbt = Some("sbt.version=latest\n"))
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assert(!run.out.contains("build.properties"), run.out)
    assertEquals(app.buildProperties, Some("sbt.version=latest\n"))
  }

  test("a release that still supports sbt 1 moves no sbt version") {
    val app = application(sbt = Some("sbt.version=1.5.8\n"), eezo = "0.4.1")
    val run = app.upgrade(OldRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(
      run.out,
      "updated build.sbt to eezo 0.4.2\n" +
        "updated project/plugins.sbt to eezo 0.4.2\n" +
        "eezo 0.4.2 is the latest release; the command line is up to date.\n"
    )
    assertEquals(app.buildProperties, Some("sbt.version=1.5.8\n"))
  }

  test("a second upgrade changes nothing and says that the project is on the release") {
    val app = application(sbt = Some("sbt.version=1.13.1\n"))
    assertEquals(app.upgrade(NewRelease).code, 0)
    val files = (app.buildSbt, app.pluginsSbt, app.buildProperties)
    val again = app.upgrade(NewRelease)
    assertEquals(again.code, 0, again.err)
    assert(again.out.contains(" is already on eezo 0.5.0\n"), again.out)
    assert(!again.out.contains("updated"), again.out)
    assertEquals((app.buildSbt, app.pluginsSbt, app.buildProperties), files)
  }

  test("an sbt version moved by hand before the upgrade is not reported as a change") {
    val app = application(sbt = Some("sbt.version=2.1.2\n"))
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(
      run.out,
      "updated build.sbt to eezo 0.5.0\n" +
        "updated project/plugins.sbt to eezo 0.5.0\n" +
        "eezo 0.4.2 -> 0.5.0\n"
    )
  }
}

object UpgradeSuite {

  final case class Release(eezo: String, sbt: String)

  val NewRelease: Release = Release("0.5.0", "2.1.2")
  val OldRelease: Release = Release("0.4.2", "1.13.1")

  final case class Run(code: Int, out: String, err: String)

  def buildSbt(eezo: String): String =
    s"""name         := "shop"
       |scalaVersion := "3.9.0"
       |
       |enablePlugins(EezoPlugin)
       |
       |libraryDependencies += "io.eezo" %% "eezo" % "$eezo"
       |""".stripMargin

  def pluginsSbt(eezo: String): String =
    s"""addSbtPlugin("io.eezo" % "sbt-eezo" % "$eezo")
       |""".stripMargin

  final class Application(root: Path) {

    private val project = root.resolve("project")
    private val home    = root.resolve("home")

    def buildSbt: String   = read(project.resolve("build.sbt"))
    def pluginsSbt: String = read(project.resolve("project/plugins.sbt"))

    def buildProperties: Option[String] = {
      val file = project.resolve("project/build.properties")
      if (Files.exists(file)) Some(read(file)) else None
    }

    def upgrade(release: Release): Run = {
      write(
        root.resolve("installer"),
        s"""cat > "$$EEZO_HOME/eezo-version" <<EOF
           |version=${release.eezo}
           |scalaVersion=3.9.0
           |jdkFloor=25
           |sbt.version=${release.sbt}
           |EOF
           |""".stripMargin
      )
      val out     = root.resolve("stdout").toFile
      val err     = root.resolve("stderr").toFile
      val builder = new ProcessBuilder(root.resolve("launcher/bin/eezo").toString, "upgrade")
        .directory(project.toFile)
        .redirectInput(new File("/dev/null"))
        .redirectOutput(out)
        .redirectError(err)
      builder.environment().put("PATH", s"${root.resolve("bin")}:/usr/bin:/bin")
      builder.environment().put("EEZO_HOME", home.toString)
      val process = builder.start()
      if (!process.waitFor(60, TimeUnit.SECONDS)) {
        process.destroyForcibly().waitFor()
        throw new AssertionError(s"eezo upgrade did not finish in 60 seconds:\n${read(err.toPath)}")
      }
      Run(process.exitValue(), read(out.toPath), read(err.toPath))
    }
  }

  def application(sbt: Option[String], eezo: String = "0.4.2"): Application = {
    val root    = Files.createTempDirectory("eezo-upgrade")
    val bin     = Files.createDirectory(root.resolve("bin"))
    val home    = Files.createDirectory(root.resolve("home"))
    val project = Files.createDirectories(root.resolve("project/project")).getParent
    val copy    = Files.createDirectories(root.resolve("launcher/bin")).resolve("eezo")
    Files.copy(DeployPreflightSuite.launcher.toPath, copy, StandardCopyOption.COPY_ATTRIBUTES)
    write(home.resolve("eezo-version"), "version=0.4.2\n")
    write(project.resolve("build.sbt"), buildSbt(eezo))
    write(project.resolve("project/plugins.sbt"), pluginsSbt(eezo))
    sbt.foreach(write(project.resolve("project/build.properties"), _))
    val curl = bin.resolve("curl")
    write(curl, s"#!/bin/sh\ncat '${root.resolve("installer")}'\n")
    if (!curl.toFile.setExecutable(true)) throw new AssertionError(s"cannot make $curl executable")
    new Application(root)
  }

  private def write(path: Path, text: String): Unit = {
    Files.write(path, text.getBytes(UTF_8))
    ()
  }

  private def read(path: Path): String = new String(Files.readAllBytes(path), UTF_8)
}
