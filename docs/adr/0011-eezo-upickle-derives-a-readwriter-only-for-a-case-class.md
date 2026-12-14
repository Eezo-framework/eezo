# eezo-upickle derives a ReadWriter only for a case class and reaches through a container to it

**Status:** accepted, amended for [issue #437](https://github.com/Eezo-framework/eezo/issues/437)

The given `serde` of `eezo-upickle` builds the `Serde` of a model from a `upickle.default.ReadWriter`. It finds that `ReadWriter` with five rules, in this order:

1. It takes the author's own `ReadWriter` when one is in scope, for a model and for a container.
2. For an `Option`, an `Either` or an `Array`, it finds the `ReadWriter` of each element type with the same five rules, then it asks upickle for its own instance of the container.
3. For a case class, it derives one with `macroRW`.
4. For a `scala.collection.Map` and for each other `Iterable`, it does as for an `Option`.
5. Else, it asks for a `ReadWriter` of the type, so the build stops there when none exists.

The case class rule was decided on [issue #309](https://github.com/Eezo-framework/eezo/issues/309) and merged in PR #318. Issue #437 added the containers, and this record was amended in place for it.

The reason for a derivation of a case class only is the error that an author sees. `List` and `Option` have a `Mirror` of their own, as a sealed trait has. A derivation for each type with a `Mirror` accepts a `List` of a model that has no `ReadWriter`, and the error then names `::` or `Some`. So eezo runs `macroRW` on a case class only. For a container, eezo reaches through to the element and lets upickle compose the container. Upickle owns the container shape: the bytes are the bytes that upickle writes when the author declares the `ReadWriter` of the model, and eezo writes no JSON punctuation. When an element cannot be derived, the message of the compiler names the element type, not `::` and not `Some`.

The order of the rules is part of the decision. The author's instance is asked for first at each level, so a `ReadWriter[List[X]]` of the author, or a model that is a `Seq` with a `ReadWriter` of its own, keeps its shape. `Option`, `Either` and `Array` come before any `Mirror`, because `Some`, `Left` and `Right` are case classes: with the `Mirror` first, a `Some`, a `Left` or a `Right` of a model with no `ReadWriter` goes to `macroRW`, and the build then stops on the field that holds the model. The case class comes before `Map` and `Iterable`, so a case class of the application that extends `Iterable` is still an object of its fields and not an array. `Nothing` and `Null` go to rule 5 after rule 1 and before all other rules. Each of them is a subtype of `Option`, so without this the resolver calls itself until the inline limit, and that message names no type. Thus `List()`, whose type is `List[Nothing]`, has a message that names `ReadWriter[Nothing]`, where before issue #437 it named `ReadWriter[List[Nothing]]`. `None`, whose type is `None.type`, gets the instance of upickle through rule 1 and is `null`, as before issue #437. An `Either` with `Nothing` on one side, such as the static type of `Right(x)`, goes to rule 3 and not to rule 2. Upickle has no `ReadWriter[Nothing]` to compose, so before issue #437 such a type got its `ReadWriter` from `macroRW`. It keeps those bytes.

The compiler forces the shape of the code:

* The given is inline, because the author's `ReadWriter`, and the `Mirror` and the `ClassTag` that `macroRW` needs, resolve only where the type of the model is known, as the spike on issue #309 found.
* The resolver matches with `inline erasedValue[A] match`. Without `inline`, the compiler expands each branch and stops at the inline limit.
* The instance of an element must be a real local given. `summonInline` does not see a `using` parameter of an inline method, and it does not see the parameter of a context function.
* That given is a member of a local `object within`, and not a given in a block. `-Wunused:all` runs on the inline method before it is expanded, so it reports a local given in a block as unused, and `-Werror` makes that an error. A line `val _ = g` that exists only for the linter was the other way, and it was rejected. The cost is one small class for each container level at each call site.
* `between` keeps its first instance in its own `object within` and gets the container from a call to `around` in a `val`. So no local object is nested directly in another local object. On Scala 3.9.0 that nesting, from inline code, crashes the compiler with an `AssertionError` in `ExpandPrivate`. A refactor that puts `around` into `between`, and each update of Scala, must run the suites of `eezo-upickle` again.

## Considered options

**Derive each type that has a `Mirror`.** Rejected. `Some`, `Left`, `Right` and `::` are then objects with fields, not the shape that upickle gives a container, and a container of a type that cannot be derived fails with an error about `::` or `Some`, and not about the element.

**Derive a flat case class only, and ask for the `ReadWriter` of a container.** This was the decision before issue #437. Rejected, because `Response.Ok(books)` with a `List[Book]`, `Response.Ok(books.headOption)` and `request.as[List[Book]]` then fail to compile until the model declares a `ReadWriter` that it needs only for the container.

**An overload of `Response.Ok` for a collection.** Rejected. An overload over `Iterable` changes `Ok(Map("a" -> 1))` from an object to an array of pairs. Each overload goes around the author's `ReadWriter[List[X]]` with no warning, a handwritten `Serde[List[X]]` with no `Serde[X]` stops compiling, and a model that is a `Seq` with a `ReadWriter` of its own becomes an array. It does nothing for an `Option`, a `Map`, an `Array`, a nested container or `request.as`.

**An imported `given ReadWriter` for each case class.** Rejected. An imported given is nearer than a companion, so it wins over the author's own `ReadWriter`, and over the instance that upickle has for `Some`.

**Derive a nested model, a field that is a case class with no `ReadWriter`, with an inline walk over the fields.** Rejected for now. Each field before the one to derive costs one level of inline expansion, so the walk stops at the inline limit after about twenty fields, with a message that does not say why. A model that holds itself fails with a message that does not name the model. Nothing is shared between the fields, so the code at each call site grows fast, and the walk needs a public type. A quoted macro can do this with none of these limits, and that is a different piece of work.

**No derivation: a given that is not inline and takes the `ReadWriter` as a using parameter.** Rejected, because each flat model then needs a `derives ReadWriter` clause before an API route can read it.

**Strict numbers, through an upickle `Api` of eezo's own**, which refuses a fraction, a number in quotes and an `Int` past its range. Rejected. The `ReadWriter` of that `Api` is a different type from the `upickle.default.ReadWriter` that an author writes, so the author's own instance stops winning over derivation.

## Consequences

A container of a model with no `ReadWriter` crosses the wire in the shape that upickle gives it. A `List`, a `Seq`, a `Vector`, a `Set` and an `Array` are a JSON array. An `Option` is the model or `null`, so `Response.Ok(None)` answers 200 with the body `null`, and a handler that wants a 404 throws `NotFound`. An `Either` is `[0,x]` or `[1,x]`. A `Map` is a JSON object when upickle writes its key as text, as for a `String` or a number, and an array of pairs for other keys. A `Map[Id[X], V]` is pairs too, because the `ReadWriter` of a key is a `bimap` over `String` and upickle takes no `bimap` for an object key. That is also what upickle writes for a model with a declared `ReadWriter`.

Each field of a derived case class needs a `ReadWriter` of its own, so a model that is a field of another model declares one. The static type `::[X]`, a tuple of a model and an `Iterator` of a model fail to compile as they did before issue #437.

The resolver is expanded at each call site. Each container level adds about one class and 2.4 kB there, and a new `ReadWriter` is built each time the expression runs. A very deep nesting of containers can reach the inline limit of 32, and that message does not name the type.

A JSON number goes into an `Int` or a `Long` as `upickle.default` reads it: a fraction is dropped, a number in quotes is read, and an `Int` past its range wraps. A model that must refuse such a number has a `ReadWriter` of its own.
