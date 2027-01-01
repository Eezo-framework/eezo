# eezo

A Scala 3 web framework where the case class is the source of truth. A model declares what it is,
and eezo derives its HTML form, its routes and, later, its storage from that one declaration.

## Language

### Derivation

**Form**:
A model's HTML presentation and decoding: how its fields become inputs on a page, and how a
submitted body is read back into an instance. It knows nothing about paths, verbs, redirects or
storage, and a model with no key field can still have one.
_Avoid_: view, codec, decoder

**Resource**:
The seven CRUD routes a model mounts: index, new, create, show, edit, update and destroy. It owns
everything a Form refuses to know, the path computed from the class name, the verb of each page,
the store calls, the redirects and the 404 for a missing row, and requires an `id` key because
`create` has to mint one before inserting.
_Avoid_: controller, CRUD, scaffold

**Api**:
The five JSON routes a model mounts for a program, under `/api` and the same plural its Resource
uses: index, show, create, update and destroy. It is to an API route what Resource is to a page:
it reads and writes through the model's Serde, mints the key on create, answers a missing row the
way the pages do, and is guarded and owned by the same declaration as the seven. New and Edit have
no counterpart, since they serve a form and a program builds its own body.
_Avoid_: REST resource, JSON resource, endpoints, API controller

**Action**:
One of the seven route roles a Resource can mount. A model subtracts from the full set in its
companion, and a handwritten route may take over the role it subtracted.
_Avoid_: verb, endpoint, operation

**Parser**:
How text from outside becomes a value of one Scala type, and what a missing text means for it. It
knows nothing of forms or inputs, so a form field and anything else that reads text share one
reading and one message for a value that will not read.
_Avoid_: decoder, reader, codec, converter

**Field**:
How one Scala type reads from and shows as a single form input. A Field is composed over a Parser,
which reads the text and says what an absent submission means, and adds how a browser input spells
that text: its input type, its rendered text and whether a checkbox renders ticked.
_Avoid_: column, property, attribute

**Serde**:
How a model reads from and shows as JSON on an API route, the way Form is how it reads from and
shows as a form: how a request body is read back into an instance, and how an instance is written
into a response. It knows nothing about paths, verbs or storage, and a model with no key field can
still have one. eezo holds only the seam; the JSON library behind it is the application's, chosen
by adding an adapter, and eezo-upickle is the first. A body that is not JSON is refused with a 400,
and JSON that does not fit the model with a 422, each saying what was wrong and where. On a write
the Serde is handed the fields eezo decided, the key it minted or read from the path and the owner
it filled, and puts each over whatever the body said, so a body need name neither.
_Avoid_: codec, encoder, decoder, JSON format, serializer

**Derivations**:
The derivations that mount routes, asked about as one: the routes a model mounts, its Resource's
seven and then its Api's five over one store, and whether it mounts any at all. Only the compiler
can answer, since a type alias or a hand written instance counts as much as a `derives` clause, so
the generated route table asks it once per model and lists none of them, and a derivation eezo
gains changes nothing the generator writes.
_Avoid_: mountables

**Config**:
A case class an application reads from its file, `src/main/resources/application.conf`, through a
Config derived for it. The file is HOCON and is committed with the code. It states a value as a
literal, or it feeds the value from the environment through a substitution, `${?VAR}`, so the
file and not a naming rule says which variable sets which value. An unset variable leaves the
value to the literal written before the substitution, or to the class. A variable under `EEZO_`
is the framework's own, and a file that names one is refused when it is read. So is a file that
states a Redacted field as a literal, since a Redacted reaches the file only through a variable.
Each field is read at its full dotted path through its Parser, or is a Section. A field with a
default takes the default when the file has no value for it, an `Option` field is `None`, and any
other absent field is missing, whatever its Parser says absence means. A read that fails names every
offender at once by its path, and the variables the file names for it, and never the text it found.
When the build names the class, the file is also checked against it at compile time, and boot reads
it before the application starts: a refused read stops the start, and a good one is installed, so a
handler reads the class, or any Section of it, with `Config[A].current`. A suite makes its own value
current for one block with `Config[A].installed(value) { body }`.
_Avoid_: settings, properties, parameters, env vars

