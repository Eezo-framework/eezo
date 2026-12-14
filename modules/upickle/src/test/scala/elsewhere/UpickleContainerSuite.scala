package elsewhere

import java.nio.charset.StandardCharsets

import scala.collection.mutable.ArrayBuffer

import upickle.default.{ReadWriter, macroRW, readwriter, write}

import io.eezo.core.Id
import io.eezo.http.api.Serde
import io.eezo.json.upickle.given

final case class Twin(name: String)

object Twin {
  given ReadWriter[Twin] = macroRW
}

final case class Enveloped(name: String)

object Enveloped {
  given ReadWriter[List[Enveloped]] =
    readwriter[ujson.Value].bimap[List[Enveloped]](
      all => ujson.Obj("items" -> all.map(_.name), "count" -> all.size),
      json => json("items").arr.toList.map(item => Enveloped(item.str))
    )
}

final class Coded(val code: String)

object Coded {
  given ReadWriter[List[Coded]] =
    readwriter[List[String]].bimap[List[Coded]](_.map(_.code), _.map(Coded(_)))
}

final class Veiled(val code: String)

object Veiled {
  given ReadWriter[Right[Nothing, Veiled]] =
    readwriter[String].bimap[Right[Nothing, Veiled]](_.value.code, text => Right(Veiled(text)))

  given ReadWriter[Left[Veiled, Nothing]] =
    readwriter[String].bimap[Left[Veiled, Nothing]](_.value.code, text => Left(Veiled(text)))

  given ReadWriter[(Veiled, Int)] =
    readwriter[String].bimap[(Veiled, Int)](
      pair => s"${pair._1.code}:${pair._2}",
      text => (Veiled(text.takeWhile(_ != ':')), text.dropWhile(_ != ':').drop(1).toInt)
    )

  given ReadWriter[Either[Veiled, Int]] =
    readwriter[String].bimap[Either[Veiled, Int]](
      _.fold(veiled => s"left ${veiled.code}", number => s"right $number"),
      text =>
        if (text.startsWith("left ")) Left(Veiled(text.drop(5))) else Right(text.drop(6).toInt)
    )

  given ReadWriter[Map[Veiled, Int]] =
    readwriter[List[String]].bimap[Map[Veiled, Int]](
      _.map((veiled, number) => s"${veiled.code}=$number").toList,
      _.map(entry =>
        Veiled(entry.takeWhile(_ != '=')) -> entry.dropWhile(_ != '=').drop(1).toInt
      ).toMap
    )
}

final case class Tags(values: List[String]) extends Iterable[String] {
  def iterator: Iterator[String] = values.iterator
}

trait Shape

final case class Account(email: String, secret: String)

object Masked extends Serde[Account] {
  def serialize(value: Account): String = ujson.write(ujson.Obj("email" -> value.email))

  def deserialize(body: Array[Byte]): Either[Serde.Failure, Account] = ujson.read(body) match {
    case ujson.Obj(fields) if fields.contains("email") => Right(Account(fields("email").str, ""))
    case _ => Left(Serde.Failure.Unfit("an account needs an email"))
  }

  def deserialize(
      body: Array[Byte],
      decided: Map[String, Id[Any]]
  ): Either[Serde.Failure, Account] =
    deserialize(body)
}

final class Tree extends Iterable[Tree] {
  def iterator: Iterator[Tree] = Iterator.empty
}

object Tree {
  given ReadWriter[Tree] = readwriter[String].bimap[Tree](_ => "tree", _ => new Tree)
}

final class Graph extends scala.collection.immutable.AbstractMap[String, Graph] {
  def get(key: String): Option[Graph]                               = None
  def iterator: Iterator[(String, Graph)]                           = Iterator.empty
  def removed(key: String): Graph                                   = this
  def updated[V1 >: Graph](key: String, value: V1): Map[String, V1] = Map(key -> value)
}

