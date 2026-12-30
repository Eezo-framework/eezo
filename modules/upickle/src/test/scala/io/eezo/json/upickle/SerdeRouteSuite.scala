package io.eezo.json.upickle

import java.net.URI
import java.net.http.{HttpRequest, HttpResponse}

import scala.jdk.CollectionConverters.*

import io.eezo.core.html.Tags.p
import io.eezo.core.internal.Json
import io.eezo.http.*

final case class Basket(product: String, quantity: Int)

class SerdeRouteSuite extends munit.FunSuite with ServerFixtures {

  private val routes: RouteTable = RouteTable(
    Seq(
      Route.handwritten(
        Method.POST,
        "/api/baskets",
        (request: api.Request) => {
          val basket = request.as[Basket]
          Response.Created(basket).withHeader("Location", s"/api/baskets/${basket.product}")
        }
      ),
      Route.handwritten(
        Method.GET,
        "/api/baskets/:product",
        (request: api.Request) => Response.Ok(Basket(request.param[String]("product"), 1))
      ),
      Route.handwritten(
        Method.GET,
        "/api/read",
        (request: api.Request) => {
          val _ = request.as[Basket]
          Response.status(204)
        }
      ),
      Route.handwritten(
        Method.GET,
        "/api/shelves/:size",
        (request: api.Request) =>
          Response.Ok(List.tabulate(request.param[Int]("size"))(at => Basket(s"cup $at", at)))
      ),
      Route.handwritten(
        Method.GET,
        "/api/found/:product",
        (request: api.Request) =>
          Response.Ok(
            Option(request.param[String]("product")).filter(_ != "none").map(Basket(_, 1))
          )
      ),
      Route.handwritten(
        Method.GET,
        "/api/stock",
        (_: api.Request) => Response.Ok(Map("mug" -> Basket("mug", 2), "cup" -> Basket("cup", 3)))
      ),
      Route.handwritten(
        Method.POST,
        "/api/batches",
        (request: api.Request) => Response.Created(request.as[List[Basket]].map(_.quantity).sum)
      ),
      Route.handwritten(
        Method.POST,
        "/api/maybe",
        (request: api.Request) => Response.Ok(request.as[Option[Basket]].fold("none")(_.product))
      ),
      Route.Http(Method.GET, PathPattern.parse("/page"), _ => Response.Ok(p("a page")))
    )
  )

