package io.github.jeongmu1.lineworks.auth

import spock.util.time.MutableClock

import java.net.http.HttpTimeoutException
import java.time.Duration

class LineWorksTokenManagerFallbackSpec extends LineWorksTokenManagerSpecSupport {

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
}
