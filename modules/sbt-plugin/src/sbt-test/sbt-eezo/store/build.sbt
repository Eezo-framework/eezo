ThisBuild / organization := "io.eezo"
ThisBuild / version      := "1.0"

val repository = settingKey[File]("The repository that holds the published eezo-db and eezo-testkit")
ThisBuild / repository := (ThisBuild / baseDirectory).value / "repository"
ThisBuild / publishTo  := Some(MavenCache("published", (ThisBuild / repository).value))
ThisBuild / resolvers += "published" at (ThisBuild / repository).value.toURI.toString
ThisBuild / packageDoc / publishArtifact := false

lazy val db      = project.settings(name := "eezo-db")
lazy val testkit = project.settings(name := "eezo-testkit").dependsOn(db)

val eezoDb      = "io.eezo" %% "eezo-db"      % "1.0"
val eezoTestkit = "io.eezo" %% "eezo-testkit" % "1.0"

lazy val models = project.settings(libraryDependencies += eezoDb)

def application(id: String): Project =
  Project(id, file(id))
    .enablePlugins(EezoPlugin)
    .settings(Compile / scalaSource := (ThisBuild / baseDirectory).value / "shared")

lazy val provided   = application("provided").settings(libraryDependencies += eezoDb % Provided)
lazy val optional   = application("optional").settings(libraryDependencies += eezoDb % Optional)
lazy val sibling    = application("sibling").dependsOn(models)
lazy val testsAlone = application("testsAlone").settings(libraryDependencies += eezoTestkit % Test)

def table(application: Project) = Def.task {
  IO.read((application / Compile / eezoGenerateRoutes).value.head)
}

def demand(name: String, table: String, databaseStore: Boolean): Unit =
  if (table.contains("io.eezo.db.") != databaseStore)
    sys.error(s"the table of $name: a store of io.eezo.db was expected to be $databaseStore\n$table")

TaskKey[Unit]("providedDatabaseGetsTheDatabaseStore") :=
  demand("provided", table(provided).value, databaseStore = true)

TaskKey[Unit]("optionalDatabaseGetsTheDatabaseStore") :=
  demand("optional", table(optional).value, databaseStore = true)

TaskKey[Unit]("databaseOfASiblingThatDoesNotCompileGetsTheDatabaseStore") :=
  demand("sibling", table(sibling).value, databaseStore = true)

TaskKey[Unit]("databaseOfTheTestsAloneGetsTheMemoryStore") :=
  demand("testsAlone", table(testsAlone).value, databaseStore = false)
