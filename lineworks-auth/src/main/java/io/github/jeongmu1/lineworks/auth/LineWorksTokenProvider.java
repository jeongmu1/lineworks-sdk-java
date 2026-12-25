package io.github.jeongmu1.lineworks.auth;

/**
 * Supplies access tokens for calling the LINE WORKS API.
 *
 * <p>API clients depend on this interface rather than on how tokens are obtained. {@link LineWorksTokenManager} is
 * the default implementation. Implementations must be safe for use by multiple threads.
 */
public interface LineWorksTokenProvider {

    /**
     * Returns an access token to send as a Bearer credential.
     *
     * <p>The token may be cached and shared between callers. The call may block while a new token is requested.
     *
     * @return an access token that is not known to be expired or rejected
     * @throws LineWorksAuthException if no usable token can be obtained
     */
    AccessToken getToken();

    /**
     * Reports that the API rejected a token, typically with HTTP 401.
     *
     * <p>Pass the exact token that was sent. If it is still the current token, it is not returned again: the next
     * {@link #getToken()} call obtains a new one, or throws if the implementation delays renewal, as
     * {@link LineWorksTokenManager} does after tokens are rejected several times in a row. If the token was already
     * replaced, for example because another caller renewed it in the meantime, the call has no effect.
     *
     * @param rejectedToken the token the API rejected
     */
    void invalidate(AccessToken rejectedToken);
}