object Graph {
  given ReadWriter[Graph] = readwriter[String].bimap[Graph](_ => "graph", _ => new Graph)
}

final class Rose extends Iterable[List[Rose]] {
  def iterator: Iterator[List[Rose]] = Iterator.empty
}

object Rose {
  given ReadWriter[Rose] = readwriter[String].bimap[Rose](_ => "rose", _ => new Rose)
}

final class Opt extends Iterable[Option[Opt]] {
  def iterator: Iterator[Option[Opt]] = Iterator.empty
}

object Opt {
  given ReadWriter[Opt] = readwriter[String].bimap[Opt](_ => "opt", _ => new Opt)
}

final class Forest extends Iterable[Grove] {
  def iterator: Iterator[Grove] = Iterator.empty
}

final class Grove extends Iterable[Forest] {
  def iterator: Iterator[Forest] = Iterator.empty
}

object Forest {
  given ReadWriter[Forest] = readwriter[String].bimap[Forest](_ => "forest", _ => new Forest)
}

object Grove {
  given ReadWriter[Grove] = readwriter[String].bimap[Grove](_ => "grove", _ => new Grove)
}

final case class Raw(text: String)

object Echo extends Serde[Raw] {
  def serialize(value: Raw): String                              = value.text
  def deserialize(body: Array[Byte]): Either[Serde.Failure, Raw] =
    Right(Raw(String(body, StandardCharsets.UTF_8)))
  def deserialize(body: Array[Byte], decided: Map[String, Id[Any]]): Either[Serde.Failure, Raw] =
    deserialize(body)
}

object Refusing extends Serde[Raw] {
  def serialize(value: Raw): String                              = value.text
  def deserialize(body: Array[Byte]): Either[Serde.Failure, Raw] = Left(
    Serde.Failure.Malformed("refused")
  )
  def deserialize(body: Array[Byte], decided: Map[String, Id[Any]]): Either[Serde.Failure, Raw] =
    deserialize(body)
}

class UpickleContainerSuite extends munit.FunSuite {

  private def bytes(text: String): Array[Byte] = text.getBytes(StandardCharsets.UTF_8)

  private def unfit[A](result: Either[Serde.Failure, A]): String = result match {
    case Left(Serde.Failure.Unfit(reason)) => reason
    case other                             => fail(s"expected Unfit, got $other")
  }

  private def crosses[A](value: A, text: String)(using serde: Serde[A]): Unit = {
    assertEquals(serde.serialize(value), text)
    assertEquals(serde.deserialize(bytes(text)), Right(value))
  }

  test("a collection of a model with no ReadWriter crosses as a JSON array, both ways") {
    crosses(List(Plain("x"), Plain("y")), """[{"name":"x"},{"name":"y"}]""")
    crosses(List(Plain("x")), """[{"name":"x"}]""")
    crosses(List.empty[Plain], "[]")
    crosses(Seq(Plain("x")), """[{"name":"x"}]""")
    crosses(Vector(Plain("x")), """[{"name":"x"}]""")
    crosses(Set(Plain("x")), """[{"name":"x"}]""")
    crosses(ArrayBuffer(Plain("x")), """[{"name":"x"}]""")
  }

  test("an Array of a model with no ReadWriter crosses as a JSON array, both ways") {
    val serde = summon[Serde[Array[Plain]]]
    assertEquals(serde.serialize(Array(Plain("x"), Plain("y"))), """[{"name":"x"},{"name":"y"}]""")
    assertEquals(
      serde.deserialize(bytes("""[{"name":"x"},{"name":"y"}]""")).map(_.toList),
      Right(List(Plain("x"), Plain("y")))
    )
  }

  test("an Option of a model with no ReadWriter is the model or null, both ways") {
    crosses(Option(Plain("x")), """{"name":"x"}""")
    crosses(Option.empty[Plain], "null")
  }

