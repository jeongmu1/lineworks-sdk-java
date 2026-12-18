package io.github.jeongmu1.lineworks.auth;

/**
 * Thrown when a LINE WORKS token request fails.
 *
 * <p>For an error response from the token endpoint, {@link #getStatus()} holds the HTTP status and {@link #getError()}
 * the OAuth {@code error} code. For a failure without a response (for example a network error), the status is
 * {@code 0}, the error is {@code null} and the cause is set.
 *
 * <p>The message never contains credentials or tokens.
 */
public class LineWorksAuthException extends RuntimeException {

    /** HTTP status of the error response, or {@code 0} if no response was received. */
    private final int status;

    /** OAuth {@code error} code of the error response, or {@code null}. */
    private final String error;

    /**
     * Creates an exception for an error response from the token endpoint.
     *
     * @param status the HTTP status code
     * @param error the OAuth {@code error} code, or {@code null} if absent
     * @param description the OAuth {@code error_description}, or {@code null} if absent
     */
    public LineWorksAuthException(int status, String error, String description) {
        super(message(status, error, description));
        this.status = status;
        this.error = error;
    }

    /**
     * Creates an exception for a failure that produced no response.
     *
     * @param message the detail message
     * @param cause the underlying failure
     */
    public LineWorksAuthException(String message, Throwable cause) {
        super(message, cause);
        this.status = 0;
        this.error = null;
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
     * Returns the OAuth {@code error} code of the error response.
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
