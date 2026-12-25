package io.github.jeongmu1.lineworks.auth;

import java.lang.System.Logger.Level;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Obtains, caches and renews LINE WORKS access tokens with service account (JWT) authentication.
 *
 * <p>The first {@link #getToken()} call issues a token with a signed JWT. The token is cached and returned until it
 * comes within the {@linkplain Builder#margin(Duration) margin} of its expiry, then it is renewed:
 *
 * <ol>
 *   <li>with the refresh token, keeping the previous refresh token when the response omits a new one, and the
 *       scopes granted so far: the configured scopes are requested again only with a new JWT;
 *   <li>with a new JWT if there is no refresh token, or if the refresh shows that the refresh token is the
 *       problem: the refresh is rejected with a 4xx status other than 408 and 429, or its response is malformed.
 *       Other refresh failures (408, 429, 5xx, a failed or timed-out request, an interrupt) are not retried with
 *       a JWT, since a new JWT would not fix them;
 *   <li>if the renewal fails, the cached token is still returned while it is outside the
 *       {@linkplain Builder#safetyMargin(Duration) safety margin}; otherwise the failure is thrown.
 * </ol>
 *
 * <p>After a failed renewal, no token request is sent until a delay has passed. Until then, calls get the cached
 * token while it is outside the safety margin, and otherwise a {@link LineWorksAuthException} with the same status and
 * error, caused by that failure. The delay starts at the {@linkplain Builder#retryInterval(Duration) retry interval}
 * and doubles with each consecutive failure. When the JWT request is rejected with a 4xx status other than 408 and
 * 429, which a retry does not fix (a wrong client secret, for example), it grows up to the
 * {@linkplain Builder#maxRetryInterval(Duration) maximum retry interval}; after any other failure, up to 1 minute, or
 * the retry interval if that is longer, but never above the maximum. A successful renewal resets it, and an interrupted
 * one neither starts nor lengthens it. One request is sent even during the delay: the first renewal after the cached
 * token stops being usable, by entering the safety margin or through {@link #invalidate(AccessToken)}, so a caller does
 * not get a failure while the endpoint may have recovered. Each token gets one such request; if it fails, the delay
 * ends as it would have.
 *
 * <p>{@link #invalidate(AccessToken)} calls in a row also delay renewal, so an API that keeps rejecting tokens does not
 * get a token request for each one. The first invalidation lets the next call renew at once; from the second in a row,
 * renewal waits from the {@code invalidate()} call for the retry interval, doubled with each one, up to the cap for
 * transient failures. During that delay, {@link #getToken()} throws a {@link LineWorksAuthException} whose error is
 * {@link LineWorksAuthException#INVALIDATE_BACKOFF}; the rejected token is never returned. A token that is not
 * invalidated for 1 minute starts the count over. The third invalidation in a row logs a warning.
 *
 * <p>Only one renewal runs at a time. While it runs, other callers get the cached token if it is outside the safety
 * margin, and wait for the renewal otherwise. Callers that waited get its outcome: if it failed, they get a
 * {@link LineWorksAuthException} with the same status and error, caused by that failure, without sending another
 * request. A renewal that ends because its thread was interrupted is not shared: the callers waiting for it renew on
 * their own.
 *
 * <p>Messages about a renewal are logged through {@link System.Logger} after it ends and the lock is released, so a
 * log handler may call {@link #getToken()}, for example to send a warning through a bot. A runtime exception from a
 * log handler is dropped and does not change the result; an {@link Error} propagates. A {@code getToken()} call made
 * on the renewing thread, while the renewal runs or its messages are logged, does not renew again: it gets the cached
 * token if it is outside the safety margin; otherwise, once the renewal has failed, a {@link LineWorksAuthException}
 * like the one waiting callers get, and an {@link IllegalStateException} if there is no such failure.
 *
 * <p>Create one instance per app and share it. Do not share its refresh token with other instances or servers: with
 * Refresh Token Rotation off, each refresh revokes the access token previously refreshed from the same refresh token.
 *
 * <pre>{@code
 * LineWorksTokenManager tokens = LineWorksTokenManager.builder(credentials, Set.of("bot")).build();
 * AccessToken token = tokens.getToken();
 * }</pre>
 *
 * <p>This class is thread-safe.
 */
public final class LineWorksTokenManager implements LineWorksTokenProvider {

    static final Duration DEFAULT_MARGIN = Duration.ofMinutes(5);
    static final Duration DEFAULT_SAFETY_MARGIN = Duration.ofSeconds(30);
    // Half the shortest token lifetime LINE WORKS issues (1 hour): up to this, a 1-hour token is still renewed at
    // most once per half its lifetime. A longer safety margin only makes renewals more frequent.
    static final Duration MAX_SAFETY_MARGIN = Duration.ofMinutes(30);
    static final Duration DEFAULT_RETRY_INTERVAL = Duration.ofSeconds(1);
    static final Duration DEFAULT_MAX_RETRY_INTERVAL = Duration.ofMinutes(5);
    // The longest delay after a failure a retry may fix, unless the retry interval is longer.
    static final Duration TRANSIENT_RETRY_CAP = Duration.ofMinutes(1);
    // How long a token must go without invalidate() for the invalidations in a row to count from zero again.
    static final Duration INVALIDATE_RESET = Duration.ofMinutes(1);

    private static final System.Logger LOGGER = System.getLogger(LineWorksTokenManager.class.getName());

    private final ReentrantLock lock = new ReentrantLock();
    // TokenState is immutable; writes happen only under lock,
    // so a volatile reference is enough for safe publication to lock-free readers.
    @SuppressWarnings("java:S3077")
    private volatile TokenState state;

    private boolean marginWarned;

    // Whether the warning for a token that came back inside the safety margin was logged. Used only under lock.
    private boolean shortLifetimeWarned;

    // Log calls made while renewing, run by getToken() after it releases the lock: a handler that calls getToken()
    // then sees the stored outcome instead of renewing again. Used only under lock.
    private final List<Runnable> pendingLogs = new ArrayList<>();

    // Set while this thread runs the collected log calls, to the outcome of the call being logged. A getToken() from
    // a log handler then does not renew: with no usable token, a renewal that fails again would log again and recurse
    // until the stack overflows.
    private final ThreadLocal<Logging> logging = new ThreadLocal<>();

    // The delay after the latest failed renewal, or null once a renewal succeeds. Read and written only under lock.
    private Backoff backoff;

    // Whether the running renewal was sent during the delay as the cached token's early attempt. Used only under lock.
    private boolean earlyAttempt;

    // The failure of the running renewal, published to lastFailure only when the renewal ends: a caller that reads
    // lastFailure before waiting must not see it early, or it would take the failure for one it already knew and
    // renew again instead of sharing it. Used only under lock.
    private RuntimeException pendingFailure;

    // The invalidate() calls in a row, and the delay after the latest one, or null for the first in a row. A renewal
    // that succeeds does not reset them: it is what the next 401 follows. Read and written only under lock.
    private int invalidations;
    private Backoff invalidateBackoff;

    // The failure of the latest renewal, whether it threw or kept the cached token, or null once a renewal succeeds;
    // written only under lock. Each failure is a new exception, so a different non-null reference after waiting for
    // the lock means a renewal failed meanwhile and none succeeded since. Volatile because getToken() reads it before
    // waiting.
    @SuppressWarnings("java:S3077")
    private volatile RuntimeException lastFailure;

    private final JwtSigner jwtSigner;
    private final TokenEndpoint endpoint;
    private final Set<String> scopes;
    private final Duration margin;
    private final Duration safetyMargin;
    private final Duration retryInterval;
    private final Duration maxRetryInterval;
    private final Duration transientRetryCap;
    private final Clock clock;
    // Monotonic nanoseconds, such as System.nanoTime(). A token's remaining time is the shorter of the two counts,
    // by this ticker and by the wall clock against expiresAt: a wall clock moved back cannot stretch a token past its
    // lifetime, and a ticker that stopped while the machine slept cannot either. A backoff delay ends once either count
    // has passed it.
    private final LongSupplier ticker;

    // Takes the builder instead of one parameter per setting; the values are checked here, not in the builder.
    private LineWorksTokenManager(
            final Builder builder, final JwtSigner jwtSigner, final TokenEndpoint endpoint, final LongSupplier ticker) {
        Objects.requireNonNull(jwtSigner, "jwtSigner must not be null");
        Objects.requireNonNull(endpoint, "endpoint must not be null");
        Objects.requireNonNull(builder.clock, "clock must not be null");
        Objects.requireNonNull(ticker, "ticker must not be null");
        Checks.requirePositive(builder.margin, "margin");
        Checks.requirePositive(builder.safetyMargin, "safetyMargin");
        if (builder.safetyMargin.compareTo(MAX_SAFETY_MARGIN) > 0) {
            throw new IllegalArgumentException("safetyMargin must not be longer than 30 minutes");
        }
        Checks.requirePositive(builder.retryInterval, "retryInterval");
        // Left unset, the maximum is raised to retryInterval, so a long retryInterval alone keeps working.
        Duration maxRetry = builder.maxRetryIntervalSet
                ? Checks.requirePositive(builder.maxRetryInterval, "maxRetryInterval")
                : max(DEFAULT_MAX_RETRY_INTERVAL, builder.retryInterval);
        Set<String> normalizedScopes = Checks.normalizeScopes(builder.scopes);
        if (builder.margin.compareTo(builder.safetyMargin) <= 0) {
            throw new IllegalArgumentException("margin must be greater than safetyMargin");
        }
        if (builder.retryInterval.compareTo(maxRetry) > 0) {
            throw new IllegalArgumentException("retryInterval must not be greater than maxRetryInterval");
        }

        this.jwtSigner = jwtSigner;
        this.endpoint = endpoint;
        this.scopes = normalizedScopes;
        this.margin = builder.margin;
        this.safetyMargin = builder.safetyMargin;
        this.retryInterval = builder.retryInterval;
        this.maxRetryInterval = maxRetry;
        this.transientRetryCap = min(max(TRANSIENT_RETRY_CAP, retryInterval), maxRetryInterval);
        this.clock = builder.clock;
        this.ticker = ticker;
    }

    /**
     * Returns a builder for a token manager.
     *
     * @param credentials the app credentials
     * @param scopes the scopes to request; each element is split on whitespace, so {@code "bot user"} requests
     *     {@code bot} and {@code user}
     * @return a new builder
     */
    public static Builder builder(final ServiceAccountCredentials credentials, final Set<String> scopes) {
        return new Builder(credentials, scopes);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if called on a thread that is renewing the token or logging about it, for example
     *     from a log handler, when there is no usable cached token and that renewal has not failed
     */
    @Override
    public AccessToken getToken() {
        TokenState current = state;
        if (isFresh(current)) return current.issued().token();
        // A call back on the renewing thread, such as from the endpoint, would otherwise renew again from scratch.
        if (lock.isHeldByCurrentThread() || logging.get() != null) return reentered(current);
        // Read before waiting: a failure stored after this point ended a renewal this call waited for.
        RuntimeException failureSeen = lastFailure;

        if (isUsable(current)) {
            if (!lock.tryLock()) return current.issued().token();
        } else {
            lock.lock();
        }
        RuntimeException thrown = null;
        try {
            return renewLocked(failureSeen);
        } catch (RuntimeException e) {
            thrown = e;
            throw e;
        } finally {
            List<Runnable> logs = takePendingLogs();
            lock.unlock();
            log(logs, thrown);
        }
    }

    /**
     * Runs the collected log calls. A log handler's runtime exception must not change what {@code getToken()} returns
     * or throws, nor stop the remaining messages, so it is dropped, as a {@link java.util.logging.ErrorManager} would.
     * It is not attached to {@code thrown}: that exception is shared with the callers that waited for this renewal.
     *
     * @param thrown what this call throws, or {@code null} if it returns a token
     */
    private void log(final List<Runnable> logs, final RuntimeException thrown) {
        if (logs.isEmpty()) return;
        logging.set(new Logging(thrown));
        try {
            for (Runnable log : logs) {
                runIgnoringFailure(log);
            }
        } finally {
            logging.remove();
        }
    }

    private static void runIgnoringFailure(final Runnable log) {
        try {
            log.run();
        } catch (RuntimeException ignored) {
            // A broken log handler must not change the outcome of getToken().
        }
    }

    /**
     * Answers a getToken() call made while this thread renews or logs about a renewal, without renewing. While logging,
     * a copy of what the logged call throws, if anything, is thrown: lastFailure may be older, for example after an
     * interrupt, or newer, from another thread.
     */
    private AccessToken reentered(final TokenState current) {
        if (isUsable(current)) return current.issued().token();
        Logging context = lock.isHeldByCurrentThread() ? null : logging.get();
        if (context != null && context.thrown() != null) throw shared(context.thrown());
        throw new IllegalStateException("getToken() was called while this thread renews the token or logs about it,"
                + " for example from a log handler, and there is no usable cached token");
    }

    // Called only while holding the lock.
    private List<Runnable> takePendingLogs() {
        if (pendingLogs.isEmpty()) return List.of();
        List<Runnable> logs = List.copyOf(pendingLogs);
        pendingLogs.clear();
        return logs;
    }

    // Called only while holding the lock.
    private AccessToken renewLocked(final RuntimeException failureSeen) {
        TokenState latest = state;
        if (isFresh(latest)) return latest.issued().token();
        // Share the failure instead of sending the same request again: during an outage, each waiting caller
        // would otherwise retry in turn, and the last one would wait for all of them.
        RuntimeException failure = lastFailure;
        if (failure != null && failure != failureSeen) {
            // The renewal this call overlapped with may have kept the cached token; a usable one beats its failure.
            if (isUsable(latest)) return latest.issued().token();
            throw shared(failure);
        }
        // After a failed renewal, send no request until the delay has passed, with or without a usable token. The
        // exception is the first request after the cached token stopped being usable: the failure becomes visible to
        // callers there, so try once in case the endpoint has recovered.
        boolean usable = isUsable(latest);
        Duration untilNext = untilNextAttempt();
        if (untilNext != null && usable) return latest.issued().token();
        throwIfDelayed(latest, failure, untilNext);

        IssuedToken previous = latest == null ? null : latest.issued();
        // Read both clocks before the request: the endpoint counts expiresAt from the request start, so a wall clock
        // that moves back while the request runs cannot lengthen the stored lifetime.
        long requestTicker = ticker.getAsLong();
        Instant requestWall = clock.instant();
        IssuedToken renewed = renewUsingEarlyAttempt(latest, usable, untilNext != null);
        // renew() hands back the cached token when every renewal failed; nothing new to store or check.
        if (renewed == previous) return previous.token();
        return storeRenewed(renewed, requestTicker, requestWall);
    }

    /**
     * Renews, using up the cached token's early attempt if the token is not usable: any request with an unusable
     * token does, so a regular one that fails is not followed by an early one right away. That includes a request
     * that started while the token was usable and failed after it stopped being usable. Called only while holding
     * the lock.
     *
     * @param early whether the request is sent during the delay after a failure, as the token's early attempt
     */
    private IssuedToken renewUsingEarlyAttempt(final TokenState latest, final boolean usable, final boolean early) {
        boolean usesEarlyAttempt = latest != null && !usable && !latest.earlyAttemptUsed();
        if (usesEarlyAttempt) state = latest.withEarlyAttemptUsed(true);
        earlyAttempt = early;
        try {
            return renewOrRecordFailure(latest == null ? null : latest.issued());
        } finally {
            earlyAttempt = false;
            // The lock is held, so no other write can come between this read and the write. state may have lost its
            // refresh token meanwhile, so it is read again rather than taken from latest.
            RuntimeException failure = pendingFailure;
            pendingFailure = null;
            if (failure != null) {
                // Published here however the renewal ended, an Error included: a delay must not start without it.
                lastFailure = failure;
            } else if (usesEarlyAttempt && Thread.currentThread().isInterrupted()) {
                // An interrupt says nothing about the endpoint; leave the early attempt to the next caller.
                TokenState current = state;
                state = current.withEarlyAttemptUsed(false);
            }
        }
    }

    // Called only while holding the lock. Records the failure for the callers waiting for this renewal.
    private IssuedToken renewOrRecordFailure(final IssuedToken previous) {
        try {
            return renew(previous);
        } catch (RuntimeException e) {
            // An interrupt stops only this caller; callers waiting for it renew on their own. A failure already
            // recorded, with its delay started, is kept even if the interrupt came after it.
            if (pendingFailure != null || !Thread.currentThread().isInterrupted()) pendingFailure = e;
            throw e;
        }
    }

    /**
     * Records a failed renewal for the callers that come after it and starts the next delay. Called only while
     * holding the lock, whether the failure is thrown or the cached token is kept.
     *
     * @param permanent whether a retry cannot fix the failure, which lets the delay grow up to maxRetryInterval
     */
    private void recordFailure(final LineWorksAuthException failure, final boolean permanent) {
        // An interrupt says nothing about the endpoint, so it does not delay the next caller.
        if (Thread.currentThread().isInterrupted()) return;
        pendingFailure = failure;
        // A failed early attempt keeps the delay as it was: restarting it, longer, from now would delay recovery.
        if (earlyAttempt) return;
        Duration cap = permanent ? maxRetryInterval : transientRetryCap;
        Duration previous = backoff == null ? null : backoff.delay();
        backoff = new Backoff(nextDelay(previous, retryInterval, cap), ticker.getAsLong(), clock.instant());
    }

    /**
     * The delay after {@code previous}: {@code first} to start with, then twice the previous one, but never more than
     * {@code cap}. Doubling stops at the cap, so it cannot overflow.
     *
     * @param previous the delay after the last failure, or {@code null} if this is the first one
     */
    static Duration nextDelay(final Duration previous, final Duration first, final Duration cap) {
        if (previous == null) return min(first, cap);
        if (previous.compareTo(cap.dividedBy(2)) >= 0) return cap;
        return previous.multipliedBy(2);
    }

    // Called only while holding the lock. The time left until a renewal may be tried, or null if it may be tried now.
    private Duration untilNextAttempt() {
        return timeLeft(backoff);
    }

    private Duration timeLeft(final Backoff delay) {
        if (delay == null) return null;
        Duration left = delay.remaining(ticker.getAsLong(), clock.instant());
        return left.compareTo(Duration.ZERO) > 0 ? left : null;
    }

    /**
     * Throws if no request may be sent now: during the delay after a failure, unless the cached token may use its
     * early attempt, and during the delay after invalidate() calls in a row. When both apply, the exception is for
     * the one that ends later. Called only while holding the lock.
     *
     * @param untilNext the time left in the delay after a failure, or {@code null} if there is none
     */
    private void throwIfDelayed(final TokenState latest, final RuntimeException failure, final Duration untilNext) {
        Duration failureWait = untilNext == null || mayUseEarlyAttempt(latest) ? null : untilNext;
        Duration invalidateWait = latest != null && latest.invalidated() ? timeLeft(invalidateBackoff) : null;
        if (invalidateWait != null && (failureWait == null || invalidateWait.compareTo(failureWait) >= 0)) {
            throw new LineWorksAuthException(
                    0,
                    LineWorksAuthException.INVALIDATE_BACKOFF,
                    "The API rejected the access token " + invalidations + " times in a row; next renewal in "
                            + invalidateWait,
                    null);
        }
        if (failureWait == null) return;
        // A delay with no failure behind it follows a token that came back inside the safety margin.
        if (failure == null) {
            throw new LineWorksAuthException(
                    "The token endpoint returned a token that expires within the safety margin " + safetyMargin
                            + "; next renewal in " + failureWait,
                    null);
        }
        throw recent(failure, failureWait);
    }

    /**
     * Whether the token came back from the endpoint already inside the safety margin and has not expired yet.
     * Such a token is returned until it expires: it is the newest one, and renewing on each call would not bring a
     * longer one.
     */
    private boolean isShortLivedAndUnexpired(final TokenState s) {
        return s != null && s.shortLived() && hasMoreThan(s, Duration.ZERO);
    }

    // Only the first invalidation in a row may use the early attempt: for later ones it would skip the invalidate
    // delay every time. Called only while holding the lock.
    private boolean mayUseEarlyAttempt(final TokenState latest) {
        return latest != null && !latest.earlyAttemptUsed() && (!latest.invalidated() || invalidations == 1);
    }

    // Called only while holding the lock.
    private AccessToken storeRenewed(final IssuedToken renewed, final long requestTicker, final Instant requestWall) {
        // The time spent on the request counts as already elapsed, which errs toward renewing early.
        Duration lifetime = Duration.between(requestWall, renewed.token().expiresAt());
        warnIfMarginTooLong(lifetime);
        lastFailure = null;
        // Judge by the time left now, not by the lifetime: the endpoint counts expiresAt from a later instant than
        // requestWall, and the response takes time to arrive, so a token can be inside the safety margin when it
        // comes back although its lifetime is longer. Both clocks are read once for every decision below.
        long storedTicker = ticker.getAsLong();
        Instant storedWall = clock.instant();
        Duration left = new TokenState(renewed, false, requestTicker, lifetime, false, false)
                .remaining(storedTicker, storedWall);
        boolean shortLived = left.compareTo(safetyMargin) <= 0;
        if (shortLived) {
            // The token is not usable from the start, so the next call would renew again: delay that renewal as
            // after a failure, doubling while tokens keep coming back like this.
            warnIfShortLived(left);
            Duration previous = backoff == null ? null : backoff.delay();
            backoff = new Backoff(nextDelay(previous, retryInterval, transientRetryCap), storedTicker, storedWall);
        } else {
            backoff = null;
        }
        // A token replaced without invalidate() lived to its margin: the invalidations in a row end there.
        TokenState replaced = state;
        if (replaced == null || !replaced.invalidated()) {
            invalidations = 0;
            invalidateBackoff = null;
        }
        // A token that had expired when it came back cannot use the early attempt: each one would bring the next.
        boolean expired = left.isNegative() || left.isZero();
        state = new TokenState(renewed, false, requestTicker, lifetime, shortLived && expired, shortLived);
        return renewed.token();
    }

    /**
     * {@inheritDoc}
     *
     * <p>From the second call in a row, the next renewal waits for a delay that starts at the retry interval and
     * doubles with each call, up to the cap for transient failures; until then {@link #getToken()} throws a
     * {@link LineWorksAuthException} whose error is {@link LineWorksAuthException#INVALIDATE_BACKOFF}. Calls are in a
     * row unless the rejected token went 1 minute without being invalidated.
     */
    @Override
    public void invalidate(AccessToken rejectedToken) {
        List<Runnable> logs;
        lock.lock();
        try {
            TokenState current = state;
            // Ignore a token that was already replaced: another thread may have renewed it in the meantime.
            if (current == null
                    || current.invalidated()
                    || !current.issued().token().equals(rejectedToken)) return;

            countInvalidation(current);
            // Drop only the access token; the refresh token stays valid and is used for the next renewal.
            state = current.asInvalidated();
            logs = takePendingLogs();
        } finally {
            lock.unlock();
        }
        // Logged outside the lock, like the messages of a renewal; a handler may call getToken().
        logs.forEach(LineWorksTokenManager::runIgnoringFailure);
    }

    // Called only while holding the lock.
    private void countInvalidation(final TokenState current) {
        long tickerNow = ticker.getAsLong();
        Instant wallNow = clock.instant();
        if (current.hasLived(INVALIDATE_RESET, tickerNow, wallNow)) {
            invalidations = 0;
            invalidateBackoff = null;
        }
        if (invalidations < Integer.MAX_VALUE) invalidations++;
        if (invalidations >= 2) {
            Duration previous = invalidateBackoff == null ? null : invalidateBackoff.delay();
            invalidateBackoff = new Backoff(nextDelay(previous, retryInterval, transientRetryCap), tickerNow, wallNow);
        }
        if (invalidations == 3) {
            pendingLogs.add(() -> LOGGER.log(
                    Level.WARNING,
                    "The API rejected the access token {0} times in a row; renewals are now delayed. If this keeps"
                            + " happening, check that no other instance or server uses the same refresh token",
                    3));
        }
    }

    /**
     * Wraps a failure from another caller's renewal in a new exception, so it carries this caller's stack trace and
     * is not shared between threads. Other runtime exceptions are programming errors and are rethrown as they are.
     */
    private static RuntimeException shared(final RuntimeException failure) {
        if (!(failure instanceof LineWorksAuthException auth)) return failure;
        return new LineWorksAuthException(
                auth.getStatus(),
                auth.getError(),
                "Token renewal failed in a concurrent call: " + auth.getMessage(),
                auth);
    }

    /**
     * Wraps the failure of an earlier renewal for a caller that comes during the delay after it, like
     * {@link #shared(RuntimeException)}, but saying when the next request may be sent.
     */
    private static RuntimeException recent(final RuntimeException failure, final Duration untilNext) {
        if (!(failure instanceof LineWorksAuthException auth)) return failure;
        return new LineWorksAuthException(
                auth.getStatus(),
                auth.getError(),
                "Token renewal failed recently; next attempt in " + untilNext + ": " + auth.getMessage(),
                auth);
    }

    // A margin longer than half the lifetime is cut to half, so each token is renewed at most once per half its
    // lifetime instead of on every call. It stays at least the safety margin: a fresh token must also be usable.
    private boolean isFresh(TokenState s) {
        return s != null && hasMoreThan(s, max(min(margin, s.lifetime().dividedBy(2)), safetyMargin));
    }

    // A short-lived token stays usable until it expires: renewing would not bring a longer one.
    private boolean isUsable(TokenState s) {
        return hasMoreThan(s, safetyMargin) || isShortLivedAndUnexpired(s);
    }

    // Compares the remaining lifetime instead of adding the margin to a point in time, which overflows for huge
    // margins.
    private boolean hasMoreThan(TokenState s, Duration lead) {
        return s != null
                && !s.invalidated()
                && s.remaining(ticker.getAsLong(), clock.instant()).compareTo(lead) > 0;
    }

    // Called only while holding the lock.
    private void warnIfMarginTooLong(Duration lifetime) {
        if (marginWarned) return;

        if (margin.compareTo(lifetime.dividedBy(2)) > 0) {
            marginWarned = true;
            pendingLogs.add(() -> LOGGER.log(
                    Level.WARNING,
                    "Refresh margin {0} is longer than half the token lifetime {1}; the token is renewed at half its"
                            + " lifetime instead",
                    margin,
                    lifetime));
        }
    }

    private void warnIfShortLived(final Duration left) {
        if (shortLifetimeWarned) return;

        shortLifetimeWarned = true;
        pendingLogs.add(() -> LOGGER.log(
                Level.WARNING,
                "The token endpoint returned a token that expires in {0}, within the safety margin {1}; renewals"
                        + " are delayed and the token is returned until it expires",
                left,
                safetyMargin));
    }

    // Called only while holding the lock. Does not store the result; the caller does.
    private IssuedToken renew(final IssuedToken previous) {
        if (previous == null) {
            try {
                return issue();
            } catch (LineWorksAuthException issuingException) {
                recordFailure(issuingException, isPermanentIssueFailure(issuingException));
                throw issuingException;
            }
        }
        if (previous.refreshToken() == null) {
            return reissueOrKeep(previous, null);
        }

        try {
            // The refresh request sends no scope, so the server keeps the earlier grant, which may be narrower.
            Set<String> granted = previous.token().scopes();
            IssuedToken refreshed = warnIfScopesDiffer(
                    endpoint.refresh(previous.refreshToken(), granted), granted, "previously granted");
            if (refreshed.refreshToken() != null) return refreshed;
            // Without rotation the server omits refresh_token; keep using the previous one.
            return new IssuedToken(refreshed.token(), previous.refreshToken());
        } catch (LineWorksAuthException refreshingException) {
            // The interrupt would abandon a JWT request right after sending it; do not send one.
            if (Thread.currentThread().isInterrupted()) {
                return keepOrThrow(previous, refreshingException, false, "Token refresh was interrupted");
            }
            // A JWT request goes to the same endpoint, so it would fail the same way on a transient error and only
            // add load while the endpoint is rate limiting or down.
            if (!isRefreshTokenProblem(refreshingException)) {
                return keepOrThrow(previous, refreshingException, false, "Token refresh failed");
            }
            // Drop the rejected refresh token, so a later attempt does not send it again when this reissue fails.
            // The lock is held, so no other write can come between this read and the write.
            TokenState current = state;
            state = current.withoutRefreshToken();
            pendingLogs.add(() -> LOGGER.log(
                    Level.DEBUG, "Token refresh failed; issuing a new token with a JWT", refreshingException));
            return reissueOrKeep(previous, refreshingException);
        }
    }

    /**
     * Whether a failed refresh points at the refresh token rather than at the endpoint: any 4xx except 408 and 429,
     * or a malformed 2xx. The code for an expired or evicted refresh token is not documented (a bogus one gives
     * {@code 401 unauthorized_client}), so every such 4xx falls back to a JWT, which costs one request. 408, 429, other
     * statuses and failures without a response (status 0) are transient.
     */
    static boolean isRefreshTokenProblem(final LineWorksAuthException failure) {
        return failure.getStatus() / 100 == 2 || isClientError(failure);
    }

    /**
     * Whether a failed JWT request cannot succeed on retry: any 4xx except 408 and 429. The endpoint reports every
     * JWT problem and a wrong client secret as {@code 400 invalid_request}. A malformed 2xx, such as a body cut off
     * mid-response, is a network problem a retry can fix.
     */
    static boolean isPermanentIssueFailure(final LineWorksAuthException failure) {
        return isClientError(failure);
    }

    private static boolean isClientError(final LineWorksAuthException failure) {
        int status = failure.getStatus();
        return status / 100 == 4 && status != 408 && status != 429;
    }

    /**
     * Issues a new token with a JWT. If that fails, returns {@code previous} while it is usable and throws otherwise.
     *
     * @param refreshingException the failed refresh before this reissue, or {@code null} if none was tried
     */
    private IssuedToken reissueOrKeep(final IssuedToken previous, final LineWorksAuthException refreshingException) {
        try {
            return issue();
        } catch (LineWorksAuthException issuingException) {
            if (refreshingException != null) issuingException.addSuppressed(refreshingException);
            String failed =
                    refreshingException != null ? "Token refresh and reissue both failed" : "Token reissue failed";
            return keepOrThrow(previous, issuingException, isPermanentIssueFailure(issuingException), failed);
        }
    }

    /**
     * Records a failed renewal, then returns {@code previous} while it is usable and throws {@code failure} otherwise.
     *
     * @param permanent whether a retry cannot fix the failure
     * @param what what failed, for the warning logged when {@code previous} is returned
     */
    private IssuedToken keepOrThrow(
            final IssuedToken previous,
            final LineWorksAuthException failure,
            final boolean permanent,
            final String what) {
        recordFailure(failure, permanent);
        // Recheck against the current time: the failed requests may have used up the safety margin.
        // The lock is held, so state still holds the access token passed in as previous (perhaps without its
        // refresh token).
        TokenState current = state;
        if (!isUsable(current)) {
            // This request was the token's early attempt, even if it started while the token was usable: decided
            // here, from the same reading of the clocks as the throw.
            if (current != null && !current.earlyAttemptUsed()) state = current.withEarlyAttemptUsed(true);
            throw failure;
        }

        pendingLogs.add(() -> LOGGER.log(
                Level.WARNING,
                () -> what + "; returning the cached token that expires at "
                        + previous.token().expiresAt(),
                failure));
        return previous;
    }

    // Called only while holding the lock.
    private IssuedToken issue() {
        return warnIfScopesDiffer(endpoint.issue(jwtSigner.sign(), scopes), scopes, "requested");
    }

    /**
     * Keeps the server's scopes, but warns when they differ from the expected ones. The warning gives only the
     * counts: scope values come from the server, earlier ones included, and may repeat a secret or a token. Called
     * only while holding the lock.
     */
    private IssuedToken warnIfScopesDiffer(final IssuedToken issued, final Set<String> expected, final String basis) {
        Set<String> granted = issued.token().scopes();
        if (!granted.equals(expected)) {
            pendingLogs.add(() -> LOGGER.log(
                    Level.WARNING,
                    "Granted scopes differ from {0} scopes ({1} granted, {2} {0})",
                    basis,
                    granted.size(),
                    expected.size()));
        }
        return issued;
    }

    /** The outcome of the getToken() call whose messages this thread is logging. */
    private record Logging(RuntimeException thrown) {}

    /**
     * The cached token, whether its access token was rejected by the API, and how long it had left when stored.
     *
     * @param issued the last issued token; its refresh token stays usable after invalidation
     * @param invalidated whether {@link #invalidate(AccessToken)} rejected the access token
     * @param requestedAt the ticker value when the request for the token started
     * @param lifetime the time from the start of that request to {@code expiresAt}
     * @param earlyAttemptUsed whether a renewal was sent since the token stopped being usable, which uses up the one
     *     request allowed during the delay after a failure
     * @param shortLived whether the token was already inside the safety margin when it came back, so it is returned
     *     until it expires
     */
    private record TokenState(
            IssuedToken issued,
            boolean invalidated,
            long requestedAt,
            Duration lifetime,
            boolean earlyAttemptUsed,
            boolean shortLived) {

        /**
         * The time left: the shorter of the lifetime minus the ticks since {@code requestedAt}, and the time from
         * {@code wallNow} to {@code expiresAt}. Trusting the shorter one errs only toward renewing early.
         */
        Duration remaining(final long tickerNow, final Instant wallNow) {
            Duration byTicker = lifetime.minus(Duration.ofNanos(tickerNow - requestedAt));
            Duration byWall = Duration.between(wallNow, issued.token().expiresAt());
            return byTicker.compareTo(byWall) <= 0 ? byTicker : byWall;
        }

        /**
         * Whether the token has existed for {@code span} since its request started, by either count, as for a
         * backoff delay. A negative ticker count, possible only with a ticker taken from a clock that moved back,
         * counts as long enough.
         */
        boolean hasLived(final Duration span, final long tickerNow, final Instant wallNow) {
            Duration byTicker = Duration.ofNanos(tickerNow - requestedAt);
            Duration byWall = Duration.between(issued.token().expiresAt().minus(lifetime), wallNow);
            return byTicker.isNegative() || byTicker.compareTo(span) >= 0 || byWall.compareTo(span) >= 0;
        }

        TokenState asInvalidated() {
            return new TokenState(issued, true, requestedAt, lifetime, earlyAttemptUsed, shortLived);
        }

        TokenState withoutRefreshToken() {
            return new TokenState(
                    new IssuedToken(issued.token(), null),
                    invalidated,
                    requestedAt,
                    lifetime,
                    earlyAttemptUsed,
                    shortLived);
        }

        TokenState withEarlyAttemptUsed(final boolean used) {
            return new TokenState(issued, invalidated, requestedAt, lifetime, used, shortLived);
        }
    }

    /**
     * The delay after a failed renewal.
     *
     * @param delay how long to wait before the next request
     * @param failedAt the ticker value when the renewal failed
     * @param failedAtWall the wall clock time when the renewal failed
     */
    private record Backoff(Duration delay, long failedAt, Instant failedAtWall) {

        /**
         * The time left: the delay minus the longer of the two elapsed counts, so a ticker that stopped while the
         * machine slept does not hold the delay in place. A wall clock moved back counts as no time passed; a negative
         * ticker count, possible only with a ticker taken from a clock that moved back, ends the delay.
         */
        Duration remaining(final long tickerNow, final Instant wallNow) {
            Duration byTicker = Duration.ofNanos(tickerNow - failedAt);
            if (byTicker.isNegative()) return Duration.ZERO;
            Duration byWall = Duration.between(failedAtWall, wallNow);
            return delay.minus(max(byTicker, byWall));
        }
    }

    private static Duration min(final Duration a, final Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static Duration max(final Duration a, final Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    /** Builder for {@link LineWorksTokenManager}. */
    public static final class Builder {

        private final ServiceAccountCredentials credentials;
        private final Set<String> scopes;
        private TokenEndpoint endpoint;
        private Duration margin = DEFAULT_MARGIN;
        private Duration safetyMargin = DEFAULT_SAFETY_MARGIN;
        private Duration retryInterval = DEFAULT_RETRY_INTERVAL;
        private Duration maxRetryInterval;
        private boolean maxRetryIntervalSet;
        private URI tokenUri = HttpTokenEndpoint.DEFAULT_URI;
        private Duration connectTimeout = HttpTokenEndpoint.DEFAULT_CONNECT_TIMEOUT;
        // Track explicit calls: null is a value to reject in build(), not "unset".
        private boolean connectTimeoutSet;
        private HttpClient httpClient;
        private boolean httpClientSet;
        private Duration requestTimeout = HttpTokenEndpoint.DEFAULT_REQUEST_TIMEOUT;
        private Clock clock = Clock.systemUTC();
        private boolean clockSet;
        private LongSupplier ticker;

        private Builder(final ServiceAccountCredentials credentials, final Set<String> scopes) {
            this.credentials = credentials;
            this.scopes = scopes;
        }

        /**
         * Sets how long before expiry the token is renewed. Defaults to 5 minutes.
         *
         * <p>For a token whose lifetime is less than twice this margin, half the lifetime is used instead, and a
         * warning is logged once, so a margin set for 24-hour tokens does not renew 1-hour tokens on every call. The
         * margin used is never shorter than the safety margin: with tokens that live less than twice the safety
         * margin, callers wait for each renewal instead of getting the cached token while it runs. A token that
         * comes back with no more than the safety margin left is returned until it expires, and the next renewal waits for a
         * delay as after a failed one; a warning is logged once. A token that lives only a little longer than the
         * safety margin is renewed each time it enters the safety margin, once per its lifetime minus the safety
         * margin.
         *
         * @param margin the renewal margin; must be greater than the safety margin
         * @return this builder
         */
        public Builder margin(final Duration margin) {
            this.margin = margin;
            return this;
        }

        /**
         * Sets how long before expiry a cached token stops being returned while another thread renews it. Defaults
         * to 30 seconds.
         *
         * <p>It can be at most 30 minutes, half the shortest token lifetime LINE WORKS issues (1 hour): a longer
         * one leaves a 1-hour token usable for less than half its lifetime, or not at all, and makes renewals more
         * frequent.
         *
         * @param safetyMargin the safety margin; must be positive, at most 30 minutes, and less than the renewal
         *     margin
         * @return this builder
         */
        public Builder safetyMargin(final Duration safetyMargin) {
            this.safetyMargin = safetyMargin;
            return this;
        }

        /**
         * Sets how long to wait after a failed renewal before sending the next token request. Defaults to 1 second.
         *
         * <p>Each consecutive failure doubles the delay: up to {@link #maxRetryInterval(Duration)} when the JWT
         * request is rejected with a 4xx status other than 408 and 429, and up to 1 minute, or this interval if it is
         * longer, after any other failure. Until the delay has passed, calls get the cached token while it is outside
         * the safety margin, and the failure otherwise, without a request, so an outage or a wrong setting does not
         * send token requests on every call.
         *
         * @param retryInterval the first delay; must be positive and, if a maximum retry interval is set, not greater
         *     than it
         * @return this builder
         */
        public Builder retryInterval(final Duration retryInterval) {
            this.retryInterval = retryInterval;
            return this;
        }

        /**
         * Sets the longest delay between token requests while renewals keep failing. Defaults to 5 minutes, or the
         * {@linkplain #retryInterval(Duration) retry interval} if that is longer.
         *
         * <p>The delay grows up to this value when the JWT request keeps being rejected with a 4xx status other than
         * 408 and 429, which a retry does not fix, for example after a wrong client secret. After other failures it
         * grows up to 1 minute, or the {@linkplain #retryInterval(Duration) retry interval} if that is longer, but
         * never above this value.
         *
         * @param maxRetryInterval the longest delay; must be positive and not less than the retry interval
         * @return this builder
         */
        public Builder maxRetryInterval(final Duration maxRetryInterval) {
            this.maxRetryInterval = maxRetryInterval;
            this.maxRetryIntervalSet = true;
            return this;
        }

        /**
         * Sets the token endpoint URI. Defaults to {@code https://auth.worksmobile.com/oauth2/v2.0/token}.
         *
         * <p>Change it only for a mock server in tests. Plain http is accepted only for a loopback host
         * ({@code localhost}, {@code 127.x.x.x} or {@code [::1]}), because the request carries the client secret and
         * tokens. To reach the endpoint through a proxy, keep this URI and set the proxy on
         * {@link #httpClient(HttpClient)}.
         *
         * @param tokenUri the token endpoint URI; must be an absolute https URI, or http to a loopback host, with no
         *     port or a port in 1-65535
         * @return this builder
         */
        public Builder tokenUri(final URI tokenUri) {
            this.tokenUri = tokenUri;
            return this;
        }

        /**
         * Sets the maximum time to establish a connection to the token endpoint. Defaults to 5 seconds.
         *
         * <p>Cannot be combined with {@link #httpClient(HttpClient)}; set the connect timeout on that client instead.
         *
         * @param connectTimeout the connect timeout; must be positive and at most 10 minutes
         * @return this builder
         */
        public Builder connectTimeout(final Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            this.connectTimeoutSet = true;
            return this;
        }

        /**
         * Sets the HTTP client used for token requests. By default, the manager creates its own.
         *
         * <p>Use it for a proxy, custom TLS settings or a client shared with the rest of the application. The client's
         * own connect timeout applies, so {@link #connectTimeout(Duration)} cannot be combined with this method.
         * {@link #requestTimeout(Duration)} still applies to each request. The manager does not close the client.
         *
         * <p>The client must not follow redirects ({@link HttpClient.Redirect#NEVER}, the default for a new client):
         * on a 307 or 308 response it would resend the request body, which holds the client secret and tokens, to
         * the new location.
         *
         * @param httpClient the HTTP client; must not follow redirects, and its connect timeout, if set, must be at
         *     most 10 minutes
         * @return this builder
         */
        public Builder httpClient(final HttpClient httpClient) {
            this.httpClient = httpClient;
            this.httpClientSet = true;
            return this;
        }

        /**
         * Sets the maximum time to wait for a complete token endpoint response, body included. Defaults to 10
         * seconds.
         *
         * <p>When no usable token is cached, other callers of {@link LineWorksTokenManager#getToken()} wait for the
         * renewing request, so a long timeout also delays them. A renewal sends a second request, with a new JWT, only
         * when the endpoint rejects the refresh token; a refresh that times out is not followed by one, so a hanging
         * endpoint holds callers for one timeout, not two.
         *
         * @param requestTimeout the request timeout; must be positive and at most 10 minutes
         * @return this builder
         */
        public Builder requestTimeout(final Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        /** Replaces the wall clock. Unless {@link #ticker(LongSupplier)} is also called, it drives the ticker too. */
        Builder clock(final Clock clock) {
            this.clock = clock;
            this.clockSet = true;
            return this;
        }

        /** Replaces the monotonic nanosecond source, {@link System#nanoTime()} by default. */
        Builder ticker(final LongSupplier ticker) {
            this.ticker = ticker;
            return this;
        }

        /** Replaces the default HTTP endpoint. */
        Builder endpoint(final TokenEndpoint endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        /**
         * Builds the token manager.
         *
         * @return a new token manager
         * @throws NullPointerException if a required value or a scope is {@code null}
         * @throws IllegalArgumentException if the private key is not an RSA PKCS#8 PEM, {@code scopes} has no scope
         *     or a scope with a control character, a margin or a retry interval is not positive, {@code retryInterval}
         *     is greater than a {@code maxRetryInterval} that was set, a timeout is not
         *     positive or is longer than 10 minutes, {@code safetyMargin} is longer than 30 minutes, {@code margin} is not greater than {@code safetyMargin}, {@code tokenUri} is not an absolute
         *     https URI or an http URI to a loopback host or has a port outside 1-65535, or {@code httpClient} follows redirects or has a connect
         *     timeout longer than 10 minutes
         * @throws IllegalStateException if both {@link #connectTimeout(Duration)} and {@link #httpClient(HttpClient)}
         *     were called
         */
        public LineWorksTokenManager build() {
            JwtSigner jwtSigner = new JwtSigner(credentials, clock);
            TokenEndpoint resolved = endpoint != null ? endpoint : createEndpoint();
            return new LineWorksTokenManager(this, jwtSigner, resolved, resolveTicker());
        }

        private LongSupplier resolveTicker() {
            if (ticker != null) return ticker;
            if (!clockSet || clock == null) return System::nanoTime;
            // A test clock moves time by hand; count the ticker from it so both stay in step.
            Clock source = clock;
            Instant base = source.instant();
            return () -> Duration.between(base, source.instant()).toNanos();
        }

        private TokenEndpoint createEndpoint() {
            if (!httpClientSet) {
                return HttpTokenEndpoint.create(credentials, tokenUri, connectTimeout, requestTimeout, clock);
            }
            if (connectTimeoutSet) {
                throw new IllegalStateException(
                        "connectTimeout cannot be combined with httpClient; set the connect timeout on the HttpClient");
            }
            return HttpTokenEndpoint.withHttpClient(credentials, tokenUri, httpClient, requestTimeout, clock);
        }
    }
}
