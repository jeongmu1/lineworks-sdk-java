package io.github.jeongmu1.lineworks.auth;

import java.util.Objects;

/**
 * A successful token endpoint result: the access token handed to SDK users and the refresh token kept internal.
 *
 * <p>{@link #toString()} never includes {@code refreshToken}.
 *
 * @param token the access token
 * @param refreshToken the refresh token, or {@code null} when the response did not include one
 */
record IssuedToken(AccessToken token, String refreshToken) {

    /** Requires {@code token} and turns a blank {@code refreshToken} into {@code null}. */
    IssuedToken {
        Objects.requireNonNull(token, "token must not be null");
        if (refreshToken != null && refreshToken.isBlank()) {
            refreshToken = null;
        }
    }

    @Override
    public String toString() {
        return "IssuedToken[token=" + token + "]";
    }
}