**Section**:
A case class nested in a Config, one field of its parent, read from the block of the file under
the field's name. It has a Config of its own, so code that needs only one section reads that
section and not the whole class. Each section type appears once in the tree, because a section is
installed and read by its type. A section has no default and is never optional: its fields have
theirs.
_Avoid_: group, sub config, namespace

**Boot check**:
What boot asks about the framework's own variables after it reads the Config and before the
application starts. It answers with one line for each wrong value, and those lines and the ones of a
refused Config are one refusal. Its one source today is the Login variables, on an application that
serves and has `eezo-auth` on its classpath. A command that starts nothing never asks it.
_Avoid_: validation, preflight, health check

### How Form and Resource relate

Form is what a handler calls. Resource is what writes handlers, and every handler it writes calls
Form. Three shapes follow.

A model that derives only Form is used from handwritten routes: the handler renders the form and
decodes the submission itself, and chooses its own path, verb and outcome. A login form is the
typical case, and it has no key.

A model that derives both mounts seven routes with no handwritten code, each doing exactly what
the handwritten handler above would have done.

A model that derives both and subtracts an Action keeps the remaining routes derived while a
handwritten route serves the subtracted one, still through Form, so the page that emitted the
inputs and the handler that reads them cannot disagree.

Merging the two would break the first shape, since a model with no key cannot mount seven routes,
and would leave the third shape with no Form for the handwritten half to call.

Serde stands to an API route as Form stands to a page. A payload is a model that derives only a
Serde: an API handler reads the body into it and chooses its own path, verb and outcome, as a login
form is a model that derives only Form. An order placed by a program is the typical case, and it
has no key.

Serde is what a handwritten API handler calls. Api is what writes handlers that call Serde, as
Resource writes handlers that call Form, and the same three shapes follow: a payload with a Serde
and no Api, a model whose five are all derived, and a model that subtracts an Action and serves it
from a handwritten file under `app/api/`. A model may derive Resource, Api or both; deriving both
mounts twelve routes over one store, so a row a program creates is a row the pages show.

### Application

**Layer**:
One of the two sides of an application that eezo brings up and takes down for it: the database
layer, which is the connection to the database and the schema commands, and the http layer, which
is the server and the routes. An application declares which layers it has, one or both, and a
derivation belongs to one layer: Table to the database layer, Form, Resource and Api to the http
layer. Deriving for a layer the application does not have is a compile error.
_Avoid_: half, side, edge, backend, runtime

**Layout**:
The one frame every HTML reply comes back in, the derived pages, the login page and the error page
included. A trait with one method, from the request, the lifted title and the content to the
document. An application writes one and names it in Main. A route returns its content with a title
element beside it; the title is lifted out and handed to the layout, which builds the document
around the rest. A route that returns a whole document steps outside it.
_Avoid_: template, shell, envelope, wrapper, master page

### Request

**Source IPs**:
Where a request comes from, as two IP addresses: the Peer IP and the Client IP. A request built by
hand has the loopback address for both.
_Avoid_: remote address, remote IP, real IP

**Peer IP**:
The IP address of the other end of the connection. It is a fact, and no header changes it. Behind a
proxy it is the IP address of the proxy.
_Avoid_: remote address, remote IP, real IP

**Client IP**:
The IP address that eezo takes as the client's. It is always the Peer IP, because eezo reads no
header for it, so behind a proxy it is the same for all users. It is not for authorization: who is
behind a request is the Current user.
_Avoid_: remote address, remote IP, real IP

**Client network**:
What the guard counts a client by. It is the Client IP for IPv4 and the /64 prefix of the Client IP
for IPv6, because a usual IPv6 subscriber has a full /64 and can take a new address for each
request.
_Avoid_: client prefix, subnet, IP range

### Session

**Session**:
What a browser carries between requests: a few named values the application keeps for that one
browser, signed so the browser can hold them but not alter them, and gone when the browser closes.
Who is signed in lives here, and the guard reads it from here.
_Avoid_: server session, session store, session id, state, cookie

**Flash**:
A value kept for exactly the next request and no other, so the page a redirect lands on can say
what the request before it did. Travels inside the session.
_Avoid_: notice, message, toast, alert, one time value

**Secret**:
The one key an application signs its sessions with, set where the application is deployed and
never written in its code. Without one the application runs on a throwaway that lasts as long as
the process, which is right on a laptop and wrong in production.
_Avoid_: secret key base, signing key, app key, salt

