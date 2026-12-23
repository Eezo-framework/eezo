lazy val app = project.enablePlugins(EezoPlugin).settings(Compile / sourceGenerators := Nil)

lazy val lib = project

lazy val root = (project in file(".")).aggregate(app, lib)

// A command and not a task: a task runs in every aggregated project, and it is the one the
// session stands in that is asked for here.
Global / commands += Command.command("currentProjectIsRoot") { state =>
  val current = Project.extract(state).currentRef.project
  if (current == "root") state
  else {
    println(s"the current project is $current and not root")
    state.fail
  }
}

Global / commands += Command.command("globalLogIsTheOneOfSbt") { state =>
  val logger = state.globalLogging.full.name
  if (logger.startsWith("GlobalLogging")) state
  else {
    println(s"the global logger is $logger and not the one of sbt")
    state.fail
  }
}