  private def post(port: Int, path: String, body: String): HttpResponse[String] =
    client.send(
      HttpRequest
        .newBuilder(URI.create(s"http://localhost:$port$path"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build(),
      HttpResponse.BodyHandlers.ofString()
    )

  private def contentTypes(response: HttpResponse[String]): Seq[String] =
    response.headers().allValues("Content-Type").asScala.toSeq

  private def problem(response: HttpResponse[String]): Map[String, Json] =
    Json.parse(response.body()) match {
      case Right(Json.Obj(fields)) => fields.toMap
      case other                   => fail(s"not a JSON object: $other in ${response.body()}")
    }

  private def adapterReason(body: String): String =
    summon[api.Serde[Basket]].deserialize(body.getBytes("UTF-8")) match {
      case Left(api.Serde.Failure.Malformed(reason))  => reason
      case Left(api.Serde.Failure.Unfit(reason))      => reason
      case Left(api.Serde.Failure.Mismatched(reason)) => reason
      case Right(value)                               => fail(s"the body read as $value")
    }

  test("a body that is not JSON answers 400 as problem+json, with the adapter's reason") {
    serving(routes) { (_, port) =>
      val response = post(port, "/api/baskets", "not json")
      assertEquals(response.statusCode(), 400)
      assertEquals(contentTypes(response), Seq("application/problem+json"))
      assertEquals(problem(response)("detail"), Json.Str(adapterReason("not json")))
    }
  }

  test("a request with no body that asks for one answers 400, never a 500") {
    serving(routes) { (_, port) =>
      val response = get(port, "/api/read")
      assertEquals(response.statusCode(), 400)
      assertEquals(problem(response)("detail"), Json.Str(adapterReason("")))
    }
  }

  test("JSON that does not fit the model answers 422 Unprocessable Content with the reason") {
    Seq("""{"product":"mug"}""", """{"product":"mug","quantity":"two"}""", "[1,2]").foreach {
      body =>
        serving(routes) { (_, port) =>
          val response = post(port, "/api/baskets", body)
          assertEquals(response.statusCode(), 422, body)
          assertEquals(contentTypes(response), Seq("application/problem+json"))
          assertEquals(problem(response)("title"), Json.Str("Unprocessable Content"))
          assertEquals(problem(response)("detail"), Json.Str(adapterReason(body)))
        }
    }
  }

  test("a body that fits is read, and Created answers 201 with it as JSON and its Location") {
    serving(routes) { (_, port) =>
      val response = post(port, "/api/baskets", """{"product":"mug","quantity":2}""")
      assertEquals(response.statusCode(), 201)
      assertEquals(contentTypes(response), Seq("application/json; charset=utf-8"))
      assertEquals(response.body(), """{"product":"mug","quantity":2}""")
      assertEquals(response.headers().firstValue("Location").orElse(""), "/api/baskets/mug")
    }
  }

  test("Ok with a model answers 200 with its serialized text as JSON") {
    serving(routes) { (_, port) =>
      val response = get(port, "/api/baskets/cup")
      assertEquals(response.statusCode(), 200)
      assertEquals(contentTypes(response), Seq("application/json; charset=utf-8"))
      assertEquals(response.body(), summon[api.Serde[Basket]].serialize(Basket("cup", 1)))
    }
  }

  test("Ok with a list of a model with no ReadWriter answers 200 with the JSON array") {
    serving(routes) { (_, port) =>
      Seq(
        "2" -> """[{"product":"cup 0","quantity":0},{"product":"cup 1","quantity":1}]""",
        "1" -> """[{"product":"cup 0","quantity":0}]""",
        "0" -> "[]"
      ).foreach { (size, array) =>
        val response = get(port, s"/api/shelves/$size")
        assertEquals(response.statusCode(), 200, size)
        assertEquals(contentTypes(response), Seq("application/json; charset=utf-8"))
        assertEquals(response.body(), array)
      }
    }
  }

  test("Ok with an Option of a model answers 200 with the model, or with null when it is None") {
    serving(routes) { (_, port) =>
      val found = get(port, "/api/found/mug")
      assertEquals(found.statusCode(), 200)
      assertEquals(contentTypes(found), Seq("application/json; charset=utf-8"))
      assertEquals(found.body(), """{"product":"mug","quantity":1}""")
      val none = get(port, "/api/found/none")
      assertEquals(none.statusCode(), 200)
      assertEquals(contentTypes(none), Seq("application/json; charset=utf-8"))
      assertEquals(none.body(), "null")
    }
  }

  test("Ok with a Map of a model under text keys answers 200 with a JSON object") {
    serving(routes) { (_, port) =>
      val response = get(port, "/api/stock")
      assertEquals(response.statusCode(), 200)
      assertEquals(contentTypes(response), Seq("application/json; charset=utf-8"))
      assertEquals(
        response.body(),
        """{"mug":{"product":"mug","quantity":2},"cup":{"product":"cup","quantity":3}}"""
      )
    }
  }

  test("a body read as a list of models answers 201, 422 at the element's path, 400 when broken") {
    serving(routes) { (_, port) =>
      val read = post(
        port,
        "/api/batches",
        """[{"product":"mug","quantity":2},{"product":"cup","quantity":3}]"""
      )
      assertEquals(read.statusCode(), 201)
      assertEquals(read.body(), "5")
      Seq(
        """[{"product":"mug","quantity":2},null]""" -> "expected a value got null at $[1]",
        """[{"product":"mug"}]""" -> "missing keys in dictionary: quantity at $[0]"
      ).foreach { (body, reason) =>
        val refused = post(port, "/api/batches", body)
        assertEquals(refused.statusCode(), 422, body)
        assertEquals(contentTypes(refused), Seq("application/problem+json"))
        assertEquals(problem(refused)("detail"), Json.Str(reason))
      }
      val broken = post(port, "/api/batches", "[{")
      assertEquals(broken.statusCode(), 400)
      assertEquals(contentTypes(broken), Seq("application/problem+json"))
    }
  }

  test("a body of null read as an Option of a model is None, and a model is Some") {
    serving(routes) { (_, port) =>
      assertEquals(post(port, "/api/maybe", "null").body(), "\"none\"")
      assertEquals(post(port, "/api/maybe", """{"product":"mug","quantity":2}""").body(), "\"mug\"")
    }
  }

  test("Ok with a page answers HTML with the adapter's given in scope") {
    serving(routes) { (_, port) =>
      val response = get(port, "/page")
      assertEquals(response.statusCode(), 200)
      assertEquals(contentTypes(response), Seq("text/html; charset=utf-8"))
      assertEquals(response.body(), plainly("<p>a page</p>"))
    }
  }
}
