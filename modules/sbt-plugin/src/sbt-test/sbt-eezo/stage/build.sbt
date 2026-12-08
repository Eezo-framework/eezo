enablePlugins(EezoPlugin)

name := "stage"

Compile / sourceGenerators := Nil

TaskKey[Unit]("applicationJarIsStagedOnce") := {
  val lib   = baseDirectory.value / "target" / "eezo" / "stage" / "lib"
  val names = IO.listFiles(lib).map(_.getName).toList.sorted
  val own   = names.filter(_.contains("stage_"))
  if (own.size != 1) sys.error(s"lib holds the application jar ${own.size} times: $own")
}

TaskKey[Unit]("stagedClasspathRuns") := {
  val stage = baseDirectory.value / "target" / "eezo" / "stage"
  val code  = scala.sys.process.Process(Seq("java", "-cp", "lib/*", "Main"), stage).!
  if (code != 0) sys.error(s"java -cp lib/* Main in $stage exited with $code")
}
