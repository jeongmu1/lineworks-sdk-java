package io.github.jeongmu1.lineworks.auth

import java.time.Duration
import java.time.Instant
import spock.lang.Specification

class AccessTokenSpec extends Specification {

    static final Instant EXPIRES_AT = Instant.parse("2026-12-18T01:00:00Z")
    static final String ACCESS_TOKEN = "access-token-value"

    // Constructor validation

    def "rejects null #field"(String field) {
        given:
        def args = [accessToken: ACCESS_TOKEN, scopes: ["bot"] as Set, expiresAt: EXPIRES_AT]
        args[field] = null

        when:
        new AccessToken(args.accessToken, args.scopes, args.expiresAt)

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["accessToken", "scopes", "expiresAt"]
    }

    def "rejects scopes containing null"() {
        given: "a set that allows null, built before the call so the constructor is what rejects it"
        def scopes = new HashSet<String>(["bot", null])

        when:
        new AccessToken(ACCESS_TOKEN, scopes, EXPIRES_AT)

        then:
        thrown(NullPointerException)
    }

    def "rejects an accessToken with a control character (#description)"(String value, String description) {
        when:
        new AccessToken(value, Set.of(), EXPIRES_AT)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "accessToken must not contain control characters"
        !e.message.contains("secret")

        where:
        value            | description
        "secret-at\r\n"  | "CR LF"
        "secret\nat"     | "LF inside"
        "secret-at\u0000" | "NUL"
        "secret-at\u007F" | "DEL"
        "secret-at\u0085" | "C1 control"
    }

    def "accepts an accessToken with the characters a real token uses"() {
        when:
        def token = new AccessToken("jp1AbC-._~+/xyz=", Set.of(), EXPIRES_AT)

        then:
        token.authorizationHeader() == "Bearer jp1AbC-._~+/xyz="
    }

    def "rejects blank accessToken (#description)"(String value, String description) {
        when:
        new AccessToken(value, Set.of(), EXPIRES_AT)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "accessToken must not be blank"

        where:
        value | description
        ""    | "empty"
        "  "  | "spaces"
        "\n"  | "newline"
    }

    // Scopes immutability

    def "keeps its own copy of scopes"() {
        given:
        def scopes = ["bot"] as Set

        when:
        def token = new AccessToken(ACCESS_TOKEN, scopes, EXPIRES_AT)
        scopes.add("user.read")

        then:
        token.scopes() == ["bot"] as Set
    }

    def "scopes cannot be modified"() {
        when:
        token().scopes().add("user.read")

        then:
        thrown(UnsupportedOperationException)
    }

    // isExpired

    def "isExpired is #expired at #now"(Instant now, boolean expired) {
        expect:
        token().isExpired(now) == expired

        where:
        now                        || expired
        EXPIRES_AT.minusSeconds(1) || false
        EXPIRES_AT                 || true
        EXPIRES_AT.plusSeconds(1)  || true
    }

    def "isExpired rejects null"() {
        when:
        token().isExpired(null)

        then:
        thrown(NullPointerException)
    }

    def "with a 5-minute margin, #remaining before expiry counts as expired: #expiredWithMargin"(
            Duration remaining, boolean expiredWithMargin) {
        given:
        def now = EXPIRES_AT - remaining
        def margin = Duration.ofMinutes(5)

        expect:
        !token().isExpired(now)
        token().isExpired(now + margin) == expiredWithMargin

        where:
        remaining             || expiredWithMargin
        Duration.ofMinutes(6) || false
        Duration.ofMinutes(5) || true
        Duration.ofMinutes(4) || true
    }

    // authorizationHeader

    def "authorizationHeader is the Bearer scheme"() {
        expect:
        token().authorizationHeader() == "Bearer " + ACCESS_TOKEN
    }

    // toString

    def "toString does not expose the access token"() {
        when:
        def text = token().toString()

        then:
        !text.contains(ACCESS_TOKEN)
        text.contains("bot")
        text.contains(EXPIRES_AT.toString())
    }

    static AccessToken token() {
        new AccessToken(ACCESS_TOKEN, ["bot"] as Set, EXPIRES_AT)
    }
}
