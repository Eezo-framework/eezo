# A request, read whole; a response, as a value

A handler is a function from `Request` to `Response`. This page is about the two shapes: what
you're handed, what you hand back, and the decisions behind both.

## The request

```scala
final case class Request(
    method: Method,
    path: String,
    query: Map[String, Seq[String]],
    headers: Map[String, Seq[String]],
    body: Array[Byte],
    pathParams: Map[String, String],
    session: Session = Session.empty,
    secure: Boolean = false,
    currentUser: Option[String] = None,
    sourceIps: SourceIps = SourceIps.loopback
)
```

A case class, with the body already read. Building one by hand in a test is a constructor
call, and nothing in it is a Jetty type.

**The body is eager and capped.** eezo reads it whole before your handler runs, up to
`maxBodySize` (1 MiB by default, an override on your `Main`). It reads one byte past the cap
and refuses with a 413, because a `Content-Length` the client sent isn't a limit. There's no
stream to drain and no body a handler can forget to close.

**Path parameters are text, read with a type.** `request.param[Id[Book]]("id")` converts the
captured segment, and a value that won't convert is a 400 with the parameter named. `Int`,
`Long`, `UUID`, `String` and `Id[T]` are covered; a `FromPath[A]` instance adds another.

**The form is decoded once, lazily, and multi-valued.** `request.form` reads an
`application/x-www-form-urlencoded` body into a `Map[String, Seq[String]]`, because checkbox
groups and multi-selects produce repeats and a single-valued map would drop them in silence.
Multipart is out of scope today.

## The API request

A handler that takes an `api.Request` instead is an API route: one a program calls, with no
browser session taking part.

```scala
final case class Request(
    method: Method,
    path: String,
    query: Map[String, Seq[String]],
    headers: Map[String, Seq[String]],
    body: Array[Byte],
    pathParams: Map[String, String],
    currentUser: Option[String] = None
)
```

A type of its own rather than a `Request` with an empty session, because the type a handler
takes is the one place a route says what it is, with no declaration elsewhere to forget. What a
browser carries is absent rather than empty: no session, no flash, no form, no CSRF token. The
`Cookie` header is still among the headers as sent, because a header is what a program chose
to send and not something eezo read for it. `request.as[Book]` reads the body through the
model's `Serde` and throws the 400 or the 422 rather than returning them, since there is no
form to render again. `currentUser` is who the guard says sent it, read off the Bearer header
and never off a session. The five routes a model mounts with `derives Api` are API routes too.

## The `_method` override

A browser issues `GET` and `POST` from markup and nothing else, and the derived routes need
`PUT` and `DELETE`. So a form carries a hidden `_method` field, and eezo applies it before
dispatch, which means the route table and every handler see the real verb. A unit test that
builds a `PUT` gets a `PUT`.

The override is narrow:

- It applies to a form-encoded `POST` and nothing else. A `POST` with a JSON body never has its
  verb rewritten by a field or a query parameter.
- It never downgrades to a safe method. Turning a `POST` into a `GET` would lose the body and
  make the request repeatable, and `HEAD` and `OPTIONS` are refused with it because the CSRF
  check skips safe methods and a forged submission naming one would reach a handler unchecked.
- A name eezo doesn't recognise is left alone.

## No attachment bag

Many frameworks give the request a `Map[String, Any]` for middleware to drop things in and
handlers to fish them out. eezo doesn't. A handler that needs something asks for it in its
signature, as a `using` parameter, and the generated route table closes over it. If it isn't
there, the compile fails at the row that needs it, instead of the first request failing with
`sys.error`.

## Three facts eezo writes before you run

**`secure`** is whether the browser used HTTPS: the connection says so, or a proxy that
terminated TLS says so with `X-Forwarded-Proto`. That header is trusted for this one question
and nothing else. A client that forges it only puts `Secure` on its own cookies, and can't take
it off anyone else's, since a TLS connection counts whatever the header says. The answer also
picks the scheme of the origin the live socket compares against, and the same reasoning
holds: a browser can't add headers to a WebSocket upgrade, and a client that can isn't a
browser and carries no victim's cookie. A forger changes the scheme for its own socket only.
When a chain of proxies writes a list of schemes, eezo reads the first one, because that is
the scheme the browser used.