  test("a Map of a model with no ReadWriter is an object under text or number keys, else pairs") {
    crosses(Map("a" -> Plain("x"), "b" -> Plain("y")), """{"a":{"name":"x"},"b":{"name":"y"}}""")
    crosses(Map(1 -> Plain("x")), """{"1":{"name":"x"}}""")
    crosses(Map(Plain("k") -> Plain("x")), """[[{"name":"k"},{"name":"x"}]]""")
  }

  test("an Either of a model with no ReadWriter is the tagged pair, both ways") {
    crosses[Either[String, Plain]](Right(Plain("x")), """[1,{"name":"x"}]""")
    crosses[Either[Plain, Int]](Left(Plain("x")), """[0,{"name":"x"}]""")
  }

  test("containers of a model with no ReadWriter nest, both ways") {
    crosses(List(Option(Plain("x")), None), """[{"name":"x"},null]""")
    crosses(Option(List(Plain("x"))), """[{"name":"x"}]""")
    crosses(
      List(Map("a" -> Vector(Option(Plain("x")), None))),
      """[{"a":[{"name":"x"},null]}]"""
    )
  }

  test("a container writes the bytes upickle writes for the same container of a declared twin") {
    val serde = summon[Serde[List[Plain]]]
    assertEquals(serde.serialize(List(Plain("x"), Plain("y"))), write(List(Twin("x"), Twin("y"))))
    assertEquals(serde.serialize(Nil), write(List.empty[Twin]))
    assertEquals(
      summon[Serde[Vector[Plain]]].serialize(Vector(Plain("x"))),
      write(Vector(Twin("x")))
    )
    assertEquals(summon[Serde[Set[Plain]]].serialize(Set(Plain("x"))), write(Set(Twin("x"))))
    assertEquals(summon[Serde[Array[Plain]]].serialize(Array(Plain("x"))), write(Array(Twin("x"))))
    assertEquals(summon[Serde[Option[Plain]]].serialize(Some(Plain("x"))), write(Option(Twin("x"))))
    assertEquals(summon[Serde[Option[Plain]]].serialize(None), write(Option.empty[Twin]))
    assertEquals(
      summon[Serde[Map[String, Plain]]].serialize(Map("a" -> Plain("x"))),
      write(Map("a" -> Twin("x")))
    )
    assertEquals(
      summon[Serde[Either[String, Plain]]].serialize(Right(Plain("x"))),
      write[Either[String, Twin]](Right(Twin("x")))
    )
    assertEquals(
      summon[Serde[Either[Plain, Int]]].serialize(Left(Plain("x"))),
      write[Either[Twin, Int]](Left(Twin("x")))
    )
  }

  test("an Option is matched before any Mirror, so a Some is the model it holds") {
    assertEquals(summon[Serde[Some[Plain]]].serialize(Some(Plain("x"))), """{"name":"x"}""")
  }

  test("an Either is matched before any Mirror, so a Right or a Left is the tagged pair") {
    assertEquals(
      summon[Serde[Right[String, Plain]]].serialize(Right(Plain("x"))),
      """[1,{"name":"x"}]"""
    )
    assertEquals(
      summon[Serde[Left[Plain, Int]]].serialize(Left(Plain("x"))),
      """[0,{"name":"x"}]"""
    )
  }

  test("a Map keyed by an Id is pairs, as upickle writes it for a declared twin") {
    val key = Id.gen[Order]()
    crosses(Map(key -> Plain("x")), s"""[["${key.show}",{"name":"x"}]]""")
    assertEquals(
      summon[Serde[Map[Id[Order], Plain]]].serialize(Map(key -> Plain("x"))),
      write(Map(key -> Twin("x")))
    )
  }

  test("a key inside an element of a collection crosses as the text Id.show gives") {
    val order = Order(Id.gen(), Id.gen(), 2, BigDecimal("9.50"))
    crosses(
      List(order),
      s"""[{"id":"${order.id.show}","product":"${order.product.show}","quantity":2,"price":"9.50"}]"""
    )
  }

