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

Every request is answered under a request id. A caller that sends `X-Request-Id` keeps its own,
which is how an id a load balancer assigned carries on through eezo's log, as long as it's one to
128 letters, digits, dots, underscores, colons or hyphens. Anything else, a line break or a
space for one, could forge a line in the log, so it's replaced, and a request that arrives
without one is given a fresh random UUID. The response hands the id back in `X-Request-Id`, the
error pages included, since an error page is the response someone quotes when they report a
problem. It's always the id the request was answered under, exactly once: a handler that sets
`X-Request-Id` itself is overruled, since the lines already logged for the request name eezo's
id and a response quoting another would point at lines that don't exist. That holds for the
error page Jetty writes itself when a response can't be sent as it is, a handler's
`Content-Length` that disagrees with its body for one: it carries the id too. The line eezo logs for
a server fault ends in the same `request_id=`, so the id someone quotes from an error page finds
the stack trace that explains it.

`RequestId.current` is the id of the request the calling thread is answering, so a handler, a
guard or a query several calls below one can name it in a line of its own without anything
passing it down. It's held in a `ScopedValue` on the request's virtual thread, which means a
thread the request didn't start, a live page's own or one a handler spawned, sees `None`.

### The access log

Each answered request leaves one line on `io.eezo.http.access`, at `INFO`, once Jetty reports the
exchange complete:

```
method=GET path=/posts/42 route=/posts/:id status=200 bytes=1834 duration_ms=12.031 request_id=3fa85f64-5717-4562-b3fc-2c963f66afa6
```

The line is the log record's message, and its fields are `key=value` pairs (logfmt), which log
tools read without a pattern of their own. What gets printed around the message is up to the
logging backend. `java.util.logging`'s default format spreads every record over two lines, the
date and the source on the first and the level ahead of the message on the second, so a log tool
reading the access log needs a format that keeps each record on one line. One system property
on the application's JVM sets it for the whole process, quoted here for a shell:

```
'-Djava.util.logging.SimpleFormatter.format=%1$tFT%1$tT.%1$tL %4$s %3$s %5$s%6$s%n'
```

and every record then reads

```
2026-12-01T19:04:57.925 INFO io.eezo.http.access method=GET path=/posts/42 route=/posts/:id status=200 bytes=1834 duration_ms=12.031 request_id=3fa85f64-5717-4562-b3fc-2c963f66afa6
```

with a stack trace, when there is one, on the lines after. Logback's `%msg%n` pattern prints the
message alone.

`route` is the pattern that answered, so lines group by route however many paths it serves; a
request no route matched has none. The path goes without its query, because the query is where
tokens and personal data most often ride. It's Jetty's canonical path rather than the request's
own spelling: an escaped letter or digit is decoded, so `/posts/%34%32` is logged as `/posts/42`,
while an escape for a character a path can't hold bare, `%20` for a space, stays as it was. A value
that would hold a space, a quote or a line break is quoted and escaped all the same, so a caller
can't forge a line.

The numbers are Jetty's account of what went out, not eezo's plan for it. `status` is the status
sent. `bytes` is the body bytes handed to the connection, so a `HEAD` response, or a `204` or
`304`, counts none. `duration_ms` runs from the arrival of the request's first bytes to the
moment the server's write completed: a large page to a slow client shows in it, because the
server waits for the connection to take the bytes, but the server can't see when the client
finished reading. A write that failed, a client gone mid response for one, adds `failure=` and
the reason's class name, and has no `bytes`: Jetty counts the body before it writes any of it, so
the count on offer would claim the whole page reached a client that left partway, and how much
did isn't known. Every number is in ASCII digits whatever the JVM's locale.

A WebSocket upgrade gets a line once its handshake response is sent: a `101` with `bytes=0` when
it was accepted, the refusal otherwise, and `failure=` for a handshake the client abandoned before
the `101` got out. The socket itself runs on long after and leaves no line.

Two kinds of request leave no line. `GET /eezo/health`, which a platform asks every few seconds
and whose lines would outnumber everyone else's. And every request to the dev server, whose log
is the dev console's pane, which a line for each stylesheet, script and reload socket would
bury. Nor does a request Jetty refuses before eezo is handed it, a path holding a raw control
character or headers past Jetty's limit, since eezo never sees one. Turning the log off is a
level: `io.eezo.http.access.level = OFF` in the logging configuration.

## Where to go next

What `eezo build` stages from this process, and how a platform runs it, is
[deployment](deployment.md).
