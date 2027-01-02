# The guard limits failed logins in the memory of the process

**Status:** accepted

On 2026-09-20 [ticket #186](https://github.com/Eezo-framework/eezo/issues/186) of the Auth map ruled rate limiting out of scope for the login. It gave three reasons: a rate limiter is a general `http` feature, eezo has no cache to count in, and eezo has no proxy header policy. [Issue #435](https://github.com/Eezo-framework/eezo/issues/435) reverses that decision for the password login only.

The three reasons do not hold for the login:

- **A general feature.** A general rate limiter stays out of scope, and the reverse proxy stays the answer for general traffic. The login is different. Each password check costs one bcrypt, so a bounded number of requests has a disproportionate cost.
- **No cache.** The default Window is 60 seconds. The memory of the process is sufficient for a count that is so short.
- **No proxy header policy.** One named header is a small policy, and the login needs no more.

## Decision

The guard has a Login throttling. It limits failed logins, and it bounds the Logins in progress. It is for the password login only, and it is private to `auth`. The count lives in the memory of the process.

The guard counts a client by its Client network, which comes from the Client IP. One declared header gives the Client IP. The variable `EEZO_CLIENT_IP_HEADER`, which issue #435 adds, names that header. With no declared header, the Client IP is the Peer IP.

## Consequences

Each instance has its own count, so the limit is multiplied by the number of instances. A restart sets the count to zero.

The Login throttling does not stop an attacker who has many Client networks, and it does not limit other routes. An operator keeps the limits of the reverse proxy.

`LoginThrottle` is private and has the shape of a seam: the guard gives it an attempt and gets a result. A public interface for the store comes only when a second implementation exists.

[Guards, guarded routes and owned rows](../explanation/guards-and-ownership.md) explains the guard.
