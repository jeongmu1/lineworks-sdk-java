package io.github.jeongmu1.lineworks.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import spock.util.time.MutableClock

import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.SimpleFormatter

class LineWorksTokenManagerRenewalSpec extends LineWorksTokenManagerSpecSupport {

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
}
