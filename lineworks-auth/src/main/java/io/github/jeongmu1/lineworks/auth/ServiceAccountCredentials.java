package io.github.jeongmu1.lineworks.auth;

/**
 * Credentials of a LINE WORKS Developer Console app used for service account (JWT) authentication.
 *
 * <p>{@link #toString()} never includes {@code clientSecret} or {@code privateKey}.
 *
 * @param clientId the app's Client ID, used as the JWT {@code iss} claim
 * @param clientSecret the app's Client Secret
 * @param serviceAccountId the Service Account ID, used as the JWT {@code sub} claim
 * @param privateKey the service account private key as PKCS#8 PEM content (not a file path); a PEM on one line
 *     with literal {@code \n} for each line break, as stored in an environment variable, is accepted
 */
public record ServiceAccountCredentials(
        String clientId, String clientSecret, String serviceAccountId, String privateKey) {

    /**
     * Validates that every component is present and that the IDs and the secret have no surrounding whitespace.
     *
     * <p>A value read from a file or a Docker secret often ends with a newline; the server would reject it only as
     * an invalid Client ID or Client Secret. The private key may have surrounding whitespace.
     *
     * @param clientId the app's Client ID
     * @param clientSecret the app's Client Secret
     * @param serviceAccountId the Service Account ID
     * @param privateKey the private key as PKCS#8 PEM content
     * @throws NullPointerException if any component is {@code null}
     * @throws IllegalArgumentException if any component is blank, or {@code clientId}, {@code clientSecret} or
     *     {@code serviceAccountId} has leading or trailing whitespace
     */
    public ServiceAccountCredentials {
        Checks.requireTrimmed(clientId, "clientId");
        Checks.requireTrimmed(clientSecret, "clientSecret");
        Checks.requireTrimmed(serviceAccountId, "serviceAccountId");
        Checks.requireText(privateKey, "privateKey");
    }

    @Override
    public String toString() {
        return "ServiceAccountCredentials[clientId=" + clientId + ", serviceAccountId=" + serviceAccountId + "]";
    }
}
