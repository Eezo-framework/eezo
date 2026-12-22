package io.eezo.sbt.dev

/** The refusals, whole: each names the way out. */
class DevCommandSuite extends munit.FunSuite {

  test("behind a thin client the console names the channel and the two ways to run") {
    assertEquals(
      DevCommand.clientRefusal(Some("network-1")),
      "[eezo dev] eezoDev runs on sbt's own terminal, and this sbt is a client of a server " +
        "(channel network-1). Run `eezo dev`, or `sbt --server eezoDev`; " +
        "`eezoDev --once` builds, starts and stops from anywhere."
    )
    assert(DevCommand.clientRefusal(None).contains("(channel ?)"))
  }

  test("without a terminal the console names the three forms that need none") {
    assertEquals(
      DevCommand.terminalRefusal,
      "[eezo dev] eezoDev needs a terminal to draw on. `eezoDev --plain` runs the same loop " +
        "printing lines and `eezoDev --json` one JSON object per line, for a pipe or an agent; " +
        "`eezoDev --once` builds, starts and stops."
    )
  }

  test("at a project without the plugin the console names the projects that have it") {
    val head =
      "[eezo dev] eezoDev runs in a project that enables EezoPlugin, and the current one does not."
    assertEquals(DevCommand.projectRefusal(Nil), head)
    assertEquals(DevCommand.projectRefusal(Seq("hello")), s"$head `project hello` first.")
    assertEquals(
      DevCommand.projectRefusal(Seq("hello", "todo")),
      s"$head One of `project hello`, `project todo` first."
    )
  }

  test("the aggregate selects its only plugin project") {
    assertEquals(ModuleChoice.forConsole("root", "root", Seq("hello")), Right("hello"))
  }

  test("the aggregate refuses zero or several plugin projects") {
    assertEquals(ModuleChoice.forConsole("root", "root", Nil), Left(Nil))
    assertEquals(
      ModuleChoice.forConsole("root", "root", Seq("hello", "todo")),
      Left(Seq("hello", "todo"))
    )
  }

  test("a project without the plugin is not replaced by a sibling") {
    assertEquals(ModuleChoice.forConsole("lib", "root", Seq("hello")), Left(Seq("hello")))
  }

  private val drawn =
    DevCommand.Flags(once = false, json = false, plain = false, interactive = true)
  private val blind = drawn.copy(interactive = false)

  test("no flag on a terminal with a width and ANSI is the interactive console") {
    assertEquals(DevCommand.flags(Nil, 80, true), drawn)
  }

  test("a terminal with no width or without ANSI is not interactive") {
    assertEquals(DevCommand.flags(Nil, 0, true), blind)
    assertEquals(DevCommand.flags(Nil, 80, false), blind)
  }

  test("each of the three flags is read by its own name and ends the interactive console") {
    assertEquals(DevCommand.flags(Seq("--once"), 80, true), blind.copy(once = true))
    assertEquals(DevCommand.flags(Seq("--plain"), 80, true), blind.copy(plain = true))
    assertEquals(DevCommand.flags(Seq("--json"), 80, true), blind.copy(json = true, plain = true))
  }

  test("two flags together are each read") {
    assertEquals(
      DevCommand.flags(Seq("--once", "--plain"), 80, true),
      blind.copy(once = true, plain = true)
    )
    assertEquals(
      DevCommand.flags(Seq("--once", "--json"), 80, true),
      blind.copy(once = true, json = true, plain = true)
    )
    assertEquals(
      DevCommand.flags(Seq("--plain", "--json"), 80, true),
      blind.copy(json = true, plain = true)
    )
  }

  test("a word that is not a flag changes nothing") {
    assertEquals(DevCommand.flags(Seq("--nope"), 80, true), drawn)
  }

  test("a flag that asks for no screen leaves the terminal unread") {
    def unread: Nothing = fail("the terminal was read")
    assert(DevCommand.flags(Seq("--once"), unread, unread).once)
    assert(DevCommand.flags(Seq("--plain"), unread, unread).plain)
    assert(DevCommand.flags(Seq("--json"), unread, unread).json)
    assert(!DevCommand.flags(Nil, 0, unread).interactive)
  }

  test("the console channel of sbt's own terminal is the console, and no channel is too") {
    assert(DevCommand.onConsole(console = true, None))
    assert(DevCommand.onConsole(console = true, Some("console0")))
  }

  test("a channel of another name, or a terminal that is not sbt's own, is a thin client") {
    assert(!DevCommand.onConsole(console = true, Some("network-1")))
    assert(!DevCommand.onConsole(console = false, None))
    assert(!DevCommand.onConsole(console = false, Some("console0")))
  }

