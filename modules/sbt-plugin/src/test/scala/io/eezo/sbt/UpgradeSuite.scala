package io.eezo.sbt

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.Locale
import java.util.concurrent.TimeUnit

import scala.concurrent.Await
import scala.concurrent.duration._

import munit.{FunSuite, TestOptions}

class UpgradeSuite extends FunSuite {

  import UpgradeSuite._

  private def application(
      sbt: Option[String],
      eezo: String = "0.4.2",
      launcher: Launcher = Launcher.Current,
      installer: Installer = Installer.Stub,
      mv: Mv = Mv.System,
      sharedPin: Boolean = false,
      java: Java = Java(List(Jdk25))
  ): FunFixture[Application] =
    FunFixture[Application](
      setup = _ => create(sbt, eezo, launcher, installer, mv, sharedPin, java),
      teardown = _.delete()
    )

  private def installation(java: Java): FunFixture[Application] =
    application(sbt = Some("sbt.version=2.1.2\n"), installer = Installer.Real, java = java)

  private def assertJdkFound(run: Run, major: String): Unit = {
    assertEquals(run.code, 0, run.err)
    assert(run.out.linesIterator.contains(s"✓ JDK $major and sbt found"), run.out)
  }

  private def assertJdkRefused(run: Run, reported: String): Unit = {
    assertEquals(run.code, 1, run.out)
    assertEquals(run.err, jdkMessage(reported))
  }

  test(
    "the fixture removes the directory of its application, so repeated runs leave nothing behind"
  ) {
    val fixture = application(sbt = Some("sbt.version=1.13.1\n"))
    val app     = Await.result(fixture.setup(TestOptions("teardown")), 10.seconds)
    app.upgrade(NewRelease)
    assert(Files.exists(app.root), "the application is missing before the teardown")
    fixture.teardown(app)
    assert(!Files.exists(app.root), s"${app.root} is still on disk after the teardown")
  }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test("an application on sbt 1 is moved to the sbt that the release names") { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(
        run.out,
        "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 1.13.1\n" +
          "updated build.sbt to eezo 0.5.0\n" +
          "updated project/plugins.sbt to eezo 0.5.0\n" +
          "eezo 0.4.2 -> 0.5.0\n"
      )
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
      assertEquals(app.buildSbt, buildSbt("0.5.0"))
    }

