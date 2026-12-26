# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html). Before 1.0, public APIs may change between minor versions.

## [0.0.1] - 2026-12-26

First release. Only `lineworks-auth` is published.

### Added
- `lineworks-auth`: service account (JWT, RS256) authentication for the LINE WORKS API 2.0, with no runtime
  dependencies.
  - `ServiceAccountCredentials` takes the Client ID, Client Secret, Service Account ID and the PKCS#8 PEM private key
    from the Developer Console.
  - `LineWorksTokenManager` caches the access token in memory, renews it with the refresh token before it expires, and
    falls back to a new JWT when the refresh token fails. Concurrent callers share one token request.
  - `invalidate(token)` drops a token the API rejected with 401, so the next `getToken()` gets a new one.
  - Bounded token requests when the token endpoint keeps failing: failures are classified (refresh token problem,
    permanent, transient) and retried with exponential backoff (`retryInterval`, `maxRetryInterval`). Repeated
    `invalidate()` calls are delayed too.
  - Configurable `tokenUri`, `connectTimeout`, `requestTimeout`, `margin`, `safetyMargin`, `retryInterval`,
    `maxRetryInterval` and `httpClient`. Invalid values are rejected by `build()`.
  - Secrets (client secret, private key, tokens) never appear in `toString()`, logs or exception messages.

[0.0.1]: https://github.com/jeongmu1/lineworks-sdk-java/releases/tag/v0.0.1