  test("a thin client is refused before a missing terminal is") {
    assertEquals(
      DevCommand.refusal(blind, direct = false, Some("network-1")),
      Some(DevCommand.clientRefusal(Some("network-1")))
    )
    assertEquals(
      DevCommand.refusal(drawn, direct = false, None),
      Some(DevCommand.clientRefusal(None))
    )
  }

  test("a flag for lines does not lift the refusal of a thin client") {
    assertEquals(
      DevCommand.refusal(blind.copy(plain = true), direct = false, Some("network-1")),
      Some(DevCommand.clientRefusal(Some("network-1")))
    )
    assertEquals(
      DevCommand.refusal(blind.copy(json = true, plain = true), direct = false, None),
      Some(DevCommand.clientRefusal(None))
    )
  }

  test("at the console, no terminal and no flag for lines is the terminal refusal") {
    assertEquals(DevCommand.refusal(blind, direct = true, None), Some(DevCommand.terminalRefusal))
  }

  test("at the console, a terminal to draw on or a flag for lines is not refused") {
    assertEquals(DevCommand.refusal(drawn, direct = true, None), None)
    assertEquals(DevCommand.refusal(blind.copy(plain = true), direct = true, None), None)
  }

  test("once is refused nowhere: behind a client and without a terminal it ends on its own") {
    val once = blind.copy(once = true)
    assertEquals(DevCommand.refusal(once, direct = false, Some("network-1")), None)
    assertEquals(DevCommand.refusal(once, direct = true, None), None)
  }

  private val build    = new java.io.File("build").toURI
  private val root     = sbt.ProjectRef(build, "root")
  private val lib      = sbt.ProjectRef(build, "lib")
  private val hello    = sbt.ProjectRef(build, "hello")
  private val todo     = sbt.ProjectRef(build, "todo")
  private val projects = Seq(root, lib, hello, todo)

  test("a project that enables the plugin stays the console's project") {
    assertEquals(
      DevCommand.selected(enabled = true, hello, "root", Seq("hello"), projects),
      Right(None)
    )
    assertEquals(DevCommand.selected(enabled = true, root, "root", Nil, Nil), Right(None))
  }

  test("the aggregate with one plugin project selects that project") {
    assertEquals(
      DevCommand.selected(enabled = false, root, "root", Seq("hello"), projects),
      Right(Some(hello))
    )
  }

  test("of two builds with a project of the chosen id, the first one listed is taken") {
    val other = sbt.ProjectRef(new java.io.File("other").toURI, "hello")
    assertEquals(
      DevCommand.selected(enabled = false, root, "root", Seq("hello"), Seq(root, other, hello)),
      Right(Some(other))
    )
  }

  test("the aggregate with no plugin project is refused with no name") {
    assertEquals(
      DevCommand.selected(enabled = false, root, "root", Nil, projects),
      Left(DevCommand.projectRefusal(Nil))
    )
  }

  test("the aggregate with several plugin projects is refused with their names") {
    assertEquals(
      DevCommand.selected(enabled = false, root, "root", Seq("hello", "todo"), projects),
      Left(DevCommand.projectRefusal(Seq("hello", "todo")))
    )
  }

  test("a project without the plugin, not the aggregate, is refused and no sibling taken") {
    assertEquals(
      DevCommand.selected(enabled = false, lib, "root", Seq("hello"), projects),
      Left(DevCommand.projectRefusal(Seq("hello")))
    )
  }

  test("a chosen id that no project of the build has is refused with the plugin projects") {
    assertEquals(
      DevCommand.selected(enabled = false, root, "root", Seq("hello"), Seq(root, lib)),
      Left(DevCommand.projectRefusal(Seq("hello")))
    )
  }

  test("after the selection, a project that still lacks the plugin is refused") {
    assertEquals(
      DevCommand.pluginRefusal(enabled = false, Seq("hello", "todo")),
      Some(DevCommand.projectRefusal(Seq("hello", "todo")))
    )
    assertEquals(DevCommand.pluginRefusal(enabled = true, Seq("hello")), None)
  }

  test("only once with an application that did not serve ends as failed") {
    assertEquals(DevCommand.ending(once = true, ok = false)("failed", "passed"), "failed")
    assertEquals(DevCommand.ending(once = true, ok = true)("failed", "passed"), "passed")
    assertEquals(DevCommand.ending(once = false, ok = false)("failed", "passed"), "passed")
    assertEquals(DevCommand.ending(once = false, ok = true)("failed", "passed"), "passed")
  }

  test("an ending builds only the state it returns") {
    def unbuilt: Nothing = fail("the other state was built")
    assertEquals(DevCommand.ending(once = true, ok = false)("failed", unbuilt), "failed")
    assertEquals(DevCommand.ending(once = false, ok = false)(unbuilt, "passed"), "passed")
  }
}
