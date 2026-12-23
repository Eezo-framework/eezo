# The server

Jetty on virtual threads, what stop does, and what the framework serves without being asked.
This page is about the process your routes run in.

## Jetty, on virtual threads

eezo runs Jetty 12 with a virtual thread pool and no cap on concurrent tasks. Every request
gets a virtual thread, and the pool's default ceiling is turned off because it reintroduces
the queueing virtual threads exist to remove. A handler can block on a query, an outbound
call or a lock, and the carrier thread moves on.

Jetty is the one dependency that provides both an HTTP server and a WebSocket server in one
artifact, with a pool built for virtual threads. Nothing Jetty-shaped
leaves the http module: your handler sees `Request` and `Response`, and the WebSocket
listener sees `WsConn`, which is an opaque wrapper.

HTTP requests, assets and WebSocket connections share a single listener. By default, the
server listens on all network interfaces. The `host` and `port` overrides
on your `Main` control where it listens.

> **Daniel:** the server comparison you ran before settling on Jetty, and what the other
> candidates lost on, belongs here if you want to say it.

## Why JDK 25

A virtual thread that blocks inside a `synchronized` block used to pin its carrier, and JDBC
drivers, connection pools and parts of Jetty itself are full of `synchronized`. Under load
that turns a pool of virtual threads back into a pool of platform threads, with the queueing
that implies. JEP 491 removed the pinning in JDK 24, and JDK 25 is the first long-term release
that carries it. The floor is checked when the build loads, so a wrong JVM fails with a reason
instead of forty lines into a compile.

## Four Jetty defaults, overridden

Each of these is a default the framework measured and calls a defect:

| setting | Jetty's default | eezo |
|---|---|---|
| thread pool | platform threads | virtual threads, no task cap |
| WebSocket idle timeout | 30 seconds | 5 minutes |
| WebSocket text message cap | 64 KiB | 1 MiB, the same as the body cap |
| outgoing frame queue | unbounded | 64 frames |

The last one matters most. An unbounded queue let a single stalled client grow the server's
heap by hundreds of megabytes before anything noticed. With the cap, a send to a client that
stopped reading blocks the page's thread, which is real back-pressure, and times out after
ten seconds, which closes the connection and lets the page's grace window take over.

The body cap and the message cap are the same number, one limit to remember, and
`maxBodySize` on your `Main` sets both.

## Stopping

The server comes down with the JVM. A shutdown hook stops it, and stopping means draining:

1. New requests are refused, and an upgrade that arrives now is refused like any other.
2. Requests in flight get up to three seconds to finish. Open WebSockets are closed with 1001
   as the drain begins, so a live page never holds the stop open.
3. A connection sitting silent is closed after one second in production and a tenth of that in
   dev, where the one client is on the loopback and the browser's idle keep-alive would
   otherwise add a second to every reload.
4. `run` returns, `serve` returns, and whatever wrapped it runs its `finally`. On the umbrella
   that's `withDatabase`, which closes the pool, after the last request has been answered
   and never under one still inside a transaction.

The hook waits up to ten seconds for that unwind. The budget is set against clocks that aren't
eezo's: the dev loop's `destroyForcibly` after ten seconds, and Fly's five-second
`kill_timeout`. Three for the drain leaves the unwind room inside both. A request still
running when the drain ends is cut off and logged.

## What the framework serves

Under `/eezo`, on every eezo server:

- **`/eezo/health`** answers `ok` with a 200. It's answered before the session cookie is read
  and before your table is consulted, so it costs nothing and nothing can shadow it. A health
  check that touched the database would turn a database blip into a restart loop, so this one
  doesn't. `eezo deploy` polls it, and so does Fly.
- **`/eezo/reload`**, the dev server's WebSocket. A 404 in production.
- **`/eezo/live/:page`** and **`/eezo/live.js`**, the live socket and client, when `LiveApp`
  is in. Appended after your table, so they're in the boot listing and not in `eezo routes`.
- **`/eezo/sync`** and **`/eezo/freeze`**, the drift page's actions, only while the drift page
  is being served.

## Logging

eezo logs through the JDK's `System.Logger`. Jetty and HikariCP log through SLF4J, and the
http and db artifacts each bring `slf4j-jdk14` so those lines land in `java.util.logging` too.
One backend, one format on stderr, nothing configured. The loggers are `io.eezo.http`,
`io.eezo.http.access`, `io.eezo.db` and `io.eezo.live`, beside `org.eclipse.jetty` and
`com.zaxxer.hikari`. [Using Logback](../how-to/use-logback.md) is the swap, and it's two build
lines that have to go together.

