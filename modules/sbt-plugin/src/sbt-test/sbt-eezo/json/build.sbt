import sjsonnew.shaded.scalajson.ast.unsafe.{JArray, JObject, JString, JValue}
import sjsonnew.support.scalajson.unsafe.Parser

val compileError = "value unknownToTheJsonTest is not a member of String"
val errorPath    = "src/main/scala/Main.scala"

def field(json: JValue, name: String): Option[JValue] = json match {
  case JObject(fields) => fields.find(_.field == name).map(_.value)
  case _               => None
}

def holdsTheCompileError(event: JObject): Boolean =
  field(event, "event").contains(JString("failed")) &&
    field(event, "diagnostics").exists {
      case JArray(diagnostics) =>
        diagnostics.exists { diagnostic =>
          field(diagnostic, "message").contains(JString(compileError)) &&
          field(diagnostic, "path").contains(JString(errorPath))
        }
      case _ => false
    }

def failedOnce(base: File, flag: String): NestedSbt =
  NestedSbt.run(base / "inner", "-error", s"eezoDev --once $flag")

def demandJsonOnly(base: File): Unit = {
  val sbt    = failedOnce(base, "--json")
  val events = sbt.stdout.map { line =>
    Parser.parseFromString(line).toOption match {
      case Some(event: JObject) => event
      case _                    => sbt.fail(s"not one JSON object: $line")
    }
  }
  if (!events.exists(holdsTheCompileError))
    sbt.fail(s"no failed event holds: $compileError, at $errorPath")
}

def refusalOf(script: String): Throwable =
  scala.util.Try(NestedSbt.capture(new ProcessBuilder("sh", "-c", script))) match {
    case scala.util.Failure(refusal) => refusal
    case scala.util.Success(sbt)     => sys.error(s"a capture with no refusal: $script, $sbt")
  }

def demandMessage(refusal: Throwable, message: String): Unit =
  if (refusal.getMessage != message)
    sys.error(s"expected the refusal: $message\nbut got: ${refusal.getMessage}")

def demandUnreadable(script: String, stream: String): Unit = {
  val refusal = refusalOf(script)
  demandMessage(refusal, s"the nested sbt's $stream could not be read")
  if (!refusal.getCause.isInstanceOf[java.nio.charset.MalformedInputException])
    sys.error(s"not the read exception as the cause: ${refusal.getCause}")
}

TaskKey[Unit]("aStreamThatDoesNotEndIsRefused") := Def.uncached {
  demandMessage(
    refusalOf("echo out; sleep 20 2>/dev/null & sleep 1"),
    "the nested sbt's stdout did not end\nstdout:\nout\nstderr:"
  )
  demandMessage(
    refusalOf("echo err >&2; sleep 20 >/dev/null & sleep 1"),
    "the nested sbt's stderr did not end\nstdout:\nstderr:\nerr"
  )
}

TaskKey[Unit]("aStreamThatCannotBeReadIsRefused") := Def.uncached {
  demandUnreadable("echo out; sleep 1; printf '\\377\\n'", "stdout")
  demandUnreadable("echo err >&2; sleep 1; printf '\\377\\n' >&2", "stderr")
}

TaskKey[Unit]("aFirstFailureIsJsonOnly") := Def.uncached(demandJsonOnly(baseDirectory.value))

TaskKey[Unit]("aRepeatedFailureIsJsonOnly") := Def.uncached(demandJsonOnly(baseDirectory.value))

TaskKey[Unit]("aRepeatedFailureIsOnePlainDiagnostic") := Def.uncached {
  val sbt = failedOnce(baseDirectory.value, "--plain")
  sbt.stdout
    .find(_.startsWith("[error]"))
    .foreach(line => sbt.fail(s"a line of sbt's log: $line"))
  val times = sbt.stdout.count(_.contains(compileError))
  if (times != 1) sbt.fail(s"the diagnostic shows $times times and not once: $compileError")
}
