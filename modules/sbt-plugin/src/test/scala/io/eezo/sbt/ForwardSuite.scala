package io.eezo.sbt

import sbt.complete.Parser

class ForwardSuite extends munit.FunSuite {

  test("a command with no argument is the input of run, with the space that run expects first") {
    assertEquals(Forward.run(Forward.Routes, Nil), " routes")
  }

  test("the arguments of the task follow the command, each after one space") {
    assertEquals(Forward.run(Forward.Sync, Seq("--apply", "--force")), " db sync --apply --force")
  }

  test("each command task names the command of the application that it runs") {
    assertEquals(Forward.Status, "db status")
    assertEquals(Forward.Routes, "routes")
    assertEquals(Forward.Sync, "db sync")
    assertEquals(Forward.Migrate, "db migrate")
    assertEquals(Forward.Freeze, "db freeze")
  }

  test("the arguments are the words after the task name") {
    assertEquals(
      Parser.parse(" --apply --force", Forward.arguments),
      Right(Seq("--apply", "--force"))
    )
    assertEquals(Parser.parse("", Forward.arguments), Right(Seq.empty[String]))
  }

  test("tab completion shows the arguments as <args>") {
    val shown = Parser.completions(Forward.arguments, " ", 1).get.map(_.display)
    assert(clue(shown).contains("<args>"))
  }
}
