package io.eezo.json.upickle

import java.util.UUID

import scala.compiletime.{erasedValue, summonFrom, summonInline}
import scala.deriving.Mirror
import scala.reflect.ClassTag

import _root_.upickle.core.TraceVisitor.TraceException
import _root_.upickle.core.{
  Abort,
  AbortException,
  ArrVisitor,
  NoOpVisitor,
  ObjVisitor,
  StringVisitor,
  TraceVisitor,
  Visitor
}
import _root_.upickle.default.{ReadWriter, macroRW, readwriter}
import ujson.Readable

import io.eezo.core.Id
import io.eezo.http.api.Serde

/** A key crosses the wire as the text [[io.eezo.core.Id.show]] gives, the same text it has in a
  * path and in a form, so a client can put the `id` it read from one response into the URL of the
  * next with nothing to translate.
  */
given idReadWriter[A]: ReadWriter[Id[A]] =
  readwriter[String].bimap[Id[A]](_.show, text => Id(UUID.fromString(text)))

/** The [[io.eezo.http.api.Serde]] of any model, through upickle.
  *
  * The author's own `ReadWriter` wins when one is in scope, for a model and for a container of
  * models, so a type that already crosses the wire in a shape of its own keeps it. Otherwise a case
  * class has one derived, so a flat model needs no `derives` clause to be a payload. A container of
  * such a model is served too, also when containers nest: an `Option`, an `Either`, an `Array`, a
  * `Map` and each other collection that upickle writes. Upickle's own instance of the container
  * gives the shape, so a `List[Book]` is a JSON array, an `Option[Book]` is the book or `null`, and
  * a `Map[String, Book]` is a JSON object.
  *
  * Derivation reaches no further than the one case class: each of its fields needs a `ReadWriter`
  * of its own, so a model that is a field of another model still declares one. When an instance is
  * missing, the compiler's message names the type that needs it at the place where the `Serde` is
  * summoned.
  *
  * Imported, it is found before any `Serde` in a model's companion. An application that writes its
  * own `Serde` for one model and brings it into scope, by a given or an import at any level, has
  * that `Serde` win over this one. That `Serde` is for the model alone: a container of the model
  * reads and writes each element by the element's `ReadWriter`, or by the one derived for it, and
  * never by a `Serde` of the element. When the `Serde` of a model changes its shape, give each
  * container of that model a `ReadWriter` or a `Serde` of its own too.
  */
inline given serde[A]: Serde[A] = adapt(resolved[A])

private inline def resolved[A]: ReadWriter[A] = summonFrom {
  case rw: ReadWriter[A] => rw
  case _: (A <:< Null)   => summonInline[ReadWriter[A]]
  case _                 => wrapped[A]
}

private inline def wrapped[A]: ReadWriter[A] = inline erasedValue[A] match {
  case _: Option[e]    => around[A, e](resolved[e])
  case _: Either[?, ?] => either[A]
  case _: Array[e]     => around[A, e](resolved[e])
  case _               => derived[A]
}

private inline def either[A]: ReadWriter[A] = inline erasedValue[A] match {
  case _: Either[Nothing, ?] => derived[A]
  case _: Either[?, Nothing] => derived[A]
  case _: Either[l, r]       => between[A, l, r](resolved[l], resolved[r])
}

private inline def derived[A]: ReadWriter[A] = summonFrom {
  case given Mirror.ProductOf[A] =>
    summonFrom {
      case given ClassTag[A] => macroRW[A]
      case _                 => summonInline[ReadWriter[A]]
    }
  case _ => collection[A]
}

private inline def collection[A]: ReadWriter[A] = inline erasedValue[A] match {
  case _: scala.collection.Map[k, v] => between[A, k, v](resolved[k], resolved[v])
  case _: Iterable[e]                => around[A, e](resolved[e])
  case _                             => summonInline[ReadWriter[A]]
}

private inline def around[A, E](element: ReadWriter[E]): ReadWriter[A] = {
  object within {
    given ReadWriter[E]          = element
    val container: ReadWriter[A] = summonInline[ReadWriter[A]]
  }
  within.container
}

private inline def between[A, K, V](first: ReadWriter[K], second: ReadWriter[V]): ReadWriter[A] = {
  object within {
    given ReadWriter[K]          = first
    val container: ReadWriter[A] = around[A, V](second)
  }
  within.container
}

