package io.github.jeongmu1.lineworks.auth

import spock.lang.Specification

import java.time.Duration

class LineWorksTokenManagerSpec extends Specification {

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
        field << ["credentials", "scopes", "margin", "safetyMargin", "clock"]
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
        def builder = LineWorksTokenManager.builder(args.credentials, args.scopes)
        if (overrides.containsKey('endpoint')) builder.endpoint(overrides.endpoint)
        if (overrides.containsKey('margin')) builder.margin(overrides.margin)
        if (overrides.containsKey('safetyMargin')) builder.safetyMargin(overrides.safetyMargin)
        if (overrides.containsKey('clock')) builder.clock(overrides.clock)
        builder.build()
    }
}
