# ADR-0001: Service account (JWT) authentication as a standalone module with no runtime dependencies

- Status: Accepted
- Date: 2026-12-18 (updated 2026-12-25)
- Related: #6

## Context

Calling the LINE WORKS API 2.0 needs an access token. There are two ways to get one:

- **User account OAuth**: a person logs in and gives consent in a browser.
- **Service account (JWT)**: the server signs an RS256 JWT with its private key and sends it to the token endpoint.
  The token comes back right away.

A bot runs on a server by itself, so there is nobody to log in. The parts that are easy to get wrong (token cache,
concurrent callers, renewal after 401) are all in authentication. The SDK must work in Spring projects and without
Spring (plain Java, AWS Lambda and so on), and it must not clash with library versions in the user's project.

Measurements on a personal test tenant showed behavior that the docs do not make clear:

- `expires_in` comes as a string (`"3600"`).
- Getting a new token does not invalidate earlier access tokens (Refresh Token Rotation on).
- With rotation on, a renewal returns a new refresh token, but the earlier refresh token still works.
- A JWT `iat` up to about 300 seconds ahead of the server clock is accepted.
- Every JWT error is `400 invalid_request`; only `error_description` differs.

## Decision

1. **Support service account (JWT) authentication only.** User account OAuth is out of scope for now.
2. **`lineworks-auth` has no runtime dependencies.** HTTP uses `java.net.http.HttpClient`, signing uses
   `java.security`, and JSON uses a small parser inside the module (flat objects only). Java 17 bytecode.
3. **The core does not depend on Spring.** Spring Boot integration belongs to the starter module.
4. **Public types carry a `LineWorks` prefix** (`LineWorksTokenProvider`, `LineWorksTokenManager`), so they do not
   collide with bean names or imports in the user's project.
5. **Renewal uses the refresh token grant first and falls back to a new JWT when it fails.** If a renewal returns a
   new refresh token, it replaces the old one.
6. **The token cache lives in process memory.** A new token does not invalidate earlier access tokens, so several
   servers that each get their own token with a JWT do not break each other. With rotation off, however, renewing
   with a refresh token invalidates the previous access token of that chain, so servers must not share a refresh
   token.
7. **Concurrent callers share one token request.**
8. **Renew before expiry.** The default `margin` is 5 minutes, and a token is treated as unusable from 30 seconds
   before expiry (`safetyMargin`). Both can be changed in the builder.
9. **Read responses leniently.** `expires_in` may be a string or a number. If `scope` is missing, the requested
   scopes are used. If the server's scopes differ from the request, the server's value wins and a warning is logged.
10. **Never leave secrets behind.** The client secret, private key and tokens never appear in `toString()`, logs or
    exception messages.
11. **Report failures with one unchecked exception, `LineWorksAuthException`.** It carries the HTTP status and the
    OAuth `error` code. The status is 0 when there was no response.
12. **Synchronous API only.** An asynchronous API will be added when there is demand.

## Options considered

| Option | Why rejected |
|---|---|
| Jackson plus a JWT library (jjwt, Nimbus) | Can clash with versions in the user's project. Pulls in large dependencies to read one flat JSON object and sign four claims |
| Build on Spring Security OAuth2 Client | Cannot be used without Spring |
| Support user account OAuth | Does not fit a bot that runs alone on a server. Can be added later if needed |
| Renew with a new JWT only | Simpler, but does not use the refresh grant that LINE WORKS provides |

## Consequences

Easier:

- `lineworks-auth` works with any framework as a single dependency and does not clash with other libraries.
- Renewal logic can be tested without HTTP (endpoint interface, injected clock).

Harder:

- JWT signing and JSON parsing are our own code, so the SDK has to follow spec changes itself.
- The JSON parser reads flat objects only, so the client and webhook modules cannot reuse it. Their JSON handling
  is decided separately.
- Two renewal paths (refresh, JWT) mean more state and more tests.
- WebFlux users have to wrap the blocking call for now.
