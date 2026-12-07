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
        PrivateKeys.fromPath(Path.of(System.getenv("LW_PRIVATE_KEY_PATH"))));

TokenProvider tokens = ServiceAccountTokenProvider.builder(credentials)
        .scopes("bot")
        .build();

String authorization = tokens.getToken().authorizationHeader(); // "Bearer ..."
```

## License
Apache License 2.0