  test("the author's ReadWriter of the element wins inside a container") {
    crosses(List(Renamed("x")), """[{"nome":"x"}]""")
    crosses(Option(Renamed("x")), """{"nome":"x"}""")
    crosses(Map("a" -> Renamed("x")), """{"a":{"nome":"x"}}""")
  }

  test("the author's ReadWriter of an element wins beside an element that is derived") {
    crosses[Either[Plain, Renamed]](Right(Renamed("x")), """[1,{"nome":"x"}]""")
    crosses(Map(Plain("k") -> Renamed("x")), """[[{"name":"k"},{"nome":"x"}]]""")
  }

  test("the author's ReadWriter of the container wins over the one upickle composes, nested too") {
    crosses(List(Enveloped("x"), Enveloped("y")), """{"items":["x","y"],"count":2}""")
    crosses(Option(List(Enveloped("x"))), """{"items":["x"],"count":1}""")
    crosses(Vector(Enveloped("x")), """[{"name":"x"}]""")
  }

  test("the author's ReadWriter of a container wins even when its element has none") {
    val serde = summon[Serde[List[Coded]]]
    assertEquals(serde.serialize(List(Coded("a"), Coded("b"))), """["a","b"]""")
    assertEquals(
      serde.deserialize(bytes("""["a","b"]""")).map(_.map(_.code)),
      Right(List("a", "b"))
    )
  }

  test("the author's ReadWriter of a one sided Either wins even when its element has none") {
    val right = summon[Serde[Right[Nothing, Veiled]]]
    assertEquals(right.serialize(Right(Veiled("a"))), "\"a\"")
    assertEquals(right.deserialize(bytes("\"a\"")).map(_.value.code), Right("a"))
    val left = summon[Serde[Left[Veiled, Nothing]]]
    assertEquals(left.serialize(Left(Veiled("b"))), "\"b\"")
    assertEquals(left.deserialize(bytes("\"b\"")).map(_.value.code), Right("b"))
  }

  test(
    "the author's ReadWriter of an Either or a Map wins when the tuple has one and its element none"
  ) {
    val either = summon[Serde[Either[Veiled, Int]]]
    assertEquals(either.serialize(Left(Veiled("a"))), "\"left a\"")
    assertEquals(either.serialize(Right(7)), "\"right 7\"")
    assertEquals(either.deserialize(bytes("\"left a\"")).map(_.left.map(_.code)), Right(Left("a")))
    val map = summon[Serde[Map[Veiled, Int]]]
    assertEquals(map.serialize(Map(Veiled("a") -> 1)), """["a=1"]""")
    assertEquals(
      map.deserialize(bytes("""["a=1"]""")).map(_.map((veiled, number) => veiled.code -> number)),
      Right(Map("a" -> 1))
    )
  }

  test("a case class is matched before Iterable, so one that extends Iterable is an object") {
    crosses(Tags(List("a", "b")), """{"values":["a","b"]}""")
  }

  test("a container of a type that cannot be derived fails to compile naming that type") {
    val listed   = compileErrors("summon[Serde[List[Opaque]]]")
    val optional = compileErrors("summon[Serde[Option[Opaque]]]")
    val keyed    = compileErrors("summon[Serde[Map[String, Shape]]]")
    val nested   = compileErrors("summon[Serde[List[Option[Shape]]]]")
    assert(clue(listed).contains("No given instance of type"), listed)
    Seq(listed, optional).foreach { errors =>
      assert(clue(errors).contains("ReadWriter[elsewhere.Opaque]"), errors)
    }
    Seq(keyed, nested).foreach { errors =>
      assert(clue(errors).contains("ReadWriter[elsewhere.Shape]"), errors)
    }
    Seq(listed, optional, keyed, nested).foreach { errors =>
      Seq("::", "Some", "List[", "Option[").foreach { container =>
        assert(!clue(errors).contains(container), errors)
      }
    }
  }

