import java.io.File
import java.io.FileInputStream
import java.util.Properties

/** Facts about the toolchain eezo is built with, and the assertions that keep them honest.
  *
  * The version numbers live here, in one place, so that `build.sbt`, the generated `BuildInfo` and
  * the CI workflow cannot drift apart.
  */
object Toolchain {

  /** The pinned language version. eezo tracks Scala 3.9.x. */
  val ScalaVersion = "3.9.0"

  /** The oldest sbt that `sbt-eezo` promises to work on, and the sbt the plugin is compiled
    * against. Whatever the plugin compiles against becomes the floor: an API of a later sbt that
    * the plugin reaches for turns into a hard requirement. Deliberately not the sbt this build runs
    * on: a floor pinned to whatever this build happens to run is an accident, not a promise. The
    * scripted test of the plugin loads it in a real sbt of this version.
    */
  val SbtFloor = "2.1.0"

  /** The Scala version `sbt-eezo` is built with: the Scala 3 of the sbt at `SbtFloor`. sbt compiles
    * a build's `build.sbt` with its own Scala 3, which is 3.9.0 in every sbt 2.1, and that compiler
    * reads TASTy only up to the version it writes. A plugin built with a newer Scala 3 writes TASTy
    * the build cannot read, and the build then fails to load with `value autoImport is not a member
    * of object io.eezo.sbt.EezoPlugin`. So this is sbt's version to choose, not eezo's, and it
    * stays where it is when `ScalaVersion` moves. It moves when `SbtFloor` moves to an sbt whose
    * Scala 3 is newer.
    */
  val PluginScalaVersion = "3.9.0"

  /** The minimum JDK, and the bytecode target.
    *
    * JEP 491 landed in JDK 24 and removed virtual-thread pinning on `synchronized`; JDK 25 is the
    * first LTS that carries it. `research/http-server.md` measured a latency degradation of roughly
    * 16.2x to 17.2x at fixed concurrency, comparing JDK 21 against JDK 26 on exactly that
    * behaviour, and eezo's server design depends on it. The floor does not move downwards.
    */
  val JdkFloor = 25

  /** The major version of the JVM running this build. */
  def runningJdkMajor: Int = {
    val raw    = System.getProperty("java.specification.version")
    val digits = (if (raw.startsWith("1.")) raw.drop(2) else raw).takeWhile(_.isDigit)
    if (digits.isEmpty) sys.error(s"cannot read a JDK major version out of '$raw'")
    else digits.toInt
  }

  /** Fails the build, at load time and with the reason, when the JVM is below the floor. */
  def assertJdk(): Unit = {
    val running = runningJdkMajor
    if (running < JdkFloor)
      sys.error(
        s"eezo needs JDK $JdkFloor or newer to build, and this is JDK $running. " +
          "JEP 491 (JDK 24) removed virtual-thread pinning on `synchronized`, JDK 25 is the first " +
          "LTS carrying it, and eezo's server design depends on it. See research/http-server.md."
      )
  }

  private def sbtVersion(buildProperties: File): String = {
    val properties = new Properties()
    val in         = new FileInputStream(buildProperties)
    try properties.load(in)
    finally in.close()
    properties.getProperty("sbt.version")
  }

  /** Fails the build, at load time and with the reason, when the examples build pins a different
    * sbt launcher version than the root build. `sbt.version` is read by the launcher before any
    * Scala code runs, so, unlike `ScalaVersion` and `JdkFloor`, it cannot be carried across through
    * the `.eezo-version` file; comparing the two `build.properties` files after the fact is the
    * closest this repo can get to one source of truth for it.
    *
    * There is one examples build holding every example, which is also why there is one file to
    * compare rather than one per example.
    */
  def assertExampleSbtVersionMatches(rootBaseDirectory: File): Unit = {
    val root    = sbtVersion(new File(rootBaseDirectory, "project/build.properties"))
    val example = sbtVersion(new File(rootBaseDirectory, "examples/project/build.properties"))
    if (root != example)
      sys.error(
        s"sbt.version drift: project/build.properties pins $root but " +
          s"examples/project/build.properties pins $example. Update " +
          "examples/project/build.properties by hand to match: sbt.version is read by the " +
          "launcher before any Scala code runs, so it cannot be generated the way ScalaVersion and " +
          "JdkFloor are."
      )
  }
}