  application(sbt = Some("sbt.version=2.0.6\n"))
    .test("an application on sbt 2.0 is moved, because the plugin does not load there") { app =>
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

  application(sbt = Some("sbt.version=2.1.0-RC1\n"))
    .test("an application on a prerelease of the first release of the line is moved") { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(
        run.out,
        "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 2.1.0-RC1\n" +
          "updated build.sbt to eezo 0.5.0\n" +
          "updated project/plugins.sbt to eezo 0.5.0\n" +
          "eezo 0.4.2 -> 0.5.0\n"
      )
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }

  application(sbt = Some("sbt.version=2.1.0\n"))
    .test("an application on the sbt line of the release keeps its own sbt version") { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assert(!run.out.contains("build.properties"), run.out)
      assertEquals(app.buildProperties, Some("sbt.version=2.1.0\n"))
    }

  application(sbt = Some("sbt.version=2.2.0\n"))
    .test("an application on a later sbt than the release names is never lowered") { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assert(!run.out.contains("build.properties"), run.out)
      assertEquals(app.buildProperties, Some("sbt.version=2.2.0\n"))
    }

  application(sbt = Some("# pinned\nsbt.version = 1.9.9\nsbt.color=always\n")).test(
    "the other lines of build.properties stay, and spaces around the equals sign are read"
  ) { app =>
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(app.buildProperties, Some("# pinned\nsbt.version=2.1.2\nsbt.color=always\n"))
  }

  application(sbt = Some("  sbt.version = 1.13.1\n")).test(
    "an sbt.version indented with spaces is read and replaced, as a properties file allows"
  ) { app =>
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assert(
      run.out.contains(
        "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 1.13.1\n"
      ),
      run.out
    )
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  application(sbt = Some("\tsbt.version=1.13.1\n")).test(
    "an sbt.version indented with a tab is read and replaced too"
  ) { app =>
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  Seq(
    "a colon"                        -> "sbt.version: 1.13.1\n",
    "a colon with no space after it" -> "sbt.version:1.13.1\n",
    "a colon with spaces around it"  -> "sbt.version : 1.13.1\n",
    "a space"                        -> "sbt.version 1.13.1\n",
    "a tab"                          -> "sbt.version\t1.13.1\n"
  ).foreach { case (separator, properties) =>
    application(sbt = Some(properties)).test(
      s"an sbt.version that $separator separates from its value is read and replaced, as java.util.Properties reads it"
    ) { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(
        run.out,
        "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 1.13.1\n" +
          "updated build.sbt to eezo 0.5.0\n" +
          "updated project/plugins.sbt to eezo 0.5.0\n" +
          "eezo 0.4.2 -> 0.5.0\n"
      )
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }
  }

  application(sbt = None, installer = Installer.Real).test(
    "an application with no build.properties gets none, as a missing plugins.sbt gets none, and is told the sbt.version to set once"
  ) { app =>
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(
      run.out.linesIterator.filter(_.contains("build.properties")).toList,
      List(noSbtVersionLine.stripSuffix("\n")),
      run.out
    )
    assert(run.out.contains("updated build.sbt to eezo 0.5.0\n"), run.out)
    assert(run.out.contains("updated project/plugins.sbt to eezo 0.5.0\n"), run.out)
    assert(run.out.endsWith("eezo 0.4.2 -> 0.5.0\n"), run.out)
    assertEquals(app.buildProperties, None)
  }

  application(sbt = Some("sbt.color=always\n"), installer = Installer.Real)
    .test(
      "a build.properties with no sbt.version line is left as it is, and the sbt.version to set is named once"
    ) { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(run.out.linesIterator.count(_.contains("build.properties")), 1, run.out)
      assert(run.out.contains(noSbtVersionLine), run.out)
      assertEquals(app.buildProperties, Some("sbt.color=always\n"))
    }

  application(sbt = Some(""), installer = Installer.Real)
    .test("an empty build.properties is left as it is, and the sbt.version to set is named once") {
      app =>
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 0, run.err)
        assertEquals(run.out.linesIterator.count(_.contains("build.properties")), 1, run.out)
        assert(run.out.contains(noSbtVersionLine), run.out)
        assertEquals(app.buildProperties, Some(""))
        assertEquals(app.buildSbt, buildSbt("0.5.0"))
        assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    }

  for (
    (properties, what) <- List(
      "sbt.version=\n"   -> "an sbt.version line with no value",
      "sbt.version =\n"  -> "an sbt.version line with no value after a blank and an equals sign",
      "sbt.version : \n" -> "an sbt.version line with no value after a blank and a colon",
      "# sbt.version=1.13.1\n" -> "an sbt.version line only in a comment"
    )
  )
    application(sbt = Some(properties), installer = Installer.Real)
      .test(
        s"a build.properties with $what is left as it is, and the sbt.version to set is named once"
      ) { app =>
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 0, run.err)
        assertEquals(
          run.out.linesIterator.filter(_.contains("build.properties")).toList,
          List(noSbtVersionLine.stripSuffix("\n")),
          run.out
        )
        assertEquals(app.buildProperties, Some(properties))
        assertEquals(app.buildSbt, buildSbt("0.5.0"))
        assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
      }

  for (
    (properties, what) <- List(
      None                       -> "no build.properties",
      Some("sbt.version=\n")     -> "an sbt.version line with no value",
      Some("sbt.color=always\n") -> "no sbt.version line"
    )
  ) {
    application(sbt = properties, installer = Installer.Real)
      .test(s"the installer run alone, with $what, names the sbt.version to set once") { app =>
        val run = app.install(NewRelease)
        assertEquals(run.code, 0, run.err)
        assertEquals(
          run.out.linesIterator.count(_ == noSbtVersionLine.stripSuffix("\n")),
          1,
          run.out
        )
        assertEquals(app.buildProperties, properties)
      }
  }

  application(sbt = None, eezo = "0.4.1")
    .test("a release that still supports sbt 1 names no sbt.version for a missing one") { app =>
      val run = app.upgrade(OldRelease)
      assertEquals(run.code, 0, run.err)
      assert(!run.out.contains("build.properties"), run.out)
    }

  application(sbt = Some("sbt.version=latest\n"))
    .test("an sbt.version that is not a version is left as it is") { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assert(!run.out.contains("build.properties"), run.out)
      assertEquals(app.buildProperties, Some("sbt.version=latest\n"))
    }

  application(sbt = Some("sbt.version=1.5.8\n"), eezo = "0.4.1")
    .test("a release that still supports sbt 1 moves no sbt version") { app =>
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

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test("a second upgrade changes nothing and says that the project is on the release") { app =>
      assertEquals(app.upgrade(NewRelease).code, 0)
      val files = (app.buildSbt, app.pluginsSbt, app.buildProperties)
      val again = app.upgrade(NewRelease)
      assertEquals(again.code, 0, again.err)
      assert(again.out.contains(" is already on eezo 0.5.0\n"), again.out)
      assert(!again.out.contains("updated"), again.out)
      assertEquals((app.buildSbt, app.pluginsSbt, app.buildProperties), files)
    }

  application(sbt = Some("sbt.version=2.1.2\n"))
    .test("an sbt version moved by hand before the upgrade is not reported as a change") { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(
        run.out,
        "updated build.sbt to eezo 0.5.0\n" +
          "updated project/plugins.sbt to eezo 0.5.0\n" +
          "eezo 0.4.2 -> 0.5.0\n"
      )
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a temporary file that cannot be written fails the upgrade, and the project stays on the eezo and sbt it had"
    ) { app =>
      app.occupyTemporaryFile()
      val run = app.upgrade(NewRelease)
      assertNotEquals(run.code, 0, run.out)
      assert(run.err.contains("eezo: could not write project/build.properties\n"), run.err)
      assert(!run.out.contains("updated"), run.out)
      assert(!run.out.contains("eezo 0.4.2 -> 0.5.0"), run.out)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      assertEquals(app.buildSbt, buildSbt("0.4.2"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"), mv = Mv.FailsOnBuildProperties)
    .test(
      "a build.properties that cannot be replaced fails the upgrade, and the project stays on the eezo and sbt it had"
    ) { app =>
      val run = app.upgrade(NewRelease)
      assertNotEquals(run.code, 0, run.out)
      assert(run.err.contains("eezo: could not replace project/build.properties\n"), run.err)
      assert(!run.out.contains("updated"), run.out)
      assert(!run.out.contains("eezo 0.4.2 -> 0.5.0"), run.out)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      assertEquals(app.buildSbt, buildSbt("0.4.2"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"), sharedPin = true)
    .test("a pin that the upgrade cannot change stops it before the sbt version moves") { app =>
      val run = app.upgrade(NewRelease)
      assertNotEquals(run.code, 0, run.out)
      assertEquals(
        run.err,
        "eezo: project/project/EezoVersion.scala pins eezo 0.4.2; set it to 0.5.0 by hand, " +
          "then run eezo upgrade-project again\n"
      )
      assert(!run.out.contains("updated"), run.out)
      assert(!run.out.contains("eezo 0.4.2 -> 0.5.0"), run.out)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      assertEquals(app.buildSbt, sharedBuildSbt)
      assertEquals(app.pluginsSbt, sharedPluginsSbt)
      assertEquals(app.eezoVersionSource, eezoVersionScala("0.4.2"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"), eezo = "0.5.0", sharedPin = true)
    .test("a shared pin that is already on the release does not stop the upgrade") { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assert(
        run.out.contains(
          "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 1.13.1\n"
        ),
        run.out
      )
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }

  Seq(
    "a closing brace on the next line" ->
      "lazy val root = project.settings {\n  libraryDependencies += \"io.eezo\" %% \"eezo\" % EezoVersion.value\n}\n",
    "a semicolon" ->
      "libraryDependencies += \"io.eezo\" %% \"eezo\" % EezoVersion.value; name := \"site\"\n",
    "a closing brace on the same line" ->
      "lazy val root = project.settings { libraryDependencies += \"io.eezo\" %% \"eezo\" % EezoVersion.value }\n"
  ).foreach { case (what, source) =>
    application(sbt = Some("sbt.version=1.13.1\n"), eezo = "0.5.0", sharedPin = true)
      .test(s"a dependency on the shared pin that ends with $what still upgrades") { app =>
        app.writeBuildSbt(source)
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 0, run.err)
        assert(
          run.out.contains(
            "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 1.13.1\n"
          ),
          run.out
        )
        assertEquals(app.buildSbt, source)
        assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
      }
  }

  application(sbt = Some("sbt.version=1.13.1\n"), sharedPin = true)
    .test("a shared pin written without its type stops the upgrade as the typed one does") { app =>
      app.pin("object EezoVersion { val value = \"0.4.2\" }\n")
      val run = app.upgrade(NewRelease)
      assertNotEquals(run.code, 0, run.out)
      assertEquals(
        run.err,
        "eezo: project/project/EezoVersion.scala pins eezo 0.4.2; set it to 0.5.0 by hand, " +
          "then run eezo upgrade-project again\n"
      )
      assert(!run.out.contains("updated"), run.out)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      assertEquals(app.buildSbt, sharedBuildSbt)
      assertEquals(app.pluginsSbt, sharedPluginsSbt)
    }

  application(sbt = Some("sbt.version=1.13.1\n"), sharedPin = true)
    .test("a plugin version that the upgrade cannot read stops it before the sbt version moves") {
      app =>
        val unreadable = "object EezoVersion { val value = sys.props(\"eezo.version\") }\n"
        app.pin(unreadable)
        val run = app.upgrade(NewRelease)
        assertNotEquals(run.code, 0, run.out)
        assertEquals(run.err, unreadablePluginMessage)
        assert(!run.out.contains("updated"), run.out)
        assert(!run.out.contains("eezo 0.4.2 -> 0.5.0"), run.out)
        assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
        assertEquals(app.buildSbt, sharedBuildSbt)
        assertEquals(app.pluginsSbt, sharedPluginsSbt)
        assertEquals(app.eezoVersionSource, unreadable)
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a plugin declaration over two lines, with a version that the upgrade cannot read, stops it with the project unchanged"
    ) { app =>
      val split =
        "addSbtPlugin(\"io.eezo\" %\n  \"sbt-eezo\" % sys.props(\"eezo.version\"))\n"
      app.writePluginsSbt(split)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, unreadablePluginMessage)
      assertEquals(run.out, "")
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      assertEquals(app.buildSbt, buildSbt("0.4.2"))
      assertEquals(app.pluginsSbt, split)
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a plugin declaration over two lines, with a version written as a literal, is read and moved with its layout kept"
    ) { app =>
      app.writePluginsSbt("addSbtPlugin(\"io.eezo\" %\n  \"sbt-eezo\" % \"0.4.2\")\n")
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
      assertEquals(app.pluginsSbt, "addSbtPlugin(\"io.eezo\" %\n  \"sbt-eezo\" % \"0.5.0\")\n")
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a trailing comment that quotes sbt-eezo is no second mention, so the plugin line is read and moved"
    ) { app =>
      app.writePluginsSbt(
        "addSbtPlugin(\"io.eezo\" % \"sbt-eezo\" % \"0.4.2\") // was \"sbt-eezo\" 0.4.1\n"
      )
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
      assertEquals(
        app.pluginsSbt,
        "addSbtPlugin(\"io.eezo\" % \"sbt-eezo\" % \"0.5.0\") // was \"sbt-eezo\" 0.4.1\n"
      )
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test("two slashes inside a string literal do not start a comment") { app =>
      val before =
        "val repo = \"http://m.test\"; addSbtPlugin(\"io.eezo\" % \"sbt-eezo\" % \"0.4.2\")\n"
      app.writePluginsSbt(before)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.pluginsSbt, before.replace("0.4.2", "0.5.0"))
    }

  application(sbt = Some("sbt.version=2.1.2\n"), eezo = "0.5.0")
    .test(
      "a plugin literal in a block comment above a live line that is current is left as it is, and no change is reported for it"
    ) { app =>
      val commented =
        "/* addSbtPlugin(\"io.eezo\" % \"sbt-eezo\" % \"0.4.0\") */\n" + pluginsSbt("0.5.0")
      app.writePluginsSbt(commented)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assert(!run.out.contains("updated project/plugins.sbt"), run.out)
      assertEquals(app.pluginsSbt, commented)
    }

  application(sbt = Some("sbt.version=2.1.2\n"))
    .test(
      "a plugin literal in a block comment over several lines is not rewritten, the live line is"
    ) { app =>
      val comment = "/*\n addSbtPlugin(\"io.eezo\" % \"sbt-eezo\" % \"0.3.0\")\n*/\n"
      app.writePluginsSbt(comment + pluginsSbt("0.4.2"))
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.pluginsSbt, comment + pluginsSbt("0.5.0"))
    }

  application(sbt = Some("sbt.version=2.1.2\n"))
    .test("a dependency literal in a block comment is not rewritten, the live one is") { app =>
      val comment = "/*\nlibraryDependencies += \"io.eezo\" %% \"eezo\" % \"0.3.0\"\n*/\n"
      app.writeBuildSbt(comment + buildSbt("0.4.2"))
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildSbt, comment + buildSbt("0.5.0"))
    }

  application(sbt = Some("sbt.version=2.1.2\n"))
    .test("a dependency it cannot read inside a comment is no offending line, the live one moves") {
      app =>
        val comment = "// libraryDependencies += \"io.eezo\" %% \"eezo\" % eezoV\n"
        app.writeBuildSbt(comment + buildSbt("0.4.2"))
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 0, run.err)
        assertEquals(run.err, "")
        assertEquals(app.buildSbt, comment + buildSbt("0.5.0"))
        assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a dependency with tabs around its percent signs is moved, as the newest version check reads it"
    ) { app =>
      app.writeBuildSbt(
        buildSbt("0.4.2") + "libraryDependencies += \"io.eezo\"\t%%\t\"eezo-http\"\t%\t\"0.4.2\"\n"
      )
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(
        app.buildSbt,
        buildSbt("0.5.0") + "libraryDependencies += \"io.eezo\"\t%%\t\"eezo-http\"\t%\t\"0.5.0\"\n"
      )
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test("a plugin declaration with tabs around its percent signs is read and moved") { app =>
      app.writePluginsSbt("addSbtPlugin(\"io.eezo\"\t%\t\"sbt-eezo\"\t%\t\"0.4.2\")\n")
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
      assertEquals(app.pluginsSbt, "addSbtPlugin(\"io.eezo\"\t%\t\"sbt-eezo\"\t%\t\"0.5.0\")\n")
    }

  application(sbt = Some("sbt.version=1.13.1\n"), sharedPin = true)
    .test(
      "a plugin literal inside a block comment is not the pin of the project, so the shared pin that the live line reads stops the upgrade"
    ) { app =>
      val commented =
        "/*\naddSbtPlugin(\"io.eezo\" % \"sbt-eezo\" % \"0.4.2\")\n*/\n" + sharedPluginsSbt
      app.writePluginsSbt(commented)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(
        run.err,
        "eezo: project/project/EezoVersion.scala pins eezo 0.4.2; set it to 0.5.0 by hand, " +
          "then run eezo upgrade-project again\n"
      )
      assertEquals(run.out, "")
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      assertEquals(app.buildSbt, sharedBuildSbt)
      assertEquals(app.pluginsSbt, commented)
      assertEquals(app.eezoVersionSource, eezoVersionScala("0.4.2"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"), eezo = "0.5.0", sharedPin = true)
    .test(
      "a plugin literal in a line comment above a shared pin that is current is left as it is, and no change is reported for it"
    ) { app =>
      val commented =
        "// addSbtPlugin(\"io.eezo\" % \"sbt-eezo\" % \"0.4.2\")\n" + sharedPluginsSbt
      app.writePluginsSbt(commented)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assert(!run.out.contains("updated project/plugins.sbt"), run.out)
      assertEquals(app.pluginsSbt, commented)
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }

  application(
    sbt = Some("sbt.version=2.1.2\n"),
    eezo = "0.5.0",
    installer = Installer.Real,
    sharedPin = true
  ).test(
    "the installer run by itself, pinned to an older release, stops with a shared pin on a newer eezo as it is"
  ) { app =>
    val run = app.install(OldRelease)
    assertEquals(run.code, 1, run.out)
    assertEquals(run.err, newerProjectMessage(app, "0.5.0", "0.4.2"))
    assertEquals(app.buildSbt, sharedBuildSbt)
    assertEquals(app.pluginsSbt, sharedPluginsSbt)
    assertEquals(app.eezoVersionSource, eezoVersionScala("0.5.0"))
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  application(sbt = Some("sbt.version=2.1.0\n"), mv = Mv.FailsOnBuildProperties)
    .test(
      "a pin that is already compatible succeeds although build.properties could not be written"
    ) { app =>
      app.occupyTemporaryFile()
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildProperties, Some("sbt.version=2.1.0\n"))
    }

  application(
    sbt = Some("sbt.version=1.13.1\n"),
    launcher = Launcher.Released042,
    installer = Installer.Real
  ).test("one eezo upgrade by the released 0.4.2 launcher moves the sbt version too") { app =>
    val run = app.upgrade(NewRelease)
    assertEquals(run.code, 0, run.err)
    assert(
      run.out.contains(
        "updated project/build.properties to sbt 2.1.2: eezo 0.5.0 needs sbt 2.1 or later, and the project was on sbt 1.13.1\n"
      ),
      run.out
    )
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    assertEquals(app.buildSbt, buildSbt("0.5.0"))
  }

  application(sbt = Some("sbt.version=1.13.1\n"), installer = Installer.Real)
    .test("the installer moves the project once when the launcher that runs is the current one") {
      app =>
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 0, run.err)
        assertEquals(
          run.out.linesIterator.count(_.startsWith("updated project/build.properties")),
          1,
          run.out
        )
        assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }

  application(
    sbt = Some("sbt.version=2.1.2\n"),
    eezo = "0.5.0",
    installer = Installer.Real
  ).test(
    "the installer run by itself, pinned to an older release, stops with an application on a newer eezo as it is"
  ) { app =>
    val run = app.install(OldRelease)
    assertEquals(run.code, 1, run.out)
    assertEquals(run.err, newerProjectMessage(app, "0.5.0", "0.4.2"))
    assertEquals(app.buildSbt, buildSbt("0.5.0"))
    assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  application(
    sbt = Some("sbt.version=2.1.2\n"),
    eezo = "0.5.0",
    launcher = Launcher.Released042,
    installer = Installer.Real
  ).test(
    "an eezo upgrade by the released 0.4.2 launcher stops when the installer refuses an older release, and does not move the project to it"
  ) { app =>
    val run = app.upgrade(OldRelease)
    assertNotEquals(run.code, 0, run.out)
    assertEquals(run.err, newerProjectMessage(app, "0.5.0", "0.4.2"))
    assert(!run.out.contains("updated"), run.out)
    assert(!run.out.contains("eezo 0.5.0 -> 0.4.2"), run.out)
    assertEquals(app.buildSbt, buildSbt("0.5.0"))
    assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  application(
    sbt = Some("sbt.version=2.1.2\n"),
    eezo = "0.10.0",
    installer = Installer.Real
  ).test("the versions of an application are compared by number, so 0.10.0 is newer than 0.9.0") {
    app =>
      val run = app.install(Release("0.9.0", "2.1.2"))
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, newerProjectMessage(app, "0.10.0", "0.9.0"))
      assertEquals(app.buildSbt, buildSbt("0.10.0"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.10.0"))
  }

  application(
    sbt = Some("sbt.version=2.1.2\n"),
    eezo = "0.5.0",
    installer = Installer.Real
  ).test("the installer run by itself, pinned to the release of the application, changes nothing") {
    app =>
      val run = app.install(NewRelease)
      assertEquals(run.code, 0, run.err)
      assert(run.out.contains(" is already on eezo 0.5.0\n"), run.out)
      assertEquals(app.buildSbt, buildSbt("0.5.0"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  application(
    sbt = Some("sbt.version=1.13.1\n"),
    eezo = "0.4.2",
    installer = Installer.Real
  ).test("the installer run by itself moves an application on an older eezo forward") { app =>
    val run = app.install(NewRelease)
    assertEquals(run.code, 0, run.err)
    assertEquals(app.buildSbt, buildSbt("0.5.0"))
    assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  application(
    sbt = Some("sbt.version=1.13.1\n"),
    eezo = "0.4.0",
    installer = Installer.Real
  ).test("a commented out dependency on a newer eezo does not stop the move forward") { app =>
    app.comment("""libraryDependencies += "io.eezo" %% "eezo" % "0.9.0"""")
    val run = app.install(OldRelease)
    assertEquals(run.code, 0, run.err)
    assert(!run.out.contains("newer than"), run.out)
    assert(run.out.contains("updated build.sbt to eezo 0.4.2\n"), run.out)
    assert(
      app.buildSbt.contains("""libraryDependencies += "io.eezo" %% "eezo" % "0.4.2""""),
      app.buildSbt
    )
    assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
  }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a dependency with one percent sign and the Scala suffix in its name is moved with the other pins"
    ) { app =>
      app.writeBuildSbt(buildSbt("0.4.2") + testkit("0.4.2"))
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildSbt, buildSbt("0.5.0") + testkit("0.5.0"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }

  application(sbt = Some("sbt.version=2.1.2\n"), installer = Installer.Real)
    .test(
      "a dependency with one percent sign on a newer eezo stops the move to an older release"
    ) { app =>
      app.writeBuildSbt(buildSbt("0.4.2") + testkit("0.6.0"))
      val run = app.install(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, newerProjectMessage(app, "0.6.0", "0.5.0"))
      assertEquals(app.buildSbt, buildSbt("0.4.2") + testkit("0.6.0"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a dependency whose version is a val stops the upgrade before any file moves, and names its line"
    ) { app =>
      val source = valBuildSbt("0.4.2")
      app.writeBuildSbt(source)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(
        run.err,
        unmovableMessage("build.sbt:6: libraryDependencies += \"io.eezo\" %% \"eezo\" % eezoV")
      )
      assertEquals(run.out, "")
      assertEquals(app.buildSbt, source)
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a readable dependency beside one whose version is a val is not moved, and neither is sbt"
    ) { app =>
      val source =
        buildSbt("0.4.2") + "libraryDependencies += \"io.eezo\" %% \"eezo-http\" % eezoV\n"
      app.writeBuildSbt(source)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(
        run.err,
        unmovableMessage("build.sbt:7: libraryDependencies += \"io.eezo\" %% \"eezo-http\" % eezoV")
      )
      assertEquals(app.buildSbt, source)
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test("a dependency spelled with three percent signs stops the upgrade and is named") { app =>
      val source =
        buildSbt("0.4.2") + "libraryDependencies += \"io.eezo\" %%% \"eezo\" % \"0.4.2\"\n"
      app.writeBuildSbt(source)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(
        run.err,
        unmovableMessage("build.sbt:7: libraryDependencies += \"io.eezo\" %%% \"eezo\" % \"0.4.2\"")
      )
      assertEquals(app.buildSbt, source)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"), sharedPin = true)
    .test(
      "a dependency on the shared pin stops the upgrade when the plugin line is a literal, and names EezoVersion.scala"
    ) { app =>
      app.writePluginsSbt(pluginsSbt("0.4.2"))
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(
        run.err,
        "eezo: project/project/EezoVersion.scala pins eezo 0.4.2; set it to 0.5.0 by hand, " +
          "then run eezo upgrade-project again\n"
      )
      assertEquals(run.out, "")
      assertEquals(app.buildSbt, sharedBuildSbt)
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
      assertEquals(app.eezoVersionSource, eezoVersionScala("0.4.2"))
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  Seq(
    "EezoVersion.valueTest",
    "EezoVersion.value.trim",
    "EezoVersion.value + \"-SNAPSHOT\""
  ).foreach { expression =>
    application(sbt = Some("sbt.version=1.13.1\n"), eezo = "0.5.0", sharedPin = true)
      .test(
        s"a dependency on $expression is no shared pin: the upgrade stops, names it, and moves nothing"
      ) { app =>
        val source = sharedBuildSbt.replace("EezoVersion.value", expression)
        app.writeBuildSbt(source)
        app.writePluginsSbt(pluginsSbt("0.4.2"))
        app.pin(
          "object EezoVersion {\n  val value = \"0.5.0\"\n  val valueTest = \"0.4.2\"\n}\n"
        )
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 1, run.out)
        assertEquals(
          run.err,
          unmovableMessage(
            s"build.sbt:6: libraryDependencies += \"io.eezo\" %% \"eezo\" % $expression"
          )
        )
        assertEquals(run.out, "")
        assertEquals(app.buildSbt, source)
        assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
        assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      }
  }

  application(sbt = Some("sbt.version=1.13.1\n"), eezo = "0.5.0", sharedPin = true)
    .test(
      "a shared pin that is a computed expression is no literal: the upgrade stops, names the dependency, and moves nothing"
    ) { app =>
      val source = "object EezoVersion {\n  val value = \"0.5.0\" + \"-RC1\"\n}\n"
      app.writePluginsSbt(pluginsSbt("0.4.2"))
      app.pin(source)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(
        run.err,
        unmovableMessage(
          "build.sbt:6: libraryDependencies += \"io.eezo\" %% \"eezo\" % EezoVersion.value"
        )
      )
      assertEquals(run.out, "")
      assertEquals(app.buildSbt, sharedBuildSbt)
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
      assertEquals(app.eezoVersionSource, source)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  Seq(
    "a call on the next line" -> "object EezoVersion {\n  val value = \"0.5.0\"\n    .concat(\"-RC1\")\n}\n",
    "an operator on the next line" -> "object EezoVersion {\n  val value = \"0.5.0\"\n    + \"-RC1\"\n}\n",
    "a call after an empty line" -> "object EezoVersion {\n  val value = \"0.5.0\"\n\n    .concat(\"-RC1\")\n}\n",
    "a call after a comment line" ->
      "object EezoVersion {\n  val value = \"0.5.0\"\n    // the candidate\n    .concat(\"-RC1\")\n}\n"
  ).foreach { case (what, source) =>
    application(sbt = Some("sbt.version=1.13.1\n"), eezo = "0.5.0", sharedPin = true)
      .test(
        s"a shared pin that continues with $what is a computed expression: the upgrade stops, names the dependency, and moves nothing"
      ) { app =>
        app.writePluginsSbt(pluginsSbt("0.4.2"))
        app.pin(source)
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 1, run.out)
        assertEquals(
          run.err,
          unmovableMessage(
            "build.sbt:6: libraryDependencies += \"io.eezo\" %% \"eezo\" % EezoVersion.value"
          )
        )
        assertEquals(run.out, "")
        assertEquals(app.buildSbt, sharedBuildSbt)
        assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
        assertEquals(app.eezoVersionSource, source)
        assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      }
  }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a dependency whose quoted version is only the start of an expression stops the upgrade, names its line, and moves nothing"
    ) { app =>
      val source = buildSbt("0.4.2") +
        "libraryDependencies += \"io.eezo\" % \"eezo-testkit_3\" % \"0.4.2\".concat(\"-RC1\") % Test\n"
      app.writeBuildSbt(source)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(
        run.err,
        unmovableMessage(
          "build.sbt:7: libraryDependencies += \"io.eezo\" % \"eezo-testkit_3\" % \"0.4.2\".concat(\"-RC1\") % Test"
        )
      )
      assertEquals(run.out, "")
      assertEquals(app.buildSbt, source)
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"))
    .test(
      "a plugin whose quoted version is only the start of an expression stops the upgrade and moves nothing"
    ) { app =>
      val plugins =
        "addSbtPlugin(\"io.eezo\" % \"sbt-eezo\" % \"0.4.2\".concat(\"-RC1\"))\n"
      app.writePluginsSbt(plugins)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, unreadablePluginMessage)
      assertEquals(run.out, "")
      assertEquals(app.buildSbt, buildSbt("0.4.2"))
      assertEquals(app.pluginsSbt, plugins)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  Seq(
    "a block comment" -> "object EezoVersion {\n  val value = \"0.4.2\"\n  /* val value = \"0.5.0\" */\n}\n",
    "a comment after a val" -> "object EezoVersion {\n  val value = \"0.4.2\"\n  val other = 1 // val value = \"0.5.0\"\n}\n"
  ).foreach { case (what, source) =>
    application(sbt = Some("sbt.version=1.13.1\n"), sharedPin = true)
      .test(
        s"$what that holds a later pin does not hide the real shared pin: the upgrade stops and moves nothing"
      ) { app =>
        app.writePluginsSbt(pluginsSbt("0.4.2"))
        app.pin(source)
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 1, run.out)
        assertEquals(
          run.err,
          "eezo: project/project/EezoVersion.scala pins eezo 0.4.2; set it to 0.5.0 by hand, " +
            "then run eezo upgrade-project again\n"
        )
        assertEquals(run.out, "")
        assertEquals(app.buildSbt, sharedBuildSbt)
        assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
        assertEquals(app.eezoVersionSource, source)
        assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
      }
  }

  application(
    sbt = Some("sbt.version=1.13.1\n"),
    launcher = Launcher.Released042,
    installer = Installer.Real
  ).test(
    "an eezo upgrade by the released 0.4.2 launcher stops when a dependency version is a val, and moves nothing"
  ) { app =>
    val source = valBuildSbt("0.4.2")
    app.writeBuildSbt(source)
    val run = app.upgrade(NewRelease)
    assertNotEquals(run.code, 0, run.out)
    assertEquals(
      run.err,
      unmovableMessage("build.sbt:6: libraryDependencies += \"io.eezo\" %% \"eezo\" % eezoV")
    )
    assert(!run.out.contains("updated"), run.out)
    assertEquals(app.buildSbt, source)
    assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
    assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
  }

  Seq(Installer.Stub, Installer.Real).foreach { installer =>
    application(sbt = Some("sbt.version=1.13.1\n"), installer = installer).test(
      s"a plugin pin with the dependencies outside build.sbt stops the upgrade and names what to set, with the ${installer.toString.toLowerCase(Locale.ROOT)} installer"
    ) { app =>
      app.writeBuildSbt(noEezoBuildSbt)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, noDependencyMessage)
      assert(!run.out.contains("updated"), run.out)
      assertEquals(app.buildSbt, noEezoBuildSbt)
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }
  }

  application(sbt = Some("sbt.version=1.13.1\n"), installer = Installer.Real)
    .test("the installer run by itself stops on a plugin pin with no dependency in build.sbt") {
      app =>
        app.writeBuildSbt(noEezoBuildSbt)
        val run = app.install(NewRelease)
        assertEquals(run.code, 1, run.out)
        assertEquals(run.err, noDependencyMessage)
        assertEquals(app.buildSbt, noEezoBuildSbt)
        assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
        assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"), installer = Installer.Real)
    .test("the installer run by itself stops on a plugin pin with no build.sbt at all") { app =>
      app.remove("build.sbt")
      val run = app.install(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, noDependencyMessage)
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  Seq(
    "a line comment"  -> "// libraryDependencies += \"io.eezo\" %% \"eezo\" % \"0.4.2\"\n",
    "a block comment" -> "/* libraryDependencies += \"io.eezo\" %% \"eezo\" % \"0.4.2\" */\n"
  ).foreach { case (shape, comment) =>
    application(sbt = Some("sbt.version=1.13.1\n")).test(
      s"an io.eezo inside $shape is no dependency, so a plugin pin alone stops the upgrade"
    ) { app =>
      app.writeBuildSbt(comment + noEezoBuildSbt)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, noDependencyMessage)
      assertEquals(app.buildSbt, comment + noEezoBuildSbt)
      assertEquals(app.pluginsSbt, pluginsSbt("0.4.2"))
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }
  }

  application(sbt = Some("sbt.version=1.13.1\n"), sharedPin = true)
    .test("a shared pin alone makes an eezo project, so the upgrade stops and names what to set") {
      app =>
        app.writeBuildSbt(noEezoBuildSbt)
        app.writePluginsSbt(otherPluginsSbt)
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 1, run.out)
        assertEquals(run.err, noDependencyMessage)
        assertEquals(app.buildSbt, noEezoBuildSbt)
        assertEquals(app.pluginsSbt, otherPluginsSbt)
        assertEquals(app.eezoVersionSource, eezoVersionScala("0.4.2"))
        assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

  Seq(Installer.Stub, Installer.Real).foreach { installer =>
    val name = installer.toString.toLowerCase(Locale.ROOT)
    application(sbt = Some("sbt.version=1.13.1\n"), installer = installer).test(
      s"a directory with no build.sbt and no plugins.sbt is left as it is, with the $name installer"
    ) { app =>
      app.remove("build.sbt")
      app.remove("project/plugins.sbt")
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(run.err, "")
      assert(!run.out.contains("build.properties"), run.out)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

    application(sbt = Some("sbt.version=1.13.1\n"), installer = installer).test(
      s"an sbt project with no eezo in it is left as it is, with the $name installer"
    ) { app =>
      app.writeBuildSbt(noEezoBuildSbt)
      app.writePluginsSbt(otherPluginsSbt)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(run.err, "")
      assert(!run.out.contains("updated"), run.out)
      assert(!run.out.contains("build.properties"), run.out)
      assertEquals(app.buildSbt, noEezoBuildSbt)
      assertEquals(app.pluginsSbt, otherPluginsSbt)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }

    application(sbt = Some("sbt.version=1.13.1\n"), installer = installer).test(
      s"an sbt project whose only io.eezo is in a comment is left as it is, with the $name installer"
    ) { app =>
      val source =
        "// libraryDependencies += \"io.eezo\" %% \"eezo\" % \"0.4.2\"\n" + noEezoBuildSbt
      app.writeBuildSbt(source)
      app.writePluginsSbt(otherPluginsSbt)
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(run.err, "")
      assert(!run.out.contains("updated"), run.out)
      assertEquals(app.buildSbt, source)
      assertEquals(app.pluginsSbt, otherPluginsSbt)
      assertEquals(app.buildProperties, Some("sbt.version=1.13.1\n"))
    }
  }

  Seq("0.5.0-RC1", "0.5.0-M1").foreach { prerelease =>
    application(
      sbt = Some("sbt.version=2.1.2\n"),
      eezo = "0.5.0",
      installer = Installer.Real
    ).test(
      s"a prerelease is older than the release of its numbers, so an application on 0.5.0 offered $prerelease stays as it is"
    ) { app =>
      val run = app.install(Release(prerelease, "2.1.2"))
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, newerProjectMessage(app, "0.5.0", prerelease))
      assertEquals(app.buildSbt, buildSbt("0.5.0"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }
  }

  application(sbt = Some("sbt.version=2.1.2\n"), eezo = "0.5.0", installer = Installer.Real)
    .test(
      "the newest pin of an application is chosen with a prerelease below its release, so a plugin on 0.5.0 is not lowered to 0.5.0-RC1"
    ) { app =>
      app.writeBuildSbt(buildSbt("0.5.0-RC1"))
      val run = app.install(Release("0.5.0-RC1", "2.1.2"))
      assertEquals(run.code, 1, run.out)
      assertEquals(run.err, newerProjectMessage(app, "0.5.0", "0.5.0-RC1"))
      assertEquals(app.buildSbt, buildSbt("0.5.0-RC1"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }

  application(sbt = Some("sbt.version=1.13.1\n"), installer = Installer.Real)
    .test("a prerelease of higher numbers moves an older application to it") { app =>
      val run = app.install(Release("0.5.0-RC1", "2.1.2"))
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildSbt, buildSbt("0.5.0-RC1"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0-RC1"))
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
    }

  application(
    sbt = Some("sbt.version=2.1.2\n"),
    eezo = "0.5.0-M1",
    installer = Installer.Real
  ).test("two prereleases of the same numbers stay unordered, so 0.5.0-M1 is moved to 0.5.0-RC1") {
    app =>
      val run = app.install(Release("0.5.0-RC1", "2.1.2"))
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildSbt, buildSbt("0.5.0-RC1"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0-RC1"))
  }

  application(
    sbt = Some("sbt.version=2.1.2\n"),
    eezo = "0.5.0-RC1",
    installer = Installer.Real
  ).test("an application on a prerelease is not newer than the same prerelease") { app =>
    val run = app.install(Release("0.5.0-RC1", "2.1.2"))
    assertEquals(run.code, 0, run.err)
    assert(run.out.contains(" is already on eezo 0.5.0-RC1\n"), run.out)
    assertEquals(app.buildSbt, buildSbt("0.5.0-RC1"))
    assertEquals(app.pluginsSbt, pluginsSbt("0.5.0-RC1"))
  }

  application(sbt = Some("sbt.version=2.1.2\n"), eezo = "0.5.0-RC1")
    .test("an application on a prerelease is moved to the release of its numbers") { app =>
      val run = app.upgrade(NewRelease)
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildSbt, buildSbt("0.5.0"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    }

  application(sbt = Some("sbt.version=2.1.2\n"), eezo = Snapshot)
    .test("an application on a snapshot counts as on the release of its numbers, so it is moved") {
      app =>
        val run = app.upgrade(NewRelease)
        assertEquals(run.code, 0, run.err)
        assertEquals(app.buildSbt, buildSbt("0.5.0"))
        assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
    }

  application(sbt = Some("sbt.version=2.1.2\n"), eezo = "0.5.0", installer = Installer.Real)
    .test(
      "a snapshot is no prerelease although it holds a dash, so an application on 0.5.0 is moved to it"
    ) { app =>
      val run = app.install(Release(Snapshot, "2.1.2"))
      assertEquals(run.code, 0, run.err)
      assertEquals(app.buildSbt, buildSbt(Snapshot))
      assertEquals(app.pluginsSbt, pluginsSbt(Snapshot))
    }

  Seq(
    "a notice for JAVA_TOOL_OPTIONS" -> List(PickedUpToolOptions),
    "a notice for _JAVA_OPTIONS"     -> List(PickedUpOptions),
    "a notice for each variable"     -> List(PickedUpToolOptions, PickedUpOptions),
    "a notice for JDK_JAVA_OPTIONS"  -> List("NOTE: Picked up JDK_JAVA_OPTIONS: -Dx=\"17\"")
  ).foreach { case (what, notices) =>
    installation(Java(notices :+ Jdk25)).test(s"the installer reads the JDK version below $what") {
      app =>
        assertJdkFound(app.install(NewRelease), "25")
    }
  }

  application(
    sbt = Some("sbt.version=1.13.1\n"),
    installer = Installer.Real,
    java = Java(List(PickedUpToolOptions, PickedUpOptions, Jdk25))
  ).test("an eezo upgrade moves the project when java prints its notices before the version") {
    app =>
      assertJdkFound(app.upgrade(NewRelease), "25")
      assertEquals(app.buildSbt, buildSbt("0.5.0"))
      assertEquals(app.pluginsSbt, pluginsSbt("0.5.0"))
      assertEquals(app.buildProperties, Some("sbt.version=2.1.2\n"))
  }

  Seq(
    "a quoted value"         -> "-Dx=\"99\"",
    "a quoted version value" -> "-Dx=java version \"99\"",
    "a memory size"          -> "-Xmx512m"
  ).foreach { case (what, options) =>
    installation(Java(List(s"Picked up JAVA_TOOL_OPTIONS: $options", Jdk17)))
      .test(s"$what in the options of a JDK below the floor is not read as its version") { app =>
        assertJdkRefused(app.install(NewRelease), "17")
      }
  }

  Seq(
    Jdk25                                    -> "25",
    "openjdk version \"26\" 2026-03-17"      -> "26",
    "java version \"25.0.1\" 2025-10-21 LTS" -> "25",
    "openjdk version \"26-ea\" 2026-03-17"   -> "26"
  ).foreach { case (line, major) =>
    installation(Java(List(line))).test(s"the installer reads JDK $major in $line") { app =>
      assertJdkFound(app.install(NewRelease), major)
    }
  }

  installation(Java(List(Jdk17, Jdk25)))
    .test("the first version line is the one the installer reads") { app =>
      assertJdkRefused(app.install(NewRelease), "17")
    }

  installation(Java(List("java version \"1.8.0_292\"")))
    .test("the installer reads 1.8.0_292 as JDK 8 and refuses it") { app =>
      assertJdkRefused(app.install(NewRelease), "8")
    }

  Seq(
    "a java that prints only a notice"  -> Java(List("Picked up JAVA_TOOL_OPTIONS: -Xmx512m")),
    "a java that prints nothing"        -> Java(Nil),
    "an unquoted version"               -> Java(List("openjdk version 25.0.1")),
    "a java that fails with no version" -> Java(
      List("The operation couldn't be completed. Unable to locate a Java Runtime."),
      1
    )
  ).foreach { case (what, java) =>
    installation(java).test(s"$what is refused as unreadable, with the SDKMAN help") { app =>
      assertJdkRefused(app.install(NewRelease), "something unreadable")
    }
  }
}

object UpgradeSuite {

  val Snapshot: String = "0.5.0+3-abcdef12-SNAPSHOT"

  final case class Release(eezo: String, sbt: String)

  val NewRelease: Release = Release("0.5.0", "2.1.2")
  val OldRelease: Release = Release("0.4.2", "1.13.1")

  final case class Run(code: Int, out: String, err: String)

  enum Launcher {

    case Current

    case Released042
  }

  enum Installer {

    case Stub

    case Real
  }

  enum Mv {
    case System

    case FailsOnBuildProperties
  }

  final case class Java(output: List[String], code: Int = 0)

  val Jdk25: String = "openjdk version \"25.0.1\" 2026-01-20"
  val Jdk17: String = "openjdk version \"17.0.2\" 2022-01-18"

  val PickedUpToolOptions: String =
    "Picked up JAVA_TOOL_OPTIONS: -Duser.language=en -Duser.country=US"
  val PickedUpOptions: String = "Picked up _JAVA_OPTIONS: -Xmx512m"

  def jdkMessage(reported: String): String =
    s"""✗ JDK 25 or newer is needed, and `java -version` reports $reported
       |
       |The easiest way to get a JDK and sbt is SDKMAN (https://sdkman.io):
       |
       |    curl -s "https://get.sdkman.io" | bash
       |    sdk install java 25-tem      # or whatever the floor above says
       |    sdk install sbt
       |
       |Then run this installer again.
       |""".stripMargin

  val unreadablePluginMessage: String =
    "eezo: project/plugins.sbt takes the sbt-eezo version from a value that this command " +
      "cannot read; the project was left as it is. To move it by hand, set that value to " +
      "0.5.0 and project/build.properties to sbt.version=2.1.2\n"

  val byHandLine: String =
    "To move it by hand, set sbt-eezo and every io.eezo dependency to 0.5.0, and " +
      "project/build.properties to sbt.version=2.1.2\n"

  def unmovableMessage(lines: String*): String =
    "eezo: build.sbt names io.eezo where this command cannot read a version, so the project " +
      "was left as it is:\n" +
      lines.map(line => s"  $line\n").mkString +
      byHandLine

  val noDependencyMessage: String =
    "eezo: build.sbt names no io.eezo dependency, so this command cannot move the eezo " +
      "dependencies of the project, and the project was left as it is\n" +
      byHandLine

  val noEezoBuildSbt: String =
    """name         := "shop"
      |scalaVersion := "3.9.0"
      |
      |enablePlugins(EezoPlugin)
      |
      |libraryDependencies ++= Dependencies.all
      |""".stripMargin

  val otherPluginsSbt: String =
    """addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")
      |""".stripMargin

  def valBuildSbt(eezo: String): String =
    s"""name         := "shop"
       |scalaVersion := "3.9.0"
       |
       |lazy val eezoV = "$eezo"
       |
       |libraryDependencies += "io.eezo" %% "eezo" % eezoV
       |""".stripMargin

  val noSbtVersionLine: String =
    "set sbt.version=2.1.2 in project/build.properties by hand: eezo 0.5.0 needs sbt 2.1 or " +
      "later, and that file names no sbt version\n"

  def newerProjectMessage(app: Application, project: String, release: String): String =
    s"eezo: the project in ${app.projectDirectory} is on eezo $project, newer than $release; " +
      "it was left as it is\n"

  def buildSbt(eezo: String): String =
    s"""name         := "shop"
       |scalaVersion := "3.9.0"
       |
       |enablePlugins(EezoPlugin)
       |
       |libraryDependencies += "io.eezo" %% "eezo" % "$eezo"
       |""".stripMargin

  def testkit(eezo: String): String =
    s"""libraryDependencies += "io.eezo" % "eezo-testkit_3" % "$eezo" % Test
       |""".stripMargin

  def pluginsSbt(eezo: String): String =
    s"""addSbtPlugin("io.eezo" % "sbt-eezo" % "$eezo")
       |""".stripMargin

  val sharedBuildSbt: String =
    """name         := "site"
      |scalaVersion := "3.9.0"
      |
      |enablePlugins(EezoPlugin)
      |
      |libraryDependencies += "io.eezo" %% "eezo" % EezoVersion.value
      |""".stripMargin

  val sharedPluginsSbt: String =
    """addSbtPlugin("io.eezo" % "sbt-eezo" % EezoVersion.value)
      |""".stripMargin

  def eezoVersionScala(eezo: String): String =
    s"""object EezoVersion {
       |  val value: String = "$eezo"
       |}
       |""".stripMargin

  final class Application(val root: Path, installer: Installer) {

    private val project = root.resolve("project")
    private val home    = root.resolve("home")

    def buildSbt: String   = read(project.resolve("build.sbt"))
    def pluginsSbt: String = read(project.resolve("project/plugins.sbt"))

    def eezoVersionSource: String = read(project.resolve("project/project/EezoVersion.scala"))

    def projectDirectory: Path = project.toRealPath()

    def writePluginsSbt(source: String): Unit =
      write(project.resolve("project/plugins.sbt"), source)

    def writeBuildSbt(source: String): Unit =
      write(project.resolve("build.sbt"), source)

    def remove(file: String): Unit = Files.delete(project.resolve(file))

    def pin(source: String): Unit =
      write(project.resolve("project/project/EezoVersion.scala"), source)

    def comment(line: String): Unit = {
      val file = project.resolve("build.sbt")
      write(file, s"// $line\n" + read(file))
    }

    def buildProperties: Option[String] = {
      val file = project.resolve("project/build.properties")
      if (Files.exists(file)) Some(read(file)) else None
    }

    def delete(): Unit = {
      val walk = Files.walk(root)
      try walk.sorted(java.util.Comparator.reverseOrder[Path]()).forEach(path => Files.delete(path))
      finally walk.close()
    }

    private def resolve(argument: String): String =
      if (argument.contains("/") || argument == "installer") root.resolve(argument).toString
      else argument

    def occupyTemporaryFile(): Unit = {
      Files.createDirectory(project.resolve("project/build.properties.eezo-upgrade"))
      ()
    }

    def upgrade(release: Release): Run =
      launch(release, Seq("launcher/bin/eezo", "upgrade"), pinned = false)

    def install(release: Release): Run =
      launch(release, Seq("bash", "installer"), pinned = true)

    private def launch(release: Release, command: Seq[String], pinned: Boolean): Run = {
      installer match {
        case Installer.Stub =>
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
        case Installer.Real =>
          Files.copy(installScript, root.resolve("installer"), StandardCopyOption.REPLACE_EXISTING)
          write(
            root.resolve("metadata"),
            s"<metadata><versioning><release>${release.eezo}</release></versioning></metadata>\n"
          )
          write(
            root.resolve("pom"),
            s"""<project>
               |<properties>
               |<eezo.jdkFloor>25</eezo.jdkFloor>
               |<eezo.sbtVersion>${release.sbt}</eezo.sbtVersion>
               |</properties>
               |<dependencies>
               |<dependency>
               |<artifactId>scala3-library_3</artifactId>
               |<version>3.9.0</version>
               |</dependency>
               |</dependencies>
               |</project>
               |""".stripMargin
          )
      }
      val out     = root.resolve("stdout").toFile
      val err     = root.resolve("stderr").toFile
      val builder = new ProcessBuilder(command.map(resolve)*)
        .directory(project.toFile)
        .redirectInput(new File("/dev/null"))
        .redirectOutput(out)
        .redirectError(err)
      builder.environment().put("PATH", s"${root.resolve("bin")}:/usr/bin:/bin")
      builder.environment().put("EEZO_HOME", home.toString)
      builder.environment().put("EEZO_BIN", root.resolve("launcher/bin").toString)
      builder.environment().put("EEZO_SITE", "http://site.test")
      builder.environment().put("EEZO_MAVEN", "http://maven.test")
      if (pinned) {
        builder.environment().put("EEZO_VERSION", release.eezo)
        ()
      }
      val process = builder.start()
      if (!process.waitFor(60, TimeUnit.SECONDS)) {
        process.destroyForcibly().waitFor()
        throw new AssertionError(
          s"${command.last} did not finish in 60 seconds:\n${read(err.toPath)}"
        )
      }
      Run(process.exitValue(), read(out.toPath), read(err.toPath))
    }
  }

  def create(
      sbt: Option[String],
      eezo: String = "0.4.2",
      launcher: Launcher = Launcher.Current,
      installer: Installer = Installer.Stub,
      mv: Mv = Mv.System,
      sharedPin: Boolean = false,
      java: Java = Java(List(Jdk25))
  ): Application = {
    val root    = Files.createTempDirectory("eezo-upgrade")
    val bin     = Files.createDirectory(root.resolve("bin"))
    val home    = Files.createDirectory(root.resolve("home"))
    val project = Files.createDirectories(root.resolve("project/project")).getParent
    val copy    = Files.createDirectories(root.resolve("launcher/bin")).resolve("eezo")
    launcher match {
      case Launcher.Current =>
        Files.copy(DeployPreflightSuite.launcher.toPath, copy, StandardCopyOption.COPY_ATTRIBUTES)
      case Launcher.Released042 =>
        val released = getClass.getResourceAsStream("/launcher-0.4.2/eezo")
        try Files.copy(released, copy)
        finally released.close()
        if (!copy.toFile.setExecutable(true))
          throw new AssertionError(s"cannot make $copy executable")
    }
    Files.copy(DeployPreflightSuite.launcher.toPath, root.resolve("current-launcher"))
    write(home.resolve("eezo-version"), "version=0.4.2\n")
    if (sharedPin) {
      write(project.resolve("build.sbt"), sharedBuildSbt)
      write(project.resolve("project/plugins.sbt"), sharedPluginsSbt)
      Files.createDirectories(project.resolve("project/project"))
      write(project.resolve("project/project/EezoVersion.scala"), eezoVersionScala(eezo))
    } else {
      write(project.resolve("build.sbt"), buildSbt(eezo))
      write(project.resolve("project/plugins.sbt"), pluginsSbt(eezo))
    }
    sbt.foreach(write(project.resolve("project/build.properties"), _))
    executable(
      bin.resolve("curl"),
      s"""#!/bin/sh
         |url=""; out=""
         |while [ $$# -gt 0 ]; do
         |  case "$$1" in -o) out="$$2"; shift ;; http*) url="$$1" ;; esac
         |  shift
         |done
         |case "$$url" in
         |  */install/eezo) src='${root.resolve("current-launcher")}' ;;
         |  */install) src='${root.resolve("installer")}' ;;
         |  */maven-metadata.xml) src='${root.resolve("metadata")}' ;;
         |  *.pom) src='${root.resolve("pom")}' ;;
         |  *) exit 22 ;;
         |esac
         |if [ -n "$$out" ]; then cat "$$src" > "$$out"; else cat "$$src"; fi
         |""".stripMargin
    )
    write(root.resolve("java-version"), java.output.map(_ + "\n").mkString)
    executable(
      bin.resolve("java"),
      s"#!/bin/sh\ncat '${root.resolve("java-version")}' >&2\nexit ${java.code}\n"
    )
    executable(bin.resolve("sbt"), "#!/bin/sh\nexit 0\n")
    mv match {
      case Mv.System                 => ()
      case Mv.FailsOnBuildProperties =>
        executable(
          bin.resolve("mv"),
          """#!/bin/sh
            |for argument in "$@"; do
            |  case "$argument" in project/build.properties) exit 1 ;; esac
            |done
            |exec /bin/mv "$@"
            |""".stripMargin
        )
    }
    new Application(root, installer)
  }

  private lazy val installScript: Path =
    DeployPreflightSuite.launcher.toPath.getParent.getParent
      .resolve("site/src/main/resources/assets/install.sh")

  private def executable(path: Path, text: String): Unit = {
    write(path, text)
    if (!path.toFile.setExecutable(true)) throw new AssertionError(s"cannot make $path executable")
  }

  private def write(path: Path, text: String): Unit = {
    Files.write(path, text.getBytes(UTF_8))
    ()
  }

  private def read(path: Path): String = new String(Files.readAllBytes(path), UTF_8)
}
