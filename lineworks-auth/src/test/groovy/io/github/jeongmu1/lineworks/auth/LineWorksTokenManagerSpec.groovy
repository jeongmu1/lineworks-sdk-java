package io.github.jeongmu1.lineworks.auth

import spock.lang.Specification

import java.net.http.HttpClient
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class LineWorksTokenManagerSpec extends Specification {

    static final Instant NOW = Instant.parse("2026-12-18T00:00:00Z")
    static final URI TOKEN_URI = URI.create("http://127.0.0.1:1/token")
    static final ServiceAccountCredentials CREDENTIALS = TestKeys.credentials()
    static final JwtSigner JWT_SIGNER = new JwtSigner(CREDENTIALS)
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC)
    static final TokenEndpoint ENDPOINT = new HttpTokenEndpoint(HttpClient.newHttpClient(),
            TOKEN_URI,
            CREDENTIALS.clientId(),
            CREDENTIALS.clientSecret(),
            Duration.ofSeconds(5),
            CLOCK)

    static final Map DEFAULTS = [jwtSigner: JWT_SIGNER,
                                 endpoint : ENDPOINT,
                                 scopes   : ["bot"] as Set]

    def "rejects null #field"(String field) {
        when:
        create([(field): null])

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["jwtSigner", "endpoint", "scopes", "margin", "safetyMargin", "clock"]
    }

    def "rejects non-positive #field (#description)"(String field, Duration margin, String description) {
        when:
        create([(field): margin])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "$field must be positive"

        where:
        field          | margin                 | description
        "margin"       | Duration.ZERO          | "zero"
        "margin"       | Duration.ofSeconds(-1) | "negative"
        "safetyMargin" | Duration.ZERO          | "zero"
        "safetyMargin" | Duration.ofSeconds(-1) | "negative"
    }

    def "rejects empty scopes"() {
        when:
        create([scopes: Set.of()])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "scopes must not be empty"
    }

    def "rejects safetyMargin not less than margin (#description)"(Duration margin, Duration safetyMargin, String description) {
        when:
        create([margin: margin, safetyMargin: safetyMargin])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "margin must be greater than safetyMargin"

        where:
        margin                 | safetyMargin           | description
        Duration.ofSeconds(10) | Duration.ofSeconds(11) | "greater"
        Duration.ofSeconds(10) | Duration.ofSeconds(10) | "same"
    }

    static LineWorksTokenManager create(Map overrides = [:]) {
        def args = DEFAULTS + overrides
        def builder = LineWorksTokenManager.builder(args.jwtSigner, args.endpoint, args.scopes)
        if (overrides.containsKey('margin')) builder.margin(overrides.margin)
        if (overrides.containsKey('safetyMargin')) builder.safetyMargin(overrides.safetyMargin)
        if (overrides.containsKey('clock')) builder.clock(overrides.clock)
        builder.build()
    }
}
