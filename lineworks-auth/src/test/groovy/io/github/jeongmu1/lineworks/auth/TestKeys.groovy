package io.github.jeongmu1.lineworks.auth

import java.security.KeyPair
import java.security.KeyPairGenerator

/** Test-only key material, generated once per JVM. */
final class TestKeys {

    static final KeyPair RSA = generate("RSA", 2048)
    static final KeyPair EC = generate("EC", 256)

    private TestKeys() {}

    static String pkcs8Pem(KeyPair pair = RSA) {
        def body = Base64.getMimeEncoder(64, "\n".bytes).encodeToString(pair.private.encoded)
        "-----BEGIN PRIVATE KEY-----\n${body}\n-----END PRIVATE KEY-----\n"
    }

    static ServiceAccountCredentials credentials() {
        new ServiceAccountCredentials("client-id", "client-secret", "sa@example", pkcs8Pem())
    }

    private static KeyPair generate(String algorithm, int size) {
        def generator = KeyPairGenerator.getInstance(algorithm)
        generator.initialize(size)
        generator.generateKeyPair()
    }
}
