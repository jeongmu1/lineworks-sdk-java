# lineworks-sdk-java

[English](README.md) | 日本語 | [한국어](README.ko.md)

> LINE WORKS API 2.0 向けの非公式 Java SDK です。LINE WORKS 株式会社とは関係ありません。

ステータス: **開発中** (0.1.0-SNAPSHOT)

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

## ライセンス
Apache License 2.0
