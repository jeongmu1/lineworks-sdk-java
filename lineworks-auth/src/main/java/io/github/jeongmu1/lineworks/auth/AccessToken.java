package io.github.jeongmu1.lineworks.auth;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * An access token issued by the LINE WORKS token endpoint.
 *
 * <p>Refresh tokens are managed internally and are not exposed. {@link #toString()} never includes
 * {@code accessToken}.
 *
 * @param accessToken the access token sent as a Bearer credential
 * @param scopes the granted scopes
 * @param expiresAt the instant the access token expires
 */
public record AccessToken(String accessToken, Set<String> scopes, Instant expiresAt) {

    /**
     * Validates the components and stores an immutable copy of {@code scopes}.
     *
     * @param accessToken the access token
     * @param scopes the granted scopes
     * @param expiresAt the expiry instant
     * @throws NullPointerException if {@code accessToken}, {@code scopes}, {@code expiresAt} or any scope is
     *     {@code null}
     * @throws IllegalArgumentException if {@code accessToken} is blank or contains a control character, such as CR
     *     or LF
     */
    public AccessToken {
        Checks.requireText(accessToken, "accessToken");
        // A CR or LF would make the HTTP client reject the Authorization header with the token in its message.
        if (Checks.hasControl(accessToken)) {
            throw new IllegalArgumentException("accessToken must not contain control characters");
        }
        Objects.requireNonNull(scopes, "scopes must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        scopes = Set.copyOf(scopes);
    }

    /**
     * Returns whether the token has expired at {@code now}.
     *
     * @param now the instant to check, usually {@code Instant.now()}
     * @return {@code true} if {@code now} is at or after {@link #expiresAt()}
     * @throws NullPointerException if {@code now} is {@code null}
     */
    public boolean isExpired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    /**
     * Returns the value for the HTTP {@code Authorization} header.
     *
     * @return {@code "Bearer "} followed by the access token
     */
    public String authorizationHeader() {
        return "Bearer " + accessToken;
    }

    @Override
    public String toString() {
        return "AccessToken[scopes=" + scopes + ", expiresAt=" + expiresAt + "]";
    }
}
