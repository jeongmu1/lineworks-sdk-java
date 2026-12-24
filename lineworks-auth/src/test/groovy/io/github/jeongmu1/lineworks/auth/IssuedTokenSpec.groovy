package io.github.jeongmu1.lineworks.auth

import java.time.Instant
import spock.lang.Specification

class IssuedTokenSpec extends Specification {

    static final String ACCESS_TOKEN = "access-token-value"
    static final String REFRESH_TOKEN = "refresh-token-value"
    static final AccessToken TOKEN =
            new AccessToken(ACCESS_TOKEN, ["bot"] as Set, Instant.parse("2026-12-18T01:00:00Z"))

    def "rejects a null token"() {
        when:
        new IssuedToken(null, REFRESH_TOKEN)

        then:
        def e = thrown(NullPointerException)
        e.message == "token must not be null"
    }

    def "accepts a null refreshToken"() {
        expect:
        new IssuedToken(TOKEN, null).refreshToken() == null
    }

    def "rejects blank refreshToken (#description)"(String value, String description) {
        when:
        new IssuedToken(TOKEN, value)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "refreshToken must not be blank"

        where:
        value | description
        ""    | "empty"
        "  "  | "spaces"
        "\n"  | "newline"
    }

    def "toString does not expose tokens"() {
        when:
        def text = new IssuedToken(TOKEN, REFRESH_TOKEN).toString()

        then:
        !text.contains(ACCESS_TOKEN)
        !text.contains(REFRESH_TOKEN)
        text.contains("bot")
    }
}
