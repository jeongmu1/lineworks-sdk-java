package io.github.jeongmu1.lineworks.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import spock.lang.Specification
import spock.util.time.MutableClock

import java.net.http.HttpClient
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.function.LongSupplier
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter

class LineWorksTokenManagerSpec extends Specification {

    static final Instant NOW = Instant.parse("2026-12-18T00:00:00Z")
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC)

    static final Map DEFAULTS = [credentials: TestKeys.credentials(),
                                 scopes     : ["bot"] as Set]

    static final Logger JUL_LOGGER = Logger.getLogger(LineWorksTokenManager.name)

    List<LogRecord> warnings = []
    Handler warningHandler = new Handler() {
        @Override
        void publish(LogRecord record) {
            if (record.level == Level.WARNING) warnings << record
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
    }

    def "builds with only the required values"() {
        when:
        create()

        then:
        noExceptionThrown()
    }

    def "rejects null #field"(String field) {
        when:
        create([(field): null])

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["credentials", "scopes", "margin", "safetyMargin", "retryInterval", "maxRetryInterval", "tokenUri", "connectTimeout", "requestTimeout", "clock",
                  "httpClient"]
    }

    def "rejects connectTimeout combined with httpClient"() {
        when:
        create([httpClient: HttpClient.newHttpClient(), connectTimeout: Duration.ofSeconds(3)])

        then:
        def e = thrown(IllegalStateException)
        e.message == "connectTimeout cannot be combined with httpClient; set the connect timeout on the HttpClient"
    }

    def "rejects an httpClient that follows redirects"() {
        when:
        create([httpClient: HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "httpClient must not follow redirects: a redirect would resend the client secret and tokens"
    }

    def "passes httpClient and requestTimeout to the endpoint"() {
        given:
        def httpClient = HttpClient.newHttpClient()

        when:
        def manager = create([httpClient    : httpClient,
                              tokenUri      : URI.create("https://example.com/token"),
                              requestTimeout: Duration.ofSeconds(3)])

        then:
        def endpoint = manager.@endpoint as HttpTokenEndpoint
        endpoint.@httpClient.is(httpClient)
        endpoint.@requestTimeout == Duration.ofSeconds(3)
    }

    def "passes connectTimeout and requestTimeout to the endpoint it creates"() {
        when:
        def manager = create([connectTimeout: Duration.ofSeconds(2), requestTimeout: Duration.ofSeconds(3)])

        then:
        def endpoint = manager.@endpoint as HttpTokenEndpoint
        endpoint.@httpClient.connectTimeout() == Optional.of(Duration.ofSeconds(2))
        endpoint.@requestTimeout == Duration.ofSeconds(3)
    }

    def "uses the default timeouts when none is set"() {
        when:
        def endpoint = create().@endpoint as HttpTokenEndpoint

        then:
        endpoint.@httpClient.connectTimeout() == Optional.of(HttpTokenEndpoint.DEFAULT_CONNECT_TIMEOUT)
        endpoint.@requestTimeout == HttpTokenEndpoint.DEFAULT_REQUEST_TIMEOUT
    }

    def "sends token requests through the given httpClient"() {
        given: "a server that answers like the token endpoint"
        def server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            def body = '{"access_token":"at-1","refresh_token":"rt-1","scope":"bot","token_type":"Bearer","expires_in":"3600"}'
                    .getBytes(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.length)
            exchange.responseBody.withCloseable { it.write(body) }
        }
        server.start()

        and: "a client that reaches it only as a proxy; nothing listens on the token URI's own port"
        def httpClient = HttpClient.newBuilder()
                .proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", server.address.port)))
                .build()
        def manager = create([httpClient: httpClient,
                              tokenUri  : URI.create("http://localhost:1/token"),
                              clock     : CLOCK])

        when:
        def token = manager.getToken()

        then:
        token.accessToken() == "at-1"

        cleanup:
        server?.stop(0)
    }

    def "rejects non-positive #field (#description)"(String field, Duration value, String description) {
        when:
        create([(field): value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "$field must be positive"

        where:
        field              | value                  | description
        "margin"           | Duration.ZERO          | "zero"
        "margin"           | Duration.ofSeconds(-1) | "negative"
        "safetyMargin"     | Duration.ZERO          | "zero"
        "safetyMargin"     | Duration.ofSeconds(-1) | "negative"
        "retryInterval"    | Duration.ZERO          | "zero"
        "retryInterval"    | Duration.ofSeconds(-1) | "negative"
        "maxRetryInterval" | Duration.ZERO          | "zero"
        "maxRetryInterval" | Duration.ofSeconds(-1) | "negative"
        "connectTimeout"   | Duration.ZERO          | "zero"
        "connectTimeout"   | Duration.ofSeconds(-1) | "negative"
        "requestTimeout"   | Duration.ZERO          | "zero"
        "requestTimeout"   | Duration.ofSeconds(-1) | "negative"
    }

    def "rejects retryInterval greater than maxRetryInterval"() {
        when:
        create([retryInterval: Duration.ofMinutes(10), maxRetryInterval: Duration.ofMinutes(10).minusNanos(1)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "retryInterval must not be greater than maxRetryInterval"
    }

    def "accepts retryInterval equal to maxRetryInterval, or longer than the default maxRetryInterval when that is raised"() {
        when:
        create([retryInterval: Duration.ofMinutes(10), maxRetryInterval: Duration.ofMinutes(10)])
        create([retryInterval: Duration.ofMinutes(10), maxRetryInterval: Duration.ofHours(1)])

        then:
        noExceptionThrown()
    }

    def "accepts retryInterval longer than 5 minutes when maxRetryInterval is not set"() {
        when:
        create([retryInterval: Duration.ofMinutes(5).plusNanos(1)])
        create([retryInterval: Duration.ofHours(1)])

        then:
        noExceptionThrown()
    }

    def "rejects #field longer than 10 minutes"(String field) {
        when:
        create([(field): Duration.ofMinutes(10).plusNanos(1)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "$field must be at most 10 minutes"

        where:
        field << ["connectTimeout", "requestTimeout"]
    }

    def "rejects an httpClient whose connect timeout is longer than 10 minutes"() {
        when:
        create([httpClient: HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(Long.MAX_VALUE)).build()])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "httpClient connect timeout must be at most 10 minutes"
    }

    def "rejects tokenUri #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri must be an absolute http or https URI"

        where:
        uri << ["/oauth2/v2.0/token", "ftp://example.com/token", "http:token", "http:///token"]
    }

    def "rejects tokenUri with an out-of-range port"() {
        when:
        create([tokenUri: URI.create("https://example.com:65536/token")])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri port must be between 1 and 65535"
    }

    def "rejects empty scopes"() {
        when:
        create([scopes: Set.of()])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "scopes must not be empty"
    }

    def "rejects scopes that are only whitespace (#scopes.inspect())"(Set<String> scopes) {
        when:
        create([scopes: scopes])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "scopes must not be empty"

        where:
        scopes << [[""] as Set, ["", " ", "\n"] as Set, ["\u3000\uFEFF"] as Set]
    }

    def "rejects scopes containing null"() {
        when:
        create([scopes: ["bot", null] as Set])

        then:
        def e = thrown(NullPointerException)
        e.message == "scopes must not contain null"
    }

    def "rejects a scope with a control character (#description)"(String scope, String shown, String description) {
        when:
        create([scopes: ["bot", scope] as Set])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "scopes must not contain control characters: \"$shown\""

        where:
        scope            | shown             | description
        "bot\u0000"      | "bot\\u0000"      | "NUL"
        "user\u007Fx"    | "user\\u007Fx"    | "DEL"
        "\u0085bot.read" | "\\u0085bot.read" | "C1 control"
    }

    def "splits, trims and dedupes configured scopes #scopes.inspect()"(Set<String> scopes, Set<String> sent) {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, scopes: scopes])

        when:
        manager.getToken()

        then:
        1 * endpoint.issue(_, sent) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        where:
        scopes                                 | sent
        ["bot user"] as Set                    | ["bot", "user"] as Set
        ["bot\n", "bot"] as Set                | ["bot"] as Set
        ["bot\u3000user\u00A0bot.read"] as Set | ["bot", "user", "bot.read"] as Set
        ["", "bot"] as Set                     | ["bot"] as Set
        [" bot.read ", "\uFEFFbot"] as Set     | ["bot", "bot.read"] as Set
    }

    def "rejects safetyMargin not less than margin (#description)"(Duration margin, Duration safetyMargin, String description) {
        when:
        create([margin: margin, safetyMargin: safetyMargin])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "margin must be greater than safetyMargin"

        where:
        margin                 | safetyMargin           | description
        Duration.ofSeconds(10) | Duration.ofSeconds(11) | "greater"
        Duration.ofSeconds(10) | Duration.ofSeconds(10) | "same"
    }

    def "rejects safetyMargin longer than 30 minutes (#description)"(Duration margin, Duration safetyMargin, String description) {
        when:
        create([margin: margin, safetyMargin: safetyMargin])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "safetyMargin must not be longer than 30 minutes"

        where:
        margin                | safetyMargin                          | description
        Duration.ofHours(1)   | Duration.ofMinutes(30).plusNanos(1)   | "1 ns over"
        Duration.ofHours(2)   | Duration.ofHours(1)                   | "the shortest token lifetime"
        LineWorksTokenManager.DEFAULT_MARGIN | Duration.ofMinutes(31) | "also not less than margin"
    }

    def "accepts a 30-minute safetyMargin"() {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, margin: Duration.ofHours(1), safetyMargin: Duration.ofMinutes(30)])

        when:
        def token = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        token.accessToken() == "at-1"
    }

    def "issues a token with a signed JWT on the first call"() {
        given:
        def issued = new IssuedToken(new AccessToken("at-1", ["bot"] as Set, NOW + Duration.ofHours(1)), "rt-1")
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK])

        when:
        def token = manager.getToken()

        then:
        1 * endpoint.issue({ isJwt(it) }, ["bot"] as Set) >> issued
        0 * endpoint.refresh(_, _)
        token == issued.token()
    }

    def "returns the cached token while it is outside the margin (#description)"(Duration elapsed, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "time passes but the token stays outside the margin"
        clock.instant = NOW + elapsed
        def token = manager.getToken()

        then:
        0 * endpoint._
        token == first.token()

        where:
        elapsed                                | description
        Duration.ZERO                          | "right away"
        Duration.ofMinutes(10)                 | "10 minutes later"
        Duration.ofMinutes(55).minusSeconds(1) | "1 second before the margin"
    }

    def "refreshes and returns the new token when the cached one is #description"(Duration elapsed, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshed = issued("at-2", "rt-2", NOW + elapsed + Duration.ofHours(1))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "time passes into the margin"
        clock.instant = NOW + elapsed
        def token = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", ["bot"] as Set) >> refreshed
        0 * endpoint.issue(_, _)
        token == refreshed.token()

        where:
        elapsed                                | description
        Duration.ofMinutes(55)                 | "exactly at the margin"
        Duration.ofMinutes(58)                 | "inside the margin"
        Duration.ofMinutes(59).plusSeconds(45) | "inside the safety margin"
        Duration.ofMinutes(61)                 | "already expired"
    }

    def "propagates the failure of the first issue and retries once the retry interval has passed"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def failure = new LineWorksAuthException(400, "invalid_request", "client_id or client_secret is not valid.")
        def recovered = issued("at-1", "rt-1", NOW + Duration.ofHours(1) + Duration.ofSeconds(1))

        when: "the first issue fails"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> { throw failure }
        0 * endpoint.refresh(_, _)
        def e = thrown(LineWorksAuthException)
        e.is(failure)

        when: "the next call, right away"
        manager.getToken()

        then: "gets the failure again without a request"
        0 * endpoint._
        def again = thrown(LineWorksAuthException)
        again.cause.is(failure)

        when: "the next call, once the retry interval has passed, tries again"
        clock.instant = NOW + Duration.ofSeconds(1)
        def token = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> recovered
        0 * endpoint.refresh(_, _)
        token == recovered.token()
    }

    def "returns the cached token when the refresh and the reissue both fail while it is usable (#description)"(
            Duration elapsed, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, both the refresh and the reissue fail"
        clock.instant = NOW + elapsed
        def token = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> {
            throw new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
        }

        then:
        1 * endpoint.issue(_, _) >> { throw new LineWorksAuthException("Token request could not be sent", null) }
        noExceptionThrown()
        token == first.token()

        where:
        elapsed                                | description
        Duration.ofMinutes(56)                 | "4 minutes left"
        Duration.ofMinutes(59).plusSeconds(29) | "1 second before the safety margin"
    }

    def "throws when the refresh and the reissue both fail and the cached token is #description"(
            Duration elapsed, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshFailure = new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
        def issueFailure = new LineWorksAuthException("Token request could not be sent", null)

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "both renewals fail after the token stopped being usable"
        clock.instant = NOW + elapsed
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw refreshFailure }

        then:
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        def e = thrown(LineWorksAuthException)
        e.is(issueFailure)
        e.suppressed.toList() == [refreshFailure]

        where:
        elapsed                                | description
        Duration.ofMinutes(59).plusSeconds(30) | "exactly at the safety margin"
        Duration.ofMinutes(61)                 | "already expired"
    }

    def "throws when the cached token stops being usable while the refresh and the reissue fail (#description)"(
            Duration perRequest, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshFailure = new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
        def issueFailure = new LineWorksAuthException("Token request could not be sent", null)

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "1 second before the safety margin, both renewals fail and each one takes time"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(29)
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> {
            clock.instant = clock.instant() + perRequest
            throw refreshFailure
        }

        then:
        1 * endpoint.issue(_, _) >> {
            clock.instant = clock.instant() + perRequest
            throw issueFailure
        }
        def e = thrown(LineWorksAuthException)
        e.is(issueFailure)
        e.suppressed.toList() == [refreshFailure]

        where:
        perRequest             | description
        Duration.ofSeconds(10) | "ends inside the safety margin"
        Duration.ofSeconds(20) | "ends past expiry"
    }

    def "warns with both causes and without the margin warning when it returns the cached token"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshFailure = new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
        def issueFailure = new LineWorksAuthException("Token request could not be sent", null)

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "inside the margin, both renewals fail"
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()

        then:
        1 * endpoint.refresh(_, _) >> { throw refreshFailure }
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        warnings.size() == 1
        warnings[0].thrown.is(issueFailure)
        warnings[0].thrown.suppressed.toList() == [refreshFailure]
        !warnings[0].message.contains("margin")
    }

    def "renews at half the lifetime and warns once when the margin is longer than half of it (#description)"(
            Duration margin, String description) {
        given: "a margin longer than half the 1-hour tokens the endpoint issues"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, margin: margin])

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        warnings.size() == 1
        new SimpleFormatter().formatMessage(warnings[0]) ==
                "Refresh margin $margin is longer than half the token lifetime PT1H; the token is renewed at half its lifetime instead"

        when: "calls up to 1 second before half the lifetime"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(30).minusSeconds(1)
        manager.getToken()

        then: "send no request"
        0 * endpoint._

        when: "a call at half the lifetime"
        clock.instant = NOW + Duration.ofMinutes(30)
        def token = manager.getToken()

        then: "renews, and does not warn again"
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofMinutes(90))
        token.accessToken() == "at-2"
        warnings.size() == 1

        where:
        margin                              | description
        Duration.ofMinutes(30).plusNanos(1) | "just over half"
        Duration.ofHours(1)                 | "the lifetime"
        Duration.ofHours(2)                 | "twice the lifetime"
    }

    def "does not warn when the margin is half the lifetime"() {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK, margin: Duration.ofMinutes(30)])

        when:
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        warnings.empty
    }

    def "renews short-lived tokens at half the lifetime, but not inside the safety margin (#description)"(
            Duration lifetime, int expected, String description) {
        given: "an endpoint whose tokens live #lifetime, much shorter than the default 5-minute margin"
        def clock = new MutableClock(NOW)
        def requests = new AtomicInteger()
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    requests.incrementAndGet()
                    issued("at-0", "rt-0", clock.instant() + lifetime)
                },
                refresh: { String refreshToken, Set<String> requested ->
                    def n = requests.incrementAndGet()
                    issued("at-$n", "rt-$n", clock.instant() + lifetime)
                }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when: "1000 calls, one every half second"
        def left = []
        for (int i = 0; i < 1000; i++) {
            clock.instant = NOW + Duration.ofMillis(500L * i)
            left << Duration.between(clock.instant(), manager.getToken().expiresAt())
        }

        then: "one request per renewal, not one per call, and no token handed out inside the 30-second safety margin"
        requests.get() == expected
        left.every { it > Duration.ofSeconds(30) }

        where:
        lifetime               | expected | description
        Duration.ofSeconds(60) | 17       | "60 seconds: renewed with 30 seconds left, half the lifetime"
        Duration.ofSeconds(50) | 25       | "50 seconds: renewed with 30 seconds left, the safety margin"
    }

    def "renews instead of failing when the margin is too long to add to the clock"() {
        given: "a margin the builder accepts, but which no Instant can be moved by, and the longest safety margin"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint    : endpoint,
                              clock       : clock,
                              margin      : Duration.ofSeconds(Long.MAX_VALUE),
                              safetyMargin: Duration.ofMinutes(30)])

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the next call compares the cached token with both margins, at half the lifetime"
        clock.instant = NOW + Duration.ofMinutes(30)
        def token = manager.getToken()

        then: "the token is inside both, so it is renewed"
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        token.accessToken() == "at-2"
    }

    def "refreshes with the scopes the token was granted, not the configured ones"() {
        given: "a manager configured for two scopes"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, scopes: ["bot", "user.read"] as Set])

        when: "the first call is granted only one of them"
        manager.getToken()

        then: "the JWT issue requests the configured scopes"
        1 * endpoint.issue(_, ["bot", "user.read"] as Set) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the token comes within the margin"
        clock.instant = NOW + Duration.ofMinutes(55)
        manager.getToken()

        then: "the refresh falls back to the granted scope, as the refresh token cannot widen it"
        1 * endpoint.refresh("rt-1", ["bot"] as Set) >> issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        0 * endpoint._
    }

    def "keeps the narrower granted scopes when the refresh response omits scope"() {
        given: "a server that grants only bot, and answers a refresh without scope"
        def server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            def request = new String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8)
            def body = (request.contains("grant_type=refresh_token")
                    ? '{"access_token":"at-2","token_type":"Bearer","expires_in":"3600"}'
                    : '{"access_token":"at-1","refresh_token":"rt-1","scope":"bot","token_type":"Bearer","expires_in":"3600"}')
                    .getBytes(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.length)
            exchange.responseBody.withCloseable { it.write(body) }
        }
        server.start()

        and: "a manager configured for two scopes"
        def clock = new MutableClock(NOW)
        def manager = create([tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"),
                              clock   : clock,
                              scopes  : ["bot", "user.read"] as Set])

        when: "the first token is issued, then refreshed once it comes within the margin"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(55)
        def token = manager.getToken()

        then: "the refreshed token keeps the scope that was granted, not the configured ones"
        token.accessToken() == "at-2"
        token.scopes() == ["bot"] as Set

        cleanup:
        server?.stop(0)
    }

    def "refreshes with the kept refresh token after the current token is invalidated"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshed = issued("at-2", "rt-2", NOW + Duration.ofMinutes(10) + Duration.ofHours(1))

        when: "the first call issues a token"
        def rejected = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the API rejects the still fresh token"
        clock.instant = NOW + Duration.ofMinutes(10)
        manager.invalidate(rejected)
        def token = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> refreshed
        0 * endpoint.issue(_, _)
        token == refreshed.token()
    }

    def "does not fall back to the invalidated token when every renewal fails"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshFailure = new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
        def issueFailure = new LineWorksAuthException("Token request could not be sent", null)

        when: "the first call issues a token"
        def rejected = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the API rejects the token and both renewals fail"
        clock.instant = NOW + Duration.ofMinutes(10)
        manager.invalidate(rejected)
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw refreshFailure }

        then:
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        def e = thrown(LineWorksAuthException)
        e.is(issueFailure)
        e.suppressed.toList() == [refreshFailure]
    }

    def "ignores the invalidation of a token that was already replaced"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def replacement = issued("at-2", "rt-1", NOW + Duration.ofMinutes(56) + Duration.ofHours(1))

        when: "a caller gets the first token"
        def stale = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "another caller renews it inside the margin"
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> replacement

        when: "the first caller's request with the old token comes back 401 after the renewal"
        manager.invalidate(stale)
        def token = manager.getToken()

        then:
        0 * endpoint._
        token == replacement.token()
    }

    def "ignores an invalidation before any token was issued"() {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when:
        manager.invalidate(first.token())
        def token = manager.getToken()

        then:
        noExceptionThrown()
        1 * endpoint.issue(_, _) >> first
        0 * endpoint.refresh(_, _)
        token == first.token()
    }

    def "next refresh uses #expected when the refresh response #description"(
            String returned, String expected, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", clock.instant() + Duration.ofHours(1))

        when: "the token enters the margin"
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", returned, clock.instant() + Duration.ofHours(1))

        when: "the refreshed token enters the margin"
        clock.instant = NOW + Duration.ofMinutes(112)
        manager.getToken()

        then:
        1 * endpoint.refresh(expected, _) >> issued("at-3", null, clock.instant() + Duration.ofHours(1))
        0 * endpoint.issue(_, _)

        where:
        returned | expected | description
        null     | "rt-1"   | "omits refresh_token"
        "rt-2"   | "rt-2"   | "has a new refresh_token"
    }

    def "issues a new token with a signed JWT when the refresh fails"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def reissued = issued("at-2", "rt-2", NOW + Duration.ofMinutes(56) + Duration.ofHours(1))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the token enters the margin and the refresh token is rejected"
        clock.instant = NOW + Duration.ofMinutes(56)
        def token = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> {
            throw new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
        }

        then:
        1 * endpoint.issue({ isJwt(it) }, ["bot"] as Set) >> reissued
        token == reissued.token()
    }

    // Refresh failure classification: only a refresh-token problem falls back to a JWT

    def "issues a new token with a signed JWT when the refresh fails with #description"(
            LineWorksAuthException refreshFailure, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def reissued = issued("at-2", "rt-2", NOW + Duration.ofMinutes(56) + Duration.ofHours(1))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the token enters the margin and the refresh fails with an error that points at the refresh token"
        clock.instant = NOW + Duration.ofMinutes(56)
        def token = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw refreshFailure }

        then:
        1 * endpoint.issue({ isJwt(it) }, ["bot"] as Set) >> reissued
        token == reissued.token()

        where:
        refreshFailure                                                                | description
        new LineWorksAuthException(400, "invalid_grant", "expired")                   | "400"
        new LineWorksAuthException(401, "unauthorized_client", "bad refresh token")   | "401"
        new LineWorksAuthException(403, "FORBIDDEN", null)                            | "403"
        new LineWorksAuthException(404, null, null)                                   | "404"
        new LineWorksAuthException(405, null, null)                                   | "405"
        new LineWorksAuthException(499, null, null)                                   | "499"
        LineWorksAuthException.malformedResponse(200, "missing access_token")         | "a malformed 200 response"
        LineWorksAuthException.malformedResponse(204, "body is not a JSON object")    | "a malformed 204 response"
    }

    def "returns the usable cached token without a JWT when the refresh fails with #description"(
            LineWorksAuthException refreshFailure, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the refresh fails with a transient error"
        clock.instant = NOW + Duration.ofMinutes(56)
        def token = manager.getToken()

        then: "a JWT request would fail the same way, so none is sent"
        1 * endpoint.refresh("rt-1", _) >> { throw refreshFailure }
        0 * endpoint.issue(_, _)
        token == first.token()

        where:
        refreshFailure                                                                    | description
        new LineWorksAuthException(429, "TOO_MANY_REQUESTS", "Too many requests.")        | "429"
        new LineWorksAuthException(408, null, null)                                       | "408"
        new LineWorksAuthException(500, null, null)                                       | "500"
        new LineWorksAuthException(503, "temporarily_unavailable", "try again")           | "503"
        new LineWorksAuthException(302, null, null)                                       | "a 302 redirect"
        new LineWorksAuthException("Token request could not be sent", new IOException())  | "a transport failure"
        new LineWorksAuthException("Token request timed out after PT10S",
                new HttpTimeoutException("timed out"))                                    | "a timeout"
    }

    def "throws the transient refresh failure without a JWT when the cached token is #description"(
            Duration elapsed, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshFailure = new LineWorksAuthException(429, "TOO_MANY_REQUESTS", "Too many requests.")

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the refresh fails with a transient error after the token stopped being usable"
        clock.instant = NOW + elapsed
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw refreshFailure }
        0 * endpoint.issue(_, _)
        def e = thrown(LineWorksAuthException)
        e.is(refreshFailure)

        where:
        elapsed                                | description
        Duration.ofMinutes(59).plusSeconds(30) | "exactly at the safety margin"
        Duration.ofMinutes(61)                 | "already expired"
    }

    def "refreshes with the same refresh token after a transient refresh failure"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the refresh fails with a transient error after the token stopped being usable"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(503, null, null) }
        0 * endpoint.issue(_, _)
        thrown(LineWorksAuthException)

        when: "the next call, once the retry interval has passed"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(31)
        def token = manager.getToken()

        then: "the refresh token was not the problem, so it is used again"
        1 * endpoint.refresh("rt-1", _) >> second
        0 * endpoint.issue(_, _)
        token == second.token()
    }

    def "drops a rejected refresh token when the reissue also fails, while the cached token is #description"(
            Duration elapsed, Duration next, boolean kept, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def reissued = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def refreshFailure = new LineWorksAuthException(401, "unauthorized_client", "bad refresh token")
        def issueFailure = new LineWorksAuthException(503, "temporarily_unavailable", "try again")

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "the refresh token is rejected and the reissue fails"
        clock.instant = NOW + elapsed
        def result = failureOrToken { manager.getToken() }

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw refreshFailure }

        then:
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        kept ? result == first.token() : result.is(issueFailure)

        when: "the next attempt, after the retry interval"
        clock.instant = NOW + elapsed + next
        def token = manager.getToken()

        then: "it goes straight to a JWT instead of sending the rejected refresh token again"
        0 * endpoint.refresh(_, _)
        1 * endpoint.issue({ isJwt(it) }, _) >> reissued
        token == reissued.token()

        where:
        elapsed                                | next                   | kept  | description
        Duration.ofMinutes(56)                 | Duration.ofSeconds(10) | true  | "usable"
        Duration.ofMinutes(59).plusSeconds(30) | Duration.ofSeconds(1)  | false | "not usable"
    }

    def "a renewal takes one request timeout, not two, when the refresh times out"() {
        given: "an endpoint that times out on the refresh"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def timeout = new LineWorksAuthException("Token request timed out after PT10S",
                new HttpTimeoutException("timed out"))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the token is past the safety margin and the refresh times out"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        manager.getToken()

        then: "no JWT request follows, so the caller waits for one request only"
        1 * endpoint.refresh("rt-1", _) >> { throw timeout }
        0 * endpoint.issue(_, _)
        def e = thrown(LineWorksAuthException)
        e.is(timeout)
    }

    def "issues a new token with a signed JWT when the cached token has no refresh token"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def reissued = issued("at-2", null, NOW + Duration.ofMinutes(56) + Duration.ofHours(1))

        when: "the first call issues a token without a refresh token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", null, NOW + Duration.ofHours(1))

        when: "the token enters the margin"
        clock.instant = NOW + Duration.ofMinutes(56)
        def token = manager.getToken()

        then:
        0 * endpoint.refresh(_, _)
        1 * endpoint.issue({ isJwt(it) }, ["bot"] as Set) >> reissued
        token == reissued.token()
    }

    def "returns the cached token without a refresh token when the reissue fails while it is usable"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", null, NOW + Duration.ofHours(1))
        def issueFailure = new LineWorksAuthException(503, "temporarily_unavailable", "try again")

        when: "the first call issues a token without a refresh token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the reissue fails"
        clock.instant = NOW + Duration.ofMinutes(56)
        def token = manager.getToken()

        then:
        0 * endpoint.refresh(_, _)
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        noExceptionThrown()
        token == first.token()
        warnings.size() == 1
        warnings[0].message.startsWith("Token reissue failed; returning the cached token")
        warnings[0].thrown.is(issueFailure)
        warnings[0].thrown.suppressed.length == 0
    }

    def "throws without a refresh token when the reissue fails and the cached token is within the safety margin"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def issueFailure = new LineWorksAuthException(503, "temporarily_unavailable", "try again")

        when: "the first call issues a token without a refresh token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", null, NOW + Duration.ofHours(1))

        when: "inside the safety margin, the reissue fails"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        manager.getToken()

        then:
        0 * endpoint.refresh(_, _)
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        def e = thrown(LineWorksAuthException)
        e.is(issueFailure)
        warnings.empty
    }

    def "issues only once when #threads threads ask for the first token at the same time"(int threads) {
        given:
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def issueCalls = new AtomicInteger()
        List<Thread> callers = Collections.synchronizedList(new ArrayList<Thread>())
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    issueCalls.incrementAndGet()
                    // Hold the request until every other caller is parked, so they all overlap with it.
                    awaitParked(callers.findAll { it != Thread.currentThread() })
                    first
                },
                refresh: { String refreshToken, Set<String> requested -> throw new IllegalStateException("unexpected refresh") }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: CLOCK])

        when:
        def tokens = runTogether(threads) {
            callers << Thread.currentThread()
        } { manager.getToken() }

        then:
        issueCalls.get() == 1
        tokens.every { it == first.token() }

        where:
        threads | _
        2       | _
        8       | _
    }

    def "only one of #threads threads refreshes while the others keep the usable token without waiting"(int threads) {
        given:
        def clock = new MutableClock(NOW)
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def refreshed = issued("at-2", "rt-2", NOW + Duration.ofMinutes(56) + Duration.ofHours(1))
        def refreshCalls = new AtomicInteger()
        def othersReturned = new CountDownLatch(threads - 1)
        boolean othersReturnedDuringRefresh = false
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> first },
                refresh: { String refreshToken, Set<String> requested ->
                    refreshCalls.incrementAndGet()
                    // The other callers must get the cached token while this request is still running.
                    othersReturnedDuringRefresh = othersReturned.await(5, TimeUnit.SECONDS)
                    refreshed
                }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56)

        when:
        def tokens = runTogether(threads, {}) {
            def token = manager.getToken()
            if (token == first.token()) othersReturned.countDown()
            token
        }

        then:
        refreshCalls.get() == 1
        othersReturnedDuringRefresh
        tokens.count { it == first.token() } == threads - 1
        tokens.count { it == refreshed.token() } == 1

        where:
        threads | _
        2       | _
        8       | _
    }

    def "shares a failed first issue among #threads callers waiting for it, then retries after the retry interval"(
            int threads) {
        given:
        def clock = new MutableClock(NOW)
        def failure = new LineWorksAuthException(503, "temporarily_unavailable", "try again")
        def recovered = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def issueCalls = new AtomicInteger()
        LineWorksTokenManager manager
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    if (issueCalls.incrementAndGet() > 1) return recovered
                    // Fail only once every other caller is queued on the lock, so they all wait for this request.
                    awaitQueued(manager, threads - 1)
                    throw failure
                },
                refresh: { String refreshToken, Set<String> requested -> throw new IllegalStateException("unexpected refresh") }
        ] as TokenEndpoint
        manager = create([endpoint: endpoint, clock: clock])

        when:
        def outcomes = runTogether(threads, {}) {
            try {
                manager.getToken()
            } catch (LineWorksAuthException e) {
                e
            }
        }

        then: "one request, and every caller gets its failure"
        issueCalls.get() == 1
        outcomes.count { it.is(failure) } == 1

        and: "the waiting callers get their own copies of it"
        def copies = outcomes.findAll { !it.is(failure) }
        copies.size() == threads - 1
        copies.every {
            it instanceof LineWorksAuthException
                    && it.cause.is(failure)
                    && it.status == 503
                    && it.error == "temporarily_unavailable"
                    && it.message == "Token renewal failed in a concurrent call: " + failure.message
        }
        copies.every { copy -> copies.count { it.is(copy) } == 1 }

        when: "the next call, once the retry interval has passed, tries again"
        clock.instant = NOW + Duration.ofSeconds(1)
        def token = manager.getToken()

        then:
        issueCalls.get() == 2
        token == recovered.token()

        where:
        threads | _
        2       | _
        8       | _
    }

    def "does not throw an earlier failure to a waiting caller after a later renewal succeeded (#description)"(
            boolean seenFailure, Duration margin, Closure trigger, String description) {
        given: "issue responses in order; a later failure only when the caller has not seen the last one"
        def clock = new GateClock(new MutableClock(NOW))
        def earlier = new LineWorksAuthException(503, "temporarily_unavailable", "try again")
        def later = new LineWorksAuthException(503, "temporarily_unavailable", "try again later")
        def renewed = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def waiterToken = issued("at-3", "rt-3", NOW + Duration.ofHours(3))
        def issues = [issued("at-1", null, NOW + Duration.ofHours(1)), earlier] + (seenFailure ? [] : [later]) + [renewed]
        def refreshes = []
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    def next = issues.remove(0)
                    if (next instanceof RuntimeException) throw next
                    next
                },
                refresh: { String refreshToken, Set<String> requested ->
                    refreshes << refreshToken
                    waiterToken
                }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock, margin: margin])
        clock.lock = manager.@lock
        def pool = Executors.newSingleThreadExecutor()

        when: "a token without a refresh token expires and its reissue fails"
        manager.getToken()
        clock.delegate.instant = NOW + Duration.ofHours(1)
        assert failureOf { manager.getToken() }.is(earlier)

        and: "a caller reads the last failure and stops right before it waits for the lock"
        def waiter = pool.submit({
            clock.gated = Thread.currentThread()
            manager.getToken()
        } as Callable)
        assert clock.parked.await(5, TimeUnit.SECONDS)

        and: "meanwhile, a minute apart, another renewal fails (unless the caller saw the last failure), then one succeeds"
        clock.delegate.instant = NOW + Duration.ofHours(1).plusMinutes(1)
        if (!seenFailure) {
            assert failureOf { manager.getToken() }.is(later)
            clock.delegate.instant = NOW + Duration.ofHours(1).plusMinutes(2)
        }
        assert manager.getToken() == renewed.token()

        and: "the new token stops being fresh, then the caller goes on"
        trigger(manager, clock.delegate, renewed.token())
        clock.resume.countDown()
        def token = waiter.get(5, TimeUnit.SECONDS)

        then: "it renews with the new refresh token instead of throwing a failure from before that success"
        token == waiterToken.token()
        refreshes == ["rt-2"]

        cleanup:
        clock.resume.countDown()
        pool.shutdownNow()

        where:
        description                                | seenFailure | margin                | trigger
        "invalidated"                              | false       | Duration.ofMinutes(5) | { m, c, t -> m.invalidate(t) }
        "past the margin"                          | false       | Duration.ofMinutes(5) | { m, c, t -> c.instant = NOW + Duration.ofMinutes(116) }
        "margin longer than half a lifetime"       | false       | Duration.ofHours(2)   | { m, c, t -> c.instant = NOW + Duration.ofMinutes(92) }
        "invalidated, caller had seen the failure" | true        | Duration.ofMinutes(5) | { m, c, t -> m.invalidate(t) }
    }

    def "shares a failed first issue that is not a LineWorksAuthException as it is among #threads callers"(
            int threads) {
        given: "a programming error, such as a signing failure, rather than a token request failure"
        def failure = new IllegalStateException("Failed to sign JWT with RS256")
        def issueCalls = new AtomicInteger()
        LineWorksTokenManager manager
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    issueCalls.incrementAndGet()
                    // Fail only once every other caller is queued on the lock, so they all wait for this request.
                    awaitQueued(manager, threads - 1)
                    throw failure
                },
                refresh: { String refreshToken, Set<String> requested -> throw new IllegalStateException("unexpected refresh") }
        ] as TokenEndpoint
        manager = create([endpoint: endpoint, clock: CLOCK])

        when:
        def outcomes = runTogether(threads, {}) {
            try {
                manager.getToken()
            } catch (IllegalStateException e) {
                e
            }
        }

        then: "one request, and every caller gets the same instance, not a LineWorksAuthException copy"
        issueCalls.get() == 1
        outcomes.every { it.is(failure) }

        where:
        threads | _
        2       | _
        8       | _
    }

    def "returns the cached token without a request within the retry interval after a failed renewal"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def failed = NOW + Duration.ofMinutes(56)

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the refresh fails with a transient error"
        clock.instant = failed
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(503, null, null) }
        0 * endpoint.issue(_, _)

        when: "a call within the retry interval"
        clock.instant = failed + Duration.ofSeconds(9)
        def kept = manager.getToken()

        then: "sends no request"
        0 * endpoint._
        kept == first.token()

        when: "a call once the retry interval has passed"
        clock.instant = failed + Duration.ofSeconds(10)
        def renewed = manager.getToken()

        then: "tries again"
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()
    }

    def "retries right away when the clock moved back after a failed renewal (#description)"(
            Duration back, int refreshes, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def failed = NOW + Duration.ofMinutes(59)

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the refresh fails with a transient error"
        clock.instant = failed
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(503, null, null) }
        0 * endpoint.issue(_, _)

        when: "the wall clock moves back, for example after an NTP correction"
        clock.instant = failed - back
        def token = manager.getToken()

        then: "a negative elapsed time ends the retry interval instead of extending it"
        refreshes * endpoint.refresh("rt-1", _) >> second
        0 * endpoint.issue(_, _)
        token == (refreshes == 1 ? second : first).token()

        where:
        back                   | refreshes | description
        Duration.ofSeconds(1)  | 1         | "1 second back"
        Duration.ofSeconds(30) | 1         | "30 seconds back"
        Duration.ZERO          | 0         | "not moved: still within the interval"
    }

    def "judges the token age by elapsed time, not by the wall clock (#description)"(
            Duration wall, int refreshes, String description) {
        given: "a monotonic ticker that runs on while the wall clock jumps"
        def clock = new MutableClock(NOW)
        def nanos = new AtomicLong()
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, ticker: { nanos.get() } as LongSupplier])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + wall + Duration.ofHours(1))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "56 minutes pass, inside the margin, while the wall clock jumps"
        nanos.set(Duration.ofMinutes(56).toNanos())
        clock.instant = NOW + wall
        def token = manager.getToken()

        then: "the token is renewed because of its real age"
        refreshes * endpoint.refresh("rt-1", _) >> second
        0 * endpoint.issue(_, _)
        token == second.token()

        where:
        wall                    | refreshes | description
        Duration.ofMinutes(26)  | 1         | "moved back 30 minutes"
        Duration.ofMinutes(-60) | 1         | "moved back past the issue time"
        Duration.ofMinutes(56)  | 1         | "did not jump"
    }

    def "does not hand out a token past its real lifetime, however far the wall clock moved back"() {
        given:
        def clock = new MutableClock(NOW)
        def nanos = new AtomicLong()
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, ticker: { nanos.get() } as LongSupplier])

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "one hour passes, but the wall clock shows the issue time, and every renewal fails"
        nanos.set(Duration.ofHours(1).toNanos())
        manager.getToken()

        then: "the expired token is not returned"
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(503, null, null) }
        0 * endpoint.issue(_, _)
        thrown(LineWorksAuthException)
    }

    def "renews early when the wall clock jumps forward, trusting the shorter remaining time"() {
        given:
        def clock = new MutableClock(NOW)
        def nanos = new AtomicLong()
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, ticker: { nanos.get() } as LongSupplier])
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(3))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "one minute passes while the wall clock jumps 56 minutes ahead"
        nanos.set(Duration.ofMinutes(1).toNanos())
        clock.instant = NOW + Duration.ofMinutes(56)
        def token = manager.getToken()

        then: "the wall clock leaves less time, so the token is renewed"
        1 * endpoint.refresh("rt-1", _) >> second
        token == second.token()
    }

    def "does not hand out an expired token after the machine slept (#description)"(
            boolean renews, String description) {
        given: "a ticker that stops during sleep, as System.nanoTime() does on macOS and Linux"
        def clock = new MutableClock(NOW)
        def nanos = new AtomicLong()
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, ticker: { nanos.get() } as LongSupplier])
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(3))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the machine sleeps for two hours: the wall clock moves on, the ticker barely does"
        nanos.set(Duration.ofSeconds(5).toNanos())
        clock.instant = NOW + Duration.ofHours(2)
        def token = null
        def failure = null
        try {
            token = manager.getToken()
        } catch (LineWorksAuthException e) {
            failure = e
        }

        then: "the expired token is renewed, or the failure is thrown instead of returning it"
        1 * endpoint.refresh("rt-1", _) >> {
            if (renews) return second
            throw new LineWorksAuthException(503, null, null)
        }
        0 * endpoint.issue(_, _)
        renews ? token == second.token() : failure != null

        where:
        renews | description
        true   | "renewal succeeds"
        false  | "every renewal fails"
    }

    def "counts the token lifetime from the request, even when the wall clock moves back during it"() {
        given: "an endpoint whose request sees the wall clock move back an hour, as a slow NTP step could"
        def clock = new MutableClock(NOW)
        def nanos = new AtomicLong()
        TokenEndpoint endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, ticker: { nanos.get() } as LongSupplier])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))

        when: "the first call issues a token whose expiry counts from the request start"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> {
            clock.instant = NOW - Duration.ofHours(1)
            first
        }

        when: "56 real minutes later, inside the margin"
        nanos.set(Duration.ofMinutes(56).toNanos())
        clock.instant = NOW - Duration.ofMinutes(4)
        def token = manager.getToken()

        then: "the token is renewed, as its lifetime was one hour, not two"
        1 * endpoint.refresh("rt-1", _) >> second
        token == second.token()
    }

    def "measures the retry interval by elapsed time when the wall clock moves back"() {
        given:
        def clock = new MutableClock(NOW)
        def nanos = new AtomicLong()
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint     : endpoint,
                              clock        : clock,
                              ticker       : { nanos.get() } as LongSupplier,
                              retryInterval: Duration.ofSeconds(10)])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def failed = Duration.ofMinutes(59)

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the refresh fails with a transient error"
        nanos.set(failed.toNanos())
        clock.instant = NOW + failed
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(503, null, null) }
        0 * endpoint.issue(_, _)

        when: "5 seconds pass while the wall clock moves back 30 seconds"
        nanos.set((failed + Duration.ofSeconds(5)).toNanos())
        clock.instant = NOW + failed - Duration.ofSeconds(30)
        def kept = manager.getToken()

        then: "still within the retry interval"
        0 * endpoint._
        kept == first.token()

        when: "10 seconds have passed"
        nanos.set((failed + Duration.ofSeconds(10)).toNanos())
        def renewed = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()
    }

    def "keeps the cached token after a failed renewal with the longest retry interval"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint        : endpoint,
                              clock           : clock,
                              retryInterval   : Duration.ofSeconds(Long.MAX_VALUE),
                              maxRetryInterval: Duration.ofSeconds(Long.MAX_VALUE)])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def failed = NOW + Duration.ofMinutes(56)

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the refresh fails with a transient error"
        clock.instant = failed
        def kept = manager.getToken()

        then: "the cached token is returned"
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(503, null, null) }
        0 * endpoint.issue(_, _)
        kept == first.token()

        when: "a later call while the token is still usable"
        clock.instant = failed + Duration.ofMinutes(1)
        def again = manager.getToken()

        then: "sends no request"
        0 * endpoint._
        again == first.token()
    }

    // Early attempt: the first renewal after the cached token stops being usable is sent even during the delay,
    // once per token

    def "sends one request when the cached token enters the safety margin during the delay"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the refresh fails with a transient error 39 seconds before expiry, so no request until 59:31"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(21)
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "9 seconds later the cached token reaches the safety margin, within the delay"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        def renewed = manager.getToken()

        then: "the endpoint has recovered, and the caller gets a new token instead of a failure"
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()
    }

    def "keeps the delay schedule after the early request fails, and sends no second one for the same token"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])
        def early = unavailable()
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the refresh fails 39 seconds before expiry, so no request until 59:31"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(21)
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "at the safety margin, the early request fails too"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        def thrownEarly = failureOf { manager.getToken() }

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw early }
        thrownEarly.is(early)

        when: "half a second later"
        clock.instant = NOW + Duration.ofMillis(Duration.ofMinutes(59).plusSeconds(30).toMillis() + 500)
        def copy = failureOf { manager.getToken() } as LineWorksAuthException

        then: "no second early request; the delay still ends at 59:31, and the copy is of the latest failure"
        0 * endpoint._
        copy.cause.is(early)
        copy.message.startsWith("Token renewal failed recently; next attempt in PT0.5S: ")

        when: "the delay has passed"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(31)
        def renewed = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()
    }

    def "sends no second early request after the early one dropped a rejected refresh token"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])

        when: "the refresh fails 39 seconds before expiry, so no request until 59:31"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(21)
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "at the safety margin, the early request finds the refresh token rejected, and the reissue fails"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        failureOf { manager.getToken() }

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw rejectedRt() }
        1 * endpoint.issue(_, _) >> { throw unavailable() }

        when: "half a second later"
        clock.instant = NOW + Duration.ofMillis(Duration.ofMinutes(59).plusSeconds(30).toMillis() + 500)
        def copy = failureOf { manager.getToken() }

        then: "the token without its refresh token has had its early request"
        0 * endpoint._
        copy instanceof LineWorksAuthException
    }

    def "sends one request after invalidate() during the delay (#description)"(
            boolean recovers, String description) {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def early = unavailable()

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the refresh fails and the cached token is kept, so no request until 56:10"
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "a second later the API rejects the token, and the caller asks for a new one"
        clock.instant = NOW + Duration.ofMinutes(56).plusSeconds(1)
        manager.invalidate(first.token())
        def result = failureOrToken { manager.getToken() }

        then: "one request, whose outcome the caller gets"
        1 * endpoint.refresh("rt-1", _) >> {
            if (recovers) return second
            throw early
        }
        recovers ? result == second.token() : result.is(early)

        when: "the next call, a second later"
        clock.instant = NOW + Duration.ofMinutes(56).plusSeconds(2)
        def next = failureOrToken { manager.getToken() }

        then: "the new token, or a copy of the failure without a second early request"
        0 * endpoint._
        recovers ? next == second.token() : (next as LineWorksAuthException).cause.is(early)

        where:
        recovers | description
        true     | "the endpoint has recovered"
        false    | "the request fails"
    }

    def "does not send an early request after invalidate() when the safety margin already used it"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the refresh fails 39 seconds before expiry, then the early request at the safety margin fails too"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(21)
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        failureOf { manager.getToken() }

        then:
        1 * endpoint.issue(_, _) >> first
        2 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "the API rejects the same token within the delay"
        manager.invalidate(first.token())
        def copy = failureOf { manager.getToken() }

        then: "the token already had its early request"
        0 * endpoint._
        copy instanceof LineWorksAuthException
    }

    def "counts a regular request made after the token stopped being usable as its early request"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))

        when: "a minute before expiry the refresh fails and the token is kept: no request until 59:01"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(59)
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "at the safety margin, after the delay, a regular request fails: no request until 59:32"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        failureOf { manager.getToken() }

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "a call within that delay"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(31)
        def copy = failureOf { manager.getToken() }

        then: "sends no early request: the token's first request after it stopped being usable was already sent"
        0 * endpoint._
        copy.message.startsWith("Token renewal failed recently; next attempt in PT1S: ")

        when: "the delay has passed"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(32)
        def renewed = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()
    }

    def "gives the early request back when it is interrupted"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))

        when: "the refresh fails 39 seconds before expiry, so no request until 59:31"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(21)
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "at the safety margin, the early request is interrupted"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        try {
            failureOf { manager.getToken() }
        } finally {
            Thread.interrupted()
        }

        then:
        1 * endpoint.refresh("rt-1", _) >> {
            Thread.currentThread().interrupt()
            throw new LineWorksAuthException("Token request was interrupted", new InterruptedException())
        }

        when: "the next call, right away"
        def renewed = manager.getToken()

        then: "it sends the early request instead"
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()
    }

    def "gives each new token its own early request"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def third = issued("at-3", "rt-3", NOW + Duration.ofHours(3))

        when: "a kept failure, then invalidate(): the early request renews the token"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56).plusSeconds(1)
        manager.invalidate(first.token())
        def renewed = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()

        when: "the same with the new token"
        clock.instant = NOW + Duration.ofMinutes(116)
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(116).plusSeconds(1)
        manager.invalidate(second.token())
        def again = manager.getToken()

        then: "it gets an early request of its own"
        1 * endpoint.refresh("rt-2", _) >> { throw unavailable() }
        1 * endpoint.refresh("rt-2", _) >> third
        again == third.token()
    }

    // Invalidate backoff: invalidate() calls in a row delay the renewal, so an API that keeps rejecting tokens does
    // not get a token request per call

    def "bounds token requests when the API rejects every token and the caller invalidates each one"() {
        given: "an endpoint that always renews, and an API that rejects every token"
        def clock = new MutableClock(NOW)
        def requests = new AtomicInteger()
        def manager = create([endpoint: renewingEndpoint(clock, requests), clock: clock])

        when: "for 10 minutes, a call every 100 ms that invalidates the token it gets"
        def delayed = 0
        for (int i = 0; i < 6000; i++) {
            clock.instant = NOW + Duration.ofMillis(100L * i)
            try {
                manager.invalidate(manager.getToken())
            } catch (LineWorksAuthException e) {
                assert e.error == "invalidate_backoff"
                delayed++
            }
        }

        then: "from the second invalidation the delay doubles from retryInterval up to 1 minute: 16 requests"
        requests.get() == 16
        delayed == 6000 - 16
    }

    def "throws invalidate_backoff, never the rejected token, during the delay after a second invalidation in a row"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(1))
        def third = issued("at-3", "rt-3", NOW + Duration.ofHours(2))

        when: "the API rejects the first token: the next call renews right away"
        manager.getToken()
        manager.invalidate(first.token())
        def renewed = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()

        when: "the API rejects the new token too, and the caller asks again half a second later"
        manager.invalidate(second.token())
        clock.instant = NOW + Duration.ofMillis(500)
        def e = failureOf { manager.getToken() } as LineWorksAuthException

        then: "no request, and an exception that tells the delay apart from a failed request"
        0 * endpoint._
        e.status == 0
        e.error == LineWorksAuthException.INVALIDATE_BACKOFF
        e.error == "invalidate_backoff"
        e.cause == null
        e.message == "The API rejected the access token 2 times in a row; next renewal in PT0.5S"

        when: "the delay has passed"
        clock.instant = NOW + Duration.ofSeconds(1)
        def token = manager.getToken()

        then:
        1 * endpoint.refresh("rt-2", _) >> third
        token == third.token()
    }

    def "counts invalidations in a row only while each token is rejected within a minute (#description)"(
            Duration ticks, Duration wall, int renewals, String description) {
        given:
        def clock = new MutableClock(NOW)
        def nanos = new AtomicLong()
        def requests = new AtomicInteger()
        def manager = create([endpoint: renewingEndpoint(clock, requests),
                              clock   : clock,
                              ticker  : { nanos.get() } as LongSupplier])

        when: "two invalidations in a row, then a third token that lives #description before the API rejects it"
        manager.invalidate(manager.getToken())
        manager.invalidate(manager.getToken())
        nanos.set(Duration.ofSeconds(1).toNanos())
        clock.instant = NOW + Duration.ofSeconds(1)
        def third = manager.getToken()
        nanos.set((Duration.ofSeconds(1) + ticks).toNanos())
        clock.instant = NOW + Duration.ofSeconds(1) + wall
        manager.invalidate(third)
        def result = failureOrToken { manager.getToken() }

        then: "a token that lived a minute starts the count over, so the next call renews right away"
        requests.get() == 3 + renewals
        renewals == 1 ? result instanceof AccessToken : (result as LineWorksAuthException).error == "invalidate_backoff"

        where:
        description                                              | ticks                       | wall                        | renewals
        "a minute"                                               | Duration.ofMinutes(1)       | Duration.ofMinutes(1)       | 1
        "a minute by the wall clock while the ticker slept"      | Duration.ofSeconds(1)       | Duration.ofMinutes(2)       | 1
        "a minute by the ticker while the wall clock moved back" | Duration.ofMinutes(1)       | Duration.ofMinutes(-10)     | 1
        "just under a minute"                                    | Duration.ofMillis(59_999)   | Duration.ofMillis(59_999)   | 0
    }

    def "starts the count over once a token is renewed at its margin instead of invalidated"() {
        given:
        def clock = new MutableClock(NOW)
        def requests = new AtomicInteger()
        def manager = create([endpoint: renewingEndpoint(clock, requests), clock: clock])

        when: "three invalidations in a row, the last renewal at 3 s"
        manager.invalidate(manager.getToken())
        manager.invalidate(manager.getToken())
        clock.instant = NOW + Duration.ofSeconds(1)
        manager.invalidate(manager.getToken())
        clock.instant = NOW + Duration.ofSeconds(3)
        manager.getToken()

        and: "that token lives to its margin and is refreshed, and the API rejects the new one 30 seconds later"
        clock.instant = NOW + Duration.ofMinutes(55).plusSeconds(3)
        def refreshed = manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(55).plusSeconds(33)
        manager.invalidate(refreshed)
        def token = manager.getToken()

        then: "the first invalidation of a new streak renews at once"
        requests.get() == 6
        token != refreshed
    }

    def "warns once, after releasing the lock, on the third invalidation in a row"() {
        given:
        def clock = new MutableClock(NOW)
        def manager = create([endpoint: renewingEndpoint(clock, new AtomicInteger()), clock: clock])
        def handler = new CallingHandler(manager)
        JUL_LOGGER.addHandler(handler)

        when: "two invalidations in a row"
        manager.invalidate(manager.getToken())
        manager.invalidate(manager.getToken())

        then:
        warnings.empty

        when: "the third and the fourth, each after its delay"
        clock.instant = NOW + Duration.ofSeconds(1)
        manager.invalidate(manager.getToken())
        clock.instant = NOW + Duration.ofSeconds(3)
        manager.invalidate(manager.getToken())

        then: "one warning that points at a shared refresh token; a handler that asks for a token gets the delay"
        warnings.collect { new SimpleFormatter().formatMessage(it) } == [
                "The API rejected the access token 3 times in a row; renewals are now delayed. If this keeps" +
                        " happening, check that no other instance or server uses the same refresh token"]
        handler.lockHeld == [false]
        (handler.results[0] as LineWorksAuthException).error == "invalidate_backoff"

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "throws the failure, without an early request, while the failure delay outlasts the invalidate delay"() {
        given: "a 100-second token, renewed with 50 seconds left"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofSeconds(100))
        def third = issued("at-3", "rt-3", NOW + Duration.ofHours(1))

        when: "the API rejects the first token, and the next call renews it"
        manager.getToken()
        manager.invalidate(first.token())
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first
        1 * endpoint.refresh("rt-1", _) >> second

        when: "inside the margin, refreshes fail and keep the token: no request until 57 s"
        [50, 51, 53].each {
            clock.instant = NOW + Duration.ofSeconds(it)
            manager.getToken()
        }

        then:
        3 * endpoint.refresh("rt-2", _) >> { throw unavailable() }

        when: "the API rejects it at 54 s, a second invalidation in a row: that delay ends at 55 s"
        clock.instant = NOW + Duration.ofSeconds(54)
        manager.invalidate(second.token())
        clock.instant = NOW + Duration.ofMillis(54_500)
        def during = failureOf { manager.getToken() } as LineWorksAuthException
        clock.instant = NOW + Duration.ofMillis(55_500)
        def after = failureOf { manager.getToken() } as LineWorksAuthException

        then: "both calls get the failure that ends later, and the token invalidated twice gets no early request"
        0 * endpoint._
        during.message.startsWith("Token renewal failed recently; next attempt in PT2.5S: ")
        after.message.startsWith("Token renewal failed recently; next attempt in PT1.5S: ")

        when: "the failure delay has passed"
        clock.instant = NOW + Duration.ofSeconds(57)
        def token = manager.getToken()

        then:
        1 * endpoint.refresh("rt-2", _) >> third
        token == third.token()
    }

    def "throws invalidate_backoff while the invalidate delay outlasts the failure delay"() {
        given: "a 100-second token, renewed with 50 seconds left"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofSeconds(100))

        when: "the API rejects the first token, the next call renews it, and at 50 s its refresh fails"
        manager.getToken()
        manager.invalidate(first.token())
        manager.getToken()
        clock.instant = NOW + Duration.ofSeconds(50)
        manager.getToken()

        then: "no request until 51 s"
        1 * endpoint.issue(_, _) >> first
        1 * endpoint.refresh("rt-1", _) >> second
        1 * endpoint.refresh("rt-2", _) >> { throw unavailable() }

        when: "the API rejects it at 50.5 s, a second invalidation in a row: no request until 51.5 s"
        clock.instant = NOW + Duration.ofMillis(50_500)
        manager.invalidate(second.token())
        clock.instant = NOW + Duration.ofMillis(50_700)
        def e = failureOf { manager.getToken() } as LineWorksAuthException

        then:
        0 * endpoint._
        e.error == "invalidate_backoff"
        e.message == "The API rejected the access token 2 times in a row; next renewal in PT0.8S"
    }

    def "does not wait for the retry interval after an interrupted refresh"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the refresh is interrupted"
        clock.instant = NOW + Duration.ofMinutes(56)
        def kept = clearingInterrupt { manager.getToken() }.result

        then:
        1 * endpoint.refresh("rt-1", _) >> {
            Thread.currentThread().interrupt()
            throw new LineWorksAuthException("Token request was interrupted", new InterruptedException())
        }
        kept == first.token()

        when: "the next call, right away"
        def renewed = manager.getToken()

        then: "tries again at once"
        1 * endpoint.refresh("rt-1", _) >> second
        renewed == second.token()
    }

    // Backoff: after a failure, no request until the delay has passed, with or without a usable cached token

    def "backs off #gaps between requests while the first issue keeps failing with #description"(
            LineWorksAuthException failure, Duration retry, Duration max, Duration step, Duration runFor,
            List<Long> gaps, String description) {
        given: "a caller that asks for a token every step while every issue fails"
        def clock = new MutableClock(NOW)
        def requests = []
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    requests << clock.instant()
                    throw failure
                },
                refresh: { String refreshToken, Set<String> requested -> throw new IllegalStateException("unexpected refresh") }
        ] as TokenEndpoint
        def overrides = [endpoint: endpoint, clock: clock]
        if (retry != null) overrides.retryInterval = retry
        if (max != null) overrides.maxRetryInterval = max
        def manager = create(overrides)

        when:
        def outcomes = []
        for (def at = NOW; at < NOW + runFor; at += step) {
            clock.instant = at
            outcomes << failureOf { manager.getToken() }
        }

        then: "requests only when the delay has passed, doubling from retryInterval up to the cap"
        (1..<requests.size()).collect { Duration.between(requests[it - 1], requests[it]).seconds } == gaps

        and: "every other call gets a copy of the failure"
        def copies = outcomes.findAll { !it.is(failure) }
        copies.size() == outcomes.size() - requests.size()
        copies.every {
            it instanceof LineWorksAuthException
                    && it.cause.is(failure)
                    && it.status == failure.status
                    && it.error == failure.error
                    && it.message.startsWith("Token renewal failed recently; next attempt in ")
        }

        where:
        description           | failure          | retry                  | max                    | step                   | runFor                    | gaps
        "400, the defaults"   | clientRejected() | null                   | null                   | Duration.ofMillis(500) | Duration.ofMinutes(20)    | [1, 2, 4, 8, 16, 32, 64, 128, 256, 300, 300]
        "503, the defaults"   | unavailable()    | null                   | null                   | Duration.ofMillis(500) | Duration.ofMinutes(5)     | [1, 2, 4, 8, 16, 32, 60, 60, 60]
        "503, 1 s up to 30 s" | unavailable()    | Duration.ofSeconds(1)  | Duration.ofSeconds(30) | Duration.ofMillis(500) | Duration.ofSeconds(150)   | [1, 2, 4, 8, 16, 30, 30, 30]
        "503, 10 min up to 30 min: the cap is never below retryInterval" |
                                unavailable()    | Duration.ofMinutes(10) | Duration.ofMinutes(30) | Duration.ofSeconds(10) | Duration.ofMinutes(35)    | [600, 600, 600]
        "400, 10 min up to 30 min" |
                                clientRejected() | Duration.ofMinutes(10) | Duration.ofMinutes(30) | Duration.ofSeconds(10) | Duration.ofMinutes(35)    | [600, 1200]
        "400, 10 min, no maximum set: the default maximum is raised to retryInterval" |
                                clientRejected() | Duration.ofMinutes(10) | null                   | Duration.ofSeconds(10) | Duration.ofMinutes(35)    | [600, 600, 600]
        "503, 10 min, no maximum set" |
                                unavailable()    | Duration.ofMinutes(10) | null                   | Duration.ofSeconds(10) | Duration.ofMinutes(35)    | [600, 600, 600]
        "400, 2 min, no maximum set: the default maximum stays 5 min" |
                                clientRejected() | Duration.ofMinutes(2)  | null                   | Duration.ofSeconds(10) | Duration.ofMinutes(20)    | [120, 240, 300, 300]
    }

    def "backs off up to #kind after a JWT request fails with #description"(
            LineWorksAuthException failure, String kind, List<Long> gaps, String description) {
        given: "a 1-minute retry interval: the transient cap is then 1 minute, the permanent one 5 minutes"
        def clock = new MutableClock(NOW)
        def requests = []
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    requests << clock.instant()
                    throw failure
                },
                refresh: { String refreshToken, Set<String> requested -> throw new IllegalStateException("unexpected refresh") }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofMinutes(1)])

        when: "a call every 30 seconds for 4 minutes"
        for (def at = NOW; at < NOW + Duration.ofMinutes(4); at += Duration.ofSeconds(30)) {
            clock.instant = at
            failureOf { manager.getToken() }
        }

        then: "a permanent failure doubles the delay, a transient one stays at its 1-minute cap"
        (1..<requests.size()).collect { Duration.between(requests[it - 1], requests[it]).seconds } == gaps

        where:
        description             | failure                                                                     | kind                | gaps
        "400"                   | clientRejected()                                                            | "maxRetryInterval"  | [60, 120]
        "401"                   | new LineWorksAuthException(401, "unauthorized_client", "bad")               | "maxRetryInterval"  | [60, 120]
        "403"                   | new LineWorksAuthException(403, "FORBIDDEN", null)                          | "maxRetryInterval"  | [60, 120]
        "404"                   | new LineWorksAuthException(404, null, null)                                 | "maxRetryInterval"  | [60, 120]
        "408"                   | new LineWorksAuthException(408, null, null)                                 | "the transient cap" | [60, 60, 60]
        "429"                   | new LineWorksAuthException(429, "TOO_MANY_REQUESTS", "Too many requests.")  | "the transient cap" | [60, 60, 60]
        "500"                   | new LineWorksAuthException(500, null, null)                                 | "the transient cap" | [60, 60, 60]
        "503"                   | unavailable()                                                               | "the transient cap" | [60, 60, 60]
        "a 302 redirect"        | new LineWorksAuthException(302, null, null)                                 | "the transient cap" | [60, 60, 60]
        "a transport failure"   | new LineWorksAuthException("Token request could not be sent", new IOException()) | "the transient cap" | [60, 60, 60]
        "a malformed 200 response" | LineWorksAuthException.malformedResponse(200, "missing access_token")    | "the transient cap" | [60, 60, 60]
    }

    def "backs off renewals of a usable cached token by #description"(
            LineWorksAuthException refreshFailure, LineWorksAuthException issueFailure, List<String> sent,
            String description) {
        given: "a 1-minute retry interval: the transient cap is then 1 minute, the permanent one 5 minutes"
        def clock = new MutableClock(NOW)
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def requests = []
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    if (requests.empty) {
                        requests << "issue at 0:00"
                        return first
                    }
                    requests << "issue at ${minutes(clock)}"
                    throw issueFailure
                },
                refresh: { String refreshToken, Set<String> requested ->
                    requests << "refresh at ${minutes(clock)}"
                    throw refreshFailure
                }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofMinutes(1)])
        manager.getToken()

        when: "inside the margin, a call every 30 seconds while the token is usable"
        def tokens = []
        for (def at = NOW + Duration.ofMinutes(55); at < NOW + Duration.ofMinutes(59).plusSeconds(30);
             at += Duration.ofSeconds(30)) {
            clock.instant = at
            tokens << manager.getToken()
        }

        then:
        requests.drop(1) == sent
        tokens.every { it == first.token() }

        where:
        description                                                | refreshFailure | issueFailure     | sent
        "the transient cap after a transient refresh failure"      | unavailable()  | null             | ["refresh at 55:00", "refresh at 56:00", "refresh at 57:00", "refresh at 58:00", "refresh at 59:00"]
        "the JWT failure after a rejected refresh token (permanent)" |
                                                                     rejectedRt()   | clientRejected() | ["refresh at 55:00", "issue at 55:00", "issue at 56:00", "issue at 58:00"]
        "the JWT failure after a rejected refresh token (transient)" |
                                                                     rejectedRt()   | unavailable()    | ["refresh at 55:00", "issue at 55:00", "issue at 56:00", "issue at 57:00", "issue at 58:00", "issue at 59:00"]
    }

    def "tells a later caller how long until the next attempt, in a new copy of the failure each time"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def failure = clientRejected()

        when: "the first issue fails"
        failureOf { manager.getToken() }

        then:
        1 * endpoint.issue(_, _) >> { throw failure }

        when: "two calls a quarter of a second later"
        clock.instant = NOW + Duration.ofMillis(250)
        def first = failureOf { manager.getToken() } as LineWorksAuthException
        def second = failureOf { manager.getToken() } as LineWorksAuthException

        then: "no request; each gets its own copy, not one that says it waited for a concurrent call"
        0 * endpoint._
        [first, second].every {
            it.message == "Token renewal failed recently; next attempt in PT0.75S: " + failure.message
                    && it.status == 400
                    && it.error == "invalid_request"
                    && it.cause.is(failure)
        }
        !first.is(second)
    }

    def "starts over from retryInterval after a renewal succeeds"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def recovered = NOW + Duration.ofSeconds(3)
        def first = issued("at-1", "rt-1", recovered + Duration.ofHours(1))

        when: "two failed issues: without a reset, the next failure would wait 4 seconds"
        failureOf { manager.getToken() }
        clock.instant = NOW + Duration.ofSeconds(1)
        failureOf { manager.getToken() }

        then:
        2 * endpoint.issue(_, _) >> { throw unavailable() }

        when: "the third issue succeeds"
        clock.instant = recovered
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "the token expires and its refresh fails"
        clock.instant = recovered + Duration.ofHours(1)
        failureOf { manager.getToken() }

        then:
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }

        when: "a call one second later"
        clock.instant = recovered + Duration.ofHours(1) + Duration.ofSeconds(1)
        def token = manager.getToken()

        then: "the delay is retryInterval again"
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofHours(3))
        token.accessToken() == "at-2"
    }

    def "ends a backoff delay by whichever count passes it first (#description)"(
            Duration ticks, Duration wall, int requests, String description) {
        given: "a ticker that can stop while the machine sleeps, and a wall clock that can be set back"
        def clock = new MutableClock(NOW)
        def nanos = new AtomicLong()
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, ticker: { nanos.get() } as LongSupplier])

        when: "the first issue fails"
        failureOf { manager.getToken() }

        then:
        1 * endpoint.issue(_, _) >> { throw unavailable() }

        when:
        nanos.set(ticks.toNanos())
        clock.instant = NOW + wall
        failureOrToken { manager.getToken() }

        then:
        requests * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + wall + Duration.ofHours(1))

        where:
        description                                        | ticks                   | wall                    | requests
        "ticker passed it, wall clock did not move"        | Duration.ofSeconds(1)   | Duration.ZERO           | 1
        "wall clock passed it while the ticker slept"      | Duration.ofMillis(10)   | Duration.ofHours(2)     | 1
        "ticker passed it while the wall clock moved back" | Duration.ofSeconds(1)   | Duration.ofMinutes(-10) | 1
        "neither passed it"                                | Duration.ofMillis(999)  | Duration.ofMillis(999)  | 0
        "wall clock moved back, ticker did not pass it"    | Duration.ofMillis(999)  | Duration.ofMinutes(-10) | 0
    }

    def "doubles the delay without overflow, up to the cap: #previous -> #expected"(
            Duration previous, Duration first, Duration cap, Duration expected) {
        expect:
        LineWorksTokenManager.nextDelay(previous, first, cap) == expected

        where:
        previous                                     | first                 | cap                                     | expected
        null                                         | Duration.ofSeconds(1) | Duration.ofMinutes(5)                   | Duration.ofSeconds(1)
        Duration.ofSeconds(1)                        | Duration.ofSeconds(1) | Duration.ofMinutes(5)                   | Duration.ofSeconds(2)
        Duration.ofSeconds(256)                      | Duration.ofSeconds(1) | Duration.ofMinutes(5)                   | Duration.ofMinutes(5)
        Duration.ofMinutes(5)                        | Duration.ofSeconds(1) | Duration.ofMinutes(1)                   | Duration.ofMinutes(1)
        Duration.ofSeconds(Long.MAX_VALUE.intdiv(2) + 1) | Duration.ofSeconds(1) | Duration.ofSeconds(Long.MAX_VALUE)  | Duration.ofSeconds(Long.MAX_VALUE)
        Duration.ofSeconds(Long.MAX_VALUE)           | Duration.ofSeconds(1) | Duration.ofSeconds(Long.MAX_VALUE)      | Duration.ofSeconds(Long.MAX_VALUE)
        null                                         | Duration.ofSeconds(Long.MAX_VALUE) | Duration.ofSeconds(Long.MAX_VALUE) | Duration.ofSeconds(Long.MAX_VALUE)
    }

    def "does not back off after an interrupted first issue"() {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK])
        def recovered = issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "the first issue is interrupted"
        try {
            failureOf { manager.getToken() }
        } finally {
            Thread.interrupted()
        }

        then:
        1 * endpoint.issue(_, _) >> {
            Thread.currentThread().interrupt()
            throw new LineWorksAuthException("Token request was interrupted", new InterruptedException())
        }

        when: "the next call, right away"
        def token = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> recovered
        token == recovered.token()
    }

    def "returns the usable cached token, not the failure, when a renewal that kept it overlapped with the call"() {
        given:
        def clock = new GateClock(new MutableClock(NOW))
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def refreshes = new AtomicInteger()
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> first },
                refresh: { String refreshToken, Set<String> requested ->
                    refreshes.incrementAndGet()
                    throw unavailable()
                }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])
        clock.lock = manager.@lock
        def pool = Executors.newSingleThreadExecutor()
        manager.getToken()
        clock.delegate.instant = NOW + Duration.ofMinutes(56)

        when: "a caller reads the last failure, none yet, and stops right before it takes the lock"
        def waiter = pool.submit({
            clock.gated = Thread.currentThread()
            manager.getToken()
        } as Callable)
        assert clock.parked.await(5, TimeUnit.SECONDS)

        and: "meanwhile a renewal fails and keeps the token, and its retry interval passes"
        assert manager.getToken() == first.token()
        clock.delegate.instant = NOW + Duration.ofMinutes(56).plusSeconds(2)
        clock.resume.countDown()
        def token = waiter.get(5, TimeUnit.SECONDS)

        then: "the caller gets the usable token, without a request"
        token == first.token()
        refreshes.get() == 1

        cleanup:
        clock.resume.countDown()
        pool.shutdownNow()
    }

    def "shares a failure with a caller that read the last failure while the renewal was still running"() {
        given: "a renewal that stops after its refresh failed and before it decides to throw"
        def clock = new KeepGateClock(new MutableClock(NOW))
        def refreshes = new AtomicInteger()
        def failure = unavailable()
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> issued("at-1", "rt-1", NOW + Duration.ofHours(1)) },
                refresh: { String refreshToken, Set<String> requested ->
                    refreshes.incrementAndGet()
                    throw failure
                }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])
        manager.getToken()
        clock.delegate.instant = NOW + Duration.ofMinutes(59).plusSeconds(25)
        def pool = Executors.newFixedThreadPool(2)

        when: "with 35 seconds left, the refresh fails and the renewal stops before rechecking the token"
        def renewer = pool.submit({
            clock.gated = Thread.currentThread()
            failureOrToken { manager.getToken() }
        } as Callable)
        assert clock.parked.await(5, TimeUnit.SECONDS)

        and: "the token is no longer usable, and another caller reads the last failure and waits for the renewal"
        clock.delegate.instant = NOW + Duration.ofMinutes(59).plusSeconds(35)
        def waiter = pool.submit({ failureOrToken { manager.getToken() } } as Callable)
        awaitQueued(manager, 1)
        clock.resume.countDown()

        then: "the renewal throws, and the waiting caller gets that failure instead of sending its own request"
        renewer.get(5, TimeUnit.SECONDS).is(failure)
        def shared = waiter.get(5, TimeUnit.SECONDS) as LineWorksAuthException
        shared.cause.is(failure)
        shared.message.startsWith("Token renewal failed in a concurrent call: ")
        refreshes.get() == 1

        cleanup:
        clock.resume.countDown()
        pool.shutdownNow()
    }

    def "does not try early right after a renewal that failed once the token was no longer usable"() {
        given: "a token with 35 seconds left: past the margin but still usable"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(25)

        when: "the refresh takes 10 seconds and fails, so the token is no longer usable when it ends"
        def first = failureOf { manager.getToken() }

        then:
        1 * endpoint.refresh(_, _) >> {
            clock.instant = clock.instant + Duration.ofSeconds(10)
            throw unavailable()
        }
        first instanceof LineWorksAuthException

        when: "the next call, within the delay"
        def next = failureOf { manager.getToken() }

        then: "that request was the token's early attempt; no other is sent"
        0 * endpoint._
        next.message.startsWith("Token renewal failed recently; ")
    }

    def "keeps the early attempt used when the thread is interrupted after the failure was recorded"() {
        given: "a token with 25 seconds left: no longer usable"
        def clock = new InterruptingClock(new MutableClock(NOW))
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        manager.getToken()
        clock.delegate.instant = NOW + Duration.ofMinutes(59).plusSeconds(35)

        when: "the refresh fails, and the thread is interrupted right after the failure was recorded"
        try {
            failureOf { manager.getToken() }
        } finally {
            Thread.interrupted()
        }

        then:
        1 * endpoint.refresh(_, _) >> { throw unavailable() }

        when: "the next call, within the delay"
        def next = failureOf { manager.getToken() }

        then: "the failed request used the early attempt; no other is sent"
        0 * endpoint._
        next.message.startsWith("Token renewal failed recently; ")
    }

    def "keeps the failure for later callers when an Error ends the renewal after the failure was recorded"() {
        given: "a token with 25 seconds left, and a clock that fails once the refresh failure was recorded"
        def clock = new HookClock(new MutableClock(NOW), { HookClock c ->
            if (inManagerMethod("keepOrThrow") && !inManagerMethod("recordFailure")) {
                c.fired = true
                throw new Error("clock failed")
            }
        })
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        manager.getToken()
        clock.delegate.instant = NOW + Duration.ofMinutes(59).plusSeconds(35)
        clock.armed = true

        when: "the refresh fails, and an Error comes right after the failure was recorded"
        def first = failureOf { manager.getToken() }

        then:
        1 * endpoint.refresh(_, _) >> { throw unavailable() }
        first instanceof Error

        when: "the next call, within the delay"
        def next = failureOf { manager.getToken() }

        then: "it gets the failure, not a NullPointerException"
        0 * endpoint._
        next instanceof LineWorksAuthException
        next.message.startsWith("Token renewal failed recently; ")
    }

    def "leaves the early attempt when the failed renewal returned the cached token, however late the clock is read"() {
        given: "a token with 30.3 seconds left, and a clock that jumps 0.5 seconds if read after the renewal"
        // The hook does not fire while the manager decides the early attempt from the clock reading it throws or
        // returns with. It is there to fail this spec if a later reading, after the renewal, decides it instead.
        def clock = new HookClock(new MutableClock(NOW), { HookClock c ->
            if (inManagerMethod("renewUsingEarlyAttempt") && !inManagerMethod("renewOrRecordFailure")) {
                c.fired = true
                c.delegate.instant = c.delegate.instant + Duration.ofMillis(500)
            }
        })
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        manager.getToken()
        clock.delegate.instant = NOW + Duration.ofMinutes(59).plusMillis(29_700)
        clock.armed = true

        when: "the refresh fails while the token is usable, so the cached token is returned"
        def kept = manager.getToken()

        then:
        1 * endpoint.refresh(_, _) >> { throw unavailable() }
        kept.accessToken() == "at-1"

        when: "0.5 seconds later, inside the delay, the token is no longer usable"
        clock.delegate.instant = NOW + Duration.ofMinutes(59).plusMillis(30_200)
        manager.getToken()

        then: "the token's early attempt is still there"
        1 * endpoint.refresh(_, _) >> issued("at-2", "rt-2", NOW + Duration.ofHours(2))
    }

    def "keeps the failure for later callers when the thread is interrupted after the failure was recorded"() {
        given: "a clock that interrupts the renewing thread while it records the failed issue"
        def clock = new InterruptingClock(new MutableClock(NOW))
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def failure = unavailable()

        when: "the first issue fails, and the thread is interrupted right after the failure was recorded"
        def first = clearingInterrupt { failureOf { manager.getToken() } }.result

        then:
        1 * endpoint.issue(_, _) >> { throw failure }
        first.is(failure)

        when: "the next call, within the delay"
        def next = failureOf { manager.getToken() }

        then: "it gets a copy of that failure, not a NullPointerException"
        0 * endpoint._
        next instanceof LineWorksAuthException
        next.cause.is(failure)
    }

    def "does not share an interrupted renewal with the callers waiting for it"() {
        given:
        def interrupted = new LineWorksAuthException("Token request was interrupted", new InterruptedException())
        def recovered = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def issueCalls = new AtomicInteger()
        LineWorksTokenManager manager
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    if (issueCalls.incrementAndGet() > 1) return recovered
                    // Interrupt only once the other caller is queued on the lock, so it waits for this request.
                    awaitQueued(manager, 1)
                    Thread.currentThread().interrupt()
                    throw interrupted
                },
                refresh: { String refreshToken, Set<String> requested -> throw new IllegalStateException("unexpected refresh") }
        ] as TokenEndpoint
        manager = create([endpoint: endpoint, clock: CLOCK])

        when:
        def outcomes = runTogether(2, {}) {
            try {
                manager.getToken()
            } catch (LineWorksAuthException e) {
                // Clear the flag so the pool thread is not left interrupted.
                assert Thread.interrupted()
                e
            }
        }

        then: "the interrupted caller gets its failure, and the waiting one renews on its own"
        issueCalls.get() == 2
        outcomes.count { it.is(interrupted) } == 1
        outcomes.count { it == recovered.token() } == 1
    }

    def "returns the cached token without reissuing when the refresh is interrupted while it is usable"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def interrupted = new LineWorksAuthException("Token request was interrupted", new InterruptedException())

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> first

        when: "inside the margin, the refresh is interrupted"
        clock.instant = NOW + Duration.ofMinutes(56)
        def call = clearingInterrupt { manager.getToken() }
        def token = call.result
        def interruptKept = call.interrupted

        then:
        1 * endpoint.refresh("rt-1", _) >> {
            Thread.currentThread().interrupt()
            throw interrupted
        }
        0 * endpoint.issue(_, _)
        token == first.token()
        interruptKept

        and:
        warnings.size() == 1
        warnings[0].message.startsWith("Token refresh was interrupted")
        warnings[0].thrown.is(interrupted)
    }

    def "throws the interrupted refresh without reissuing when the cached token is not usable"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def interrupted = new LineWorksAuthException("Token request was interrupted", new InterruptedException())

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "at the safety margin, the refresh is interrupted"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        def call = clearingInterrupt { failureOf { manager.getToken() } }

        then:
        1 * endpoint.refresh("rt-1", _) >> {
            Thread.currentThread().interrupt()
            throw interrupted
        }
        0 * endpoint.issue(_, _)
        call.result.is(interrupted)
        call.interrupted
    }

    def "logs the cached-token warning after releasing the lock, so a handler that calls getToken() does not renew again"() {
        given:
        def clock = new MutableClock(NOW)
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def issueCalls = new AtomicInteger()
        def refreshCalls = new AtomicInteger()
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    if (issueCalls.incrementAndGet() == 1) return first
                    throw new LineWorksAuthException(503, "temporarily_unavailable", "try again")
                },
                refresh: { String refreshToken, Set<String> requested ->
                    refreshCalls.incrementAndGet()
                    throw new LineWorksAuthException(503, "temporarily_unavailable", "try again")
                }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])
        def handler = new CallingHandler(manager)

        when: "inside the margin, every renewal fails and the warning handler asks for a token"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56)
        JUL_LOGGER.addHandler(handler)
        def token = manager.getToken()

        then: "one refresh and no reissue; the handler runs outside the lock and gets the kept token"
        token == first.token()
        refreshCalls.get() == 1
        issueCalls.get() == 1
        handler.lockHeld == [false]
        handler.results == [first.token()]

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "backs off #gaps between renewals while each token comes back with #description, and returns it meanwhile"(
            Duration life, List<Long> gaps, String description) {
        given: "an endpoint whose every token lives no longer than the 30-second safety margin"
        def clock = new MutableClock(NOW)
        def requests = []
        def count = 0
        def next = {
            requests << clock.instant()
            count++
            issued("at-$count", "rt-$count", clock.instant() + life)
        }
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> next() },
                refresh: { String refreshToken, Set<String> requested -> next() }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when: "a caller asks for a token every 100 ms for 20 seconds"
        def outcomes = []
        for (def at = NOW; at < NOW + Duration.ofSeconds(20); at += Duration.ofMillis(100)) {
            clock.instant = at
            outcomes << outcomeOf { manager.getToken() }
        }

        then: "requests only when the delay has passed, doubling from retryInterval"
        (1..<requests.size()).collect { Duration.between(requests[it - 1], requests[it]).seconds } == gaps

        and: "every call gets the latest token"
        outcomes.every { it instanceof AccessToken }

        where:
        description                                        | life                   | gaps
        "20 seconds"                                       | Duration.ofSeconds(20) | [1, 2, 4, 8]
        "30 seconds, the safety margin"                    | Duration.ofSeconds(30) | [1, 2, 4, 8]
    }

    def "spaces requests #gaps ms apart when each token comes back with #description"(
            Duration before, Duration life, Duration after, List<Long> gaps, String description) {
        given: "an endpoint that takes #before before it reads its clock and #after after it"
        def clock = new MutableClock(NOW)
        def requests = []
        def count = 0
        def next = {
            requests << clock.instant()
            count++
            clock.instant = clock.instant() + before
            def token = issued("at-$count", "rt-$count", clock.instant() + life)
            clock.instant = clock.instant() + after
            token
        }
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> next() },
                refresh: { String refreshToken, Set<String> requested -> next() }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when: "a caller asks for a token every 100 ms for 20 seconds"
        def outcomes = []
        while (clock.instant() < NOW + Duration.ofSeconds(20)) {
            outcomes << outcomeOf { manager.getToken() }
            clock.instant = clock.instant() + Duration.ofMillis(100)
        }

        then:
        (1..<requests.size()).collect { Duration.between(requests[it - 1], requests[it]).toMillis() } == gaps

        and: "every call gets the latest token"
        outcomes.every { it instanceof AccessToken }

        where:
        description                                                      | before                | life                   | after                 | gaps
        "the safety margin left, read 1 second after the request starts" | Duration.ofSeconds(1) | Duration.ofSeconds(30) | Duration.ZERO         | [2000, 3000, 5000, 9000]
        "29 seconds left, after a response that takes 2 seconds"        | Duration.ZERO         | Duration.ofSeconds(31) | Duration.ofSeconds(2) | [3000, 4000, 6000]
        "1 second more than the safety margin left: no delay"            | Duration.ZERO         | Duration.ofSeconds(31) | Duration.ZERO         | [1000] * 19
    }

    def "sends one request when a token that came back inside the safety margin expires during the delay"() {
        given: "a 10-second retry interval and an endpoint whose tokens live 5 seconds"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])

        when:
        def first = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(5))
        first.accessToken() == "at-1"

        when: "inside the delay, before the token expires"
        clock.instant = NOW + Duration.ofSeconds(4)
        def kept = manager.getToken()

        then: "the token, without a request"
        0 * endpoint._
        kept.accessToken() == "at-1"

        when: "inside the delay, after the token expired"
        clock.instant = NOW + Duration.ofSeconds(6)
        def renewed = manager.getToken()
        def again = manager.getToken()

        then: "one request, and the next call gets its token"
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofSeconds(11))
        0 * endpoint._
        renewed.accessToken() == "at-2"
        again.accessToken() == "at-2"
    }

    def "throws without a request during the delay after the endpoint returned a token that has already expired"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when: "the token expires at the moment it was requested"
        def first = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW)

        when: "the calls during the delay"
        clock.instant = NOW + Duration.ofMillis(500)
        def next = failureOf { manager.getToken() }

        then: "no request; a failure that says why"
        0 * endpoint._
        next instanceof LineWorksAuthException
        next.status == 0
        next.cause == null
        next.message == "The token endpoint returned a token that expires within the safety margin PT30S; next" +
                " renewal in PT0.5S"

        when: "after the delay"
        clock.instant = NOW + Duration.ofSeconds(1)
        def renewed = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofHours(1))
        renewed.accessToken() == "at-2"
        first.accessToken() == "at-1"
    }

    def "stops delaying once a token comes back with a normal lifetime"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when: "a short token, then after the delay a normal one"
        manager.getToken()
        clock.instant = NOW + Duration.ofSeconds(1)
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(20))
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofSeconds(1) + Duration.ofHours(1))

        when: "the normal token reaches its margin"
        clock.instant = NOW + Duration.ofSeconds(1) + Duration.ofMinutes(56)
        def renewed = manager.getToken()

        then: "it is renewed at once"
        1 * endpoint.refresh("rt-2", _) >> issued("at-3", "rt-3", clock.instant() + Duration.ofHours(1))
        renewed.accessToken() == "at-3"
    }

    def "returns a short-lived token that has not expired when the renewal after its delay fails"() {
        given: "a token that lives 20 seconds"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(20))
        manager.getToken()

        when: "after the delay, the refresh fails"
        clock.instant = NOW + Duration.ofMillis(1500)
        def kept = manager.getToken()

        then: "the token, with 18.5 seconds left, instead of the failure"
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }
        kept.accessToken() == "at-1"
    }

    def "returns a short-lived token that has not expired after its refresh token is rejected and the reissue fails"() {
        given: "a token that lives 20 seconds"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        manager.getToken()
        clock.instant = NOW + Duration.ofMillis(1500)
        def kept = manager.getToken()

        then: "after the delay the refresh token is rejected and the reissue fails, so the token is kept without it"
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(20))
        1 * endpoint.refresh("rt-1", _) >> {
            throw new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
        }
        1 * endpoint.issue(_, _) >> { throw unavailable() }
        kept.accessToken() == "at-1"
    }

    def "sends no request during the delay after a token that expired before its response arrived"() {
        given: "an endpoint whose token lives 1 second, read before a response that takes 2 seconds"
        def clock = new MutableClock(NOW)
        def count = 0
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    count++
                    def token = issued("at-$count", "rt-$count", clock.instant() + Duration.ofSeconds(1))
                    clock.instant = clock.instant() + Duration.ofSeconds(2)
                    token
                },
                refresh: { String refreshToken, Set<String> requested -> throw new AssertionError("no refresh expected") }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        def first = manager.getToken()
        clock.instant = clock.instant() + Duration.ofMillis(100)
        def next = outcomeOf { manager.getToken() }

        then: "the expired token came back once, and the next call waits for the delay without an early request"
        first.accessToken() == "at-1"
        count == 1
        next instanceof LineWorksAuthException
        next.message.startsWith("The token endpoint returned a token that expires within the safety margin PT30S")
    }

    def "warns with the time the token has left when it comes back"() {
        given: "an endpoint whose token lives 31 seconds, read before a response that takes 2 seconds"
        def clock = new MutableClock(NOW)
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    def token = issued("at-1", "rt-1", clock.instant() + Duration.ofSeconds(31))
                    clock.instant = clock.instant() + Duration.ofSeconds(2)
                    token
                },
                refresh: { String refreshToken, Set<String> requested -> throw new AssertionError("no refresh expected") }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        manager.getToken()

        then: "29 seconds, not the 31-second lifetime"
        def shortLived = warnings.findAll { it.message.startsWith("The token endpoint returned a token") }
        shortLived.size() == 1
        new SimpleFormatter().formatMessage(shortLived[0]).startsWith(
                "The token endpoint returned a token that expires in PT29S, within the safety margin PT30S")
    }

    def "returns a short-lived token that has not expired to a log handler that calls getToken()"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def handler = new CallingHandler(manager)
        JUL_LOGGER.addHandler(handler)

        when: "the first token lives 20 seconds, so its warning is logged"
        def token = manager.getToken()

        then: "the handler's call gets that token"
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(20))
        0 * endpoint._
        token.accessToken() == "at-1"
        !handler.results.empty
        handler.results.every { it == token }

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "warns once when a token comes back inside the safety margin"() {
        given:
        def clock = new MutableClock(NOW)
        def count = 0
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> issued("at-${++count}", "rt", clock.instant() + Duration.ofSeconds(20)) },
                refresh: { String refreshToken, Set<String> requested -> issued("at-${++count}", "rt", clock.instant() + Duration.ofSeconds(20)) }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        manager.getToken()
        clock.instant = NOW + Duration.ofSeconds(1)
        manager.getToken()

        then:
        count == 2
        def shortLived = warnings.findAll { it.message.startsWith("The token endpoint returned a token") }
        shortLived.size() == 1
        new SimpleFormatter().formatMessage(shortLived[0]) == "The token endpoint returned a token that expires in PT20S," +
                " within the safety margin PT30S; renewals are delayed and the token is returned until it expires"
    }

    def "logs the margin warning once after releasing the lock, even when its handler calls getToken()"() {
        given: "a margin longer than the token lifetime, so each call renews"
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK, margin: Duration.ofHours(2)])
        def handler = new CallingHandler(manager)
        JUL_LOGGER.addHandler(handler)

        when:
        def token = manager.getToken()

        then: "the handler's call gets the stored token without renewing while the messages are written"
        1 * endpoint.issue(_, _) >> first
        0 * endpoint._
        token == first.token()
        handler.lockHeld == [false]
        handler.results == [first.token()]

        and:
        warnings.size() == 1
        warnings[0].message.startsWith("Refresh margin")

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "does not renew again when a log handler calls getToken() while the messages of a failed renewal are written"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def issueFailure = new LineWorksAuthException(400, "invalid_request", "client_id or client_secret is not valid.")
        def handler = new CallingHandler(manager, Level.FINE)
        def level = JUL_LOGGER.level

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "at the safety margin, the refresh and the reissue fail, and the DEBUG handler asks for a token"
        JUL_LOGGER.level = Level.FINE
        JUL_LOGGER.addHandler(handler)
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        manager.getToken()

        then: "one refresh and one reissue; the caller gets the failure"
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(401, "unauthorized_client", "bad refresh token") }
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        def e = thrown(LineWorksAuthException)
        e.is(issueFailure)

        and: "the handler's call gets a copy of that failure instead of renewing"
        handler.lockHeld == [false]
        handler.results.size() == 1
        with(handler.results[0] as LineWorksAuthException) {
            cause.is(issueFailure)
            status == 400
            error == "invalid_request"
        }

        cleanup:
        JUL_LOGGER.removeHandler(handler)
        JUL_LOGGER.level = level
    }

    def "gives a log handler the failure of the renewal being logged, not an earlier one"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def earlier = new LineWorksAuthException(503, "temporarily_unavailable", "try again")
        def interrupted = new LineWorksAuthException("Token request was interrupted", new InterruptedException())
        def handler = new CallingHandler(manager, Level.FINE)
        def level = JUL_LOGGER.level

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "at the safety margin, the refresh fails with a transient error: the last failure is stored"
        JUL_LOGGER.level = Level.FINE
        JUL_LOGGER.addHandler(handler)
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        failureOf { manager.getToken() }

        then: "the refresh token is kept, and nothing is logged"
        1 * endpoint.refresh("rt-1", _) >> { throw earlier }
        0 * endpoint.issue(_, _)
        handler.results.isEmpty()

        when: "after the retry interval, the next refresh fails and its reissue is interrupted, which is not stored"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(31)
        def thrownByCall = failureOf { manager.getToken() }
        def interruptKept = Thread.interrupted()

        then: "the handler of this call gets a copy of the interrupt, not of the earlier failure"
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(401, "unauthorized_client", "bad") }
        1 * endpoint.issue(_, _) >> {
            Thread.currentThread().interrupt()
            throw interrupted
        }
        thrownByCall.is(interrupted)
        interruptKept
        handler.results.size() == 1
        (handler.results[0] as LineWorksAuthException).cause.is(interrupted)

        cleanup:
        JUL_LOGGER.removeHandler(handler)
        JUL_LOGGER.level = level
        Thread.interrupted()
    }

    def "warns after releasing the lock when the granted scopes differ from the #basis ones"(
            String basis, Set<String> firstScopes, Set<String> secondScopes, String expected) {
        given:
        def clock = new MutableClock(NOW)
        def first = new IssuedToken(new AccessToken("at-1", firstScopes, NOW + Duration.ofHours(1)), "rt-1")
        def second = new IssuedToken(new AccessToken("at-2", secondScopes, NOW + Duration.ofHours(2)), "rt-2")
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, scopes: ["bot", "user.read"] as Set])
        def handler = new CallingHandler(manager)
        JUL_LOGGER.addHandler(handler)

        when: "a token is issued, then refreshed inside the margin"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()

        then:
        1 * endpoint.issue(_, ["bot", "user.read"] as Set) >> first
        1 * endpoint.refresh("rt-1", firstScopes) >> second
        0 * endpoint._

        and: "one warning with counts only, logged outside the lock; the handler gets the cached token"
        warnings.collect { new SimpleFormatter().formatMessage(it) } == [expected]
        handler.lockHeld == [false]
        handler.results.every { it instanceof AccessToken }

        cleanup:
        JUL_LOGGER.removeHandler(handler)

        where:
        basis                | firstScopes                       | secondScopes             | expected
        "requested"          | ["bot"] as Set                    | ["bot"] as Set           | "Granted scopes differ from requested scopes (1 granted, 2 requested)"
        "previously granted" | ["bot", "user.read"] as Set       | ["bot"] as Set           | "Granted scopes differ from previously granted scopes (1 granted, 2 previously granted)"
    }

    def "never logs scope values, even a token a response repeated as a scope"() {
        given:
        def clock = new MutableClock(NOW)
        def firstScopes = ["bot", "at-1-secret", "client-secret"] as Set
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> new IssuedToken(new AccessToken("at-1-secret", firstScopes, NOW + Duration.ofHours(1)), "rt-1")
        1 * endpoint.refresh("rt-1", firstScopes) >> new IssuedToken(
                new AccessToken("at-2", ["bot", "user.read"] as Set, NOW + Duration.ofHours(2)), "rt-2")

        and: "both warnings give counts only"
        def messages = warnings.collect { new SimpleFormatter().formatMessage(it) }
        messages == ["Granted scopes differ from requested scopes (3 granted, 1 requested)",
                     "Granted scopes differ from previously granted scopes (2 granted, 3 previously granted)"]
        messages.every { !it.contains("secret") }
    }

    def "does not warn when the granted scopes match the requested ones in a different order"() {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK, scopes: ["bot", "user.read"] as LinkedHashSet])

        when:
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> new IssuedToken(
                new AccessToken("at-1", ["user.read", "bot"] as LinkedHashSet, NOW + Duration.ofHours(1)), "rt-1")
        warnings.isEmpty()
    }

    def "returns the renewed token and logs the rest when a log handler throws"() {
        given: "a renewal that logs two warnings, and a handler that throws on the first"
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK, margin: Duration.ofHours(2),
                              scopes  : ["bot", "user.read"] as Set])
        def renewed = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def published = []
        def handler = new ThrowingHandler(published)
        JUL_LOGGER.addHandler(handler)

        when:
        def token = manager.getToken()

        then: "the handler's failure does not replace the token, and the second warning is still logged"
        1 * endpoint.issue(_, _) >> renewed
        token == renewed.token()
        published.size() == 2

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "throws the renewal failure unchanged when a log handler throws"() {
        given: "a refresh that fails and logs at DEBUG, then a reissue that fails too"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshFailure = new LineWorksAuthException(401, "unauthorized_client", "bad refresh token")
        def issueFailure = new LineWorksAuthException(400, "invalid_request", "client_id or client_secret is not valid.")
        def published = []
        def handler = new ThrowingHandler(published)
        def level = JUL_LOGGER.level

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "at the safety margin, every renewal fails while the handler throws"
        JUL_LOGGER.level = Level.FINE
        JUL_LOGGER.addHandler(handler)
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        manager.getToken()

        then: "the caller gets the renewal failure; the handler's exception is not attached to that shared object"
        1 * endpoint.refresh("rt-1", _) >> { throw refreshFailure }
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        def e = thrown(LineWorksAuthException)
        e.is(issueFailure)
        published.size() == 1
        e.suppressed as List == [refreshFailure]

        cleanup:
        JUL_LOGGER.removeHandler(handler)
        JUL_LOGGER.level = level
    }

    def "does not renew again when getToken() is called on the renewing thread (#description)"(
            boolean cached, Closure check, String description) {
        given: "an endpoint that calls getToken() from inside its request, as a synchronous log handler might"
        def clock = new MutableClock(NOW)
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def requests = new AtomicInteger()
        def nested = []
        LineWorksTokenManager manager
        Closure callBack = {
            // Cut the recursion the unguarded code runs into, so a failing run ends quickly.
            if (requests.incrementAndGet() > 3) throw new IllegalStateException("recursed")
            try {
                nested << manager.getToken()
            } catch (RuntimeException e) {
                nested << e
            }
        }
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    if (!cached) callBack()
                    first
                },
                refresh: { String refreshToken, Set<String> requested ->
                    callBack()
                    second
                }
        ] as TokenEndpoint
        manager = create([endpoint: endpoint, clock: clock])

        when:
        if (cached) {
            manager.getToken()
            clock.instant = NOW + Duration.ofMinutes(56)
        }
        def token = manager.getToken()

        then: "one request; the nested call does not send another"
        token == (cached ? second : first).token()
        requests.get() == 1
        nested.size() == 1
        check(nested[0], first.token())

        where:
        description                                  | cached | check
        "returns the usable cached token"            | true   | { result, cachedToken -> result == cachedToken }
        "throws when there is no usable cached token" | false  | { result, cachedToken ->
            result instanceof IllegalStateException
                    && result.message == "getToken() was called while this thread renews the token or logs about it," +
                    " for example from a log handler, and there is no usable cached token"
        }
    }

    /** A log handler that records each record and throws on the first one, like a broken bot forwarder. */
    static class ThrowingHandler extends Handler {
        final List<LogRecord> published

        ThrowingHandler(List<LogRecord> published) {
            this.published = published
        }

        @Override
        void publish(LogRecord record) {
            published << record
            if (published.size() == 1) throw new IllegalStateException("handler failed")
        }

        @Override
        void flush() {}

        @Override
        void close() {}
    }

    /** A log handler that calls getToken() on each WARNING, like one that forwards warnings to a bot. */
    static class CallingHandler extends Handler {
        final LineWorksTokenManager manager
        final Level level
        final List<Boolean> lockHeld = []
        final List results = []

        CallingHandler(LineWorksTokenManager manager, Level level = Level.WARNING) {
            this.manager = manager
            this.level = level
        }

        @Override
        void publish(LogRecord record) {
            // Cut the recursion the old code runs into, so a failing run ends quickly.
            if (record.level != level || lockHeld.size() >= 3) return
            lockHeld << manager.@lock.heldByCurrentThread
            try {
                results << manager.getToken()
            } catch (RuntimeException e) {
                results << e
            }
        }

        @Override
        void flush() {}

        @Override
        void close() {}
    }

    /** Waits until {@code count} threads are queued on the manager's lock, up to 5 seconds. */
    static void awaitQueued(LineWorksTokenManager manager, int count) {
        def deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (manager.@lock.queueLength < count && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
    }

    /** Starts {@code threads} callers at once and returns their results; {@code register} runs before the start. */
    static List runTogether(int threads, Closure register, Closure call) {
        def pool = Executors.newFixedThreadPool(threads)
        def ready = new CountDownLatch(threads)
        def start = new CountDownLatch(1)
        try {
            def futures = (1..threads).collect {
                pool.submit({
                    register()
                    ready.countDown()
                    start.await()
                    call()
                } as Callable)
            }
            assert ready.await(5, TimeUnit.SECONDS)
            start.countDown()
            futures.collect { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Waits until every thread is parked (for example on the manager's lock), up to 5 seconds. */
    static void awaitParked(Collection<Thread> threads) {
        def deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (threads.every { it.state in [Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.BLOCKED] }) return
            Thread.sleep(10)
        }
    }

    /**
     * A clock that stops the {@code gated} thread once, inside the manager's {@code isUsable} check made before it
     * takes the lock: the point after {@code getToken()} has read the last failure and before it waits for the lock.
     */
    static class GateClock extends Clock {
        final MutableClock delegate
        final CountDownLatch parked = new CountDownLatch(1)
        final CountDownLatch resume = new CountDownLatch(1)
        volatile Thread gated
        volatile ReentrantLock lock

        GateClock(MutableClock delegate) {
            this.delegate = delegate
        }

        @Override
        Instant instant() {
            if (Thread.currentThread().is(gated) && parked.count > 0 && !lock.heldByCurrentThread && inIsUsable()) {
                parked.countDown()
                assert resume.await(5, TimeUnit.SECONDS)
            }
            delegate.instant()
        }

        private static boolean inIsUsable() {
            Thread.currentThread().stackTrace.any {
                it.className == LineWorksTokenManager.name && it.methodName == "isUsable"
            }
        }

        @Override
        ZoneId getZone() {
            delegate.zone
        }

        @Override
        Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException()
        }
    }

    /** What {@code call} returns, or what it throws. */
    static Object outcomeOf(Closure call) {
        try {
            call()
        } catch (Throwable t) {
            t
        }
    }

    /** Runs {@code call}, then clears the interrupt flag, so a test that interrupts itself leaves no flag behind. */
    static Map clearingInterrupt(Closure call) {
        try {
            [result: call(), interrupted: Thread.interrupted()]
        } finally {
            Thread.interrupted()
        }
    }

    /** A clock that runs {@code hook} on each read once armed, until the hook sets {@code fired}. */
    static class HookClock extends Clock {
        final MutableClock delegate
        final Closure hook
        boolean armed
        boolean fired

        HookClock(MutableClock delegate, Closure hook) {
            this.delegate = delegate
            this.hook = hook
        }

        @Override
        Instant instant() {
            if (armed && !fired) hook(this)
            delegate.instant()
        }

        @Override
        ZoneId getZone() {
            delegate.zone
        }

        @Override
        Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException()
        }
    }

    /** Whether the calling thread is inside the given method of the manager. */
    static boolean inManagerMethod(String method) {
        Thread.currentThread().stackTrace.any { it.className == LineWorksTokenManager.name && it.methodName == method }
    }

    /** A clock that interrupts the calling thread once, inside {@code recordFailure}, as another thread might. */
    static class InterruptingClock extends Clock {
        final MutableClock delegate
        boolean done

        InterruptingClock(MutableClock delegate) {
            this.delegate = delegate
        }

        @Override
        Instant instant() {
            if (!done && inManagerMethod("recordFailure")) {
                done = true
                Thread.currentThread().interrupt()
            }
            delegate.instant()
        }

        @Override
        ZoneId getZone() {
            delegate.zone
        }

        @Override
        Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException()
        }
    }

    /** A clock that stops the {@code gated} thread once, inside {@code keepOrThrow}: after a failed renewal was recorded. */
    static class KeepGateClock extends Clock {
        final MutableClock delegate
        final CountDownLatch parked = new CountDownLatch(1)
        final CountDownLatch resume = new CountDownLatch(1)
        volatile Thread gated

        KeepGateClock(MutableClock delegate) {
            this.delegate = delegate
        }

        @Override
        Instant instant() {
            if (Thread.currentThread().is(gated) && parked.count > 0 && inManagerMethod("keepOrThrow")) {
                parked.countDown()
                assert resume.await(5, TimeUnit.SECONDS)
            }
            delegate.instant()
        }

        @Override
        ZoneId getZone() {
            delegate.zone
        }

        @Override
        Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException()
        }
    }

    static Throwable failureOf(Closure call) {
        try {
            call()
        } catch (Throwable e) {
            return e
        }
        throw new AssertionError("expected a failure")
    }

    /** The token the call returns, or the failure it throws. */
    static Object failureOrToken(Closure call) {
        try {
            call()
        } catch (LineWorksAuthException e) {
            e
        }
    }

    /** A wrong client secret, as the token endpoint reports it: permanent on the JWT path. */
    static LineWorksAuthException clientRejected() {
        new LineWorksAuthException(400, "invalid_request", "client_id or client_secret is not valid.")
    }

    /** A transient failure. */
    static LineWorksAuthException unavailable() {
        new LineWorksAuthException(503, "temporarily_unavailable", "try again")
    }

    /** A rejected refresh token, as the token endpoint reports a bogus one. */
    static LineWorksAuthException rejectedRt() {
        new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
    }

    /** The clock's time since {@link #NOW} as minutes:seconds, such as {@code 55:30}. */
    static String minutes(Clock clock) {
        def elapsed = Duration.between(NOW, clock.instant())
        String.format("%d:%02d", elapsed.toMinutes(), elapsed.toSecondsPart())
    }

    /** An endpoint that issues and refreshes every time, each token new and valid for an hour. */
    static TokenEndpoint renewingEndpoint(Clock clock, AtomicInteger requests) {
        Closure next = {
            def n = requests.incrementAndGet()
            issued("at-$n", "rt-$n", clock.instant() + Duration.ofHours(1))
        }
        [issue  : { String assertion, Set<String> requested -> next() },
         refresh: { String refreshToken, Set<String> requested -> next() }] as TokenEndpoint
    }

    static boolean isJwt(String value) {
        value.split(/\./).length == 3
    }

    static IssuedToken issued(String accessToken, String refreshToken, Instant expiresAt) {
        new IssuedToken(new AccessToken(accessToken, ["bot"] as Set, expiresAt), refreshToken)
    }


    static LineWorksTokenManager create(Map overrides = [:]) {
        def args = DEFAULTS + overrides
        def builder = LineWorksTokenManager.builder(args.credentials, args.scopes)
        if (overrides.containsKey('endpoint')) builder.endpoint(overrides.endpoint)
        if (overrides.containsKey('margin')) builder.margin(overrides.margin)
        if (overrides.containsKey('safetyMargin')) builder.safetyMargin(overrides.safetyMargin)
        if (overrides.containsKey('retryInterval')) builder.retryInterval(overrides.retryInterval)
        if (overrides.containsKey('maxRetryInterval')) builder.maxRetryInterval(overrides.maxRetryInterval)
        if (overrides.containsKey('tokenUri')) builder.tokenUri(overrides.tokenUri)
        if (overrides.containsKey('connectTimeout')) builder.connectTimeout(overrides.connectTimeout)
        if (overrides.containsKey('requestTimeout')) builder.requestTimeout(overrides.requestTimeout)
        if (overrides.containsKey('clock')) builder.clock(overrides.clock)
        if (overrides.containsKey('ticker')) builder.ticker(overrides.ticker)
        if (overrides.containsKey('httpClient')) builder.httpClient(overrides.httpClient)
        builder.build()
    }
}