**Redacted**:
Text an application must not leak, such as an API key, held so that printing it shows
`Redacted(redacted)` and comparing it takes the same time whatever it holds. The Secret is the one
key a session is signed with and belongs to the framework; a Redacted is any value of the
application's own that must stay out of logs and pages, with no length rule and no fixed variable.
_Avoid_: secret, sensitive string, masked value

### Authentication

**Guard**:
What identifies the user behind a request and what makes routes guarded. On a browser route it
reads the session, turns what it finds there into the application's own user, sends a browser it
cannot identify to the Login page, and carries that page with it. On an API route it reads the
API token instead, and answers a program it cannot identify with a 401 and never a page. One per
user model. eezo-auth ships the password guard, which also knows tokens when the application
hands it a lookup for them. A sign in lasts a fixed time from the moment it was made, however
active the user is; past it the guard no longer knows the browser.
_Avoid_: authenticator, filter, middleware, interceptor, before action, timeout, idle

**Guarded**:
The declaration, made beside a model or a page, of which of its routes require a known user and
refuse otherwise. A model says it per Action; a page is guarded or public. It is the concept a
guard fulfils, and any way of signing in can produce one. The guard behind it identifies by route
kind: the session on a browser route, the Bearer header carrying an API token on an API route, and
never the one in place of the other. In an application that has a guard, every route mounted has
said whether it is guarded; silence is an error.
_Avoid_: protected, secured, authenticated route, policy

**Current user**:
Who the guard says is behind this request. A handler behind a guarded route asks for it and gets
it; outside one, asking when there is nobody is an error, not a redirect. That is the handler's
question; the key an owned route reads to find its scope answers nothing when there is nobody, so
a public page may ask it and be told nobody. eezo turns that nothing into the same error at the
two places that cannot go on without somebody, narrowing a store to its owner's rows and filling
the owner of a new row. A request carries the guard's answer as a fact about itself, and a live
socket's upgrade is a request with a current user like any other; what the session spells is only
a claim until the guard has read it.
_Avoid_: principal, subject, identity, context, session user

**Bound page**:
A live page rendered behind a guarded route. It remembers the current user of the request that
rendered it and admits one socket, whose upgrade must name the same current user; a sign in that
has expired or been replaced names nobody and is refused. A page rendered on a public route is
unbound, whoever the visitor was, and anyone holding its id may join, as before guards existed.
Binding is checked when the socket opens and never again while it stays open.
_Avoid_: page owner, authenticated page, page identity, page session

**Password**:
The stored hash of a user's password, one self describing string that names its own algorithm
and cost, and the only form of a password a model carries or a table stores. As a form input it
hashes on decode and never renders its value, so no handler and no page ever holds or shows the
plain text. Changing a password is a flow of its own, not an edit of the user. A credential is
not another word for it: Credentials is the lookup that answers with one, and the hash itself
goes by this name alone.
_Avoid_: digest, encrypted password, password hash, credential

**Plain password**:
What a login form decodes to: the text as typed, alive only until it is hashed or verified, with
no way to be stored.
_Avoid_: raw password, cleartext, secret

**API token**:
The hash of a secret an application issued once to a program, stored on the user and looked up by
the guard. The program holds the secret and sends it as a Bearer header on an API route; the
guard hashes what arrives and asks the application whose hash it is, so the secret itself is
neither stored nor looked up. Issuing, listing and revoking tokens is the application's own page.
_Avoid_: API key, access token, personal access token, bearer token

**Login page**:
The page a guard carries for signing in, with the sign in form and the sign out route beside it.
It exists because a browser route is guarded: a guard brings it along with every browser page and
socket it wraps, so a refused browser always has somewhere to go. An application whose guarded
routes are all API routes has none, because a program is never sent to a page.
_Avoid_: sign in page, auth page

**Credentials**:
What an application hands the password guard: for an email, that user's key and their Password,
or nothing when no such user exists. The application says where the hash is kept and stops there;
the guard owns the verify, so the plain text never travels out to be compared.
_Avoid_: authenticate, authenticator, user lookup

**Login throttling**:
The limit on failed logins and the bound on the logins that run at one time. An attempt that the
password check rejects is a failure, and it counts on the Pair key and on the Network key. A
correct login changes no count of failures. An attempt over a limit is Limited, and an attempt that
finds no Waiting place is Busy; the two are refused before the password check. It never counts by
the email alone, because then anyone who knows an email could lock its account.
_Avoid_: rate limiter, lockout, login defence, brute force protection

