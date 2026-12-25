# lineworks-sdk-java

English | [日本語](README.ja.md) | [한국어](README.ko.md)

> Unofficial Java SDK for the LINE WORKS API 2.0. Not affiliated with or endorsed by LINE WORKS Corp. or NAVER Cloud Corp.

Status: **work in progress** (0.1.0-SNAPSHOT)

NAVER WORKS (the Korean edition of LINE WORKS) uses the same API 2.0 according to the official docs, but it has
not been tested yet. NAVER WORKS for Gov is not supported.

## Modules
- `lineworks-auth` — service account (JWT) authentication with token caching and automatic renewal. No runtime dependencies.
- `lineworks-client` — *planned*
- `lineworks-webhook` — *planned*
- `lineworks-spring-boot-starter` — *planned*

See the [roadmap](docs/ROADMAP.md) for what each version adds.

## Requirements
- Java 17+ (artifacts are compiled for Java 17; CI tests on 17, 21 and 25)
- Building from source also needs JDK 17+
- Modular (JPMS) applications: the jars are automatic modules, which do not pull in `java.net.http`. Add
  `requires java.net.http;` to your `module-info.java` (or run with `--add-modules java.net.http`), otherwise the
  first `LineWorksTokenManager.builder()` call fails with `NoClassDefFoundError: java/net/http/HttpTimeoutException`.
  Classpath applications, including Spring Boot fat jars, need nothing extra.

## Quick look
```java
ServiceAccountCredentials credentials = new ServiceAccountCredentials(
        System.getenv("LW_CLIENT_ID"),
        System.getenv("LW_CLIENT_SECRET"),
        System.getenv("LW_SERVICE_ACCOUNT_ID"),
        Files.readString(Path.of(System.getenv("LW_PRIVATE_KEY_PATH")))); // PKCS#8 PEM from the Developer Console

// Create once and share: it caches the token and renews it before expiry. Thread-safe.
LineWorksTokenManager tokens = LineWorksTokenManager.builder(credentials, Set.of("bot")).build();

AccessToken token = tokens.getToken();
String authorization = token.authorizationHeader(); // "Bearer ..."

// If the API answers 401 for this token, report it so the next getToken() renews it.
tokens.invalidate(token);
```

## License
Apache License 2.0
