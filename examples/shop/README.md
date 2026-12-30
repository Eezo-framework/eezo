# shop: a small shop with Stripe

| | |
|---|---|
| artifact | `"io.eezo" %% "eezo"`, `"io.eezo" %% "eezo-auth"` and `"io.eezo" %% "eezo-upickle"` |
| entry trait | `io.eezo.EezoApp` |
| layers | database and http |

The shop from the Scala Days talk. Anybody browses the products on `/` and pays for one through
Stripe Checkout; the board at `/board` shows every sale as it is paid; a signed in admin keeps the
catalogue at `/products`. A program reads the same catalogue as JSON at `/api/products`, and writes
to it with an API token the admin issues at `/settings/token`.

`models/Product.scala` says most of that in one line, `derives Table, Form, Resource, Api`: the
table, the form, the seven pages and the five JSON routes. Its one guard declaration,
`User.guard.except(Action.Index, Action.Show)`, covers the pages and the JSON routes alike, so
reading is open to anybody and every write needs a user: a browser by its session, a program by its
API token.

The `Product` model also has `version: Version = Version.initial`. Its form carries the version
in a hidden input. If another edit wins, the page returns 409 with the submitted values and the
latest version; saving again overwrites that latest row only if it has not changed again.

The shop keeps its tables in a Postgres schema named `shop`, so it shares the dev database with the
other examples.

## Run it locally

The shop boots with a Postgres, two Stripe secrets, a session key and port 8080 free. The shop's own
values come from `src/main/resources/application.conf`, and the file feeds each one from a variable:

```hocon
stripe {
  secretKey = ${?STRIPE_SECRET_KEY}
  webhookSecret = ${?STRIPE_WEBHOOK_SECRET}
}

shopUrl = ${?SHOP_URL}

createUser {
  email = ${?SHOP_EMAIL}
  password = ${?SHOP_PASSWORD}
}
```

`shop/ShopConfig.scala` is the case class the file is read into, and `examples/build.sbt` names it
with `eezoConfigClass`. The framework's own values, the database and the session key, stay out of
the file and come from the environment as before. Together they are these variables:

| variable | what it is for | when unset |
|---|---|---|
| `EEZO_DB_URL`, `EEZO_DB_USER`, `EEZO_DB_PASS` | the Postgres the tables live in | `jdbc:postgresql://localhost:5442/eezo`, `postgres`, `postgres`, which is the container below |
| `STRIPE_SECRET_KEY` | `stripe.secretKey`, the test mode key Stripe Checkout sessions are created with | the server refuses to boot |
| `STRIPE_WEBHOOK_SECRET` | `stripe.webhookSecret`, the signing secret the `POST /webhooks/stripe` guard verifies | the server refuses to boot |
| `EEZO_SECRET` | the key the session cookie is signed with, at least 32 bytes | a throwaway key announced at WARNING, so every restart signs the admin out |
| `SHOP_URL` | `shopUrl`, where Stripe sends the buyer back | `http://localhost:8080`, the default `ShopConfig` gives it |
| `SHOP_EMAIL`, `SHOP_PASSWORD` | `createUser.email` and `createUser.password`, the first user | the server boots; `CreateUser` refuses to run |

A refused boot starts nothing. It prints one line for each value it lacks, with the path and the
variable to set, and exits with code 1:

```text
[eezo] stripe.secretKey is missing: set STRIPE_SECRET_KEY, which application.conf names for it
[eezo] stripe.webhookSecret is missing: set STRIPE_WEBHOOK_SECRET, which application.conf names for it
```

`sbt "shop/run config"` lists the variables the file names, and which of them are required and
redacted, without reading a single one.

The port is `EezoApp`'s default, 8080, and `Main.scala` does not override it, so stop whatever else
listens there. Stripe cannot reach localhost on its own: the Stripe CLI forwards test events with
`stripe listen --forward-to localhost:8080/webhooks/stripe` and prints the `whsec_...` secret to
export. The `sbt` commands below run in `examples/`, except the one that publishes eezo locally,
and `--server -batch` on any of them runs it in an sbt of its own, which waits on no prompt and
leaves no sbt server behind.

```bash
docker run -d --name eezo-pg -p 5442:5432 \
  -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=eezo postgres:17   # skip if it already runs
sbt publishLocalForExample      # once, at the repository root
cd examples
sbt "shop/run db migrate --apply"
```

The first user comes next, since there is no sign up page. `CreateUser.scala` reads the whole of
`application.conf` before it runs, as the server does, so it refuses to run until the two Stripe
secrets are set. Export them first. They stay set for the server after it:

