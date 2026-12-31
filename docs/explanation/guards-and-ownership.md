# Guards, guarded routes and owned rows

Three questions get mixed up in most frameworks: is somebody there, may they take this action,
and are these rows theirs. eezo keeps them apart, with one type for each. This page is about
those three and the fourth question eezo doesn't answer yet.

## The guard: is somebody there

A `Guard[User]` is one way of signing in, for one user model. You build it from two functions
and a few defaults:

```scala
given guard: Guard[User] = Guard[User](
  find        = id => read(Table[User].findById(id)),
  credentials = email => byEmail(email).map(user => (user.id, user.password)),
  home        = Url.Mounted("/books")
)
```

`find` turns the key in the session into your user. `credentials` turns an email into the key
and the stored password hash. Both are yours, which is what keeps `eezo-auth` off the database
module: the guard never opens a connection or learns that a table exists. It also means the
guard owns the comparison. Your lookup says where the hash is and stops; the verify happens
inside the guard, so the plain text never travels out to be compared.

The guard carries its own three routes, `GET /login`, `POST /login` and `POST /logout`, and
they come along with every declaration that guards a page or a socket. Guard one route and the
page it redirects to is mounted, without you writing a line. The login path is a `Url.Mounted`,
so a guard under `/admin` logs in at `/admin/login`. A declaration that guards only API routes
mounts no login page, because a program is never sent to one.

A sign in lasts a fixed time from the moment it was made, two weeks by default, however active
the user is. It isn't refreshed by use, because a sliding window would cost a `Set-Cookie` on
every page that merely reads the session, and a laptop left in a taxi should stop being a way
in on a known date.

## Guarded: may they take this action

`Guarded[A]` is the declaration, written in a model's companion or a page's, of which routes
need a signed in user. A model says it per role; a page is guarded or public:

```scala
given Guarded[Post]       = User.guard.required
given Guarded[Post]       = User.guard.only(Action.Create, Action.Update, Action.Destroy)
given Guarded[Index.type] = Guarded.public
```

A guarded route's handler runs behind a wrapper that reads the session, finds the user, and
either lets the request through with the user named on it or answers a 303 to the login page.
The refused address is remembered in the session, so signing in lands where the browser was
going. A guarded WebSocket route can't be redirected, so it's refused with a 403 instead. A
guarded API route has no session to read, so the wrapper reads its Bearer header instead, and
refuses with a 401; that is the second door, below.

The actions a declaration names cover a model's pages and its JSON routes alike, since both
sets come from the one `Actions`. `except(Index, Show)` on a model that derives `Resource` and
`Api` leaves the list and the detail open on a page and under `/api`, and guards every write
in both places.

**Silence is an error.** In an application whose build names `eezo-auth`, every route mounted
has to say who may reach it, and a route with no `Guarded` in scope is a compile error naming
the type, raised in the generated route table. The reason is the default you'd get otherwise.
A default of public makes an unguarded route the thing you get by forgetting. A default of
guarded makes every application need a guard. So there's no default, and `Guarded.public` is a
named, visible decision in the companion of the thing it was made about. An application that
never names `eezo-auth` isn't asked, because it has nobody to sign in; a `Guarded` written in
one is still honoured.

## The current user

Inside a handler behind a guarded route, `User.guard.current(request)` is the user. If nobody
is there, it throws an `IllegalStateException`, because the wrapper already sent everyone else
to the login page and reaching the handler anonymous means the route wasn't guarded. That's a
mistake in the route table, and a 500 with a message naming it is the right answer.

The request also carries `currentUser`, the key, as a fact written by the wrapper. A public
page that wants to greet a signed in visitor reads the key through an ownership declaration's
`currentUser`, which answers `None` for an anonymous browser and throws nothing. Nobody is
an ordinary visitor on a public page and a defect on a guarded one, and only the call site
knows which.

## The second door: a program and its token

A program calling an API route has no session and never will: it sends
`Authorization: Bearer <token>` with every request, and the token is one the application
issued to a user, once. The guard is the same guard with a second way in, built from one more
function:

