package io.github.jeongmu1.lineworks.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import spock.lang.Specification

class HttpTokenEndpointSpec extends Specification {

    static final Instant NOW = Instant.parse("2026-12-18T00:00:00Z")
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC)
    static final URI TOKEN_URI = URI.create("http://127.0.0.1:1/token")
    static final Set<String> SCOPES = ["bot"] as Set
    static final Logger JUL_LOGGER = Logger.getLogger(HttpTokenEndpoint.name)
    static final Map DEFAULTS = [
            httpClient    : HttpClient.newHttpClient(),
            tokenUri      : TOKEN_URI,
            credentials   : TestKeys.credentials(),
            requestTimeout: Duration.ofSeconds(5),
            clock         : CLOCK,
    ]

    static final String OK_BODY =
            '{"access_token":"jp1-access","refresh_token":"jp1-refresh","scope":"bot","token_type":"Bearer","expires_in":"3600"}'
    static final String ERROR_BODY =
            '{"error_description":"client_id or client_secret is not valid.","error":"invalid_request","error_uri":"See document on https://developers.worksmobile.com/docs/auth-oauth"}'

    HttpServer server
    Map<String, String> received = [:]
    /** Released in cleanup so a stalled handler from {@link #respondAndStall} lets the server stop. */
    CountDownLatch stalled = new CountDownLatch(1)
    List<String> warnings = []
    Handler warningHandler = new Handler() {
        @Override
        void publish(LogRecord record) {
            if (record.level == Level.WARNING) warnings << new SimpleFormatter().formatMessage(record)
        }

        @Override
        void flush() {}

        @Override
        void close() {}
    }

    def setup() {
        JUL_LOGGER.addHandler(warningHandler)
    }

    def cleanup() {
        JUL_LOGGER.removeHandler(warningHandler)
        stalled.countDown()
        server?.stop(0)
    }

    // Step 1: constructor validation

    def "rejects null #field"(String field) {
        when:
        create([(field): null])

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["httpClient", "tokenUri", "credentials", "requestTimeout", "clock"]
    }

    def "rejects non-positive request timeout (#description)"(Duration timeout, String description) {
        when:
        create([requestTimeout: timeout])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "requestTimeout must be positive"

        where:
        timeout                | description
        Duration.ZERO          | "zero"
        Duration.ofSeconds(-1) | "negative"
    }

    def "rejects a request timeout longer than 10 minutes (#description)"(Duration timeout, String description) {
        when:
        create([requestTimeout: timeout])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "requestTimeout must be at most 10 minutes"

        where:
        timeout                             | description
        Duration.ofMinutes(10).plusNanos(1) | "by one nanosecond"
        Duration.ofMillis(Long.MAX_VALUE)   | "Long.MAX_VALUE milliseconds"
        Duration.ofSeconds(Long.MAX_VALUE)  | "Long.MAX_VALUE seconds"
        ChronoUnit.FOREVER.duration         | "forever"
    }

    def "sends a request with a request timeout of exactly 10 minutes and leaves a shared client usable"() {
        given:
        respond(200, OK_BODY)
        def uri = URI.create("http://127.0.0.1:${server.address.port}/token")
        def shared = HttpClient.newHttpClient()

        when:
        def issued = create([httpClient: shared, tokenUri: uri, requestTimeout: Duration.ofMinutes(10)]).refresh("rt", SCOPES)
        def other = shared.send(HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.ofString("")).build(),
                HttpResponse.BodyHandlers.ofString())

        then:
        issued.token().accessToken() == "jp1-access"
        other.statusCode() == 200
    }

    def "rejects plain http to the non-loopback host #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri must use https unless it points to a loopback host"

        where:
        uri << ["http://example.com/token", "http://10.0.0.1/token", "http://127.example.com/token"]
    }

    def "accepts plain http to the loopback host #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        noExceptionThrown()

        where:
        uri << ["http://localhost:8080/token", "http://LOCALHOST/token", "http://127.0.0.1:1/token",
                "http://[::1]:8080/token"]
    }

    def "rejects uri #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri must be an absolute http or https URI"

        where:
        uri << ["/oauth2/v2.0/token", "ftp://example.com/token", "http:token", "http:///token"]
    }

    def "accepts an https uri"() {
        when:
        create([tokenUri: URI.create("https://auth.worksmobile.com/oauth2/v2.0/token")])

        then:
        noExceptionThrown()
    }

    def "rejects tokenUri with port #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri port must be between 1 and 65535"

        where:
        uri << ["https://example.com:0/token", "https://example.com:65536/token", "https://example.com:99999/token",
                "http://127.0.0.1:0/token"]
    }

    def "accepts tokenUri with port #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        noExceptionThrown()

        where:
        uri << ["https://example.com:1/token", "https://example.com:65535/token", "https://example.com/token",
                "https://example.com:/token"]
    }

    // Step 1b: factory

    def "create posts to the given uri with the credentials' client id and secret"() {
        given:
        respond(200, OK_BODY)
        def uri = URI.create("http://127.0.0.1:${server.address.port}/token")

        when:
        def issued = HttpTokenEndpoint.create(
                TestKeys.credentials(), uri, Duration.ofSeconds(5), Duration.ofSeconds(5), CLOCK).refresh("rt", SCOPES)

        then:
        form(received.body).client_id == "client-id"
        form(received.body).client_secret == "client-secret"
        issued.token().accessToken() == "jp1-access"
    }

    def "withHttpClient rejects a client that follows redirects (#redirect)"(HttpClient.Redirect redirect) {
        given:
        def httpClient = HttpClient.newBuilder().followRedirects(redirect).build()

        when:
        HttpTokenEndpoint.withHttpClient(TestKeys.credentials(), TOKEN_URI, httpClient, Duration.ofSeconds(5), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "httpClient must not follow redirects: a redirect would resend the client secret and tokens"

        where:
        redirect << [HttpClient.Redirect.NORMAL, HttpClient.Redirect.ALWAYS]
    }

    def "withHttpClient accepts a client that never follows redirects"() {
        given:
        def httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

        when:
        HttpTokenEndpoint.withHttpClient(TestKeys.credentials(), TOKEN_URI, httpClient, Duration.ofSeconds(5), CLOCK)

        then:
        noExceptionThrown()
    }

    def "withHttpClient rejects a client whose connect timeout is longer than 10 minutes (#description)"(
            Duration timeout, String description) {
        given:
        def httpClient = HttpClient.newBuilder().connectTimeout(timeout).build()

        when:
        HttpTokenEndpoint.withHttpClient(TestKeys.credentials(), TOKEN_URI, httpClient, Duration.ofSeconds(5), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "httpClient connect timeout must be at most 10 minutes"

        where:
        timeout                             | description
        Duration.ofMinutes(10).plusNanos(1) | "by one nanosecond"
        Duration.ofSeconds(Long.MAX_VALUE)  | "Long.MAX_VALUE seconds"
        ChronoUnit.FOREVER.duration         | "forever"
    }

    def "withHttpClient accepts a client #description"(HttpClient httpClient, String description) {
        when:
        HttpTokenEndpoint.withHttpClient(TestKeys.credentials(), TOKEN_URI, httpClient, Duration.ofSeconds(5), CLOCK)

        then:
        noExceptionThrown()

        where:
        httpClient                                                             | description
        HttpClient.newHttpClient()                                             | "without a connect timeout"
        HttpClient.newBuilder().connectTimeout(Duration.ofMinutes(10)).build() | "with a connect timeout of exactly 10 minutes"
    }

    def "create rejects null #field"(String field) {
        given:
        def args = [credentials   : TestKeys.credentials(), tokenUri: TOKEN_URI,
                    connectTimeout: Duration.ofSeconds(5), requestTimeout: Duration.ofSeconds(5)]
        args[field] = null

        when:
        HttpTokenEndpoint.create(args.credentials, args.tokenUri, args.connectTimeout, args.requestTimeout, CLOCK)

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["credentials", "tokenUri", "connectTimeout", "requestTimeout"]
    }

    def "create rejects non-positive connect timeout (#description)"(Duration timeout, String description) {
        when:
        HttpTokenEndpoint.create(TestKeys.credentials(), TOKEN_URI, timeout, Duration.ofSeconds(5), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "connectTimeout must be positive"

        where:
        timeout                | description
        Duration.ZERO          | "zero"
        Duration.ofSeconds(-1) | "negative"
    }

    def "create rejects a connect timeout longer than 10 minutes (#description)"(Duration timeout, String description) {
        when:
        HttpTokenEndpoint.create(TestKeys.credentials(), TOKEN_URI, timeout, Duration.ofSeconds(5), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "connectTimeout must be at most 10 minutes"

        where:
        timeout                             | description
        Duration.ofMinutes(10).plusNanos(1) | "by one nanosecond"
        Duration.ofSeconds(Long.MAX_VALUE)  | "Long.MAX_VALUE seconds"
        ChronoUnit.FOREVER.duration         | "forever"
    }

    def "create sends a request with a connect timeout of exactly 10 minutes"() {
        given:
        respond(200, OK_BODY)
        def uri = URI.create("http://127.0.0.1:${server.address.port}/token")

        when:
        def issued = HttpTokenEndpoint.create(
                TestKeys.credentials(), uri, Duration.ofMinutes(10), Duration.ofSeconds(5), CLOCK).refresh("rt", SCOPES)

        then:
        issued.token().accessToken() == "jp1-access"
    }

    // Step 2: request

    def "issue posts the jwt-bearer form"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().issue("signed-jwt", ["bot", "bot.read"] as LinkedHashSet)

        then:
        received.method == "POST"
        form(received.body) == [
                assertion    : "signed-jwt",
                grant_type   : "urn:ietf:params:oauth:grant-type:jwt-bearer",
                client_id    : "client-id",
                client_secret: "client-secret",
                scope        : "bot bot.read",
        ]
    }

    def "refresh posts the refresh_token form"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().refresh("old-refresh-token", SCOPES)

        then:
        received.method == "POST"
        form(received.body) == [
                refresh_token: "old-refresh-token",
                grant_type   : "refresh_token",
                client_id    : "client-id",
                client_secret: "client-secret",
        ]
    }

    def "sends form content type"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        received.contentType == "application/x-www-form-urlencoded"
    }

    def "url-encodes form values"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().issue("a+b=c&d e", ["bot"] as Set)

        then:
        !received.body.contains("a+b=c&d e")
        form(received.body).assertion == "a+b=c&d e"
    }

    // Step 3: success response

    def "parses the real token response"() {
        given:
        respond(200, OK_BODY)

        when:
        def issued = endpoint().issue("jwt", ["bot"] as Set)

        then:
        issued.token().accessToken() == "jp1-access"
        issued.refreshToken() == "jp1-refresh"
        issued.token().scopes() == ["bot"] as Set
        issued.token().expiresAt() == NOW.plusSeconds(3600)
    }

    def "accepts expires_in as #description"(String expiresIn, String description) {
        given:
        respond(200, '{"access_token":"at","expires_in":' + expiresIn + '}')

        expect:
        endpoint().refresh("rt", SCOPES).token().expiresAt() == NOW.plusSeconds(3600)

        where:
        expiresIn | description
        '"3600"'  | "string"
        '3600'    | "number"
    }

    def "#call rejects a token that expired #description"(String call, long elapsed, String description) {
        given: "expires_in of 1 second, and a clock that moves forward while the server handles the request"
        def now = new AtomicReference<Instant>(NOW)
        def clock = new Clock() {
            @Override ZoneId getZone() { ZoneOffset.UTC }
            @Override Clock withZone(ZoneId zone) { this }
            @Override Instant instant() { now.get() }
        }
        respond(200, '{"access_token":"at","scope":"bot","expires_in":"1"}', Duration.ZERO) {
            now.set(NOW.plusSeconds(elapsed))
        }

        when:
        exchange(create(tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), clock: clock), call, SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 200
        e.message == "Malformed token response (HTTP 200): token expired before the response was read"

        where:
        call      | elapsed | description
        "issue"   | 1       | "exactly when the response arrived"
        "issue"   | 2       | "before the response arrived"
        "refresh" | 1       | "exactly when the response arrived"
        "refresh" | 2       | "before the response arrived"
    }

    def "#call counts the expiry from when the request is sent, not from when the response arrives"(String call) {
        given: "a clock that moves 5 seconds forward while the server handles the request"
        def now = new AtomicReference<Instant>(NOW)
        def clock = new Clock() {
            @Override ZoneId getZone() { ZoneOffset.UTC }
            @Override Clock withZone(ZoneId zone) { this }
            @Override Instant instant() { now.get() }
        }
        respond(200, OK_BODY, Duration.ZERO) { now.set(NOW.plusSeconds(5)) }

        when:
        def issued = exchange(
                create(tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), clock: clock), call, SCOPES)

        then:
        issued.token().expiresAt() == NOW.plusSeconds(3600)

        where:
        call << ["issue", "refresh"]
    }

    def "refresh token is null when the response #description"(String refreshToken, String description) {
        given:
        def field = refreshToken == null ? '' : ',"refresh_token":' + refreshToken
        respond(200, '{"access_token":"at","scope":"bot","expires_in":"3600"' + field + '}')

        expect:
        endpoint().refresh("rt", SCOPES).refreshToken() == null

        where:
        refreshToken | description
        null         | "omits it"
        '""'         | "sends it empty"
        '"  "'       | "sends it blank"
        '"\\uFEFF"'   | "sends only a BOM"
        '"\\u00A0 "'  | "sends only a no-break space"
        '123'        | "sends a non-string"
    }

    def "issue sends the scopes in sorted order"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().issue("jwt", ["user", "bot", "bot.read"] as LinkedHashSet)

        then:
        form(received.body).scope == "bot bot.read user"
    }

    def "splits a granted scope on any whitespace (#description)"(String scope, String description) {
        given:
        respond(200, OK_BODY.replace('"scope":"bot"', '"scope":"' + scope + '"'))

        when:
        def issued = endpoint().issue("jwt", ["bot", "user"] as Set)

        then:
        issued.token().scopes() == ["bot", "user"] as Set
        warnings.empty

        where:
        scope                | description
        "bot\\u3000user"     | "ideographic space"
        "bot\\u00A0user"     | "no-break space"
        " bot\\t\\tuser\\n" | "tabs and a newline"
    }

    def "splits a space-separated scope"() {
        given:
        respond(200, '{"access_token":"at","scope":"bot  bot.read","expires_in":"3600"}')

        expect:
        endpoint().refresh("rt", SCOPES).token().scopes() == ["bot", "bot.read"] as Set
    }

    def "#call uses the requested scopes without a warning when the response #description"(
            String call, String scope, String description) {
        given:
        def field = scope == null ? '' : ',"scope":' + scope
        respond(200, '{"access_token":"at","expires_in":"3600"' + field + '}')
        def requested = ["bot", "user.read"] as Set

        when:
        def issued = exchange(endpoint(), call, requested)

        then:
        issued.token().scopes() == requested
        warnings.isEmpty()

        where:
        call      | scope  | description
        "issue"   | null   | "omits scope"
        "issue"   | '""'   | "sends an empty scope"
        "issue"   | '"  "' | "sends a blank scope"
        "issue"   | '"\\uFEFF\\u00A0"' | "sends a BOM and a no-break space as scope"
        "issue"   | '123'  | "sends a non-string scope"
        "refresh" | null   | "omits scope"
        "refresh" | '""'   | "sends an empty scope"
        "refresh" | '"  "' | "sends a blank scope"
        "refresh" | '"\\uFEFF\\u00A0"' | "sends a BOM and a no-break space as scope"
        "refresh" | '123'  | "sends a non-string scope"
    }

    def "#call keeps the granted scopes without logging when they differ from the expected ones"(String call) {
        given: "the token manager compares the scopes and warns once it has released its lock"
        respond(200, '{"access_token":"at","expires_in":"3600","scope":"bot user.read"}')

        when:
        def issued = exchange(endpoint(), call, ["bot"] as Set)

        then:
        issued.token().scopes() == ["bot", "user.read"] as Set
        warnings.isEmpty()

        where:
        call << ["issue", "refresh"]
    }

    def "#call rejects null scopes"(String call) {
        when:
        exchange(create(), call, null)

        then:
        def e = thrown(NullPointerException)
        e.message == "scopes must not be null"

        where:
        call << ["issue", "refresh"]
    }

    def "rejects a 2xx response that is #description"(String body, String reason, String description) {
        given:
        respond(200, body)

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 200
        e.error == null
        e.message == "Malformed token response (HTTP 200): " + reason
        !e.message.contains("secret-at")
        !e.message.contains("secret-rt")
        e.cause == null

        where:
        body                                            | reason                      | description
        'not json'                                      | "body is not a JSON object" | "not JSON"
        '{"expires_in":"3600"}'                         | "missing access_token"      | "missing access_token"
        '{"access_token":"","expires_in":"3600"}'       | "missing access_token"      | "blank access_token"
        '{"access_token":"\\uFEFF","expires_in":"3600"}' | "missing access_token"    | "BOM-only access_token"
        '{"access_token":"\\u00A0\\u3000","expires_in":"3600"}' | "missing access_token" | "Unicode-space-only access_token"
        '{"access_token":"secret-at"}'                  | "missing expires_in"        | "missing expires_in"
        '{"access_token":"secret-at","expires_in":"x"}' | "invalid expires_in"        | "non-numeric expires_in"
        '{"access_token":"secret-at","expires_in":0}'   | "invalid expires_in"        | "zero expires_in"
        '{"access_token":"secret-at","expires_in":9223372036854775807}' | "invalid expires_in" | "overflowing expires_in"
        '{"access_token":"secret-at","expires_in":32000000000000000}'   | "invalid expires_in" | "expires_in past Instant.MAX"
        '{"access_token":"secret-at\\r\\n","expires_in":"3600"}'        | "access_token contains control characters" | "CR LF in access_token"
        '{"access_token":"secret\\nat","expires_in":"3600"}'            | "access_token contains control characters" | "LF inside access_token"
        '{"access_token":"secret-at\\u0000","expires_in":"3600"}'       | "access_token contains control characters" | "NUL in access_token"
        '{"access_token":"secret-at\\u007F","expires_in":"3600"}'       | "access_token contains control characters" | "DEL in access_token"
        '{"access_token":"ok","refresh_token":"secret-rt\\r\\n","expires_in":"3600"}' | "refresh_token contains control characters" | "CR LF in refresh_token"
        '{"access_token":"ok","refresh_token":"secret-rt\\u0085","expires_in":"3600"}'  | "refresh_token contains control characters" | "C1 control in refresh_token"
    }

    // Step 4: error response

    def "maps the real error response"() {
        given:
        respond(400, ERROR_BODY)

        when:
        endpoint().issue("jwt", ["bot"] as Set)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 400
        e.error == "invalid_request"
        e.message == "Token request failed with HTTP 400: invalid_request (client_id or client_secret is not valid.)"
    }

    def "maps an error body in the API format (code and description)"() {
        given: "the body the LINE WORKS API gateway sends, which has no OAuth error fields"
        respond(429, '{"code":"TOO_MANY_REQUESTS","description":"Too many requests."}')

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 429
        e.error == "TOO_MANY_REQUESTS"
        e.message == "Token request failed with HTTP 429: TOO_MANY_REQUESTS (Too many requests.)"
    }

    def "uses only the OAuth fields when the error body also has #description"(String body, String description) {
        given:
        respond(400, body)

        when:
        endpoint().issue("jwt", SCOPES)

        then: "the two formats are not mixed: an OAuth error never takes the API description"
        def e = thrown(LineWorksAuthException)
        e.error == "invalid_request"
        e.message == expected

        where:
        body                                                                                      | description            || expected
        '{"error":"invalid_request","error_description":"oauth text","code":"C","description":"api text"}' | "code and description" || "Token request failed with HTTP 400: invalid_request (oauth text)"
        '{"error":"invalid_request","description":"api text"}'                                    | "only description"     || "Token request failed with HTTP 400: invalid_request"
    }

    def "maps only the code when the API error body #description"(String body, String description) {
        given:
        respond(403, body)

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.error == "FORBIDDEN"
        e.message == "Token request failed with HTTP 403: FORBIDDEN"

        where:
        body                                                  | description
        '{"code":"FORBIDDEN"}'                                | "has no description"
        '{"code":"FORBIDDEN","error_description":"oauth text"}' | "has the OAuth description instead"
        '{"code":"FORBIDDEN","description":1}'                | "has a description that is not a string"
    }

    def "ignores a code that is not a string"() {
        given:
        respond(429, '{"code":429,"description":"Too many requests."}')

        when:
        endpoint().refresh("rt", SCOPES)

        then: "a body without a string code is not in the API format"
        def e = thrown(LineWorksAuthException)
        e.error == null
        e.message == "Token request failed with HTTP 429"
    }

    def "keeps only the status for a non-JSON error body"() {
        given:
        respond(502, "<html>Bad Gateway</html>")

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 502
        e.error == null
        e.message == "Token request failed with HTTP 502"
    }

    def "#call masks the sent #field when the error response echoes it"(String call, String field, String sent) {
        given: "an error response that repeats the rejected value in both fields"
        respond(400, '{"error":"bad ' + sent + '","error_description":"rejected ' + sent + '"}')

        when:
        call == "issue"
                ? endpoint().issue("eyJ-assertion-value", SCOPES)
                : endpoint().refresh("jp1-refresh-value", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.error == "bad ***"
        e.message == "Token request failed with HTTP 400: bad *** (rejected ***)"

        where:
        call      | field           | sent
        "issue"   | "client_secret" | "client-secret"
        "issue"   | "assertion"     | "eyJ-assertion-value"
        "refresh" | "client_secret" | "client-secret"
        "refresh" | "refresh_token" | "jp1-refresh-value"
    }

    def "#call masks the sent #field when an API error body echoes it"(String call, String field, String sent) {
        given: "an API error body that repeats the rejected value in both fields"
        respond(400, '{"code":"bad ' + sent + '","description":"rejected ' + sent + '"}')

        when:
        call == "issue"
                ? endpoint().issue("eyJ-assertion-value", SCOPES)
                : endpoint().refresh("jp1-refresh-value", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.error == "bad ***"
        e.message == "Token request failed with HTTP 400: bad *** (rejected ***)"

        where:
        call      | field           | sent
        "issue"   | "client_secret" | "client-secret"
        "issue"   | "assertion"     | "eyJ-assertion-value"
        "refresh" | "client_secret" | "client-secret"
        "refresh" | "refresh_token" | "jp1-refresh-value"
    }

    def "masks a secret that contains another secret"() {
        given: "a refresh token that contains the client secret, echoed in both error fields"
        respond(400, '{"error":"bad xxabcyy","error_description":"rejected xxabcyy"}')
        def credentials = new ServiceAccountCredentials("client-id", "abc", "sa@example", TestKeys.pkcs8Pem())
        def endpoint = create(
                tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), credentials: credentials)

        when:
        endpoint.refresh("xxabcyy", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.error == "bad ***"
        e.message == "Token request failed with HTTP 400: bad *** (rejected ***)"
    }

    def "#call masks the form-encoded #field when the error response echoes it"(String call, String field) {
        given: "a secret that changes when form-encoded, echoed encoded in both error fields"
        def secret = "a+b/c="
        def encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8)
        respond(400, '{"error":"bad ' + encoded + '","error_description":"rejected ' + encoded + '"}')
        def credentials = field == "client_secret"
                ? new ServiceAccountCredentials("client-id", secret, "sa@example", TestKeys.pkcs8Pem())
                : TestKeys.credentials()
        def endpoint = create(
                tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), credentials: credentials)

        when:
        call == "issue"
                ? endpoint.issue("jwt", SCOPES)
                : endpoint.refresh(field == "refresh_token" ? secret : "rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        encoded != secret
        e.error == "bad ***"
        e.message == "Token request failed with HTTP 400: bad *** (rejected ***)"
        !e.message.contains(encoded)
        !e.message.contains(secret)

        where:
        call      | field
        "issue"   | "client_secret"
        "refresh" | "client_secret"
        "refresh" | "refresh_token"
    }

    // Step 5: transport failures

    def "wraps a refused connection"() {
        when:
        create().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request could not be sent"
        e.cause instanceof IOException
    }

    def "wraps a body cut off before Content-Length"() {
        given: "a server that declares 100 bytes, sends the first 40 (through the access token), then drops the connection"
        respondCutOff(100, 40)

        when:
        endpoint().refresh("jp1-sent-refresh", SCOPES)

        then: "it is a transport failure, not a malformed 2xx response"
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request could not be sent"
        e.cause instanceof IOException

        and: "no message in the cause chain repeats the partial body or a sent secret"
        def messages = causeChain(e)*.message.findAll()
        messages.every { !it.contains("jp1-access") && !it.contains("jp1-sent-refresh") && !it.contains("client-secret") }
    }

    def "rejects a response body larger than the limit"() {
        given:
        respond(200, "x" * (HttpTokenEndpoint.MAX_RESPONSE_BYTES + 1))

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 200
        e.message == "Malformed token response (HTTP 200): body exceeds 65536 bytes"
    }

    def "keeps the status of an error response larger than the limit"() {
        given: "a proxy error page that repeats the request"
        respond(403, "x" * HttpTokenEndpoint.MAX_RESPONSE_BYTES + "client-secret")

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 403
        e.error == null
        e.message == "Token request failed with HTTP 403"
    }

    def "stops reading a chunked body once it passes the limit and keeps the status #status"(
            int status, String message) {
        given: "a chunked body without Content-Length that the server keeps writing until the client hangs up"
        def aborted = respondChunkedUntilAborted(status)

        when:
        long started = System.nanoTime()
        endpoint(Duration.ofSeconds(5)).refresh("rt", SCOPES)

        then: "it stops at the limit instead of waiting for the body to end until the timeout"
        def e = thrown(LineWorksAuthException)
        e.status == status
        e.error == null
        e.message == message
        Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2)

        and: "the client closed the connection, so the server could not go on writing"
        aborted.await(5, TimeUnit.SECONDS)

        where:
        status | message
        200    | "Malformed token response (HTTP 200): body exceeds 65536 bytes"
        403    | "Token request failed with HTTP 403"
    }

    def "rejects a declared Content-Length larger than the limit without reading the body"() {
        given: "a server that declares a large body, sends one byte, then stalls"
        respondDeclaringAndStall(200, HttpTokenEndpoint.MAX_RESPONSE_BYTES + 1)

        when:
        long started = System.nanoTime()
        endpoint(Duration.ofSeconds(5)).refresh("rt", SCOPES)

        then: "it stops at the headers instead of waiting for the body until the timeout"
        def e = thrown(LineWorksAuthException)
        e.status == 200
        e.message == "Malformed token response (HTTP 200): body exceeds 65536 bytes"
        Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2)
    }

    def "accepts a response body of exactly the limit"() {
        given: "a valid token response padded with whitespace to the limit"
        def padding = " " * (HttpTokenEndpoint.MAX_RESPONSE_BYTES - OK_BODY.length())
        respond(200, "{" + padding + OK_BODY.substring(1))

        when:
        def issued = endpoint().refresh("rt", SCOPES)

        then:
        issued.token().accessToken() == "jp1-access"
    }

    def "wraps a runtime failure from the client"() {
        given: "a client whose exchange fails with a runtime exception, as a throwing cookie handler would"
        def failure = new IllegalStateException("cookie handler failed")

        when:
        create(httpClient: new FailingHttpClient(failure)).refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request failed"
        e.cause.is(failure)
    }

    def "wraps a runtime failure the client throws before returning a future"() {
        given: "a client whose executor rejects the exchange, so sendAsync throws instead of returning a future"
        def failure = new RejectedExecutionException("executor is shut down")

        when:
        create(httpClient: new FailingHttpClient(failure, true)).refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request failed"
        e.cause.is(failure)
    }

    def "wraps a cancelled future from the client"() {
        given: "a client that hands back a cancelled future"
        def failure = new CancellationException("exchange cancelled")

        when:
        create(httpClient: new FailingHttpClient(failure)).refresh("rt", SCOPES)

        then: "the original cancellation is in the cause chain; JDK 25 wraps it in a new CancellationException(\"get\")"
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request failed"
        causes(e).any { it.is(failure) }
    }

    def "times out after the request timeout"() {
        given:
        respond(200, OK_BODY, Duration.ofSeconds(1))

        when:
        endpoint(Duration.ofMillis(200)).refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.message == "Token request timed out after PT0.2S"
        e.cause instanceof HttpTimeoutException
    }

    def "times out when the body stalls after the headers"() {
        given: "a server that sends the headers and part of the body, then stalls"
        respondAndStall()

        when:
        long started = System.nanoTime()
        endpoint(Duration.ofMillis(200)).refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.message == "Token request timed out after PT0.2S"
        e.cause instanceof HttpTimeoutException
        // The endpoint's own deadline fired, not the client's header timeout ("request timed out").
        e.cause.message == "Response not complete within PT0.2S"
        Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2)
    }

    def "restores the interrupt flag"() {
        given:
        respond(200, OK_BODY)
        def endpoint = endpoint()

        when:
        Thread.currentThread().interrupt()
        endpoint.refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.message == "Token request was interrupted"
        e.cause instanceof InterruptedException
        Thread.interrupted()
    }

    // Helpers

    /** Returns the causes of {@code thrown}, nearest first. */
    static List<Throwable> causes(Throwable thrown) {
        def chain = []
        for (def cause = thrown.cause; cause != null && !chain.any { it.is(cause) }; cause = cause.cause) {
            chain << cause
        }
        chain
    }

    /** Calls {@code issue} or {@code refresh} with the given scopes. */
    static IssuedToken exchange(HttpTokenEndpoint endpoint, String call, Set<String> scopes) {
        call == "issue" ? endpoint.issue("jwt", scopes) : endpoint.refresh("rt", scopes)
    }

    /** Creates an endpoint from {@link #DEFAULTS}, replacing the given arguments. */
    static HttpTokenEndpoint create(Map overrides = [:]) {
        def args = DEFAULTS + overrides
        new HttpTokenEndpoint(args.httpClient, args.tokenUri, args.credentials, args.requestTimeout, args.clock)
    }

    /** Creates an endpoint that calls the server started by {@link #respond}. */
    HttpTokenEndpoint endpoint(Duration timeout = Duration.ofSeconds(5)) {
        create(tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), requestTimeout: timeout)
    }

    /** Starts a server that records the request and answers with the given status and body after {@code delay}. */
    void respond(int status, String body, Duration delay = Duration.ZERO, Closure onRequest = {}) {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            Thread.sleep(delay.toMillis())
            onRequest()
            received.method = exchange.requestMethod
            received.contentType = exchange.requestHeaders.getFirst("Content-Type")
            received.body = new String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8)
            def bytes = body.getBytes(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.length)
            exchange.responseBody.withCloseable { it.write(bytes) }
        }
        server.start()
    }

    /**
     * Starts a server that writes a chunked body, without Content-Length, in 8 KiB writes for up to 5 seconds or until
     * the spec ends. The returned latch is released when a write fails, which happens only once the client closes
     * the connection: a client that kept reading and discarding the body would let the writes go on.
     */
    CountDownLatch respondChunkedUntilAborted(int status) {
        def aborted = new CountDownLatch(1)
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            // A length of 0 makes HttpServer send the body chunked.
            exchange.sendResponseHeaders(status, 0)
            def chunk = ("x" * 8192).getBytes(StandardCharsets.UTF_8)
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            try {
                while (System.nanoTime() < deadline && stalled.count > 0) {
                    exchange.responseBody.write(chunk)
                    exchange.responseBody.flush()
                }
                exchange.close()
            } catch (IOException ignored) {
                aborted.countDown()
            }
        }
        server.start()
        aborted
    }

    /** Starts a server that sends the headers and the first byte of a body, then stalls until the spec ends. */
    void respondAndStall() {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write("{".getBytes(StandardCharsets.UTF_8))
            exchange.responseBody.flush()
            stalled.await(5, TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
    }

    /**
     * A client whose every exchange fails with the given failure: as a failed future, or thrown from
     * {@code sendAsync} itself when {@code thrown} is set. A Groovy map coercion cannot stand in here: its proxy is
     * defined in the java.net.http class loader, which cannot see Groovy.
     */
    static class FailingHttpClient extends HttpClient {
        final Throwable failure
        final boolean thrown

        FailingHttpClient(Throwable failure, boolean thrown = false) {
            this.failure = failure
            this.thrown = thrown
        }

        @Override
        <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            fail()
        }

        @Override
        <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) {
            fail()
        }

        private <T> CompletableFuture<T> fail() {
            if (thrown) {
                throw failure
            }
            CompletableFuture.failedFuture(failure)
        }

        @Override
        <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException()
        }

        @Override Optional<CookieHandler> cookieHandler() { Optional.empty() }
        @Override Optional<Duration> connectTimeout() { Optional.empty() }
        @Override HttpClient.Redirect followRedirects() { HttpClient.Redirect.NEVER }
        @Override Optional<ProxySelector> proxy() { Optional.empty() }
        @Override SSLContext sslContext() { SSLContext.getDefault() }
        @Override SSLParameters sslParameters() { new SSLParameters() }
        @Override Optional<Authenticator> authenticator() { Optional.empty() }
        @Override HttpClient.Version version() { HttpClient.Version.HTTP_1_1 }
        @Override Optional<Executor> executor() { Optional.empty() }
    }

    /** Starts a server that declares a body of {@code length} bytes, sends one byte, then stalls until the spec ends. */
    void respondDeclaringAndStall(int status, long length) {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, length)
            exchange.responseBody.write("{".getBytes(StandardCharsets.UTF_8))
            exchange.responseBody.flush()
            stalled.await(5, TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
    }

    /**
     * Starts a server that declares a body of {@code length} bytes, sends the first {@code sent} bytes of a valid token
     * response, then drops the connection. Closing the exchange alone leaves the keep-alive socket open, so the server
     * is stopped as well.
     */
    void respondCutOff(long length, int sent) {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, length)
            exchange.responseBody.write(OK_BODY.substring(0, sent).getBytes(StandardCharsets.UTF_8))
            exchange.responseBody.flush()
            exchange.close()
            server.stop(0)
        }
        server.start()
    }

    /** The throwable and its causes, outermost first. */
    static List<Throwable> causeChain(Throwable throwable) {
        def chain = []
        for (def t = throwable; t != null && !chain.contains(t); t = t.cause) chain << t
        chain
    }

    /** Decodes an application/x-www-form-urlencoded body. */
    static Map<String, String> form(String body) {
        body.split("&").collectEntries { pair ->
            def (k, v) = pair.split("=", 2)
            [(URLDecoder.decode(k, StandardCharsets.UTF_8)): URLDecoder.decode(v, StandardCharsets.UTF_8)]
        }
    }
}
