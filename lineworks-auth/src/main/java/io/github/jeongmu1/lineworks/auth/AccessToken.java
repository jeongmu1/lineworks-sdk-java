package io.github.jeongmu1.lineworks.auth;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * An access token issued by the LINE WORKS token endpoint.
 *
 * <p>{@link #toString()} never includes {@code accessToken} or {@code refreshToken}.
 *
 * @param accessToken the access token sent as a Bearer credential
 * @param refreshToken the refresh token, or {@code null} when the response did not include one
 * @param scopes the granted scopes
 * @param expiresAt the instant the access token expires
 */
public record AccessToken(String accessToken, String refreshToken, Set<String> scopes, Instant expiresAt) {

    /**
     * Validates the components, stores an immutable copy of {@code scopes} and turns a blank
     * {@code refreshToken} into {@code null}.
     *
     * @param accessToken the access token
     * @param refreshToken the refresh token, or {@code null}
     * @param scopes the granted scopes
     * @param expiresAt the expiry instant
     * @throws NullPointerException if {@code accessToken}, {@code scopes}, {@code expiresAt} or any scope is
     *     {@code null}
     * @throws IllegalArgumentException if {@code accessToken} is blank
     */
    public AccessToken {
        Checks.requireText(accessToken, "accessToken");
        Objects.requireNonNull(scopes, "scopes must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        if (refreshToken != null && refreshToken.isBlank()) {
            refreshToken = null;
        }
        scopes = Set.copyOf(scopes);
    }

    /**
     * Returns whether the token has expired according to {@code clock}.
     *
     * <p>To treat a token as expired some time before its real expiry, pass a shifted clock such as
     * {@code Clock.offset(clock, margin)}.
     *
     * @param clock the clock to read the current instant from
     * @return {@code true} if the current instant is at or after {@link #expiresAt()}
     */
    public boolean isExpired(Clock clock) {
        return !clock.instant().isBefore(expiresAt);
    }

    /**
     * Returns a copy of this token with a different refresh token.
     *
     * @param refreshToken the refresh token, or {@code null}
     * @return a new token that differs only in its refresh token
     */
    public AccessToken withRefreshToken(String refreshToken) {
        return new AccessToken(accessToken, refreshToken, scopes, expiresAt);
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