```scala
given guard: Guard[User] = Guard[User](
  find        = id => read(Table[User].findById(id)),
  credentials = email => byEmail(email).map(user => (user.id, user.password)),
  home        = Url.Mounted("/books"),
  tokens      = hash => byToken(hash).map(_.id)
)
```

`tokens` turns a `Token`, the hash of what the program sent, into the user's key or nothing.
The guard hashes the header's value and asks; the plain text is neither stored nor looked up,
for the same reason the password's isn't. A `Token` is an unsalted SHA 256 where a `Password`
is a salted bcrypt, because the two answer different questions. A password is verified against
the one row an email names, so its hash may differ on every write. A token arrives with
nothing beside it, so the only way to its row is to hash it the same way twice and look the
hash up. What makes that safe is how a token is made, not how it is hashed: `Token.gen()`
draws 256 random bits, which nobody picks and nobody can walk.

On a refusal there is no login page to send a program to, so the answer is a 401 with
`WWW-Authenticate: Bearer`, as a problem whose detail says what was missing. A guard built
without `tokens` refuses to wrap an API route at boot, naming the route: no program could ever
be let through, and a route nobody can reach is a mistake worth finding before the first
request.

Issuing is the application's. `Token.gen()` gives the plain text to show once and the hash to
store, in a `Column[Token]` beside the password; listing, revoking and expiring are pages the
application writes. The shop keeps one token per user, so issuing a new one revokes the last.
Inside a handler, `currentUser` is the same key it is on a page, so an owned model is owned
through either door.

## Owned: are these rows theirs

An owned model records who created each row, in an ordinary field, and says which of its
routes are that user's alone:

```scala
case class Post(id: Id[Post], author: Id[User], title: String, body: String)
  derives Table, Form, Resource

object Post {
  given Owned[Post, User] =
    User.guard.required[Post].owning(_.author).except(Action.Index, Action.Show)
}
```

`required` is who has to be signed in. `owning(_.author)` is the field, written as a selector
so the compiler checks it. `except(Index, Show)` is which routes read the whole table: here
everybody reads everybody's posts, and the other five routes read and write the signed in
author's rows alone. A cart would say `.all`, so a cart is invisible to anyone but its owner.
There's no default for this last part, because covering everything makes the blog's index
private and covering nothing makes the declaration do nothing.

Being owned implies being guarded, never the reverse. `Owned` is a subtype of `Guarded`, so a
model writes one declaration, and a covered route that the guard left open is refused when the
table is built.

Three things follow from the declaration, all decided when the route table is assembled:

- **The owner field is on no page.** The form shows no input for it, the index heads no column
  with it, the show page prints no row. The handler fills it from who is signed in on `create`
  and on a covered `update`, so a hand-crafted `POST` carrying `author=<somebody else>` writes
  a post attributed to whoever sent it.
- **Covered routes read through a scope.** A scope is the rows whose owner is the current
  user, as a store of its own. A row outside it is not there: `find` answers nothing,
  `update` and `delete` match nothing, and the derived route answers 404. The owner is in the
  `where` clause of every statement, so there's no read-then-check race.
- **One case answers 403 instead.** When `Show` is public and mounted, saying "that row is
  somebody else's" reveals nothing a `GET` wouldn't, so asking for someone else's edit page is
  a 403. When `Show` is covered, a 403 would turn the key space into a list of which rows
  exist, so it stays a 404.

The show page offers an Edit link and a Delete button only when the viewer owns the row. A
stranger sees the fields and nothing to click.

The same three hold on the model's JSON routes. A covered list answers the caller's rows, a
foreign row is the same 404 or 403, and a `POST` body that names an owner is overwritten with
the user the token names, so a program writes rows as itself and as nobody else.

## Passwords

`Password` is the stored hash: a string that names its own algorithm and cost, bcrypt at
strength 12. It's an opaque type, so a `String` read from a row becomes one through
`Password.stored`, and a `String` typed in a browser becomes one only by being hashed. There's
no third door. `Password.Plain` is the text as typed, alive until it's hashed or verified, with
a `toString` that prints stars so it can't reach a log by interpolation.

A login attempt that gets to the password check costs one bcrypt whether the email exists or not.
On a miss, the guard verifies against a dummy hash and answers false whatever the result, so the
clock can't say which emails have accounts. How many attempts get there is the subject of the next
section.

