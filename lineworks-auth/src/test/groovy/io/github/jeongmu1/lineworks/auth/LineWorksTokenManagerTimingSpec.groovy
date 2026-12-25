package io.github.jeongmu1.lineworks.auth

import spock.util.time.MutableClock

import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import java.util.function.LongSupplier

class LineWorksTokenManagerTimingSpec extends LineWorksTokenManagerSpecSupport {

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
}
