package io.eezo.http

import scala.annotation.implicitNotFound
import scala.compiletime.{constValue, constValueTuple, summonAll}
import scala.deriving.Mirror

import io.eezo.core.Version
import io.eezo.core.html.{Attrs, Html, Url}
import io.eezo.core.html.Tags.*

/** One field, as the view side names it.
  *
  * `name` is the exact Scala label, because that is what the input carries and what `parse` reads
  * back; `label` is humanised for people. This is published rather than internal on purpose: it
  * makes `Form[A]` the single source of a model's presentation vocabulary, so a derived `show` or
  * `index` reads its column headings here rather than from `Table[A].columns`, whose names are
  * snake case and belong to the database side.
  */
final case class FormField(name: String, label: String, inputType: String)

/** One thing wrong with one field. */
final case class FieldError(name: String, message: String)

/** Everything wrong with a submission.
  *
  * List shaped from the first day even though nothing yet produces more than a decode failure and
  * `"is required"`, because validation rules arrive later and a `Map[String, String]` would have to
  * change signature to hold two problems with one field.
  */
final case class FormErrors(errors: Seq[FieldError]) {
  def isEmpty: Boolean              = errors.isEmpty
  def of(name: String): Seq[String] = errors.collect { case e if e.name == name => e.message }
}

object FormErrors {
  val empty: FormErrors = FormErrors(Nil)
}

/** Renders a case class as an HTML form, and reads one back.
  *
  * `Form` emits the **whole** `<form>` element rather than a bag of inputs, because it is the one
  * place that knows both the target verb and the encoding, and so it is the only place that can own
  * the `_method` override. A `Resource` hands it `Method.PUT` without knowing the override exists.
  * The CSRF token is the other reserved input for unsafe forms, and it is a required parameter of
  * [[render]] rather than a default or a given: callers cannot accidentally omit it from a form
  * that needs protection, and the caller already holds it as `request.csrf`.
  *
  * The key is never rendered. A form that carried its own key would either need a placeholder value
  * meaning "not set", which is a real value the server cannot tell from a real one, or a hidden
  * input, which the browser lets the user edit. Instead `parse` takes the key as raw text from the
  * caller: `Id.gen().show` on create, the path parameter on update, decoded through the key field's
  * own `Field` so there is one decoder rather than two.
  */
@implicitNotFound(
  "No Form instance for ${A}.\n" +
    "Add `derives Form` to its declaration:\n" +
    "  case class ${A}(...) derives Form"
)
trait Form[A] {

  /** Declaration order, with the key and version absent. */
  def fields: Seq[FormField]

  /** One record's fields paired with their values, as a `show` page renders them.
    *
    * The values come from each field's [[Field.display]], which is the same [[Field.show]] the
    * inputs use unless the Field gives the pages a text of its own, so a show page and the edit
    * form for the same record cannot disagree about one field's text. The alternative, reading
    * `productElement(i).toString`, prints `Some(3)` for an `Option` field and disagrees on the
    * spot. The key and version are absent, exactly as they are from [[fields]].
    */
  def show(value: A): Seq[(FormField, String)]

  /** The whole `<form>`, including its submit button, the CSRF token and, when the verb needs one,
    * `_method`. A version in `value` or `raw` is rendered as a hidden input.
    *
    * `token` is the request's, `request.csrf` inside a handler and `Csrf.Token.gen()` in a test
    * that renders outside one. It sits after `value` and before the defaulted parameters because it
    * has no default: see the class comment.
    *
    * `raw` is submitted text, winning field by field over `value`. A rejected submission has no `A`
    * to render from, which is why it was rejected, so without `raw` the user gets an empty form
    * back with error messages beside it and their typing gone. `banner` is an optional message
    * rendered above the fields.
    *
    * `action` is a union rather than two overloads because only one alternative of an overloaded
    * method may carry default arguments, and `errors` and `raw` have them. A `String` is a finished
    * address; a [[Url.Mounted]] is one that still travels with `Route.under`.
    */
  def render(
      action: Url | String,
      method: Method,
      value: Option[A],
      token: Csrf.Token,
      errors: FormErrors = FormErrors.empty,
      raw: Map[String, Seq[String]] = Map.empty,
      banner: Option[String] = None
  ): Html

  /** Reads a submission.
    *
    * `key` is the caller's, and is required exactly when the model has a key field. Extra keys in
    * `data` are ignored, which is what lets `_method` and `_csrf` travel in the same body without
    * either being declared here. A missing version becomes [[Version.initial]].
    *
    * @throws BadRequest
    *   if the key or version is present but will not decode.
    * @throws IllegalArgumentException
    *   if the model has a key and the caller supplied none. That is a bug in the caller rather than
    *   bad input, so it is not a `FormErrors`.
    */
  def parse(data: Map[String, Seq[String]], key: Option[String]): Either[FormErrors, A]

