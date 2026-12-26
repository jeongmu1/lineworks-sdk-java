# lineworks-sdk-java

[English](README.md) | [日本語](README.ja.md) | 한국어

> LINE WORKS API 2.0용 비공식 Java SDK입니다. LINE WORKS Corp., 네이버클라우드와는 관련이 없습니다.

상태: **0.0.1** — 지금은 `lineworks-auth`만 배포합니다. 다른 모듈은 개발 중입니다. 변경 내역은 [CHANGELOG](CHANGELOG.md)(영문)에 있습니다.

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

## 설치
Maven Central에서 받을 수 있습니다.

```kotlin
// build.gradle.kts
implementation("io.github.jeongmu1:lineworks-auth:0.0.1")
```

```xml
<dependency>
    <groupId>io.github.jeongmu1</groupId>
    <artifactId>lineworks-auth</artifactId>
    <version>0.0.1</version>
</dependency>
```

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

## 로깅
SDK는 `System.Logger`로 로그를 남깁니다 (로거 이름 `io.github.jeongmu1.lineworks.auth.LineWorksTokenManager`). 로깅 라이브러리에 의존하지 않으므로, 로그를 어디로
보낼지는 사용하는 쪽에서 정하면 됩니다.

- 브리지가 없으면 `java.util.logging`으로 나갑니다. 클래스패스에 `log4j-core`만 있어도 마찬가지이고, Log4j 설정은
  적용되지 않습니다.
- Log4j 2로 보내려면 `org.apache.logging.log4j:log4j-jpl`을 추가해 주세요.
- SLF4J 2.x(Logback 등)로 보내려면 `org.slf4j:slf4j-jdk-platform-logging`을 추가해 주세요.

```kotlin
runtimeOnly("org.apache.logging.log4j:log4j-jpl:<log4j version>")      // Log4j 2
runtimeOnly("org.slf4j:slf4j-jdk-platform-logging:<slf4j version>") // SLF4J 2.x (Logback etc.)
```

Log4j는 설정 파일이 없으면 기본 레벨이 `ERROR`라서 SDK의 경고가 보이지 않습니다.

## 라이선스
Apache License 2.0
