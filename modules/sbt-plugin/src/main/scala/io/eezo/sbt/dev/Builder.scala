package io.eezo.sbt.dev

import sbt._
import sbt.Keys._

import xsbti.{FileConverter, VirtualFileRef}

import java.io.File
import java.nio.file.{InvalidPathException, Path}
import java.util.regex.Pattern

/** One build, asked of sbt from the console: the application's runtime classpath, which compiles
  * the project first, and its main class. A failed compile comes back as diagnostics rather than as
  * sbt's log, because the console's log is silenced and the errors pane wants values.
  */
private[sbt] object Builder {

  /** What a build produced: the classpath to fork, the main class, and the warnings the analysis
    * holds for every source, not only the ones this increment compiled.
    */
  final case class Built(classpath: Seq[File], mainClass: String, warnings: Vector[Diagnostic])

  sealed trait Result
  final case class Succeeded(built: Built)                 extends Result
  final case class Failed(diagnostics: Vector[Diagnostic]) extends Result
  final case class Broken(message: String)                 extends Result

  def build(state: State, classpathKey: TaskKey[Seq[File]], base: File): Result =
    contained {
      val extracted = Project.extract(state)
      val converter = extracted.get(fileConverter)
      val root      = buildRoot(extracted.get(rootPaths), base)
      finished(root, converter) {
        val (s1, classpath) = extracted.runTask(classpathKey, state)
        val (s2, main)      = extracted.runTask(Compile / run / mainClass, s1)
        val (_, analysis)   = extracted.runTask(Compile / compile, s2)
        (classpath, main, analysis)
      }
    }

  private[sbt] def buildRoot(roots: collection.Map[String, Path], base: File): Path =
    roots.getOrElse("BASE", base.toPath)

  private[sbt] def contained(result: => Result): Result =
    try result
    catch { case e: Exception => Broken(s"${e.getClass.getSimpleName}: ${e.getMessage}") }

  private[sbt] def finished(root: Path, converter: FileConverter)(
      ran: => (Seq[File], Option[String], xsbti.compile.CompileAnalysis)
  ): Result =
    try {
      val (classpath, main, analysis) = ran
      main.fold[Result](
        Broken("no main class. Define an `object Main` extending `EezoApp`, `HttpApp` or `DbApp`.")
      )(mainClass => Succeeded(Built(classpath, mainClass, warnings(analysis, root, converter))))
    } catch {
      case incomplete: Incomplete =>
        unfinished(Incomplete.allExceptions(incomplete).toVector, root, converter)
    }

  private[sbt] def unfinished(
      exceptions: Vector[Throwable],
      root: Path,
      converter: FileConverter
  ): Result = {
    val failed = exceptions.collect { case cf: xsbti.CompileFailed => cf }
    if (failed.isEmpty)
      Broken(
        exceptions.headOption
          .map(e => s"${e.getClass.getSimpleName}: ${e.getMessage}")
          .getOrElse("the build failed without saying why; `sbt compile` has the log")
      )
    else Failed(failed.flatMap(_.problems.toVector).map(diagnostic(_, root, converter)))
  }

  private[sbt] def warnings(
      analysis: xsbti.compile.CompileAnalysis,
      root: Path,
      converter: FileConverter
  ): Vector[Diagnostic] = {
    val infos = analysis.readSourceInfos().getAllSourceInfos
    val out   = Vector.newBuilder[Diagnostic]
    val it    = infos.values().iterator()
    while (it.hasNext) {
      val problems = it.next().getReportedProblems
      var i        = 0
      while (i < problems.length) {
        val d = diagnostic(problems(i), root, converter)
        if (!d.isError) out += d
        i += 1
      }
    }
    out.result().sortBy(d => (d.path, d.line))
  }

  private[sbt] def diagnostic(
      p: xsbti.Problem,
      root: Path,
      converter: FileConverter
  ): Diagnostic = {
    val position = p.position
    val reported = position.sourcePath.orElse("?")
    val file     = resolved(reported, converter)
    val path     = file.fold(reported)(shown(_, root))
    Diagnostic(
      path = path,
      line = if (position.line.isPresent) position.line.get.intValue else 0,
      column = if (position.pointer.isPresent) position.pointer.get.intValue + 1 else 0,
      severity = severity(p.severity),
      message = p.message,
      rendered =
        if (p.rendered.isPresent)
          Some(excerpt(p.rendered.get, reported, file.fold(reported)(_.toString), path, root))
        else None
    )
  }

  private def severity(reported: xsbti.Severity): Severity = reported match {
    case xsbti.Severity.Error => Severity.Error
    case xsbti.Severity.Warn  => Severity.Warning
    case _                    => Severity.Info
  }

  private def excerpt(
      rendered: String,
      reported: String,
      file: String,
      path: String,
      root: Path
  ): String =
    rendered
      .replace(reported, path)
      .replace(file, path)
      .replaceAll("(?<!\\S)" + Pattern.quote(root.toString + File.separator), "")

  private def resolved(sourcePath: String, converter: FileConverter): Option[Path] =
    try Some(converter.toPath(VirtualFileRef.of(sourcePath))).filter(_.isAbsolute)
    catch { case _: InvalidPathException => None }

  private def shown(file: Path, root: Path): String = {
    val direct = file.normalize
    if (direct.startsWith(root))
      root.relativize(direct).toString.replace(File.separatorChar, '/')
    else direct.toString
  }
}