## Login throttling

The guard limits its login. It counts the failed logins, and it bounds the logins that run at one
time. This is on by default. The counts are in the memory of the process, and all the guards of the
process share them. The numbers on this page are the defaults, and
[the reference](../reference/configuration.md#the-login-throttling) has the variables that change
them.

### Three attackers

- **Guessing on one account.** The attacker tries many passwords for one email. From one Client
  network, eezo stops the guesses at 5 failed logins in one window. From many Client networks, eezo
  only slows them, and the rest is the work of the reverse proxy and of a strong password.
- **Credential stuffing.** The attacker has a list of emails and passwords from another site, and
  tries each pair one time. From one Client network, eezo stops the attempts at 25 failed logins in
  one window. From many Client networks, eezo only slows them, and the rest is the work of the
  reverse proxy.
- **CPU exhaustion.** The attacker sends many logins, because each one costs a bcrypt. From one
  Client network, the failed logins stop at the same limits, and an attempt over a limit costs no
  bcrypt. From many Client networks, eezo only slows the attack: the queue bounds how many bcrypts
  run at one time, but it can stay full. The rest is the work of the reverse proxy.

"Stops" means the written limit in each window and no more. The [accepted limits](#accepted-limits)
say what stays possible.

### The two keys

A failed login counts on two keys:

- The **pair key** is the Client network together with the email, trimmed and in lower case. Its
  limit is 5.
- The **network key** is the Client network alone, whatever the email. Its limit is 25. It is
  higher because an office can be one Client network.

The Client network is the Client IP for IPv4. For IPv6 it is the /64 prefix of the Client IP,
because a usual subscriber has a full /64 and can take a new address for each request.

The Client IP is the Peer IP, the address of the other end of the connection, until you name the
header in which your proxy writes the address of the client. The variable
[`EEZO_CLIENT_IP_HEADER`](../reference/configuration.md#environment) names it. Behind a proxy that
you do not declare in this way, all users have the IP address of the proxy and are one Client
network. eezo trusts the header fully. The application must be reachable only from the proxy, and
the proxy must replace a value that the client sent. If not, each client chooses its own Client IP
and passes the limit.

No key is the email alone. With such a key, anyone who knows your email could close your login from
any place in the world.

Only failures count. A failure is an attempt that the password check rejects, for a wrong password
or for an email with no account. A correct sign in neither adds nor removes a count, so an attacker
cannot use an account of his own to set the counts back to zero. A body that does not decode, such
as an empty password, runs no bcrypt and counts nothing.

The window is fixed at 60 seconds by default. It starts at the first attempt of the key that goes
to the password check, and later attempts do not move it. When it ends, the key starts again from
zero.

### The queue

A bounded number of logins is in progress at one time: the processors less one, at least 1 and at
most 8. The next attempts wait for their turn, and the number of waiting places is bounded too, 16
for each login in progress. An attempt that finds no waiting place is busy. For example, a machine
with one processor has one login in progress and 16 waiting places. If 30 people sign in at the
same moment with the correct password, 17 get in and 13 get the busy response.

An attempt on a key at its limit is limited immediately and takes no waiting place. Each other
attempt needs an admission when its turn comes, before the credentials lookup and the bcrypt. The
admission examines the two keys again and takes a place on each. That place counts to the limit
until the password check ends, so parallel attempts cannot pass a limit together.

### The two responses

A failed login gets a 422 with the login page. An attempt that eezo refuses before the password
check gets one of two other responses:

- **Limited is a 429** with the login page and `Retry-After`, the seconds to the end of the window.
  It is the same for a correct password, because eezo does no credentials lookup and no bcrypt. So
  the response does not tell an attacker that a guess was correct.
- **Busy is a 503** with the login page and no `Retry-After`. It says nothing about the person, who
  exceeded no limit and can try again after some seconds.

### When someone else closes your login

An administrator and a hostile colleague are behind the same NAT, so they are one Client network.
At the start of each window the colleague sends 5 wrong passwords for the administrator's email.
The administrator then gets the 429, also with the correct password. This is what helps and what
does not:

- **A different network lets you in immediately**, but not behind an undeclared proxy, as the last
  point says. From a phone connection the administrator has a different Client network, and the
  colleague closed the login for one Client network only.
- **An open session stays open.** The limit is only on the `POST` of the login, so a person who is
  signed in continues to work.
- **A restart is not a remedy.** It sets the counts to zero, but the colleague sends 5 wrong
  passwords again.
- **Behind an undeclared proxy a different network does not help**, because all clients are one
  Client network. The remedy is `EEZO_CLIENT_IP_HEADER`, under the conditions of
  [the two keys](#the-two-keys). If no header can be declared, the remedy is
  `EEZO_LOGIN_THROTTLING=off`. Its price is a login with no limit on failed logins. It turns off
  the counts and the 429, and only the queue and the 503 stay.

There is no unlock operation. The login opens again when the window ends.

### Accepted limits

eezo accepts these limits of the login throttling. The numbers are correct for the defaults only.

- **A person in your Client network can close your login.** A colleague sends 5 wrong passwords for
  your email, and your correct password does not get in until the window ends.
- **Behind an undeclared proxy, anyone can close the login for all users.** All users are one
  Client network, so 25 failed logins from one person are sufficient.
- **Guessing from many networks on one account is not stopped.** Each new Client network gives the
  attacker 5 more guesses in each window. A strong password and the reverse proxy are the answer.
- **Slow guessing from one Client network stays possible.** An attacker who continues for a full
  day gets 7,200 guesses on one account, or 36,000 pairs of an email and a password.
- **The counts belong to one process.** With three instances an attacker can get three times the
  limit, and a restart or a deploy sets the counts to zero.
- **An attacker with many Client networks can keep the waiting places full.** Honest users then get
  the 503 while the attack continues. The other routes continue to answer, because the number of
  logins in progress is bounded.
- **The number of entries that hold the counts has a maximum**, `EEZO_LOGIN_ENTRIES`. An attacker
  who gets to it with many Client networks and emails removes the oldest entries, and their keys
  start again from zero.
- **The honest users of one NAT share the network key.** On a campus, 25 typing errors in one
  minute close the login for all its people. Such an application can need a higher
  `EEZO_LOGIN_NETWORK_ATTEMPTS`.
- **An IPv6 prefix larger than a /64 is many Client networks.** An attacker with a /48 has 65,536
  of them.
- **Some forms of one email are different pair keys.** eezo does not join dots or a `+tag`. If your
  credentials lookup finds one account for `ada@example.com` and `ada+1@example.com`, each form
  gives 5 more guesses, up to the limit of the network key.
- **A correct sign in costs a bcrypt and counts nothing.** An attacker with an account of his own
  can repeat his sign in, and only the queue bounds the cost.
- **The log line has no email.** When a key gets to its limit, the log names the Client network. An
  operator sees where the failed logins come from, and not which account they are for.
- **In development all requests are one Client network**, your own machine. Your errors on one page
  count together with the ones of a script that you run.

### The logins of a suite

The failed logins of a suite are counted too. They come from loopback, unless the suite gives a
request another address with `SourceIps.direct`. So they are one Client network, and the limits are
5 failed logins for one email and 25 in total in 60 seconds. After that the suite sees a 429 where
it expects a 422 or a redirect. The suite of an application does not test the throttling, which is
the work of eezo's own suites, and eezo gives no way to turn it off in a test.

## What doesn't exist: roles

Authorization by role, whether this user is an admin, is distinct from being known (the guard)
and from owning a row (ownership). No role exists in eezo today. Every signed in user is equal.
When you need one, it's a handwritten check in a handwritten route.

## The bound live page

A live page rendered behind a guarded route remembers the user it was rendered for and admits
one socket, whose upgrade must name the same user. A lapsed sign in names nobody and a browser
signed in as someone else names that account, and both are refused with close code 4403. The
check happens when the socket opens and never again while it stays open; the refusal arrives at
the next reconnect. A page rendered on a public route is unbound, and anyone holding its id
may join.

## Where to go next

The scope a covered route reads through is a store over the database, which is
[the database layer](the-database-layer.md). The bound page is one piece of
[the live layer](the-live-layer.md). The token column, the lookup and the page that issues one
are in [serve a JSON API](../how-to/serve-a-json-api.md).
