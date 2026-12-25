# lineworks-sdk-java

[English](README.md) | [日本語](README.ja.md) | 한국어

> LINE WORKS API 2.0용 비공식 Java SDK입니다. LINE WORKS Corp., 네이버클라우드와는 관련이 없습니다.

상태: **개발 중** (0.1.0-SNAPSHOT)

네이버웍스(NAVER WORKS)도 공식 문서상으로는 같은 API 2.0을 쓰지만, 아직 실제로 테스트하지는 않았습니다.
공공 네이버웍스(Gov)는 지원하지 않습니다.

## 모듈
- `lineworks-auth` — 서비스 계정(JWT) 인증을 처리합니다. 토큰을 캐시하고 만료 전에 알아서 갱신합니다. 런타임 의존성은 없습니다.
- `lineworks-client` — *예정*
- `lineworks-webhook` — *예정*
- `lineworks-spring-boot-starter` — *예정*

버전별로 어떤 기능이 들어가는지는 [로드맵](docs/ROADMAP.md)(영문)에서 볼 수 있습니다.

## 요구 사항
- Java 17 이상. jar는 Java 17 기준으로 빌드하고, CI에서 17·21·25로 테스트합니다.
- 직접 빌드할 때도 JDK 17 이상이 필요합니다.
- JPMS(`module-info.java`)를 쓰는 경우: 이 jar는 자동 모듈이라 `java.net.http`가 함께 로드되지 않습니다.
  `module-info.java`에 `requires java.net.http;`를 넣거나 `--add-modules java.net.http` 옵션으로 실행해 주세요.
  빠뜨리면 처음 `LineWorksTokenManager.builder()`를 호출할 때
  `NoClassDefFoundError: java/net/http/HttpTimeoutException`이 납니다.
  Spring Boot fat jar처럼 클래스패스로 실행하는 경우에는 신경 쓰지 않아도 됩니다.

## 사용법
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

- `LineWorksTokenManager`는 하나만 만들어서 같이 쓰면 됩니다. 토큰을 캐시해 두었다가 만료되기 전에 갱신하고, 여러 스레드에서 동시에 써도 안전합니다.
- API 호출이 401로 실패하면 그 토큰으로 `invalidate(token)`을 호출해 주세요. 다음 `getToken()`에서 새 토큰을 받아 옵니다.

## 라이선스
Apache License 2.0