**Login variables**:
The seven `EEZO_LOGIN_*` variables, the only place where a deployment sets the Login throttling: its
six numbers, and the switch `EEZO_LOGIN_THROTTLING`. With the switch at `off` no failure is counted
and no attempt is Limited, but the bound on the Logins in progress and on the Waiting places stays.
They belong to the process and not to a Guard. A wrong value is never replaced by a default.
_Avoid_: login settings, login options, throttling config

**Pair key**:
What the login throttling counts the failures of one person by: the Client network and the email,
trimmed and in lower case. It is kept as a digest and never as text.
_Avoid_: account key, user key, email key

**Network key**:
What the login throttling counts the failures of a whole Client network by, whatever the email. Its
default limit is higher than the one of the pair key, because an office can be one Client network.
_Avoid_: IP key, client key

**Window**:
The fixed time in which the failures of one key are counted. It starts when the entry of the key
opens, at the first admission or at the failure of a login that ends after its entry is gone, and it
does not move. No correct login sets the failures back: they go when the window ends or when the
entry is removed at the maximum, and the next entry of the key counts from zero in a new window.
_Avoid_: period, ban, cool down

**Throttling entry**:
What the login throttling holds for one key: its failures, its logins in progress and the start of
its window. The number of entries has a maximum, and at the maximum the oldest entry that belongs to
neither key of the current attempt is removed.
_Avoid_: record, bucket, counter

**Admission**:
The step that lets an attempt go to its password check. It takes a place on the pair key and on the
network key, both or none, and it comes before the check, so that parallel attempts cannot pass a
limit together.
_Avoid_: permit, reservation

**Login in progress**:
An attempt between its admission and the end of its password check. Until it ends, its place on each
key counts to the limit as a failure does. The number of logins in progress is bounded for the whole
process.
_Avoid_: active login, running login, in flight

**Waiting place**:
A place for an attempt that waits for its turn, because the maximum number of logins is in progress.
The number of waiting places is bounded too.
_Avoid_: queue slot, backlog

**Matched**:
The result of an admitted attempt whose password is correct. It gives back the places of the attempt
and changes no count of failures.
_Avoid_: accepted, authenticated, successful

**Rejected**:
The result of an admitted attempt whose password check fails. It is the only result that counts a
failure. An attempt that is Limited or Busy is refused and not rejected, because nobody checked its
password.
_Avoid_: refused, denied, invalid

**Limited**:
The result of an attempt on a key that is at its limit. It carries the seconds to the end of the
window, and it is the same for a correct password and for a wrong one, since nobody checks it.
_Avoid_: blocked, banned, locked out

**Busy**:
The result of an attempt that finds no waiting place. It says nothing about the person who made it,
who exceeded no limit, and it carries no time.
_Avoid_: overloaded, limited, unavailable

**Busy window**:
The fixed time, as long as a Window, in which the login throttling warns only once that its queue is
full. It starts at the busy result that writes the warning, and the first busy result after its end
starts a new one. It belongs to the whole login throttling and to no key, and it counts nothing.
_Avoid_: busy period, quiet time, cool down

**CSRF token**:
The value a form carries and an unsafe request must return, proving the submission came from a
page this application served to this browser and not from a stranger's. One per session, minted
the first time a browser is seen, verified before any handler runs, on every browser route of
every application whether or not anyone can sign in. An API route has none, because no session
takes part in it.
_Avoid_: authenticity token, anti forgery token, form token, nonce

**API route**:
A route called by a program and not by a browser. No session takes part in it, so it carries no
CSRF token, and who may call it is said by its Guarded like on any other route; a guarded one
knows its caller by the API token it sends and never by a cookie. A page is one in two ways
only: its handwritten handler takes an api.Request rather than a Request, or it is one of the five
a model that derives Api mounts.
_Avoid_: endpoint, webhook route, REST route, stateless route, CSRF exempt route

**Mount**:
The prefix a set of routes is addressed under, and everything that moves with it: the pages, the
redirects between them, and the login page of the guard that protects them. What the servlet world
calls the context root.
_Avoid_: context root, base path, namespace, scope

**Authorization**:
Whether the user holds the role for what they are asking, anywhere in the application. Distinct
from being known (the guard) and from owning a row (ownership). No role exists in eezo today; every
signed in user is equal.
_Avoid_: permission, policy, access control, ACL

