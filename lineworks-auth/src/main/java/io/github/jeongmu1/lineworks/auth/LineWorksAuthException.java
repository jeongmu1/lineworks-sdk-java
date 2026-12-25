package io.github.jeongmu1.lineworks.auth;

/**
 * Thrown when a LINE WORKS token request fails.
 *
 * <p>For an error response from the token endpoint, {@link #getStatus()} holds the HTTP status and {@link #getError()}
 * the error code: the OAuth {@code error}, or the {@code code} of a LINE WORKS API error body (such as
 * {@code TOO_MANY_REQUESTS}) when the body has no OAuth error. For a failure without a response (for example a network
 * error), the status is {@code 0}, the error is {@code null} and the cause is set.
 *
 * <p>{@link LineWorksTokenManager} also throws one without sending a request while it delays renewal after the API
 * rejected tokens several times in a row: the status is {@code 0}, the error is {@link #INVALIDATE_BACKOFF} and there
 * is no cause. Tell it apart from a failed request by {@link #getError()}, not by the status.
 *
 * <p>The secrets sent in the failed request (the Client Secret, the JWT assertion and the refresh token) are masked
 * in the message. Other text from the server's error response, such as {@code error_description} or
 * {@code description}, is included as the server sent it.
 */
public class LineWorksAuthException extends RuntimeException {

    /**
     * The error of an exception thrown while renewal is delayed after the API rejected tokens several times in a row
     * (see {@link LineWorksTokenManager#invalidate(AccessToken)}). No request was sent.
     */
    public static final String INVALIDATE_BACKOFF = "invalidate_backoff";

    /** HTTP status of the error response, or {@code 0} if no response was received. */
    private final int status;

    /** Error code of the error response (OAuth {@code error} or API {@code code}), or {@code null}. */
    private final String error;

    /**
     * Creates an exception for an error response from the token endpoint.
     *
     * @param status the HTTP status code
     * @param error the OAuth {@code error} code, or {@code null} if absent
     * @param description the OAuth {@code error_description}, or {@code null} if absent
     */
    public LineWorksAuthException(int status, String error, String description) {
        this(status, error, message(status, error, description), null);
    }

    /**
     * Creates an exception for a failure that produced no response.
     *
     * @param message the detail message
     * @param cause the underlying failure
     */
    public LineWorksAuthException(String message, Throwable cause) {
        this(0, null, message, cause);
    }

    // Package-private so the token manager can rethrow a shared failure with its status and error.
    LineWorksAuthException(int status, String error, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.error = error;
    }

    /**
     * Creates an exception for a response that cannot be turned into a token, such as a 2xx body without
     * {@code access_token}. The error is {@code null} because the server reported no error.
     *
     * @param status the HTTP status code
     * @param reason what is wrong with the response; must not contain the response body
     * @return a new exception
     */
    static LineWorksAuthException malformedResponse(int status, String reason) {
        String message = "Malformed token response (HTTP " + status + "): " + reason;
        return new LineWorksAuthException(status, null, message, null);
    }

    /**
     * Returns the HTTP status of the error response.
     *
     * @return the HTTP status, or {@code 0} if no response was received
     */
    public int getStatus() {
        return status;
    }

    /**
     * Returns the error code of the error response: the OAuth {@code error}, or the API {@code code} when the body has
     * no OAuth error.
     *
     * @return the error code, or {@code null} if absent or no response was received
     */
    public String getError() {
        return error;
    }

    private static String message(int status, String error, String description) {
        StringBuilder message = new StringBuilder("Token request failed with HTTP ").append(status);
        if (error != null && !error.isBlank()) {
            message.append(": ").append(error);
        }
        if (description != null && !description.isBlank()) {
            message.append(" (").append(description).append(')');
        }
        return message.toString();
    }
}