  test("a null where an element of a collection is a model is Unfit at the element's path") {
    val serde = summon[Serde[List[Plain]]]
    assertEquals(
      unfit(serde.deserialize(bytes("""[{"name":"a"},null]"""))),
      "expected a value got null at $[1]"
    )
    assertEquals(
      unfit(serde.deserialize(bytes("""[{"name":"a"},{"name":null}]"""))),
      "expected a value got null at $[1]['name']"
    )
    assertEquals(
      unfit(summon[Serde[Map[String, Plain]]].deserialize(bytes("""{"a":null}"""))),
      "expected a value got null at $['a']"
    )
    assertEquals(unfit(serde.deserialize(bytes("null"))), "expected a value got null at $")
  }

  test("Nothing and Null are matched before any container, so the error names them") {
    Seq(
      compileErrors("summon[Serde[List[Nothing]]]")        -> "ReadWriter[Nothing]",
      compileErrors("summon[Serde[Option[Nothing]]]")      -> "ReadWriter[Nothing]",
      compileErrors("summon[Serde[Map[String, Nothing]]]") -> "ReadWriter[Nothing]",
      compileErrors("summon[Serde[Null]]")                 -> "ReadWriter[Null]"
    ).foreach { (errors, named) =>
      assert(clue(errors).contains(s"No given instance of type upickle.default.$named"), errors)
      assert(!clue(errors).contains("Maximal number of successive inlines"), errors)
    }
  }

  test("a Right or a Left with Nothing on the other side is derived from its field") {
    assertEquals(
      summon[Serde[Right[Nothing, Twin]]].serialize(Right(Twin("x"))),
      write(Right(Twin("x")))(using macroRW[Right[Nothing, Twin]])
    )
    assertEquals(
      summon[Serde[Left[Twin, Nothing]]].serialize(Left(Twin("x"))),
      write(Left(Twin("x")))(using macroRW[Left[Twin, Nothing]])
    )
  }

  test("a Serde the application gives for a model is the shape of that model inside a container") {
    given Serde[Account] = Masked
    val ada              = Account("ada@eezo.io", "s3cret")
    val read             = Account("ada@eezo.io", "")
    val one              = """{"email":"ada@eezo.io"}"""
    assertEquals(summon[Serde[Account]].serialize(ada), one)
    assertEquals(summon[Serde[List[Account]]].serialize(List(ada, ada)), s"[$one,$one]")
    assertEquals(summon[Serde[Vector[Account]]].serialize(Vector(ada)), s"[$one]")
    assertEquals(summon[Serde[Array[Account]]].serialize(Array(ada)), s"[$one]")
    assertEquals(summon[Serde[Option[Account]]].serialize(Some(ada)), one)
    assertEquals(summon[Serde[Map[String, Account]]].serialize(Map("a" -> ada)), s"""{"a":$one}""")
    assertEquals(summon[Serde[Either[String, Account]]].serialize(Right(ada)), s"[1,$one]")
    assertEquals(
      summon[Serde[List[Option[Account]]]].serialize(List(Some(ada), None)),
      s"[$one,null]"
    )
    assertEquals(
      summon[Serde[List[Map[String, Vector[Option[Account]]]]]]
        .serialize(List(Map("a" -> Vector(Some(ada))))),
      s"""[{"a":[$one]}]"""
    )
    assertEquals(
      summon[Serde[List[Account]]].deserialize(bytes(s"[$one,$one]")),
      Right(List(read, read))
    )
    assertEquals(summon[Serde[Option[Account]]].deserialize(bytes(one)), Right(Some(read)))
    assertEquals(
      summon[Serde[Map[String, Account]]].deserialize(bytes(s"""{"a":$one}""")),
      Right(Map("a" -> read))
    )
    assertEquals(
      summon[Serde[List[Option[Account]]]].deserialize(bytes(s"[null,$one]")),
      Right(List(None, Some(read)))
    )
    assertEquals(
      summon[Serde[Vector[Account]]].deserialize(bytes(s"[$one]")),
      Right(Vector(read))
    )
    assertEquals(
      summon[Serde[Array[Account]]].deserialize(bytes(s"[$one]")).map(_.toList),
      Right(List(read))
    )
    assertEquals(
      summon[Serde[Either[String, Account]]].deserialize(bytes(s"[1,$one]")),
      Right(Right(read))
    )
    assertEquals(
      summon[Serde[List[Map[String, Vector[Option[Account]]]]]]
        .deserialize(bytes(s"""[{"a":[$one]}]""")),
      Right(List(Map("a" -> Vector(Some(read)))))
    )
  }

