# The request boundary answers a browser with a page and a program with a problem document

**Status:** accepted

The request boundary renders each failure in one of two shapes: eezo's error page, or an RFC 9457 problem document (`application/problem+json`). This extends [ADR 0006](0006-a-failure-travels-to-the-nearest-boundary-that-owns-it.md) the way 0006 extends 0001, and does not supersede it: `Boundary.resolve`, the `problems` hook, the log line and the three boundaries stay as 0006 fixed them. What 0006 left unsaid is which shape a failure gets. It was decided on [issue #409](https://github.com/Eezo-framework/eezo/issues/409), in the comment of 2026-12-15.

The rule has two parts.

* **An API route** answers every failure out of its handler with a problem document, whatever the request says. The route decides the shape, so the boundary reads no header for it and adds no `Vary`. The failure is answered inside the match, in `respond`, because that is the one place that knows the route.
* **Every other failure** gets the page only when the caller names `text/html` in `Accept`, and the problem document in every other case. These failures are the 404 and the 405 from matching, the five refusals `readRequest` raises before matching (`NotImplemented` for an unknown method, `PayloadTooLarge`, and `BadRequest` for a query string or a form body that is not valid percent encoded UTF-8, or for a connection that has no peer IP address), a failure out of a browser route's handler, and a layout that throws. A caller names `text/html` when one item of the `Accept` list, read over every `Accept` field line, is the media range `text/html` after the case is lowered and the spaces are removed, and its `q` parameter is not the number 0. The boundary adds `Vary: Accept` to each of these answers, the page and the problem document alike, because the same URL now has two shapes and a shared cache must not give one to the other.

A browser that navigates or submits a form always names `text/html`, so no person loses the page. A program that sends no `Accept`, or `*/*`, gets JSON it can read. The boundary never answers 406: a caller that names neither shape still gets the problem document, with the status of the failure.

| `Accept` | answer |
|---|---|
| `text/html,application/xhtml+xml,*/*;q=0.8` | the page |
| `text/html` | the page |
| `application/json, text/html` | the page |
| `*/*` | the problem document |
| no header | the problem document |
| `text/*` | the problem document |
| `text/html;q=0` | the problem document |
| `application/json` | the problem document |
| `application/xml` | the problem document, the status unchanged, never 406 |

The two shapes come from one `Resolution`, resolved one time and logged one time. The status, the redaction of a 500 outside dev, the message of a 500 in dev, the result of the `problems` hook, and the `Allow` and `WWW-Authenticate` headers are the same on the page and on the problem document. A problem document gets no layout and no reload client, because both touch only an HTML body. No failure answer writes a session cookie.

The `type` of the problem document stays `about:blank`, and its `title` is the status phrase, as section 4.2.1 of RFC 9457 permits exactly when `type` is `about:blank`. eezo does not mint problem type URIs such as `https://eezo.io/problems/...`, because each URI is a documentation obligation: the URI must resolve to a page that explains the problem.

A refused WebSocket upgrade keeps the page whatever `Accept` says. The creator answers it apart from the HTTP handler, and a socket client reads only the status.

## Considered options

**Match first, then read the request.** Matching first would let the route kind decide the shape of a `PayloadTooLarge` or of a bad query string too. Rejected, because the body size check must run before any route code, and the read must stay the first step of `handle`. The `Accept` header is in the request line and headers, which exist before the read, so the rule needs no change of order.

**The `/api` prefix as evidence of a program.** A path under `/api` would get the problem document. Rejected, because a prefix is a convention of the derived routes and not a fact the server knows: a handwritten API route can live anywhere, and a mount moves the prefix. The directory rule is a separate question, on [issue #459](https://github.com/Eezo-framework/eezo/issues/459).

**The problem document only to a caller that names JSON.** A caller that names `application/json` or `application/problem+json` would get the problem document, and every other caller the page. Rejected, because a program that sends no `Accept`, or `*/*`, which is the default of `curl` and of `fetch`, would then get HTML it cannot read. A browser always names `text/html`, so the test for the browser is the safe one.

## Consequences

Application code that calls a browser route with the default `Accept` of `fetch` (`*/*`) and puts the error body into the page as HTML now gets JSON for a failure. A search found no `fetch` or `XMLHttpRequest` in eezo's modules, examples or site, and a live page uses a WebSocket, so the risk is for application code only. Such code sends `Accept: text/html` to keep the page.

The successful answer does not change: a 2xx or a 3xx from a route, and the health endpoint, get no `Vary` and keep their bytes. Content negotiation stops at the `text/html` test: no `q` weights are compared, no other media type is read, and no `Content-Type` is checked on the way in.

The predicate is `Boundary.isBrowser`, and the choice is made one time per request, at the top of `EezoHandler.handle`, because `readRequest` can fail before an eezo `Request` exists. A malformed `Accept` does not throw: a `q` that is not a number keeps the range, and an empty item names nothing.
