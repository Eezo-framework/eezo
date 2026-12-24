package io.eezo.sbt.dev

import sbt.Incomplete
import sbt.internal.inc.{Analysis, MappedFileConverter, SourceInfos}
import sbt.util.InterfaceUtil
import xsbti.{FileConverter, VirtualFile, VirtualFileRef}

import java.io.File
import java.nio.file.{Path, Paths}
import scala.collection.immutable.ListMap

class BuilderSuite extends munit.FunSuite {

  private val root: Path   = Paths.get("work", "app").toAbsolutePath
  private val output: Path = root.resolve("target/out")

  private def problem(
      sourcePath: Option[String],
      rendered: Option[String] = None,
      severity: xsbti.Severity = xsbti.Severity.Error,
      line: Option[Int] = Some(3),
      pointer: Option[Int] = Some(4)
  ): xsbti.Problem =
    InterfaceUtil.problem(
      cat = "",
      pos = InterfaceUtil.position(
        line0 = line.map(Integer.valueOf),
        content = "",
        offset0 = None,
        pointer0 = pointer.map(Integer.valueOf),
        pointerSpace0 = None,
        sourcePath0 = sourcePath,
        sourceFile0 = None,
        startOffset0 = None,
        endOffset0 = None,
        startLine0 = None,
        startColumn0 = None,
        endLine0 = None,
        endColumn0 = None
      ),
      msg = "Found: Int",
      sev = severity,
      rendered = rendered,
      diagnosticCode = None,
      diagnosticRelatedInformation = Nil,
      actions = Nil
    )

  private def converter(output: Path = output): FileConverter =
    MappedFileConverter(ListMap("OUT" -> output, "BASE" -> root), allowMachinePath = true)

  private def diagnostic(problem: xsbti.Problem, output: Path = output): Diagnostic =
    Builder.diagnostic(problem, root, converter(output))

  private def path(sourcePath: String, output: Path = output): String =
    diagnostic(problem(Some(sourcePath)), output).path

  test("a file under the output directory is named by its path from the build root") {
    assertEquals(
      path("${OUT}/jvm/scala-3.9.0/app/src_managed/main/io/eezo/generated/Routes.scala"),
      "target/out/jvm/scala-3.9.0/app/src_managed/main/io/eezo/generated/Routes.scala"
    )
  }

  test("a source under the build root is named by its path from the build root") {
    assertEquals(path("${BASE}/src/main/scala/app/Index.scala"), "src/main/scala/app/Index.scala")
    assertEquals(path("${BASE}/app/src/X.scala"), "app/src/X.scala")
  }

  test("an absolute path under the build root becomes relative to it") {
    assertEquals(path(root.resolve("app/src/X.scala").toString), "app/src/X.scala")
  }

  test("a file outside the build root keeps its absolute path") {
    val sibling = root.resolveSibling("app2").resolve("X.scala").toString
    assertEquals(path(sibling), sibling)
  }

  test("an output directory outside the build root gives an absolute path with no .. segment") {
    assertEquals(
      path("${OUT}/jvm/Routes.scala", output = root.resolve("../elsewhere")),
      root.resolveSibling("elsewhere").resolve("jvm/Routes.scala").toString
    )
  }

  test("a source path the converter cannot place stays as the compiler reported it") {
    assertEquals(path("${CACHE}/X.scala"), "${CACHE}/X.scala")
    assertEquals(path("not a\u0000file"), "not a\u0000file")
  }

  private def excerpt(
      sourcePath: String,
      header: String,
      output: Path = output
  ): Option[String] =
    diagnostic(
      problem(Some(sourcePath), rendered = Some(s"-- Error: $header:3:4")),
      output
    ).rendered