**`currentUser`** is who the guard says is behind the request, as the key the session spells.
It's written by the guard's wrapper on a guarded page, and by the route table's `identify` on
a socket upgrade, in both cases before the code that reads it. It is never taken from a
header, a query parameter, a path parameter or a frame. Those are things a client chooses, and
who is signed in is not.

**`sourceIps`** is where the request comes from, as two IP addresses. `sourceIps.peer` is the
other end of the connection, and no header changes it. Behind a proxy it is the address of the
proxy. `sourceIps.client` is the address eezo takes as the client's, and by default it is equal to
the peer, so behind a proxy it is the same for every user. To change that, the deployment names in
`EEZO_CLIENT_IP_HEADER` the one header in which its proxy writes the address of the client as one
value. eezo then takes the client from that header when the request has exactly one IPv4 or IPv6
address there, and falls back to the peer in every other case. It never resolves a name and never
refuses a request because of the header. The header is trusted fully, so the application must be
reachable only from the proxy; [the configuration reference](../reference/configuration.md#the-client-ip-header)
has the rules.

Don't use the client's address for authorization: `currentUser` answers that question. A WebSocket
upgrade has two addresses of its own, read in the same way from its connection and its headers. A
request you build by hand has `SourceIps.loopback`, `SourceIps.direct(address)` gives it another
address, and `SourceIps.behindProxy(peer, client)` gives it two that differ.

## The response

```scala
final case class Response(
    status: Int,
    headers: Seq[(String, Url | String)],
    body: Body,
    session: Option[Session] = None
)
```

**The status is an `Int`.** `Response.Ok`, `Response.Created` and `Response.Redirect(url)` are
the named constructors, because those are the responses with structure beyond the code.
`Response.Ok(page)` carries a page and its content type, and its overload `Response.Ok(value)`
carries a model through the `Serde` in scope. `Response.Created(value)` carries a model the same
way. `Response.Redirect(url)` carries a `Location`. Everything else goes through
`Response.status(418)`. A framework that can't say 418 is one people work around.

**Headers are an ordered sequence that allows repeats.** Writing wants both, and `Set-Cookie`
is the header that needs both. The request's headers are a map, because reading wants lookup.
A header value can be a `Url`, which is how a `Location` of `Url.Mounted` travels with a mount.

**The body has four cases.** `Body.Html` is a page from the DSL, rendered once on the way out.
`Body.Json` is text a `Serde` wrote, sent as `application/json` unless the response names its
own type. `Body.Bytes` is anything already encoded. `Body.Empty` is a redirect's. A fifth,
streaming, is reserved and absent, because nothing has needed it yet and the renderer already
writes into a builder, so it can arrive without reshaping anything.

**The session is carried as a value.** A handler reads `request.session` and, when it wants a
change kept, returns `response.withSession(amended)`. Signing it needs the secret, which the
handler doesn't have, so the cookie is written once, after dispatch, and only when the session
differs from the one that arrived. A page that only reads the session costs no `Set-Cookie`.

## Why there is no `Response.NotFound`

A 404 is reached by throwing `NotFound(request.path)`, and the request boundary turns it into
the status, a title and the detail: an `application/problem+json` document from an API route,
and outside one a page for a caller that names `text/html` in `Accept` and the document for any
other caller. A `Response.NotFound` constructor would sit one letter from that exception,
return an empty body, and skip that answer. If you want a bare 404 with no body,
`Response.status(404)` says so plainly. [Failures](failures.md) covers the thrown set and what
each boundary does with it.

## A handler on a virtual thread

Every request runs on its own virtual thread. Blocking in a handler is fine: a query, an
outbound HTTP call, a `Thread.sleep`. The thread parks and the carrier moves on. This is why
the API is direct style with no `Future` anywhere, and it's why eezo needs JDK 25. Before JEP
491, a virtual thread that blocked inside a `synchronized` block pinned its carrier, and JDBC
drivers and connection pools are full of `synchronized`. JDK 24 removed the pinning and JDK 25
is the first long-term release that carries the fix.

## Where to go next

The session the request carries and the token every form returns are
[sessions and CSRF](sessions-and-csrf.md). What the boundary does with a thrown refusal is
[failures](failures.md).
