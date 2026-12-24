package io.github.jeongmu1.lineworks.auth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Creates RS256-signed JWT assertions for the LINE WORKS service account token request.
 *
 * <p>The private key is parsed once when the signer is created. Instances are thread-safe.
 */
final class JwtSigner {

    /** Lifetime of each assertion. The server accepts at most 60 minutes; the assertion is used immediately. */
    static final Duration LIFETIME = Duration.ofMinutes(10);

    private static final String HEADER = base64Url("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
    private static final String PEM_BEGIN = "-----BEGIN PRIVATE KEY-----";
    private static final String PEM_END = "-----END PRIVATE KEY-----";

    /** Matches a PEM header label. Only upper-case labels of normal length are quoted, never key text. */
    private static final Pattern PEM_LABEL = Pattern.compile("-----BEGIN ([A-Z0-9 ]{1,40})-----");

    private static final String NOT_PEM = "privateKey is not a PKCS#8 PEM (expected '" + PEM_BEGIN + "')";
    private static final String CONVERT = "convert it with 'openssl pkcs8 -topk8 -nocrypt -in <key> -out <new key>'";

    private final String clientId;
    private final String serviceAccountId;
    private final RSAPrivateKey privateKey;
    private final Clock clock;

    /**
     * Creates a signer.
     *
     * @param credentials the app credentials
     * @param clock the clock used for the {@code iat} and {@code exp} claims
     * @throws IllegalArgumentException if the private key is not an RSA PKCS#8 PEM
     */
    JwtSigner(ServiceAccountCredentials credentials, Clock clock) {
        Objects.requireNonNull(credentials, "credentials must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.clientId = credentials.clientId();
        this.serviceAccountId = credentials.serviceAccountId();
        this.privateKey = parsePrivateKey(credentials.privateKey());
    }

    /**
     * Creates a new signed assertion with {@code iss}, {@code sub}, {@code iat} and {@code exp} claims.
     *
     * @return the compact JWT ({@code header.claims.signature})
     */
    String sign() {
        long iat = clock.instant().getEpochSecond();
        long exp = iat + LIFETIME.toSeconds();
        String claims = base64Url("{\"iss\":" + Json.quote(clientId) + ",\"sub\":" + Json.quote(serviceAccountId)
                + ",\"iat\":" + iat + ",\"exp\":" + exp + "}");
        String signingInput = HEADER + "." + claims;
        return signingInput + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(rs256(signingInput));
    }

    private byte[] rs256(String signingInput) {
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(privateKey);
            signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signature.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to sign JWT with RS256", e);
        }
    }

    private static RSAPrivateKey parsePrivateKey(String pem) {
        // A PEM stored on one line in an environment variable or YAML often has literal "\n" for each line break.
        // Base64 has no backslash, so turning them back into line breaks cannot change the key.
        String text = Checks.strip(pem.replace("\\r", "").replace("\\n", "\n"));
        if (!text.startsWith(PEM_BEGIN)) {
            throw new IllegalArgumentException(notPkcs8Message(text));
        }
        // The length check rejects markers that overlap, such as "-----BEGIN PRIVATE KEY-----END PRIVATE KEY-----".
        if (text.length() < PEM_BEGIN.length() + PEM_END.length() || !text.endsWith(PEM_END)) {
            throw new IllegalArgumentException(NOT_PEM);
        }
        String body = Checks.removeSpaces(text.substring(PEM_BEGIN.length(), text.length() - PEM_END.length()));
        try {
            byte[] der = Base64.getDecoder().decode(body);
            return (RSAPrivateKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            // The cause is dropped on purpose: Base64 errors quote the offending key character.
            throw new IllegalArgumentException("privateKey is not a valid RSA PKCS#8 key");
        }
    }

    /** Explains a PEM of another type, or a value that is not a PEM at all, such as a file path. */
    private static String notPkcs8Message(String text) {
        Matcher label = PEM_LABEL.matcher(text);
        if (!label.lookingAt()) {
            return NOT_PEM + "; pass the key file's content, not its path";
        }
        return switch (label.group(1)) {
            case "RSA PRIVATE KEY" -> "privateKey is a PKCS#1 key; " + CONVERT;
            case "ENCRYPTED PRIVATE KEY" -> "privateKey is an encrypted key; " + CONVERT;
            default ->
                "privateKey is a '" + label.group() + "' PEM, not a PKCS#8 private key (expected '" + PEM_BEGIN
                        + "'); if the file holds several PEM blocks, pass only the private key";
        };
    }

    private static String base64Url(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
}
