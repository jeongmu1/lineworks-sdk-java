package io.github.jeongmu1.lineworks.auth

import spock.lang.Specification

class LineWorksAuthExceptionSpec extends Specification {

    def "error response keeps status and error code"() {
        when:
        def e = new LineWorksAuthException(400, "invalid_request", "client_id or client_secret is not valid.")

        then:
        e.status == 400
        e.error == "invalid_request"
        e.cause == null
    }

    def "message for #description"(String error, String errorDescription, String expected, String description) {
        expect:
        new LineWorksAuthException(400, error, errorDescription).message == expected

        where:
        error             | errorDescription | expected                                                     | description
        "invalid_request" | "bad client"     | "Token request failed with HTTP 400: invalid_request (bad client)" | "error and description"
        "invalid_request" | null             | "Token request failed with HTTP 400: invalid_request"        | "error only"
        null              | "bad client"     | "Token request failed with HTTP 400 (bad client)"            | "description only"
        null              | null             | "Token request failed with HTTP 400"                         | "neither"
        ""                | "  "             | "Token request failed with HTTP 400"                         | "blank values"
    }

    def "failure without a response keeps the cause"() {
        given:
        def cause = new IOException("connection refused")

        when:
        def e = new LineWorksAuthException("Token request could not be sent", cause)

        then:
        e.status == 0
        e.error == null
        e.cause.is(cause)
        e.message == "Token request could not be sent"
    }

    def "malformed response keeps the status without an error code"() {
        when:
        def e = LineWorksAuthException.malformedResponse(200, "missing access_token")

        then:
        e.status == 200
        e.error == null
        e.cause == null
        e.message == "Malformed token response (HTTP 200): missing access_token"
    }

    def "is unchecked"() {
        expect:
        RuntimeException.isAssignableFrom(LineWorksAuthException)
    }
}