  test("the excerpt of a compile in this session names the file as the path does") {
    assertEquals(
      excerpt("${BASE}/app/src/X.scala", root.resolve("app/src/X.scala").toString),
      Some("-- Error: app/src/X.scala:3:4")
    )
    assertEquals(
      excerpt("${OUT}/jvm/Routes.scala", output.resolve("jvm/Routes.scala").toString),
      Some("-- Error: target/out/jvm/Routes.scala:3:4")
    )
  }

  test("the excerpt of an analysis read from disk names the file as the path does") {
    assertEquals(
      excerpt("${BASE}/app/src/X.scala", "${BASE}/app/src/X.scala"),
      Some("-- Error: app/src/X.scala:3:4")
    )
    assertEquals(
      excerpt("${OUT}/jvm/Routes.scala", "${OUT}/jvm/Routes.scala"),
      Some("-- Error: target/out/jvm/Routes.scala:3:4")
    )
  }

  test("the excerpt names a file outside the build root as the path does") {
    val elsewhere = root.resolve("../elsewhere")
    assertEquals(
      excerpt(
        "${OUT}/jvm/Routes.scala",
        elsewhere.resolve("jvm/Routes.scala").toString,
        output = elsewhere
      ),
      Some(s"-- Error: ${root.resolveSibling("elsewhere").resolve("jvm/Routes.scala")}:3:4")
    )
  }

  test("the excerpt names a second file under the build root by its path from the build root") {
    val message = "X is already defined as object X in"
    val shown   = diagnostic(
      problem(
        Some("${BASE}/app/src/X.scala"),
        rendered = Some(s"$message ${root.resolve("app/src/Y.scala")}")
      )
    )
    assertEquals(shown.rendered, Some(s"$message app/src/Y.scala"))
  }

  test("the excerpt keeps a directory of the source that has the name of the build root") {
    val short = Paths.get("/app")
    val shown = Builder.diagnostic(
      problem(
        Some("${BASE}/src/main/scala/app/Index.scala"),
        rendered = Some("-- Error: /app/src/main/scala/app/Index.scala:3:4")
      ),
      short,
      MappedFileConverter(
        ListMap("OUT" -> short.resolve("target/out"), "BASE" -> short),
        allowMachinePath = true
      )
    )
    assertEquals(shown.path, "src/main/scala/app/Index.scala")
    assertEquals(shown.rendered, Some("-- Error: src/main/scala/app/Index.scala:3:4"))
  }

  test("a diagnostic with no source path is named ? and keeps its other fields") {
    assertEquals(
      diagnostic(problem(None)),
      Diagnostic("?", 3, 5, Severity.Error, "Found: Int", None)
    )
  }

  test("a diagnostic with no line is on line 0") {
    assertEquals(diagnostic(problem(Some("${BASE}/X.scala"), line = None)).line, 0)
  }

  test("a diagnostic with no pointer is on column 0") {
    assertEquals(diagnostic(problem(Some("${BASE}/src/X.scala"), pointer = None)).column, 0)
  }

  test("the build root is the BASE root of the build") {
    val project = root.resolve("web").toFile
    assertEquals(Builder.buildRoot(Map("OUT" -> output, "BASE" -> root), project), root)
  }

  test("a build with no BASE root takes the project directory as its root") {
    val project = root.resolve("web").toFile
    assertEquals(Builder.buildRoot(Map("OUT" -> output), project), project.toPath)
  }

  test("a warning of the compiler is a warning and every other severity is an info") {
    def severity(reported: xsbti.Severity): Severity =
      diagnostic(problem(None, severity = reported)).severity
    assertEquals(severity(xsbti.Severity.Warn), Severity.Warning)
    assertEquals(severity(xsbti.Severity.Info), Severity.Info)
  }

  private def analysis(problems: (String, Seq[xsbti.Problem])*): Analysis =
    Analysis.Empty.copy(infos = SourceInfos.of(problems.map { case (source, reported) =>
      VirtualFileRef.of(source) -> SourceInfos.makeInfo(reported, Nil, Nil)
    }.toMap))

