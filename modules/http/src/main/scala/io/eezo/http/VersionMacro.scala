package io.eezo.http

import scala.quoted.*

import io.eezo.core.Version
import io.eezo.core.internal.VersionRules

private[http] object VersionMacro {
  def index[A: Type](using Quotes): Expr[Int] = {
    import quotes.reflect.*
    val model  = TypeRepr.of[A]
    val fields = model.typeSymbol.caseFields.zipWithIndex.filter { case (field, _) =>
      model.memberType(field) =:= TypeRepr.of[Version]
    }
    Expr(VersionRules.index(fields.map(_._2)).fold(report.errorAndAbort(_), _.getOrElse(-1)))
  }
}
