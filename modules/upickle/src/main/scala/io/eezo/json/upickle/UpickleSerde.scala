package io.eezo.json.upickle

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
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
import _root_.upickle.default.{ReadWriter, Reader, Writer, macroRW, readwriter}
import ujson.{BytesRenderer, JsVisitor, ParsingFailedException, Readable}

import io.eezo.core.{Id, Version}
import io.eezo.http.api.Serde

/** A key crosses the wire as the text [[io.eezo.core.Id.show]] gives, the same text it has in a
  * path and in a form, so a client can put the `id` it read from one response into the URL of the
  * next with nothing to translate.
  */
given idReadWriter[A]: ReadWriter[Id[A]] =
  readwriter[String].bimap[Id[A]](_.show, text => Id(UUID.fromString(text)))

given versionReadWriter: ReadWriter[Version] =
  readwriter[Long].bimap[Version](
    _.value,
    n => if (n >= 1L) Version(n) else throw Abort("is not a valid version")
  )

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
  * that `Serde` win over this one, for the model and for each element of that type in a container:
  * a `List[Book]` is then a JSON array of what the `Serde` of `Book` writes, and each element is
  * read by that `Serde`. Inside a container the `Serde` of an element wins over a `ReadWriter` of
  * the element too, and a `ReadWriter` of the container itself wins over both. A `Serde` whose
  * model sits in a container must write JSON text: the adapter throws an `IllegalStateException`
  * when it writes other text.
  */
inline given serde[A]: Serde[A] = adapt(resolved[A, A *: EmptyTuple])

private type Same[X, Y] <: Boolean = X match {
  case Y =>
    Y match {
      case X => true
      case _ => false
    }
  case _ => false
}

private type Met[Seen <: Tuple, E] <: Boolean = Seen match {
  case EmptyTuple => false
  case h *: t     =>
    Same[h, E] match {
      case true  => true
      case false => Met[t, E]
    }
}

private inline def resolved[A, Seen <: Tuple]: ReadWriter[A] = summonFrom {
  case _: (A <:< Null) => summonInline[ReadWriter[A]]
  case _               =>
    inline erasedValue[A] match {
      case _: Option[e]          => single[A, e, Seen]
      case _: Either[Nothing, r] => sided[A, r, Seen]
      case _: Either[l, Nothing] => sided[A, l, Seen]
      case _: Either[l, r]       => paired[A, l, r, Seen]
      case _: Array[e]           => single[A, e, Seen]
      case _                     => derived[A, Seen]
    }
}

private inline def derived[A, Seen <: Tuple]: ReadWriter[A] = summonFrom {
  case given Mirror.ProductOf[A] =>
    summonFrom {
      case rw: ReadWriter[A] => rw
      case given ClassTag[A] => macroRW[A]
      case _                 => summonInline[ReadWriter[A]]
    }
  case _ =>
    inline erasedValue[A] match {
      case _: scala.collection.Map[k, v] => paired[A, k, v, Seen]
      case _: Iterable[e]                => single[A, e, Seen]
      case _                             => summonInline[ReadWriter[A]]
    }
}

private inline def single[A, E, Seen <: Tuple]: ReadWriter[A] = summonFrom {
  case _: ReadWriter[E] => around[A, E](element[E, Seen])
  case _                =>
    summonFrom {
      case rw: ReadWriter[A] => rw
      case _                 => around[A, E](element[E, Seen])
    }
}

private inline def sided[A, E, Seen <: Tuple]: ReadWriter[A] = summonFrom {
  case _: ReadWriter[E] => wrapped[A, E, Seen](element[E, Seen])
  case _                =>
    summonFrom {
      case rw: ReadWriter[A] => rw
      case _                 => wrapped[A, E, Seen](element[E, Seen])
    }
}

private inline def paired[A, K, V, Seen <: Tuple]: ReadWriter[A] = summonFrom {
  case _: ReadWriter[K] =>
    summonFrom {
      case _: ReadWriter[V] => between[A, K, V](element[K, Seen], element[V, Seen])
      case _                =>
        summonFrom {
          case rw: ReadWriter[A] => rw
          case _                 => between[A, K, V](element[K, Seen], element[V, Seen])
        }
    }
  case _ =>
    summonFrom {
      case rw: ReadWriter[A] => rw
      case _                 => between[A, K, V](element[K, Seen], element[V, Seen])
    }
}

private inline def element[E, Seen <: Tuple]: ReadWriter[E] = summonFrom {
  case serde: Serde[E]            => readWriter(serde)
  case _: (Met[Seen, E] =:= true) => summonInline[ReadWriter[E]]
  case _                          => resolved[E, E *: Seen]
}

private def readWriter[E](serde: Serde[E]): ReadWriter[E] = serde match {
  case own: UpickleSerde[E] => own.rw
  case other => ReadWriter.join(using Reader.Delegate(ElementReader(other)), ElementWriter(other))
}

private inline def around[A, E](element: ReadWriter[E]): ReadWriter[A] = {
  object within {
    given ReadWriter[E]          = element
    val container: ReadWriter[A] = summonInline[ReadWriter[A]]
  }
  within.container
}

