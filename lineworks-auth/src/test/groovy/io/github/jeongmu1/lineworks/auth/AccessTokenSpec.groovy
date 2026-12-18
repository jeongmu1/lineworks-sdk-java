package io.github.jeongmu1.lineworks.auth

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import spock.lang.Specification

class AccessTokenSpec extends Specification {

    static final Instant EXPIRES_AT = Instant.parse("2026-12-18T01:00:00Z")
    static final String ACCESS_TOKEN = "access-token-value"
    static final String REFRESH_TOKEN = "refresh-token-value"

    // Constructor validation

    def "rejects null #field"(String field) {
        given:
        def args = [accessToken: ACCESS_TOKEN, refreshToken: REFRESH_TOKEN, scopes: ["bot"] as Set, expiresAt: EXPIRES_AT]
        args[field] = null

        when:
        new AccessToken(args.accessToken, args.refreshToken, args.scopes, args.expiresAt)

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["accessToken", "scopes", "expiresAt"]
    }

    def "rejects blank accessToken (#description)"(String value, String description) {
        when:
        new AccessToken(value, REFRESH_TOKEN, Set.of(), EXPIRES_AT)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "accessToken must not be blank"

        where:
        value | description
        ""    | "empty"
        "  "  | "spaces"
        "\n"  | "newline"
    }

    def "accepts a null refreshToken"() {
        expect:
        new AccessToken(ACCESS_TOKEN, null, Set.of(), EXPIRES_AT).refreshToken() == null
    }

    def "turns blank refreshToken (#description) into null"(String value, String description) {
        expect:
        new AccessToken(ACCESS_TOKEN, value, Set.of(), EXPIRES_AT).refreshToken() == null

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
        def token = new AccessToken(ACCESS_TOKEN, REFRESH_TOKEN, scopes, EXPIRES_AT)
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
        token().isExpired(clockAt(now)) == expired

        where:
        now                        || expired
        EXPIRES_AT.minusSeconds(1) || false
        EXPIRES_AT                 || true
        EXPIRES_AT.plusSeconds(1)  || true
    }

    def "with a 5-minute margin, #remaining before expiry counts as expired: #expiredWithMargin"(
            Duration remaining, boolean expiredWithMargin) {
        given:
        def now = clockAt(EXPIRES_AT - remaining)
        def margin = Duration.ofMinutes(5)

        expect:
        !token().isExpired(now)
        token().isExpired(Clock.offset(now, margin)) == expiredWithMargin

        where:
        remaining             || expiredWithMargin
        Duration.ofMinutes(6) || false
        Duration.ofMinutes(5) || true
        Duration.ofMinutes(4) || true
    }

    // withRefreshToken

    def "withRefreshToken replaces only the refresh token and leaves the original unchanged"() {
        given:
        def token = token()
        def newToken = token.withRefreshToken("new-refresh-token")

        expect:
        token.accessToken() == newToken.accessToken()
        token.scopes() == newToken.scopes()
        token.expiresAt() == newToken.expiresAt()
        newToken.refreshToken() == "new-refresh-token"
        token.refreshToken() == REFRESH_TOKEN
    }

    def "withRefreshToken accepts null"() {
        expect:
        token().withRefreshToken(null).refreshToken() == null
    }

    // authorizationHeader

    def "authorizationHeader is the Bearer scheme"() {
        expect:
        token().authorizationHeader() == "Bearer " + ACCESS_TOKEN
    }

    // toString

    def "toString does not expose tokens"() {
        when:
        def text = token().toString()

        then:
        !text.contains(ACCESS_TOKEN)
        !text.contains(REFRESH_TOKEN)
        text.contains("bot")
        text.contains(EXPIRES_AT.toString())
    }

    static AccessToken token(String refreshToken = REFRESH_TOKEN) {
        new AccessToken(ACCESS_TOKEN, refreshToken, ["bot"] as Set, EXPIRES_AT)
    }

    static Clock clockAt(Instant instant) {
        Clock.fixed(instant, ZoneOffset.UTC)
    }
}
