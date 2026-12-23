package sbt.internal.eezo

import munit.FunSuite
import sbt.{Keys, State}
import sbt.internal.util.{
  AttributeKey,
  AttributeMap,
  ConsoleAppender,
  ConsoleOut,
  GlobalLogging,
  MainAppender
}
import sbt.util.{Level, LoggerContext}

import java.io.{ByteArrayOutputStream, File, PrintStream}

class TerminalAccessSuite extends FunSuite {

  private final class Screen {
    private val bytes   = new ByteArrayOutputStream
    val out: ConsoleOut = ConsoleOut.printStreamOut(new PrintStream(bytes, true, "UTF-8"))
    def text: String    = bytes.toString("UTF-8")
    val state: State    = {
      val backing = File.createTempFile("terminal-access-suite", ".log")
      backing.deleteOnExit()
      State(
        configuration = null,
        definedCommands = Nil,
        exitHooks = Set.empty,
        onFailure = None,
        remainingCommands = Nil,
        history = State.newHistory,
        attributes = AttributeMap.empty,
        globalLogging = GlobalLogging.initial(MainAppender.globalDefault(out), backing, out),
        currentCommand = None,
        next = State.Continue
      )
    }
  }

  private def canAttachAppender(logger: String): Boolean = {
    val appender = ConsoleAppender(ConsoleAppender.generateName(), ConsoleOut.NullConsoleOut)
    LoggerContext.globalContext.addAppender(logger, appender -> Level.Info)
    LoggerContext.globalContext.appenders(logger).nonEmpty
  }

  test("the global log of the quiet state writes nothing to the console of sbt") {
    val screen = new Screen
    TerminalAccess.withQuietGlobalLog(screen.state)(_.log.error("replayed"))
    assertEquals(screen.text, "")
  }

  test("the global log of the state that was given writes to the console of sbt afterwards") {
    val screen = new Screen
    TerminalAccess.withQuietGlobalLog(screen.state)(_ => ())
    screen.state.log.error("later")
    assert(screen.text.contains("later"), screen.text)
  }

  test("the quiet logger is registered in sbt while the body runs and not after it") {
    val (name, during) = TerminalAccess.withQuietGlobalLog((new Screen).state) { quiet =>
      val name = quiet.globalLogging.full.name
      (name, canAttachAppender(name))
    }
    assertEquals((during, canAttachAppender(name)), (true, false))
  }

  test("the quiet logger is not registered in sbt after a body that throws") {
    var name    = ""
    val failure = new RuntimeException("the console broke")
    val thrown  = intercept[RuntimeException] {
      TerminalAccess.withQuietGlobalLog((new Screen).state) { quiet =>
        name = quiet.globalLogging.full.name
        throw failure
      }
    }
    assertEquals((thrown, canAttachAppender(name)), (failure, false))
  }

  test("the labels are those of the two progress attributes in the sbt of the floor") {
    assertEquals(
      TerminalAccess.ProgressLabels,
      Set(Keys.taskProgress.label, Keys.currentCommandProgress.label)
    )
  }

  test("the progress keys of a state are found by label, whatever object the key is") {
    val progress = AttributeKey[String]("activeTaskProgress")
    val command  = AttributeKey[Int]("currentCommandProgress")
    val other    = AttributeKey[String]("historyPath")
    assertEquals(
      TerminalAccess.progressKeys(List(progress, other, command)).toList,
      List[AttributeKey[?]](progress, command)
    )
  }

  test(
    "an sbt that names its progress attributes in a different way loses no key and throws nothing"
  ) {
    val renamed = List[AttributeKey[?]](AttributeKey[String]("taskProgressReporter"))
    assertEquals(TerminalAccess.progressKeys(renamed).toList, Nil)
  }
}
