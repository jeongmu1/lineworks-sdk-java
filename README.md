# lineworks-sdk-java

> Unofficial Java SDK for the LINE WORKS API 2.0. Not affiliated with or endorsed by LINE WORKS Corp.

Status: **work in progress** (0.1.0-SNAPSHOT)

## Modules
- `lineworks-auth` — service account (JWT) authentication with token caching and automatic renewal. No runtime dependencies.
- `lineworks-client` — *planned*
- `lineworks-webhook` — *planned*
- `lineworks-spring-boot-starter` — *planned*

## Requirements
- Java 17+ (artifacts are compiled for Java 17; newer runtimes such as 21 work too)
- Building from source also needs JDK 17+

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