  test("a Right or a Left with Nothing on the other side hides what the Serde of its model hides") {
    given ReadWriter[Account] = macroRW
    given Serde[Account]      = Masked
    val ada                   = Account("ada@eezo.io", "s3cret")
    val read                  = Account("ada@eezo.io", "")
    val right                 = """{"$type":"Right","value":{"email":"ada@eezo.io"}}"""
    val left                  = """{"$type":"Left","value":{"email":"ada@eezo.io"}}"""
    assertEquals(write(ada), """{"email":"ada@eezo.io","secret":"s3cret"}""")
    assertEquals(summon[Serde[Account]].serialize(ada), """{"email":"ada@eezo.io"}""")
    val onRight = summon[Serde[Right[Nothing, Account]]]
    val onLeft  = summon[Serde[Left[Account, Nothing]]]
    assertEquals(onRight.serialize(Right(ada)), right)
    assertEquals(onLeft.serialize(Left(ada)), left)
    assertEquals(onRight.deserialize(bytes(right)), Right(Right(read)))
    assertEquals(onLeft.deserialize(bytes(left)), Right(Left(read)))
  }

  test("an Iterable of itself with a ReadWriter of its own takes that ReadWriter") {
    assertEquals(summon[Serde[Tree]].serialize(new Tree), "\"tree\"")
    assert(summon[Serde[Tree]].deserialize(bytes("\"tree\"")).isRight)
    assert(
      !clue(compileErrors("summon[Serde[Tree]]")).contains("Maximal number of successive inlines")
    )
    assertEquals(summon[Serde[Graph]].serialize(new Graph), "\"graph\"")
  }

  test("an Iterable of itself through another type takes its own ReadWriter too") {
    assertEquals(summon[Serde[Rose]].serialize(new Rose), "\"rose\"")
    assertEquals(summon[Serde[Opt]].serialize(new Opt), "\"opt\"")
    assertEquals(summon[Serde[Forest]].serialize(new Forest), "\"forest\"")
    assertEquals(summon[Serde[Grove]].serialize(new Grove), "\"grove\"")
    assert(summon[Serde[Rose]].deserialize(bytes("\"rose\"")).isRight)
    assert(summon[Serde[Forest]].deserialize(bytes("\"forest\"")).isRight)
    val refused = compileErrors("summon[Serde[Rose]]") + compileErrors("summon[Serde[Opt]]") +
      compileErrors("summon[Serde[Forest]]") + compileErrors("summon[Serde[Grove]]")
    assert(!clue(refused).contains("Maximal number of successive inlines"))
  }

  test(
    "the JSON value and the exact number text of an element cross the Serde of the application"
  ) {
    given Serde[Raw] = Echo
    val each         = List(
      "true",
      "false",
      "null",
      "9007199254740993",
      "-1.50e3",
      "\"a\\\"b\"",
      "[1,[2,[]]]",
      """{"k":{"n":null}}"""
    )
    val text  = each.mkString("[", ",", "]")
    val serde = summon[Serde[List[Raw]]]
    assertEquals(serde.serialize(each.map(Raw(_))), text)
    assertEquals(serde.deserialize(bytes(text)), Right(each.map(Raw(_))))
  }

