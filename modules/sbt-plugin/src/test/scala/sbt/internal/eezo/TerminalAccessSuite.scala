package sbt.internal.eezo

import munit.FunSuite
import sbt.Keys
import sbt.internal.util.AttributeKey

class TerminalAccessSuite extends FunSuite {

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
