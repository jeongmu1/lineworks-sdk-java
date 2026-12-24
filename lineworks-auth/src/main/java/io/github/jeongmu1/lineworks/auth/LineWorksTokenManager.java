package io.github.jeongmu1.lineworks.auth;

import java.lang.System.Logger.Level;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

public final class LineWorksTokenManager implements LineWorksTokenProvider {

    static final Duration DEFAULT_MARGIN = Duration.ofMinutes(5);
    static final Duration DEFAULT_SAFETY_MARGIN = Duration.ofSeconds(30);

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

            IssuedToken renewed = renew(latest);
            // renew() hands back the cached token when every renewal failed; nothing new to store or check.
            if (renewed == latest) return latest.token();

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
        return issued != null && !issued.token().isExpired(clock.instant().plus(margin));
    }

    private boolean isUsable(IssuedToken issued) {
        return issued != null && !issued.token().isExpired(clock.instant().plus(safetyMargin));
    }

    // Called only while holding the lock.
    private void warnIfMarginTooLong(AccessToken token) {
        if (marginWarned) return;

        Duration lifetime = Duration.between(clock.instant(), token.expiresAt());
        if (margin.compareTo(lifetime) >= 0) {
            LOGGER.log(
                    Level.WARNING,
                    "Refresh margin {0} is not shorter than the token lifetime {1}; the token will be renewed on every"
                            + " call",
                    margin,
                    lifetime);
            marginWarned = true;
        }
    }

    // Called only while holding the lock. Does not store the result; the caller does.
    private IssuedToken renew(final IssuedToken previous) {
        if (previous == null || previous.refreshToken() == null) {
            return endpoint.issue(jwtSigner.sign(), scopes);
        }

        try {
            IssuedToken refreshed = endpoint.refresh(previous.refreshToken(), scopes);
            if (refreshed.refreshToken() != null) return refreshed;
            // Without rotation the server omits refresh_token; keep using the previous one.
            return new IssuedToken(refreshed.token(), previous.refreshToken());
        } catch (LineWorksAuthException refreshingException) {
            LOGGER.log(Level.DEBUG, "Token refresh failed; issuing a new token with a JWT", refreshingException);

            try {
                return endpoint.issue(jwtSigner.sign(), scopes);
            } catch (LineWorksAuthException issuingException) {
                issuingException.addSuppressed(refreshingException);
                if (!isUsable(previous)) throw issuingException;

                LOGGER.log(
                        Level.WARNING,
                        () -> "Token refresh and reissue both failed; returning the cached token that expires at "
                                + previous.token().expiresAt(),
                        issuingException);
                return previous;
            }
        }
    }

    /** Builder for {@link LineWorksTokenManager}. */
    public static final class Builder {

        private final ServiceAccountCredentials credentials;
        private final Set<String> scopes;
        private TokenEndpoint endpoint;
        private Duration margin = DEFAULT_MARGIN;
        private Duration safetyMargin = DEFAULT_SAFETY_MARGIN;
        private URI tokenUri = HttpTokenEndpoint.DEFAULT_URI;
        private Duration connectTimeout = HttpTokenEndpoint.DEFAULT_CONNECT_TIMEOUT;
        private Duration requestTimeout = HttpTokenEndpoint.DEFAULT_REQUEST_TIMEOUT;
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

        /**
         * Sets the token endpoint URI. Defaults to {@code https://auth.worksmobile.com/oauth2/v2.0/token}.
         *
         * <p>Change it only to route requests through a proxy or to a mock server in tests.
         *
         * @param tokenUri the token endpoint URI; must be an absolute http or https URI
         * @return this builder
         */
        public Builder tokenUri(final URI tokenUri) {
            this.tokenUri = tokenUri;
            return this;
        }

        /**
         * Sets the maximum time to establish a connection to the token endpoint. Defaults to 5 seconds.
         *
         * @param connectTimeout the connect timeout; must be positive
         * @return this builder
         */
        public Builder connectTimeout(final Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        /**
         * Sets the maximum time to wait for a token endpoint response. Defaults to 10 seconds.
         *
         * <p>When no usable token is cached, other callers of {@link LineWorksTokenManager#getToken()} wait for the
         * renewing request, so a long timeout also delays them.
         *
         * @param requestTimeout the request timeout; must be positive
         * @return this builder
         */
        public Builder requestTimeout(final Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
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
         *     margin or timeout is not positive, {@code margin} is not greater than {@code safetyMargin}, or
         *     {@code tokenUri} is not an absolute http or https URI
         */
        public LineWorksTokenManager build() {
            JwtSigner jwtSigner = new JwtSigner(credentials, clock);
            TokenEndpoint resolved = endpoint != null
                    ? endpoint
                    : HttpTokenEndpoint.create(credentials, tokenUri, connectTimeout, requestTimeout, clock);
            return new LineWorksTokenManager(jwtSigner, resolved, scopes, margin, safetyMargin, clock);
        }
    }
}
