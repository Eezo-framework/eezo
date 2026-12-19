package io.eezo.sbt

import sbt.complete.DefaultParsers
import sbt.complete.Parser

private[sbt] object Forward {

  val Status: String  = "db status"
  val Routes: String  = "routes"
  val Sync: String    = "db sync"
  val Migrate: String = "db migrate"
  val Freeze: String  = "db freeze"

  val arguments: Parser[Seq[String]] = DefaultParsers.spaceDelimited("<args>")

  def run(command: String, arguments: Seq[String]): String =
    (command +: arguments).mkString(" ", " ", "")
}
