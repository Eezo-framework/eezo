package io.eezo.sbt

import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

private[sbt] object DevProcess {

  private var running: Map[String, Process] = Map.empty

  private def key(base: File): String =
    try base.getCanonicalPath
    catch { case _: java.io.IOException => base.getAbsolutePath }

  /** The variable the http layer reads its secret from. Spelled again here rather than read off
    * `Secret.EnvVar`, because the plugin must not depend on the http module.
    */
  private[sbt] val SecretVar: String = "EEZO_SECRET"

  /** This sbt session's secret: 32 bytes from `SecureRandom`, base64 encoded so that it is text an
    * environment variable can carry and 44 UTF-8 bytes when the child parses it, above the 32 the
    * http layer requires. Generated on first use, so a build that never starts the dev loop never
    * makes one.
    */
  private lazy val sessionSecret: String = {
    val bytes = new Array[Byte](32)
    new SecureRandom().nextBytes(bytes)
    Base64.getEncoder.encodeToString(bytes)
  }

  /** What the child's `EEZO_SECRET` should be set to: nothing when sbt's environment already has
    * one, since the child inherits it, and this session's secret otherwise.
    */
  private[sbt] def secretFor(inherited: Option[String]): Option[String] =
    if (inherited.isDefined) None else Some(sessionSecret)

  private[sbt] val reaper: Thread = new Thread(() => stop(), "eezo-dev-reaper")

  private lazy val reapedWhenSbtExits: Unit = java.lang.Runtime.getRuntime.addShutdownHook(reaper)

  /** The variable that turns the application's marker lines on (`DevMarkers` in the http module,
    * spelled again here for the reason `SecretVar` is): set on every child the console forks.
    */
  private[sbt] val MarkersVar: String = "EEZO_DEV_MARKERS"

  private[sbt] val Building: String = "eezo dev: building"

  private[sbt] val Arguments: Seq[String] = Seq("dev")

  private[sbt] def entry(mainClass: Option[String]): String =
    mainClass.getOrElse(
      sys.error(
        "eezoRestart: no main class. Define an `object Main` extending `EezoApp`, `HttpApp` or `DbApp`."
      )
    )

  /** Kills the previous application, if any, then forks the next one with its output inherited into
    * sbt's console: the `eezoRestart` task's kernel, for `sbt eezoRestart` by hand.
    *
    * The kill completes before the fork starts, so the new process never races the old one for the
    * port: `research/http-server.md` measured the rebind itself at 0.7 ms, but only once the socket
    * is actually released.
    */
  def restart(
      javaHome: Option[File],
      jvmOptions: Seq[String],
      classpath: Seq[File],
      mainClass: String,
      args: Seq[String],
      workingDirectory: File,
      log: String => Unit
  ): Unit = {
    launch(javaHome, jvmOptions, classpath, mainClass, args, workingDirectory, piped = false): Unit
    log(s"eezo dev: started $mainClass")
  }

  /** The dev console's fork: the previous application killed, the next one started with its stdout
    * and stderr piped to the caller, each its own stream so a marker line on stdout can never be
    * split by a log record on stderr, its stdin closed, since the console owns the terminal, and
    * the marker lines turned on. The caller drains both pipes. `supplied` are the values the
    * console's config pane took, which the caller hands to every fork after it took them.
    */
  def launch(
      javaHome: Option[File],
      jvmOptions: Seq[String],
      classpath: Seq[File],
      mainClass: String,
      args: Seq[String],
      workingDirectory: File,
      piped: Boolean,
      supplied: Map[String, String] = Map.empty
  ): Process = synchronized {
    reapedWhenSbtExits
    val slot = key(workingDirectory)
    reap(slot, quiet = true, log = _ => ())

    val builder = new ProcessBuilder(command(javaHome, jvmOptions, classpath, mainClass, args))
    builder.directory(workingDirectory)
    if (piped) {
      builder.redirectOutput(ProcessBuilder.Redirect.PIPE)
      builder.redirectError(ProcessBuilder.Redirect.PIPE)
      builder.redirectInput(ProcessBuilder.Redirect.PIPE)
    } else
      // The app's output belongs in the same console as the compile that produced it: inherited,
      // so that a reader of sbt's output reads the app's with it.
      builder.inheritIO()
    // `environment()` starts as a copy of sbt's own, so an inherited secret is already there.
    this.environment(builder.environment(), piped, supplied)

    val process = builder.start()
    process.getOutputStream.close()
    running = running.updated(slot, process)
    process
  }

  /** The variables a fork gets on top of sbt's own, `environment`. A supplied value goes over an
    * inherited one, since retyping a malformed value is what it is for; one under the framework's
    * prefix never does, so the secret and the markers stay the loop's.
    */
  private[sbt] def environment(
      environment: java.util.Map[String, String],
      piped: Boolean,
      supplied: Map[String, String]
  ): Unit = {
    supplied.foreach { case (variable, value) =>
      if (!variable.startsWith(FrameworkPrefix)) environment.put(variable, value): Unit
    }
    secretFor(Option(environment.get(SecretVar)))
      .foreach(secret => environment.put(SecretVar, secret): Unit)
    if (piped) environment.put(MarkersVar, "1"): Unit
  }

  /** `Config`'s reserved prefix, spelled again here for the reason `SecretVar` is. */
  private val FrameworkPrefix: String = "EEZO_"

  /** `java <options> -cp <classpath> <main> <args>`, the one spelling every fork and every one-off
    * command of the console uses.
    */
  private[sbt] def command(
      javaHome: Option[File],
      jvmOptions: Seq[String],
      classpath: Seq[File],
      mainClass: String,
      args: Seq[String]
  ): java.util.List[String] = {
    val command = new java.util.ArrayList[String]
    command.add(javaBin(javaHome))
    jvmOptions.foreach(option => command.add(option): Unit)
    command.add("-cp")
    command.add(classpath.map(_.getAbsolutePath).mkString(File.pathSeparator))
    command.add(mainClass)
    args.foreach(arg => command.add(arg): Unit)
    command
  }

  private def javaBin(javaHome: Option[File]): String =
    javaHome
      .map(home => new File(new File(home, "bin"), "java"))
      .getOrElse(new File(new File(new File(sys.props("java.home")), "bin"), "java"))
      .getAbsolutePath

  def alive: Boolean = synchronized { running.values.exists(_.isAlive) }

  def stop(base: File, quiet: Boolean = false, log: String => Unit = _ => ()): Unit =
    synchronized { reap(key(base), quiet, log) }

  def stop(): Unit = synchronized {
    running.keysIterator.foreach(slot => reap(slot, quiet = true, log = _ => ()))
  }

  private def reap(slot: String, quiet: Boolean, log: String => Unit): Unit = {
    running.get(slot).foreach { process =>
      if (process.isAlive) {
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
          process.destroyForcibly()
          process.waitFor(10, TimeUnit.SECONDS): Unit
        }
        if (!quiet) log("eezo dev: stopped")
      }
    }
    running = running - slot
  }
}
