package io.github.jeongmu1.lineworks.auth

import spock.util.time.MutableClock

import java.time.Duration

class LineWorksTokenManagerEarlyRequestSpec extends LineWorksTokenManagerSpecSupport {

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
}
