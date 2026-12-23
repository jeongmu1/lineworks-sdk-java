package io.github.jeongmu1.lineworks.auth;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

public final class LineWorksTokenManager implements LineWorksTokenProvider {

    static final Duration DEFAULT_MARGIN = Duration.ofMinutes(5);
    static final Duration DEFAULT_SAFETY_MARGIN = Duration.ofSeconds(30);
    static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);

    private static final System.Logger LOGGER = System.getLogger(LineWorksTokenManager.class.getName());

    private final ReentrantLock lock = new ReentrantLock();
    // IssuedToken and AccessToken are immutable; writes happen only under lock,
    // so a volatile reference is enough for safe publication to lock-free readers.
    @SuppressWarnings("java:S3077")
    private volatile IssuedToken currentIssuedToken;

    private boolean marginWarned;

    private final JwtSigner jwtSigner;
    private final TokenEndpoint endpoint;
    private final Set<String> scopes;
    private final Duration margin;
    private final Duration safetyMargin;
    private final Clock clock;

    private LineWorksTokenManager(
            final JwtSigner jwtSigner,
            final TokenEndpoint endpoint,
            final Set<String> scopes,
            final Duration margin,
            final Duration safetyMargin,
            final Clock clock) {
        Objects.requireNonNull(jwtSigner, "jwtSigner must not be null");
        Objects.requireNonNull(endpoint, "endpoint must not be null");
        Objects.requireNonNull(scopes, "scopes must not be null");
        Objects.requireNonNull(clock, "clock must not be null");
        Checks.requirePositive(margin, "margin");
        Checks.requirePositive(safetyMargin, "safetyMargin");
        if (scopes.isEmpty()) {
            throw new IllegalArgumentException("scopes must not be empty");
        }
        if (margin.compareTo(safetyMargin) <= 0) {
            throw new IllegalArgumentException("margin must be greater than safetyMargin");
        }

        this.jwtSigner = jwtSigner;
        this.endpoint = endpoint;
        this.scopes = Set.copyOf(scopes);
        this.margin = margin;
        this.safetyMargin = safetyMargin;
        this.clock = clock;
    }

    /**
     * Returns a builder for a token manager.
     *
     * @param credentials the app credentials
     * @param scopes the scopes to request
     * @return a new builder
     */
    public static Builder builder(final ServiceAccountCredentials credentials, final Set<String> scopes) {
        return new Builder(credentials, scopes);
    }

    @Override
    public AccessToken getToken() {
        IssuedToken current = currentIssuedToken;
        if (isFresh(current)) return current.token();

        if (isUsable(current)) {
            if (!lock.tryLock()) return current.token();
        } else {
            lock.lock();
        }
        try {
            IssuedToken latest = currentIssuedToken;
            if (isFresh(latest)) return latest.token();

            IssuedToken renewed = renew();
            warnIfMarginTooLong(renewed.token());
            currentIssuedToken = renewed;
            return renewed.token();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void invalidate(AccessToken rejectedToken) {}

    private boolean isFresh(IssuedToken issued) {
        return issued != null && !issued.token().isExpired(Clock.offset(clock, margin));
    }

    private boolean isUsable(IssuedToken issued) {
        return issued != null && !issued.token().isExpired(Clock.offset(clock, safetyMargin));
    }

    // Called only while holding the lock.
    private void warnIfMarginTooLong(AccessToken token) {
        if (marginWarned) return;

        Duration lifetime = Duration.between(clock.instant(), token.expiresAt());
        if (margin.compareTo(lifetime) >= 0) {
            LOGGER.log(
                    System.Logger.Level.WARNING,
                    "Refresh margin {0} is not shorter than the token lifetime {1}; the token will be renewed on every"
                            + " call",
                    margin,
                    lifetime);
            marginWarned = true;
        }
    }

    private IssuedToken renew() {
        return null;
    }

    /** Builder for {@link LineWorksTokenManager}. */
    public static final class Builder {

        private final ServiceAccountCredentials credentials;
        private final Set<String> scopes;
        private TokenEndpoint endpoint;
        private Duration margin = DEFAULT_MARGIN;
        private Duration safetyMargin = DEFAULT_SAFETY_MARGIN;
        private Clock clock = Clock.systemUTC();

        private Builder(final ServiceAccountCredentials credentials, final Set<String> scopes) {
            this.credentials = credentials;
            this.scopes = scopes;
        }

        /**
         * Sets how long before expiry the token is renewed. Defaults to 5 minutes.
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
         * @param safetyMargin the safety margin; must be positive and less than the renewal margin
         * @return this builder
         */
        public Builder safetyMargin(final Duration safetyMargin) {
            this.safetyMargin = safetyMargin;
            return this;
        }

        Builder clock(final Clock clock) {
            this.clock = clock;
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
         * @throws NullPointerException if a required value is {@code null}
         * @throws IllegalArgumentException if the private key is not an RSA PKCS#8 PEM, {@code scopes} is empty, a
         *     margin is not positive, or {@code margin} is not greater than {@code safetyMargin}
         */
        public LineWorksTokenManager build() {
            JwtSigner jwtSigner = new JwtSigner(credentials, clock);
            TokenEndpoint resolved = endpoint != null ? endpoint : defaultEndpoint();
            return new LineWorksTokenManager(jwtSigner, resolved, scopes, margin, safetyMargin, clock);
        }

        private TokenEndpoint defaultEndpoint() {
            return new HttpTokenEndpoint(
                    HttpClient.newBuilder()
                            .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                            .build(),
                    HttpTokenEndpoint.DEFAULT_URI,
                    credentials.clientId(),
                    credentials.clientSecret(),
                    DEFAULT_REQUEST_TIMEOUT,
                    clock);
        }
    }
}