  test("an element reaches the Serde of the application in compact form") {
    given Serde[Raw] = Echo
    assertEquals(
      summon[Serde[List[Raw]]].deserialize(bytes("""[ { "n" : 1 } , [ 2 , 3 ] ]""")),
      Right(List(Raw("""{"n":1}"""), Raw("[2,3]")))
    )
    assertEquals(
      summon[Serde[List[Raw]]].deserialize(bytes("[\"\\u0041\"]")),
      Right(List(Raw("\"A\"")))
    )
    assertEquals(
      summon[Serde[List[Raw]]].serialize(List(Raw("""{ "n" : 1 }"""))),
      """[{"n":1}]"""
    )
  }

  test("a refusal by the Serde of an element is Unfit at the path of the element") {
    given Serde[Account] = Masked
    assertEquals(
      unfit(summon[Serde[List[Account]]].deserialize(bytes("""[{"email":"a"},{"name":"x"}]"""))),
      "an account needs an email at $[1]"
    )
    assertEquals(
      unfit(summon[Serde[Map[String, Account]]].deserialize(bytes("""{"a":7}"""))),
      "an account needs an email at $['a']"
    )
    given Serde[Raw] = Refusing
    assertEquals(unfit(summon[Serde[List[Raw]]].deserialize(bytes("[1,2]"))), "refused at $[0]")
  }

  test("the Serde of an element wins over the author's ReadWriter of that element") {
    given Serde[Renamed] = Fixed("\"application\"")
    assertEquals(summon[Serde[List[Renamed]]].serialize(List(Renamed("x"))), """["application"]""")
  }

  test("the author's ReadWriter of a container wins over a Serde of its element") {
    given Serde[Enveloped] = Fixed("\"application\"")
    assertEquals(summon[Serde[Enveloped]].serialize(Enveloped("a")), "\"application\"")
    assertEquals(
      summon[Serde[List[Enveloped]]].serialize(List(Enveloped("a"))),
      """{"items":["a"],"count":1}"""
    )
  }

  test(
    "a Serde that writes text that is not JSON cannot sit in a container, and the error shows the text"
  ) {
    given Serde[Plain] = Fixed("application")
    val thrown         =
      intercept[IllegalStateException](summon[Serde[List[Plain]]].serialize(List(Plain("x"))))
    assertEquals(
      thrown.getMessage,
      "a Serde wrote text that is not JSON, so no container can hold it: application"
    )
  }

  test("five levels of containers of a model with no ReadWriter fit in the inline limit") {
    crosses(List(List(List(List(List(Plain("x")))))), """[[[[[{"name":"x"}]]]]]""")
    crosses(
      Map("a" -> Map("b" -> Map("c" -> Map("d" -> Map("e" -> Plain("x")))))),
      """{"a":{"b":{"c":{"d":{"e":{"name":"x"}}}}}}"""
    )
  }

  test("None alone takes the instance upickle has for it, so it is null both ways") {
    val serde = summon[Serde[None.type]]
    assertEquals(serde.serialize(None), "null")
    assertEquals(serde.deserialize(bytes("null")), Right(None))
  }

  test("a null where an element of a collection is an Option reads as None") {
    assertEquals(
      summon[Serde[List[Option[Plain]]]].deserialize(bytes("""[null,{"name":"a"}]""")),
      Right(List(None, Some(Plain("a"))))
    )
  }

  test("the names eezo decided fill a model at the top only, never the elements of a collection") {
    val decided = Map("id" -> Id[Any](Id.gen[Entry]().value), "owner" -> Id.gen[Any]())
    assertEquals(
      unfit(summon[Serde[List[Entry]]].deserialize(bytes("""[{"count":1}]"""), decided)),
      "missing keys in dictionary: id, owner at $[0]"
    )
  }
}
