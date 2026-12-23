import java.io.{File, InputStream}
import java.util.concurrent.TimeUnit
import scala.io.Source
import scala.util.control.NonFatal

final case class NestedSbt(stdout: Vector[String], stderr: Vector[String]) {

  def fail(reason: String): Nothing =
    sys.error(
      (Seq(reason, "stdout:") ++ stdout ++ Seq("stderr:") ++
        stderr.filterNot(_.contains("Picked up "))).mkString("\n")
    )
}

object NestedSbt {

  private val TimeoutMinutes = 5L
  private val DrainMillis    = 10000L

  def run(directory: File, commands: String*): NestedSbt = {
    val java       = new File(sys.props("java.home"), "bin/java").getPath
    val properties = "-Dsbt.log.noformat=true" +:
      Seq("sbt.global.base", "plugin.version").map(p => s"-D$p=${sys.props(p)}")
    val arguments = properties ++ Seq("-jar", sys.props("java.class.path")) ++ commands
    val builder   = new ProcessBuilder((java +: arguments)*).directory(directory)
    builder.environment.put("CI", "true")
    capture(builder)
  }

  def capture(builder: ProcessBuilder): NestedSbt = {
    val process = builder.start()
    process.getOutputStream.close()
    val stdout   = new Drain("stdout", process.getInputStream)
    val stderr   = new Drain("stderr", process.getErrorStream)
    val finished = process.waitFor(TimeoutMinutes, TimeUnit.MINUTES)
    if (!finished) process.destroyForcibly()
    stdout.join(DrainMillis)
    stderr.join(DrainMillis)
    val drains = Seq(stdout, stderr)
    val open   = drains.find(_.isAlive)
    val sbt    = NestedSbt(stdout.lines, stderr.lines)
    if (!finished) sbt.fail("the nested sbt did not end")
    open.foreach(drain => sbt.fail(s"the nested sbt's ${drain.stream} did not end"))
    for (drain <- drains; cause <- drain.failure)
      throw new RuntimeException(s"the nested sbt's ${drain.stream} could not be read", cause)
    sbt
  }

  private final class Drain(val stream: String, in: InputStream) extends Thread {
    @volatile var lines: Vector[String]      = Vector.empty
    @volatile var failure: Option[Throwable] = None
    setDaemon(true)
    start()
    override def run(): Unit =
      try Source.fromInputStream(in, "UTF-8").getLines().foreach(line => lines = lines :+ line)
      catch { case NonFatal(error) => failure = Some(error) }
  }
}
