package io.github.jeongmu1.lineworks.auth;

import java.util.Set;

/** Calls the LINE WORKS token endpoint. Failures are thrown as {@link LineWorksAuthException}. */
interface TokenEndpoint {

    /**
     * Issues a token with a signed JWT assertion.
     *
     * @param assertion the signed JWT
     * @param scopes the scopes to request
     * @return the issued token
     */
    IssuedToken issue(String assertion, Set<String> scopes);

    /**
     * Refreshes a token.
     *
     * @param refreshToken the refresh token to exchange
     * @return the new token, whose refresh token is {@code null} when the server did not send a new one
     */
    IssuedToken refresh(String refreshToken);
}
