package io.github.jeongmu1.lineworks.auth

import spock.util.time.MutableClock

import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.function.LongSupplier
import java.util.logging.SimpleFormatter

class LineWorksTokenManagerBackoffSpec extends LineWorksTokenManagerSpecSupport {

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
}