**Owner**:
The user a row records as the one who created it, held as that user's key in a field of the model
like any other. Filled once, from the current user, when the row is created, and never taken from a
form.
_Avoid_: creator, user id, foreign key, tenant

**Owned**:
A model that records an owner and says, per Action, which of its routes the owner alone may take.
Being owned requires being guarded, never the reverse. A model is public, guarded or owned.
_Avoid_: scoped model, private model, per user model

**Scope**:
The rows of an owned model that exist for the current user: the ones whose owner they are. What
an owned route reads and writes through, so that a row outside it is simply not there rather than
refused.
_Avoid_: filter, tenant, visibility, where clause

### Development

**Dev loop**:
The build tool's side of developing an application: watching the sources, recompiling on save,
and replacing the running application with a fresh one. A failed compile leaves the previous
application serving.
_Avoid_: hot reload, watch mode, revolver

**Dev console**:
What `eezo dev` draws on the terminal: the dev loop's state, the application's log, the compile
errors, the route table, the schema drift and the Config's variables as panes, and the schema
commands and supplying a value boot refused as keys. A value supplied there lasts for that
session of the console and its row says so; the Session entry is the browser's. One sbt command
of the plugin, so the sbt shell has it too.
_Avoid_: TUI, dashboard, watch mode, REPL

**Dev server**:
The application started in development: the same routes, plus the drift check at boot, the route
listing, and the reload client on every page.
_Avoid_: dev mode, debug server

**Reload**:
The browser's side of the dev loop: the open tab notices the application was replaced and
refreshes itself, showing the new code without a manual refresh. Whole page, no state kept.
_Avoid_: live reload, livereload, HMR, hot module replacement, LiveView

**Reload client**:
The script every dev server page carries: it watches for the application being replaced and asks
the browser to refresh. Present only on the dev server, never in production.
_Avoid_: dev client, livereload script, reload agent

### Failure

**Refusal**:
A failure the caller is expected to handle: the request cannot be honoured and the client or the
caller is at fault, a missing row, a stale CSRF token, a foreign owner, a body too large. A refusal
is raised where it is detected and travels to the nearest boundary that owns it, which answers it
with its status. It never carries that status itself.
_Avoid_: error, exception, fault, HTTP error

**Defect**:
A failure that means the application is built wrong: a guard asked on an unguarded route, a
session too large for a cookie. Nobody handles a defect where it is raised, because the fix is a
code change; it reaches the boundary and is answered as a server fault, while its message, which
names the mistake, goes to the log and reaches the client only in dev. An environment failure, a
database or a socket gone, is answered the same way. A defect found while the application starts,
such as a resource mounted twice, stops the boot instead and reaches no boundary.
_Avoid_: bug, crash, internal error, panic

**Boundary**:
The place a failure changes shape. A boundary owns the failures it names and lets the rest travel
on. The request boundary is last and names everything, so it answers a refusal with its status,
offers anything else to the application's problems hook, and answers what the hook does not cover
as a server fault. It answers a browser, a caller that names text/html in Accept, with a page and
a program with a problem document, and an API route always with a problem document. The
savepoint boundary names only what its caller declares and gives it back as a value, so a
transaction can carry on. The socket boundary answers a mounted
page once the request is gone: a malformed frame as an error frame, a socket opened from the wrong
origin, by the wrong user or for an unknown or taken page by closing it with a 44xx code, a defect
as a generic error frame and a log line, a dead connection by closing.
_Avoid_: handler, catch, error handler, middleware

### Observability

**Request id**:
The id a request is answered under: the caller's `X-Request-Id` if it's safe to keep, a fresh one
otherwise. The response sends it back, and the access log line and the line eezo logs for a 5xx it
answers name it. Code on the request's thread can read it with `RequestId.current`.
_Avoid_: correlation id, trace id, transaction id

**Access log**:
One line per answered request, written once the response is out: method, path, matched route,
status, size, duration and request id. The health check and the dev server are logged too.
_Avoid_: request log, audit log, HTTP log

### Outbound client

**Content**:
Bytes that know their media type: what a request body is once it has been encoded for the wire. An
application never builds one; it gets one from an encoder such as `Http.form` and hands it to
`post`.
_Avoid_: body, payload, entity
