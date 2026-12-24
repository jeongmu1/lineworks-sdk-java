package io.github.jeongmu1.lineworks.auth

import spock.lang.Specification

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class LineWorksTokenManagerSpec extends Specification {

    static final Instant NOW = Instant.parse("2026-12-18T00:00:00Z")
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC)

    static final Map DEFAULTS = [credentials: TestKeys.credentials(),
                                 scopes     : ["bot"] as Set]

    def "builds with only the required values"() {
        when:
        create()

        then:
        noExceptionThrown()
    }

    def "rejects null #field"(String field) {
        when:
        create([(field): null])

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["credentials", "scopes", "margin", "safetyMargin", "tokenUri", "connectTimeout", "requestTimeout", "clock"]
    }

    def "rejects non-positive #field (#description)"(String field, Duration value, String description) {
        when:
        create([(field): value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "$field must be positive"

        where:
        field            | value                  | description
        "margin"         | Duration.ZERO          | "zero"
        "margin"         | Duration.ofSeconds(-1) | "negative"
        "safetyMargin"   | Duration.ZERO          | "zero"
        "safetyMargin"   | Duration.ofSeconds(-1) | "negative"
        "connectTimeout" | Duration.ZERO          | "zero"
        "connectTimeout" | Duration.ofSeconds(-1) | "negative"
        "requestTimeout" | Duration.ZERO          | "zero"
        "requestTimeout" | Duration.ofSeconds(-1) | "negative"
    }

    def "rejects tokenUri #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri must be an absolute http or https URI"

        where:
        uri << ["/oauth2/v2.0/token", "ftp://example.com/token"]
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
        def builder = LineWorksTokenManager.builder(args.credentials, args.scopes)
        if (overrides.containsKey('endpoint')) builder.endpoint(overrides.endpoint)
        if (overrides.containsKey('margin')) builder.margin(overrides.margin)
        if (overrides.containsKey('safetyMargin')) builder.safetyMargin(overrides.safetyMargin)
        if (overrides.containsKey('tokenUri')) builder.tokenUri(overrides.tokenUri)
        if (overrides.containsKey('connectTimeout')) builder.connectTimeout(overrides.connectTimeout)
        if (overrides.containsKey('requestTimeout')) builder.requestTimeout(overrides.requestTimeout)
        if (overrides.containsKey('clock')) builder.clock(overrides.clock)
        builder.build()
    }
}