  /** The same form with one named field gone from everything a page shows, and still read by
    * [[parse]].
    *
    * That split is the whole of it. An owned model's owner field is filled by the handler from who
    * is signed in, so it must not be an input the browser can edit, a heading on an index or a row
    * on a show page; but the record still has to be built, and building it is `parse`'s job, from a
    * value the caller puts into `data` under this same name. Suppressing it from `parse` too would
    * leave the field with nothing to hold.
    *
    * By name rather than by index, because the caller holds an [[io.eezo.core.OwnerOf]], whose
    * `name` is the model's own field label. A name that names no field changes nothing, which is
    * what a `Form` derived from a `Mirror` can honestly promise: it has no way to know whether the
    * caller meant a field of another model.
    */
  def without(name: String): Form[A]
}

object Form {

  def apply[A](using f: Form[A]): Form[A] = f

  /** The reserved hidden inputs a form carries: `_method` when its verb is one a browser cannot
    * issue, and the CSRF token on every verb dispatch verifies, which is every verb that is not
    * safe. A `GET` form is a search, and its fields go into the address bar: a token there rides
    * into referrers and logs and protects nothing, since a `GET` is never verified.
    *
    * Two places emit them, the `<form>` below and the delete button a derived `show` page renders,
    * since a browser cannot issue `DELETE` from a link either, and one place reads each,
    * [[Request.withMethodOverride]] and [[Csrf.verify]]. Written out twice, a field name would live
    * in three files and each copy would be pinned by its own test, which is how two of them agree
    * and the third drifts.
    */
  private[http] def reserved(method: Method, token: Csrf.Token): Seq[Html] = method match {
    case verb if verb.safe => Nil
    case Method.POST       => Seq(Csrf.hidden(token))
    case other             =>
      Seq(
        input(
          Attrs.tpe   := "hidden",
          Attrs.name  := Request.MethodField,
          Attrs.value := other.toString
        ),
        Csrf.hidden(token)
      )
  }

  /** `inline` only long enough to read the `Mirror`, then straight into [[make]].
    *
    * Returning an anonymous class from an `inline def` duplicates its definition at every call
    * site, which `research/derivation-design.md` §6.3 rules out for exactly this reason. The
    * anonymous class lives in `make`, which is compiled once.
    */
  inline def derived[A](using m: Mirror.ProductOf[A]): Form[A] = {
    val vIdx = Model.versionIndex[A]
    make[A](
      constValue[m.MirroredLabel],
      constValueTuple[m.MirroredElemLabels].toList.map(_.asInstanceOf[String]),
      summonAll[Tuple.Map[m.MirroredElemTypes, Field]].toList.asInstanceOf[List[Field[Any]]],
      values => m.fromProduct(Tuple.fromArray(values)),
      versionIndex = Option.when(vIdx >= 0)(vIdx)
    )
  }

  /** The key is the field literally named `id`, matching what `db`'s `TableMacro` enforces. Located
    * by name and not by type, and optional: `Login(email, password)` has none, forms, and parses.
    */
  private[http] val KeyName = "id"

  /** The one input type whose value never reaches the page.
    *
    * Matched on the input type rather than on the Scala type, because `http` cannot see
    * `io.eezo.auth.Password` and should not: any field that renders as a password box wants the
    * same treatment, whoever wrote it.
    *
    * Both sources are suppressed, not just one. `show` is the obvious half, and for
    * `Field[Password]` it is empty anyway; `raw` is the half that matters, because it is the
    * rejected submission, and echoing it puts the text the user just typed into the HTML of the
    * page that told them it was wrong. Losing the typing is the point here rather than a cost: a
    * password box is retyped, and every browser's password manager refills it.
    */
  private val Password = Field.PasswordInput

