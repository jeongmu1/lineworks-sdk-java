package io.github.jeongmu1.lineworks.auth

import spock.util.time.MutableClock

import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LineWorksTokenManagerConcurrencySpec extends LineWorksTokenManagerSpecSupport {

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
}
