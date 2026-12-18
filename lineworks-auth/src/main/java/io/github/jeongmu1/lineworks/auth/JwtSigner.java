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

/**
 * Creates RS256-signed JWT assertions for the LINE WORKS service account token request.
 *
 * <p>The private key is parsed once when the signer is created. Instances are thread-safe.
 */
public final class JwtSigner {

    /** Lifetime of each assertion. The server accepts at most 60 minutes; the assertion is used immediately. */
    static final Duration LIFETIME = Duration.ofMinutes(10);

    private static final String HEADER = base64Url("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
    private static final String PEM_BEGIN = "-----BEGIN PRIVATE KEY-----";
    private static final String PEM_END = "-----END PRIVATE KEY-----";

    private final String clientId;
    private final String serviceAccountId;
    private final RSAPrivateKey privateKey;
    private final Clock clock;

    /**
     * Creates a signer that uses the system clock.
     *
     * @param credentials the app credentials
     * @throws IllegalArgumentException if the private key is not an RSA PKCS#8 PEM
     */
    public JwtSigner(ServiceAccountCredentials credentials) {
        this(credentials, Clock.systemUTC());
    }

    /**
     * Creates a signer.
     *
     * @param credentials the app credentials
     * @param clock the clock used for the {@code iat} and {@code exp} claims
     * @throws IllegalArgumentException if the private key is not an RSA PKCS#8 PEM
     */
    public JwtSigner(ServiceAccountCredentials credentials, Clock clock) {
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
    public String sign() {
        long iat = clock.instant().getEpochSecond();
        long exp = iat + LIFETIME.toSeconds();
        String claims = base64Url("{\"iss\":\"" + escape(clientId) + "\",\"sub\":\"" + escape(serviceAccountId)
                + "\",\"iat\":" + iat + ",\"exp\":" + exp + "}");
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
        String text = pem.strip();
        if (!text.startsWith(PEM_BEGIN) || !text.endsWith(PEM_END)) {
            throw new IllegalArgumentException("privateKey is not a PKCS#8 PEM (expected '" + PEM_BEGIN + "')");
        }
        String body = text.substring(PEM_BEGIN.length(), text.length() - PEM_END.length())
                .replaceAll("\\s", "");
        try {
            byte[] der = Base64.getDecoder().decode(body);
            return (RSAPrivateKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            // The cause is dropped on purpose: Base64 errors quote the offending key character.
            throw new IllegalArgumentException("privateKey is not a valid RSA PKCS#8 key");
        }
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static String base64Url(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
}
