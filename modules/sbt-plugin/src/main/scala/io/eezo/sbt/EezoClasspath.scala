package io.eezo.sbt

import sbt._
import sbt.Keys._

private[sbt] object EezoClasspath {

  def files: Def.Initialize[Task[Seq[File]]] = Def.task {
    val converter = fileConverter.value
    (Runtime / fullClasspath).value.map(entry => converter.toPath(entry.data).toFile)
  }

  def packagedJar: Def.Initialize[Task[File]] = Def.task {
    fileConverter.value.toPath((Compile / packageBin).value).toFile
  }
}
