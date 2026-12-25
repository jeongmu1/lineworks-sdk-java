package io.github.jeongmu1.lineworks.auth

import spock.lang.Specification
import spock.util.time.MutableClock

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
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * Shared fields, setup and helpers for the {@link LineWorksTokenManager} specs, one spec per behavior:
 * <ul>
 *   <li>{@link LineWorksTokenManagerBuilderSpec}: builder validation (null checks, timeouts, {@code httpClient},
 *       {@code tokenUri}, scopes, margins, retry intervals)</li>
 *   <li>{@link LineWorksTokenManagerRenewalSpec}: first issue, cache, margin cap, granted scopes,
 *       {@code invalidate()}, refresh token rotation</li>
 *   <li>{@link LineWorksTokenManagerFallbackSpec}: JWT fallback and refresh failure classification,
 *       tokens without a refresh token</li>
 *   <li>{@link LineWorksTokenManagerConcurrencySpec}: concurrent callers, shared failures, overlapping renewals,
 *       interrupts</li>
 *   <li>{@link LineWorksTokenManagerTimingSpec}: retry interval, ticker versus wall clock, clock jumps, sleep</li>
 *   <li>{@link LineWorksTokenManagerEarlyRequestSpec}: the one early request during a delay</li>
 *   <li>{@link LineWorksTokenManagerBackoffSpec}: invalidate backoff and exponential backoff after failures</li>
 *   <li>{@link LineWorksTokenManagerShortTokenSpec}: tokens that come back inside the safety margin</li>
 *   <li>{@link LineWorksTokenManagerLoggingSpec}: logging after unlock, log handler re-entry, scope warnings</li>
 * </ul>
 */
abstract class LineWorksTokenManagerSpecSupport extends Specification {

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