```bash
export STRIPE_SECRET_KEY=sk_test_... STRIPE_WEBHOOK_SECRET=whsec_...
SHOP_EMAIL=you@example.com SHOP_PASSWORD='a long password' sbt "shop/runMain CreateUser"
```

`SHOP_EMAIL` and `SHOP_PASSWORD` are set for that one command and are not exported, so the server
never sees them. Keep it that way: the server reads the same file, so a `SHOP_PASSWORD` in its
environment is hashed at every boot for nothing, and one that bcrypt cannot read stops the boot. A
password longer than the 72 bytes bcrypt reads is refused before any user is created, with
`[eezo] createUser.password is longer than the 72 bytes bcrypt reads`.

The server needs the session key as well:

```bash
export EEZO_SECRET=$(openssl rand -base64 32)   # or leave it out and sign in again after a restart
sbt --server -batch shop/run    # http://localhost:8080
```

`sbt --server -batch shop/testFull` runs the shop's own suite against a Postgres of its own, started through Docker.

## Calling the shop from a program

A program gets an API token from the admin, once. Sign in at `/login`, follow "API token" in the
nav to `/settings/token`, and press "Issue a new API token". The reply page shows the token, and it
is the only time anybody sees it: the shop keeps the hash of it on the user's row and nothing else,
so a lost token cannot be shown again, only replaced. Issuing a new one replaces the last, and a
program still sending the old one is refused from then on; that is how a token is revoked.

The button posts a form carrying the CSRF token, like every form the shop serves, so another site
cannot make a signed in admin's browser issue one. Reloading the reply page posts again, which issues
a fresh token and revokes the one just shown.

Reading needs no token. The list is every product, each as its `id`, `name`, `price` and `version`, the
fields of the model:

```bash
curl -i localhost:8080/api/products
```

```text
HTTP/1.1 200 OK
Content-Type: application/json; charset=utf-8

[{"id":"2142e6f5-9771-4959-843e-23e66e78eafd","name":"Mug","price":9,"version":1}]
```

Writing without a token is refused. The 401 carries `WWW-Authenticate: Bearer`, which tells the
program what to send, and a problem detail saying what was missing:

```bash
curl -i -X POST localhost:8080/api/products -d '{"name":"Cap","price":15}'
```

```text
HTTP/1.1 401 Unauthorized
Content-Type: application/problem+json
WWW-Authenticate: Bearer

{
  "type": "about:blank",
  "title": "Unauthorized",
  "status": 401,
  "detail": "this API route needs an API token issued to a user",
  "instance": "/api/products"
}
```

The same call with the token in the `Authorization` header creates the product. The shop chooses its
key, so the body names none, and the answer is the row as stored with its address in `Location`:

```bash
curl -i -X POST localhost:8080/api/products \
  -H "Authorization: Bearer $TOKEN" -d '{"name":"Cap","price":15}'
```

```text
HTTP/1.1 201 Created
Location: /api/products/9466b6d1-145f-42d0-9504-51ef2b66aef0
ETag: "1"
Content-Type: application/json; charset=utf-8

{"id":"9466b6d1-145f-42d0-9504-51ef2b66aef0","name":"Cap","price":15,"version":1}
```

The admin pages read the same rows, so the cap is now in the admin list, which anybody may read.
The reply is the whole page in the shop's layout, title and nav included; the block after the call
is only its main content, spaced out to read:

```bash
curl localhost:8080/products
```

```html
<h1>All products</h1>
<table><thead><tr><th>Name</th><th>Price</th></tr></thead><tbody>
<tr><td><a href="/products/2142e6f5-9771-4959-843e-23e66e78eafd">Mug</a></td><td>9</td></tr>
<tr><td><a href="/products/9466b6d1-145f-42d0-9504-51ef2b66aef0">Cap</a></td><td>15</td></tr>
</tbody></table>
<p><a href="/products/new">New Product</a></p>
```

The other three routes work the same way: `GET /api/products/<id>` reads one product with no token,
and `PUT` and `DELETE` at the same address replace and remove it with one. Orders are not exposed:
there is no `/api/orders`.

A `GET` of one product returns its version in both the body and the `ETag` header. A program can
send that tag with an update:

```bash
curl -i -X PUT localhost:8080/api/products/9466b6d1-145f-42d0-9504-51ef2b66aef0 \
  -H "Authorization: Bearer $TOKEN" -H 'If-Match: "1"' \
  -d '{"name":"Cap","price":16}'
```

The successful response carries version 2 and `ETag: "2"`. Reusing `"1"` returns 409 rather than
overwriting the new edit. The JSON body may carry the version instead of `If-Match`.
