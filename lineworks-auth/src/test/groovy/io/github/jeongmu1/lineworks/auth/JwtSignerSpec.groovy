package io.github.jeongmu1.lineworks.auth

import java.nio.charset.StandardCharsets
import java.security.Signature
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import spock.lang.Specification

class JwtSignerSpec extends Specification {

    static final Instant NOW = Instant.parse("2026-12-18T00:00:00Z")
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC)

    def "creates a three-part JWT without padding"() {
        when:
        def jwt = new JwtSigner(TestKeys.credentials(), CLOCK).sign()

        then:
        jwt.split("\\.").length == 3
        !jwt.contains("=")
    }

    def "header declares RS256"() {
        expect:
        decode(part(sign(), 0)) == '{"alg":"RS256","typ":"JWT"}'
    }

    def "claims carry client id, service account id and a 10-minute lifetime"() {
        given:
        long iat = NOW.epochSecond

        expect:
        decode(part(sign(), 1)) == """{"iss":"client-id","sub":"sa@example","iat":${iat},"exp":${iat + 600}}"""
    }

    def "signature verifies with the matching public key"() {
        given:
        def jwt = sign()
        def signingInput = jwt.substring(0, jwt.lastIndexOf("."))
        def verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(TestKeys.RSA.public)
        verifier.update(signingInput.getBytes(StandardCharsets.US_ASCII))

        expect:
        verifier.verify(Base64.urlDecoder.decode(part(jwt, 2)))
    }

    def "escapes quotes and backslashes in claim values"() {
        given:
        def credentials = new ServiceAccountCredentials('id"with\\quote', "secret", "sa@example", TestKeys.pkcs8Pem())

        expect:
        decode(part(new JwtSigner(credentials, CLOCK).sign(), 1)).startsWith('{"iss":"id\\"with\\\\quote"')
    }

    def "uses the clock at signing time, not at construction"() {
        given:
        def clock = new MutableClock(NOW)
        def signer = new JwtSigner(TestKeys.credentials(), clock)

        when:
        def first = decode(part(signer.sign(), 1))
        clock.advance(Duration.ofSeconds(30))
        def second = decode(part(signer.sign(), 1))

        then:
        first.contains("\"iat\":${NOW.epochSecond},")
        second.contains("\"iat\":${NOW.epochSecond + 30},")
    }

    def "rejects #description without leaking key material"() {
        when:
        new JwtSigner(new ServiceAccountCredentials("client-id", "secret", "sa@example", pem), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith("privateKey is not")
        !e.message.contains(keyBody())
        e.cause == null

        where:
        description           | pem
        "a non-PEM value"     | "not a key"
        "a label of key text" | "-----BEGIN ${keyBody()}-----\n${keyBody()}\n-----END PRIVATE KEY-----"
        "a trailing block"    | TestKeys.pkcs8Pem() + "\n-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"
        "broken Base64"       | "-----BEGIN PRIVATE KEY-----\n${keyBody()}!!\n-----END PRIVATE KEY-----"
        "an EC key"           | TestKeys.pkcs8Pem(TestKeys.EC)
        "overlapping markers" | "-----BEGIN PRIVATE KEY-----END PRIVATE KEY-----"
    }

    def "tells a file path from key content"() {
        when:
        new JwtSigner(new ServiceAccountCredentials("client-id", "secret", "sa@example", "/etc/lineworks/key.pem"), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "privateKey is not a PKCS#8 PEM (expected '-----BEGIN PRIVATE KEY-----'); pass the key file's" +
                " content, not its path"
    }

    def "names the PEM type and the fix for #description"(String pem, String message, String description) {
        when:
        new JwtSigner(new ServiceAccountCredentials("client-id", "secret", "sa@example", pem), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == message
        !e.message.contains(keyBody())
        e.cause == null

        where:
        description             | pem                                                                           | message
        "a PKCS#1 key"          | TestKeys.pkcs8Pem().replace("PRIVATE KEY", "RSA PRIVATE KEY")                | "privateKey is a PKCS#1 key; " + CONVERT
        "an encrypted key"      | TestKeys.pkcs8Pem().replace("PRIVATE KEY", "ENCRYPTED PRIVATE KEY")          | "privateKey is an encrypted key; " + CONVERT
        "a certificate"         | "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"               | wrongType("CERTIFICATE")
        "a certificate bundle"  | "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n" + TestKeys.pkcs8Pem() | wrongType("CERTIFICATE")
        "an EC key in SEC1"     | TestKeys.pkcs8Pem().replace("PRIVATE KEY", "EC PRIVATE KEY")                 | wrongType("EC PRIVATE KEY")
    }

    def "accepts a PEM #description"(String pem, String description) {
        expect:
        new JwtSigner(new ServiceAccountCredentials("client-id", "secret", "sa@example", pem), CLOCK).sign()

        where:
        description                                | pem
        "on one line with literal \\n"             | TestKeys.pkcs8Pem().replace("\n", "\\n")
        "on one line with literal \\r\\n"          | TestKeys.pkcs8Pem().replace("\n", "\\r\\n")
        "with a leading BOM"                       | "\uFEFF" + TestKeys.pkcs8Pem()
        "with a BOM and a trailing newline"        | "\uFEFF" + TestKeys.pkcs8Pem() + "\n"
        "indented with no-break spaces"            | TestKeys.pkcs8Pem().readLines().collect { "\u00A0$it" }.join("\n")
        "with a line separator inside the body"    | TestKeys.pkcs8Pem().replaceFirst("\n", "\n\u2028")
        "with a trailing ideographic space"        | TestKeys.pkcs8Pem() + "\u3000"
    }

    def "accepts CRLF line endings and indentation"() {
        given:
        def pem = TestKeys.pkcs8Pem().readLines().collect { "  $it" }.join("\r\n")

        expect:
        new JwtSigner(new ServiceAccountCredentials("client-id", "secret", "sa@example", pem), CLOCK).sign()
    }

    static final String CONVERT = "convert it with 'openssl pkcs8 -topk8 -nocrypt -in <key> -out <new key>'"

    private static String wrongType(String label) {
        "privateKey is a '-----BEGIN $label-----' PEM, not a PKCS#8 private key (expected '-----BEGIN PRIVATE KEY-----');" +
                " if the file holds several PEM blocks, pass only the private key"
    }

    private static String sign() {
        new JwtSigner(TestKeys.credentials(), CLOCK).sign()
    }

    private static String part(String jwt, int index) {
        jwt.split("\\.")[index]
    }

    private static String decode(String part) {
        new String(Base64.urlDecoder.decode(part), StandardCharsets.UTF_8)
    }

    private static String keyBody() {
        TestKeys.pkcs8Pem().readLines()[1]
    }
}
