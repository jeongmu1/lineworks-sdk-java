package io.github.jeongmu1.lineworks.auth;

import java.util.Objects;

/**
 * A successful token endpoint result: the access token handed to SDK users and the refresh token kept internal.
 *
 * <p>{@link #toString()} never includes {@code refreshToken}.
 *
 * @param token the access token
 * @param refreshToken the refresh token, or {@code null} when the response did not include one; never blank
 */
record IssuedToken(AccessToken token, String refreshToken) {

    /**
     * Requires {@code token} and a {@code refreshToken} that is either {@code null} or not blank.
     *
     * @throws NullPointerException if {@code token} is {@code null}
     * @throws IllegalArgumentException if {@code refreshToken} is blank
     */
    IssuedToken {
        Objects.requireNonNull(token, "token must not be null");
        if (refreshToken != null) {
            Checks.requireText(refreshToken, "refreshToken");
        }
    }

    @Override
    public String toString() {
        return "IssuedToken[token=" + token + "]";
    }
}
