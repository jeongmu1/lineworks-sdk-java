# Roadmap

Planned features per version. The project is pre-1.0: public APIs may change between minor versions, and
the order below may change too. Progress is tracked in [milestones](https://github.com/jeongmu1/lineworks-sdk-java/milestones).

Each module is released when it is ready. All modules share one version: a new module bumps the minor version,
and bug fixes bump the patch version.

Most LINE WORKS bots send one-way notifications (approvals, alerts, reminders), so the push path comes first and
receiving events comes after it.

## 0.0.1 — first release
- `lineworks-auth` published to Maven Central
- Service account (JWT) authentication: token issue, in-memory cache, renewal with the refresh token before expiry,
  JWT fallback when the refresh token fails
- Bounded token requests when the token endpoint keeps failing (retry backoff)

## 0.1.0 — push client
- `lineworks-client`: send messages to users and channels; text and button templates; a raw JSON escape hatch;
  renew the token on 401 and retry on 429

## 0.2.0 — Spring Boot push
- `lineworks-spring-boot-starter`: auto-configured `BotClient` from `application.yml`

## 0.3.0 — receive events
- `lineworks-webhook`: `X-WORKS-Signature` verification; message, postback and join/leave events as Java types

## 0.4.0 — Spring Boot receive and sample
- `lineworks-spring-boot-starter`: event handler annotations such as `@OnMessage`
- `samples/demo-bot`: Kotlin + Spring Boot sample: a notification bot and an echo bot

## Later
- Asynchronous token retrieval ([#9](https://github.com/jeongmu1/lineworks-sdk-java/issues/9))
- Image, file, carousel and Flex messages
- Rich menus
- User and organization APIs

## Not planned
- Login with user ID and password (only service account authentication is supported)
- Wrapping every LINE WORKS API: the client stays thin, with a raw JSON escape hatch for the rest
