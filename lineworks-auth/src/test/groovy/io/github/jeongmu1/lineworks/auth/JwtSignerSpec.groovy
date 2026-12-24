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
        "a PKCS#1 header"     | TestKeys.pkcs8Pem().replace("PRIVATE KEY", "RSA PRIVATE KEY")
        "broken Base64"       | "-----BEGIN PRIVATE KEY-----\n${keyBody()}!!\n-----END PRIVATE KEY-----"
        "an EC key"           | TestKeys.pkcs8Pem(TestKeys.EC)
        "overlapping markers" | "-----BEGIN PRIVATE KEY-----END PRIVATE KEY-----"
    }

    def "accepts CRLF line endings and indentation"() {
        given:
        def pem = TestKeys.pkcs8Pem().readLines().collect { "  $it" }.join("\r\n")

        expect:
        new JwtSigner(new ServiceAccountCredentials("client-id", "secret", "sa@example", pem), CLOCK).sign()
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
