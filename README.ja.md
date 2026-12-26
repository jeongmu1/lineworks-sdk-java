# lineworks-sdk-java

[English](README.md) | 日本語 | [한국어](README.ko.md)

> LINE WORKS API 2.0 向けの非公式 Java SDK です。LINE WORKS 株式会社とは関係ありません。

ステータス: **0.0.1** — 現在は `lineworks-auth` のみ公開しています。ほかのモジュールは開発中です。変更履歴は [CHANGELOG](CHANGELOG.md) (英語) をご覧ください。

## モジュール
- `lineworks-auth` — サービスアカウント (JWT) 認証を担当します。トークンをキャッシュし、期限が切れる前に自動で更新します。ランタイム依存はありません。
- `lineworks-client` — *予定*
- `lineworks-webhook` — *予定*
- `lineworks-spring-boot-starter` — *予定*

各バージョンで追加される機能は[ロードマップ](docs/ROADMAP.md) (英語) をご覧ください。

## 動作環境
- Java 17 以上。jar は Java 17 向けにビルドし、CI では 17・21・25 でテストしています。
- ソースからビルドする場合も JDK 17 以上が必要です。
- JPMS (`module-info.java`) を使う場合: この jar は自動モジュールなので、`java.net.http` は一緒に読み込まれません。
  `module-info.java` に `requires java.net.http;` を書くか、`--add-modules java.net.http` を付けて実行してください。
  忘れると、最初に `LineWorksTokenManager.builder()` を呼んだときに
  `NoClassDefFoundError: java/net/http/HttpTimeoutException` が発生します。
  Spring Boot の fat jar などクラスパスで動かす場合は、何もしなくて大丈夫です。

## インストール
Maven Central から取得できます。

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

## 使い方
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

- `LineWorksTokenManager` は一つだけ作って使い回してください。トークンをキャッシュして期限前に更新します。複数スレッドから同時に呼んでも安全です。
- API 呼び出しが 401 で失敗したら、そのトークンで `invalidate(token)` を呼んでください。次の `getToken()` で新しいトークンを取得します。

## ログ
SDK は `System.Logger` でログを出力します (ロガー名 `io.github.jeongmu1.lineworks.auth.LineWorksTokenManager`)。ロギングライブラリには依存していないので、
出力先は利用側で選んでください。

- ブリッジがない場合は `java.util.logging` に出力されます。クラスパスに `log4j-core` だけがあっても同じで、
  Log4j の設定は適用されません。
- Log4j 2 に出力するには `org.apache.logging.log4j:log4j-jpl` を追加してください。
- SLF4J 2.x (Logback など) に出力するには `org.slf4j:slf4j-jdk-platform-logging` を追加してください。

```kotlin
runtimeOnly("org.apache.logging.log4j:log4j-jpl:<log4j version>")      // Log4j 2
runtimeOnly("org.slf4j:slf4j-jdk-platform-logging:<slf4j version>") // SLF4J 2.x (Logback etc.)
```

Log4j は設定ファイルがないとデフォルトのレベルが `ERROR` になるため、SDK の警告が表示されません。

## ライセンス
Apache License 2.0
