package io.github.jeongmu1.lineworks.auth;

/**
 * Credentials of a LINE WORKS Developer Console app used for service account (JWT) authentication.
 *
 * <p>{@link #toString()} never includes {@code clientSecret} or {@code privateKey}.
 *
 * @param clientId the app's Client ID, used as the JWT {@code iss} claim
 * @param clientSecret the app's Client Secret
 * @param serviceAccountId the Service Account ID, used as the JWT {@code sub} claim
 * @param privateKey the service account private key as PKCS#8 PEM content (not a file path)
 */
public record ServiceAccountCredentials(
        String clientId, String clientSecret, String serviceAccountId, String privateKey) {

    /**
     * Validates that every component is present.
     *
     * @param clientId the app's Client ID
     * @param clientSecret the app's Client Secret
     * @param serviceAccountId the Service Account ID
     * @param privateKey the private key as PKCS#8 PEM content
     * @throws NullPointerException if any component is {@code null}
     * @throws IllegalArgumentException if any component is blank
     */
    public ServiceAccountCredentials {
        Checks.requireText(clientId, "clientId");
        Checks.requireText(clientSecret, "clientSecret");
        Checks.requireText(serviceAccountId, "serviceAccountId");
        Checks.requireText(privateKey, "privateKey");
    }

    @Override
    public String toString() {
        return "ServiceAccountCredentials[clientId=" + clientId + ", serviceAccountId=" + serviceAccountId + "]";
    }
}