  private def warning(sourcePath: String, line: Int): xsbti.Problem =
    problem(Some(sourcePath), severity = xsbti.Severity.Warn, line = Some(line))

  private val classpath: Seq[File] = Seq(new File("classes"))

  private def finished(
      main: Option[String],
      analysis: Analysis = Analysis.Empty
  ): Builder.Result =
    Builder.finished(root, converter())((classpath, main, analysis))

  private def interrupted(cause: Option[Throwable], placed: FileConverter = converter()) =
    Builder.finished(root, placed)(throw Incomplete(None, directCause = cause))

  private def compileFailed(reported: xsbti.Problem*): xsbti.CompileFailed =
    new xsbti.CompileFailed {
      def arguments: Array[String]       = Array.empty
      def problems: Array[xsbti.Problem] = reported.toArray
    }

  private val unplaced: FileConverter = new FileConverter {
    def toPath(ref: VirtualFileRef): Path      = throw new IllegalStateException("no root")
    def toVirtualFile(path: Path): VirtualFile = throw new IllegalStateException("no root")
  }

  test("the warnings of an analysis are those of every source, by path and line, with no error") {
    val held = analysis(
      "${BASE}/src/B.scala" -> Seq(warning("${BASE}/src/B.scala", 9)),
      "${BASE}/src/A.scala" -> Seq(
        warning("${BASE}/src/A.scala", 7),
        problem(Some("${BASE}/src/A.scala")),
        warning("${BASE}/src/A.scala", 2)
      )
    )
    assertEquals(
      Builder.warnings(held, root, converter()).map(d => (d.path, d.line, d.severity)),
      Vector(
        ("src/A.scala", 2, Severity.Warning),
        ("src/A.scala", 7, Severity.Warning),
        ("src/B.scala", 9, Severity.Warning)
      )
    )
  }

  test("a build with a main class succeeded, with its classpath and the warnings held") {
    val held = analysis("${BASE}/src/A.scala" -> Seq(warning("${BASE}/src/A.scala", 2)))
    assertEquals(
      finished(Some("app.Main"), held),
      Builder.Succeeded(
        Builder.Built(classpath, "app.Main", Builder.warnings(held, root, converter()))
      )
    )
    assertEquals(Builder.warnings(held, root, converter()).map(_.path), Vector("src/A.scala"))
  }

  test("a build with no main class is broken and says what to define") {
    assertEquals(
      finished(None),
      Builder.Broken(
        "no main class. Define an `object Main` extending `EezoApp`, `HttpApp` or `DbApp`."
      )
    )
  }

  test("a failed compile gives the diagnostics of its problems") {
    val reported = problem(Some("${BASE}/app/src/X.scala"))
    assertEquals(
      interrupted(Some(compileFailed(reported))),
      Builder.Failed(Vector(diagnostic(reported)))
    )
  }

  test("a task that failed for another reason is broken and names the exception") {
    assertEquals(
      interrupted(Some(new IllegalStateException("boom"))),
      Builder.Broken("IllegalStateException: boom")
    )
  }

  test("a build that stopped with no exception is broken and points at sbt compile") {
    assertEquals(
      interrupted(None),
      Builder.Broken("the build failed without saying why; `sbt compile` has the log")
    )
  }

  test("an exception that is not of a task is broken and does not escape") {
    assertEquals(
      Builder.contained(throw new IllegalStateException("no project")),
      Builder.Broken("IllegalStateException: no project")
    )
  }

  test("an exception while a failed compile becomes diagnostics is broken and does not escape") {
    val reported = problem(Some("${BASE}/app/src/X.scala"))
    assertEquals(
      Builder.contained(interrupted(Some(compileFailed(reported)), unplaced)),
      Builder.Broken("IllegalStateException: no root")
    )
  }

  test("a contained build that throws nothing is the result it gave") {
    assertEquals(Builder.contained(finished(Some("app.Main"))), finished(Some("app.Main")))
  }
}