### The request id

Every request gets an id. eezo keeps the caller's `X-Request-Id` if it's 1 to 128 ASCII letters,
digits, dots, underscores, colons or hyphens, so an id from a load balancer carries through.
Anything else is replaced, since it could forge a log line or bloat it, and a request without one
gets a random UUID.

Every response eezo writes sends the id back in `X-Request-Id`, exactly once, error pages
included: those are what people quote when they report a problem. A handler can't override it,
because the access log line and the line for a server fault name eezo's id, and a different id on
the response would not find them. Jetty's own error page, for a response that can't be sent as
written, carries it too. The line eezo logs for a server fault ends in the
same `request_id=`, so an id quoted from an error page finds the stack trace. The warning Jetty logs
for a 500 of its own doesn't name it; the access line does.

`RequestId.current` gives the id to any code on the request's thread, a query several calls
below a handler included, without passing it down. It lives in a `ScopedValue`, which only the
request's thread sees, and the forks of a `StructuredTaskScope` opened on it. Every other thread
gets `None`, a live page's and one the request starts itself included.

### The access log

Each answered request leaves one line on `io.eezo.http.access`, at `INFO`, once Jetty reports the
exchange complete:

```
method=GET path=/posts/42 route=/posts/:id status=200 bytes=1834 duration_ms=12.031 request_id=3fa85f64-5717-4562-b3fc-2c963f66afa6
```

The line is the log record's message, in logfmt. `java.util.logging`'s default format prints
every record over two lines; this system property keeps each on one, with time, level and logger
in front (quoted for a shell):

```
'-Djava.util.logging.SimpleFormatter.format=%1$tFT%1$tT.%1$tL %4$s %3$s %5$s%6$s%n'
```

With Logback, `%msg%n` prints the message alone.

The fields keep short names. Each maps to an OpenTelemetry semantic convention, for a pipeline
that wants the long ones:

| Field | OpenTelemetry |
|---|---|
| `method` | `http.request.method` |
| `path` | `url.path` |
| `route` | `http.route` |
| `status` | `http.response.status_code` |
| `bytes` | `http.response.body.size` |
| `duration_ms` | `http.server.request.duration` metric, in seconds |
| `request_id` | `http.response.header.x-request-id`, if headers are kept |
| `failure` | `error.type` |

Three of them hold something other than their convention does, so a pipeline that only renames the
fields carries the difference along. `method` is the method the route matched with: `PUT` for a
form that overrides its `POST`, and a method OpenTelemetry doesn't know, such as `BREW`, as it
came. `http.request.method` is the method on the request line, and `_OTHER` for one it doesn't
know, with the original in `http.request.method_original`. `path` is Jetty's canonical form, which
can differ from the path on the request line: `/posts/%34%32` logs as `/posts/42`. `failure` is the
exception's short class name, where `error.type` asks for the full one.

The field names are stable. A new field is added at the end of the line, and the order of the
others never changes.

`route` is the pattern that matched, so lines group by route. A request no route answered has
none: a 404, the health check, or a request refused before routing. The path is Jetty's canonical
form without the query string, where tokens and personal data usually ride: `/posts/%34%32` logs
as `/posts/42`, and `%20` stays escaped. A value with a space, quote or line break is quoted, so a
caller can't forge a line.

The numbers are what Jetty actually sent. `bytes` is the body bytes, so `HEAD`, `204` and `304`
count none, and a response Jetty replaced with its own error page counts that page. `duration_ms`
runs from the request's first byte to the end of the server's write, so a slow client reading a
large page shows in it. A failed write, such as a client leaving mid response, gets `failure=`
with the exception's class name and no `bytes`, because Jetty's count would claim the whole body
went out. Numbers are ASCII digits in every locale.

Sent means written to the connection, not read by the client. After a `413` for a large upload,
Jetty closes the connection with the rest of the body unread. The server's system can then reset
the connection, and a reset can discard the `413` before the client reads it. The line still says
it was sent.

A WebSocket upgrade is logged when its handshake response goes out: `101` with `bytes=0`, or the
refusal, or `failure=` if the client gave up first. The open socket leaves no line.

Every request eezo answers is logged, `GET /eezo/health` and the dev server's included, so a
platform's health checks show up in the log, every 15 seconds per machine on Fly. A request Jetty
rejects before eezo sees it, like a path with a control character, gets Jetty's 400 with no id
and leaves no line.

To turn the log off, set `io.eezo.http.access.level = OFF` in the logging configuration.

## Where to go next

What `eezo build` stages from this process, and how a platform runs it, is
[deployment](deployment.md).