private def adapt[A](rw: ReadWriter[A]): Serde[A] = UpickleSerde(rw)

private final class UpickleSerde[A](rw: ReadWriter[A]) extends Serde[A] {

  def serialize(value: A): String = _root_.upickle.default.write(value)(using rw)

  def deserialize(body: Array[Byte]): Either[Serde.Failure, A] =
    parsed(body).flatMap(_ => fitted(body, rw))

  def deserialize(body: Array[Byte], decided: Map[String, Id[Any]]): Either[Serde.Failure, A] =
    parsed(body).flatMap(_ => fitted(body, Decided(rw, decided.view.mapValues(_.show).toMap)))

  private def parsed(body: Array[Byte]): Either[Serde.Failure, Unit] =
    traced(
      TraceVisitor.withTrace(true, NoOpVisitor)(Readable.fromByteArray(body).transform(_))
    ).left
      .map(Serde.Failure.Malformed(_))

  private def fitted(body: Array[Byte], model: Visitor[Any, A]): Either[Serde.Failure, A] =
    traced(
      TraceVisitor.withTrace(true, NoNulls(model))(Readable.fromByteArray(body).transform(_))
    ).left
      .map(Serde.Failure.Unfit(_))

  private def traced[B](reading: => B): Either[String, B] =
    try Right(reading)
    catch {
      case trace: TraceException =>
        val complaint = trace.getCause match {
          case abort: AbortException => abort.clue
          case other                 => Option(other.getMessage).getOrElse(other.toString)
        }
        Left(s"$complaint at ${trace.jsonPath}")
    }
}

private final class Decided[A](model: Visitor[Any, A], decided: Map[String, String])
    extends Visitor.Delegate[Any, A](model) {

  override def visitObject(length: Int, jsonableKeys: Boolean, index: Int): ObjVisitor[Any, A] = {
    val fields = model.visitObject(length, jsonableKeys, index)
    new ObjVisitor[Any, A] {
      private var keyIndex = index
      private var skipping = false

      def visitKey(index: Int): Visitor[?, ?] = {
        keyIndex = index
        StringVisitor
      }

      def visitKeyValue(name: Any): Unit = {
        val text = name.toString
        skipping = decided.contains(text)
        if (!skipping) named(text, keyIndex)
      }

      def subVisitor: Visitor[?, ?] = if (skipping) NoOpVisitor else fields.subVisitor

      def visitValue(value: Any, index: Int): Unit =
        if (!skipping) fields.visitValue(value, index)

      def visitEnd(index: Int): A = {
        decided.foreach { (name, key) =>
          named(name, index)
          fields.visitValue(fields.subVisitor.visitString(key, index), index)
        }
        fields.visitEnd(index)
      }

      private def named(name: String, index: Int): Unit =
        fields.visitKeyValue(fields.visitKey(index).visitString(name, index))
    }
  }
}

private final class NoNulls[T, J](model: Visitor[T, J]) extends Visitor.Delegate[T, J](model) {

  override def visitNull(index: Int): J = {
    val value = model.visitNull(index)
    if (value == null) throw Abort("expected a value got null")
    value
  }

  override def visitObject(length: Int, jsonableKeys: Boolean, index: Int): ObjVisitor[T, J] = {
    val fields = model.visitObject(length, jsonableKeys, index)
    new ObjVisitor[T, J] {
      def visitKey(index: Int): Visitor[?, ?]    = fields.visitKey(index)
      def visitKeyValue(name: Any): Unit         = fields.visitKeyValue(name)
      def subVisitor: Visitor[?, ?]              = NoNulls(fields.subVisitor)
      def visitValue(value: T, index: Int): Unit = fields.visitValue(value, index)
      def visitEnd(index: Int): J                = fields.visitEnd(index)
    }
  }

  override def visitArray(length: Int, index: Int): ArrVisitor[T, J] = {
    val items = model.visitArray(length, index)
    new ArrVisitor[T, J] {
      def subVisitor: Visitor[?, ?]              = NoNulls(items.subVisitor)
      def visitValue(value: T, index: Int): Unit = items.visitValue(value, index)
      def visitEnd(index: Int): J                = items.visitEnd(index)
    }
  }
}