private inline def wrapped[A, E, Seen <: Tuple](element: ReadWriter[E]): ReadWriter[A] = {
  object within {
    given ReadWriter[E]          = element
    val container: ReadWriter[A] = derived[A, Seen]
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

private final class UpickleSerde[A](val rw: ReadWriter[A]) extends Serde[A] {

  def serialize(value: A): String = _root_.upickle.default.write(value)(using rw)

  override def serialize(value: A, version: Option[(String, Version)]): String =
    version.fold(serialize(value)) { v =>
      val renderer = BytesRenderer().asInstanceOf[JsVisitor[Any, ByteArrayOutputStream]]
      val output   = Decided(renderer, Map.empty, Some(v))
      val bytes    = Readable.fromString(serialize(value)).transform(output)
      if (!output.sawObject)
        throw new IllegalStateException("a versioned model must be written as a JSON object")
      new String(bytes.toByteArray, StandardCharsets.UTF_8)
    }

  def deserialize(body: Array[Byte]): Either[Serde.Failure, A] =
    parsed(body).flatMap(_ => fitted(body, rw))

  def deserialize(body: Array[Byte], decided: Map[String, Id[Any]]): Either[Serde.Failure, A] =
    parsed(body).flatMap(_ => fitted(body, Decided(rw, decided.view.mapValues(_.show).toMap, None)))

  override def deserialize(
      body: Array[Byte],
      decided: Map[String, Id[Any]],
      version: Option[(String, Version)]
  ): Either[Serde.Failure, A] =
    parsed(body).flatMap(_ =>
      fitted(body, Decided(rw, decided.view.mapValues(_.show).toMap, version))
    )

  override def deserializeUpdate(
      body: Array[Byte],
      decided: Map[String, Id[Any]],
      field: String,
      expected: Option[Version]
  ): Either[Serde.Failure, A] =
    parsed(body).flatMap { _ =>
      val visitor =
        Decided(rw, decided.view.mapValues(_.show).toMap, expected.map(field -> _), Some(field))
      val result = fitted(body, visitor)
      if (visitor.sawObject && !visitor.sawVersion && expected.isEmpty)
        Left(Serde.Failure.Unfit(s"$field is required"))
      else if (visitor.mismatched)
        Left(Serde.Failure.Mismatched(s"If-Match does not match $field"))
      else result
    }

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

private final class ElementReader[E](serde: Serde[E]) extends JsVisitor[Any, E] {

  private def text: JsVisitor[Any, ByteArrayOutputStream] =
    BytesRenderer().asInstanceOf[JsVisitor[Any, ByteArrayOutputStream]]

  private def read(body: ByteArrayOutputStream): E = serde.deserialize(body.toByteArray) match {
    case Right(value)                        => value
    case Left(Serde.Failure.Malformed(why))  => throw Abort(why)
    case Left(Serde.Failure.Unfit(why))      => throw Abort(why)
    case Left(Serde.Failure.Mismatched(why)) => throw Abort(why)
  }

  def visitArray(length: Int, index: Int): ArrVisitor[Any, E] =
    Visitor.MapArrContext(text.visitArray(length, index), read)

  def visitJsonableObject(length: Int, index: Int): ObjVisitor[Any, E] =
    Visitor.MapObjContext(text.visitJsonableObject(length, index), read)

  def visitNull(index: Int): E = read(text.visitNull(index))

  def visitFalse(index: Int): E = read(text.visitFalse(index))

  def visitTrue(index: Int): E = read(text.visitTrue(index))

  def visitFloat64StringParts(s: CharSequence, decIndex: Int, expIndex: Int, index: Int): E =
    read(text.visitFloat64StringParts(s, decIndex, expIndex, index))

  def visitString(s: CharSequence, index: Int): E = read(text.visitString(s, index))
}

private final class ElementWriter[E](serde: Serde[E]) extends Writer[E] {

  def write0[V](out: Visitor[?, V], value: E): V = {
    val text = serde.serialize(value)
    try Readable.fromString(text).transform(out)
    catch {
      case notJson: ParsingFailedException =>
        throw IllegalStateException(
          s"a Serde wrote text that is not JSON, so no container can hold it: $text",
          notJson
        )
    }
  }
}

private final class Decided[A](
    model: Visitor[Any, A],
    decided: Map[String, String],
    version: Option[(String, Version)],
    checkVersion: Option[String] = None
) extends Visitor.Delegate[Any, A](model) {

  var sawObject  = false
  var sawVersion = false
  var mismatched = false

  override def visitObject(length: Int, jsonableKeys: Boolean, index: Int): ObjVisitor[Any, A] = {
    sawObject = true
    val fields = model.visitObject(length, jsonableKeys, index)
    new ObjVisitor[Any, A] {
      private var keyIndex = index
      private var skipping = false
      private var checking = false

      def visitKey(index: Int): Visitor[?, ?] = {
        keyIndex = index
        StringVisitor
      }

      def visitKeyValue(name: Any): Unit = {
        val text = name.toString
        if (checkVersion.contains(text)) sawVersion = true
        checking = checkVersion.contains(text) && version.isDefined
        skipping = decided.contains(text) || version.exists(_._1 == text)
        if (!skipping) named(text, keyIndex)
      }

      def subVisitor: Visitor[?, ?] =
        if (checking) versionReadWriter
        else if (skipping) NoOpVisitor
        else fields.subVisitor

      def visitValue(value: Any, index: Int): Unit =
        if (checking) {
          if (!version.exists(_._2 == value.asInstanceOf[Version])) mismatched = true
        } else if (!skipping) fields.visitValue(value, index)

      def visitEnd(index: Int): A = {
        decided.foreach { (name, key) =>
          named(name, index)
          fields.visitValue(fields.subVisitor.visitString(key, index), index)
        }
        version.foreach { (name, v) =>
          named(name, index)
          fields.visitValue(fields.subVisitor.visitInt64(v.value, index), index)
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