  private def make[A](
      modelName: String,
      labels: List[String],
      instances: List[Field[Any]],
      build: Array[Any] => A,
      hidden: Set[String] = Set.empty,
      versionIndex: Option[Int]
  ): Form[A] = {
    val keyIndex = labels.indexOf(KeyName)

    val visible: Seq[(FormField, Int)] =
      labels.zip(instances).zipWithIndex.collect {
        case ((name, field), i) if i != keyIndex && !versionIndex.contains(i) && !hidden(name) =>
          FormField(name, humanise(name), field.inputType) -> i
      }

    new Form[A] {

      def without(name: String): Form[A] =
        make(modelName, labels, instances, build, hidden + name, versionIndex)

      val fields: Seq[FormField] = visible.map(_._1)

      def show(value: A): Seq[(FormField, String)] =
        visible.map { case (f, i) =>
          f -> instances(i).display(value.asInstanceOf[Product].productElement(i))
        }

      private def text(value: A, i: Int): String =
        instances(i).show(value.asInstanceOf[Product].productElement(i))

      /** A rejected submission's text wins over the stored value, as it does for every input. */
      private def ticked(i: Int, submitted: Option[String], value: Option[A]): Boolean =
        submitted match {
          case Some(text) => instances(i).read(text).exists(instances(i).checked)
          case None       =>
            value.exists(v => instances(i).checked(v.asInstanceOf[Product].productElement(i)))
        }

      def render(
          action: Url | String,
          method: Method,
          value: Option[A],
          token: Csrf.Token,
          errors: FormErrors,
          raw: Map[String, Seq[String]],
          banner: Option[String]
      ): Html = {
        val reserved     = Form.reserved(method, token)
        val versionInput = versionIndex.toSeq.flatMap { vIdx =>
          val vName = labels(vIdx)
          raw
            .get(vName)
            .flatMap(_.headOption)
            .orElse(value.map(text(_, vIdx)))
            .map(v => input(Attrs.tpe := "hidden", Attrs.name := vName, Attrs.value := v))
        }

        val rows = visible.map { case (f, i) =>
          val current  = raw.get(f.name).flatMap(_.headOption).orElse(value.map(text(_, i)))
          val messages = errors.of(f.name)

          val control =
            if (f.inputType == "checkbox")
              input(
                Attrs.tpe     := "checkbox",
                Attrs.id      := f.name,
                Attrs.name    := f.name,
                Attrs.checked := ticked(i, raw.get(f.name).flatMap(_.headOption), value)
              )
            else
              input(
                Attrs.tpe   := f.inputType,
                Attrs.id    := f.name,
                Attrs.name  := f.name,
                Attrs.value := (if (f.inputType == Password) "" else current.getOrElse("")),
                instances(i).step.map(Attrs.step := _)
              )

          div(
            label(Attrs.htmlFor := f.name, f.label),
            control,
            messages.map(m => p(Attrs.cls := "error", m))
          )
        }

        form(
          // `Response.asUrl` rather than a match on the union here: a `String` action is a finished
          // address, which is what `Url.Absolute` means, and one place in the package decides that.
          Attrs.action := Response.asUrl(action),
          Attrs.method := (if (method == Method.GET) "get" else "post"),
          reserved,
          versionInput,
          banner.map(m => p(Attrs.cls := "error", m)).toSeq,
          rows,
          button(Attrs.tpe := "submit", "Save")
        )
      }

      def parse(data: Map[String, Seq[String]], key: Option[String]): Either[FormErrors, A] = {
        val values = new Array[Any](labels.size)
        val errors = Seq.newBuilder[FieldError]

        labels.zip(instances).zipWithIndex.foreach { case ((name, field), i) =>
          if (i == keyIndex) {
            val raw = key.getOrElse(
              throw new IllegalArgumentException(
                s"$modelName has a key field `$name`, so parse needs the caller's key: " +
                  "Id.gen().show on create, the path parameter on update."
              )
            )
            field.read(raw) match {
              case Right(v)  => values(i) = v
              case Left(why) => throw BadRequest(s"$name $why")
            }
          } else if (versionIndex.contains(i)) {
            data.get(name).flatMap(_.headOption) match {
              case Some(text) =>
                field.read(text) match {
                  case Right(v)  => values(i) = v
                  case Left(why) => throw BadRequest(s"$name $why")
                }
              case None =>
                values(i) = Version.initial
            }
          } else
            data.get(name).flatMap(_.headOption) match {
              case Some(text) =>
                field.read(text) match {
                  case Right(v)  => values(i) = v
                  case Left(why) => errors += FieldError(name, why)
                }
              case None =>
                field.absent match {
                  case Some(v) => values(i) = v
                  case None    => errors += FieldError(name, "is required")
                }
            }
        }

        val found = errors.result()
        if (found.nonEmpty) Left(FormErrors(found)) else Right(build(values))
      }
    }
  }

  /** `publishedOn` becomes `Published on`. Deliberately dumb, in the same spirit as #110's
    * inflector: no dictionary, no acronym table, and a companion override is the escape hatch when
    * it reads badly.
    */
  private def humanise(name: String): String = {
    val spaced = name
      .foldLeft(new StringBuilder) { (b, ch) =>
        if (ch.isUpper && b.nonEmpty) { val _ = b += ' ' }
        b += ch.toLower
      }
      .toString
    if (spaced.isEmpty) spaced else spaced.head.toUpper +: spaced.tail
  }
}

/** Decoding a request body into a model.
  *
  * A thin extension over [[Form.parse]] and nothing else, so the form's decoder and the request's
  * decoder cannot disagree about what a submission means.
  */
extension (req: Request) {

  /** For a model with no key field. */
  def as[A](using f: Form[A]): Either[FormErrors, A] = f.parse(req.form, None)

  /** For a model with one, where the caller owns the key. */
  def as[A](key: String)(using f: Form[A]): Either[FormErrors, A] = f.parse(req.form, Some(key))
}
