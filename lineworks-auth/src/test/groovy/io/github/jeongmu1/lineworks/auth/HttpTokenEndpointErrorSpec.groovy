package io.github.jeongmu1.lineworks.auth

import java.nio.charset.StandardCharsets

class HttpTokenEndpointErrorSpec extends HttpTokenEndpointSpecSupport {

    // Step 4: error response

    def "maps the real error response"() {
        given:
        respond(400, ERROR_BODY)

        when:
        endpoint().issue("jwt", ["bot"] as Set)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 400
        e.error == "invalid_request"
        e.message == "Token request failed with HTTP 400: invalid_request (client_id or client_secret is not valid.)"
    }

    def "maps an error body in the API format (code and description)"() {
        given: "the body the LINE WORKS API gateway sends, which has no OAuth error fields"
        respond(429, '{"code":"TOO_MANY_REQUESTS","description":"Too many requests."}')

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 429
        e.error == "TOO_MANY_REQUESTS"
        e.message == "Token request failed with HTTP 429: TOO_MANY_REQUESTS (Too many requests.)"
    }

    def "uses only the OAuth fields when the error body also has #description"(String body, String description) {
        given:
        respond(400, body)

        when:
        endpoint().issue("jwt", SCOPES)

        then: "the two formats are not mixed: an OAuth error never takes the API description"
        def e = thrown(LineWorksAuthException)
        e.error == "invalid_request"
        e.message == expected

        where:
        body                                                                                      | description            || expected
        '{"error":"invalid_request","error_description":"oauth text","code":"C","description":"api text"}' | "code and description" || "Token request failed with HTTP 400: invalid_request (oauth text)"
        '{"error":"invalid_request","description":"api text"}'                                    | "only description"     || "Token request failed with HTTP 400: invalid_request"
    }

    def "maps only the code when the API error body #description"(String body, String description) {
        given:
        respond(403, body)

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.error == "FORBIDDEN"
        e.message == "Token request failed with HTTP 403: FORBIDDEN"

        where:
        body                                                  | description
        '{"code":"FORBIDDEN"}'                                | "has no description"
        '{"code":"FORBIDDEN","error_description":"oauth text"}' | "has the OAuth description instead"
        '{"code":"FORBIDDEN","description":1}'                | "has a description that is not a string"
    }

    def "ignores a code that is not a string"() {
        given:
        respond(429, '{"code":429,"description":"Too many requests."}')

        when:
        endpoint().refresh("rt", SCOPES)

        then: "a body without a string code is not in the API format"
        def e = thrown(LineWorksAuthException)
        e.error == null
        e.message == "Token request failed with HTTP 429"
    }

    def "keeps only the status for a non-JSON error body"() {
        given:
        respond(502, "<html>Bad Gateway</html>")

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 502
        e.error == null
        e.message == "Token request failed with HTTP 502"
    }

    def "#call masks the sent #field when the error response echoes it"(String call, String field, String sent) {
        given: "an error response that repeats the rejected value in both fields"
        respond(400, '{"error":"bad ' + sent + '","error_description":"rejected ' + sent + '"}')

        when:
        call == "issue"
                ? endpoint().issue("eyJ-assertion-value", SCOPES)
                : endpoint().refresh("jp1-refresh-value", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.error == "bad ***"
        e.message == "Token request failed with HTTP 400: bad *** (rejected ***)"

        where:
        call      | field           | sent
        "issue"   | "client_secret" | "client-secret"
        "issue"   | "assertion"     | "eyJ-assertion-value"
        "refresh" | "client_secret" | "client-secret"
        "refresh" | "refresh_token" | "jp1-refresh-value"
    }

    def "#call masks the sent #field when an API error body echoes it"(String call, String field, String sent) {
        given: "an API error body that repeats the rejected value in both fields"
        respond(400, '{"code":"bad ' + sent + '","description":"rejected ' + sent + '"}')

        when:
        call == "issue"
                ? endpoint().issue("eyJ-assertion-value", SCOPES)
                : endpoint().refresh("jp1-refresh-value", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.error == "bad ***"
        e.message == "Token request failed with HTTP 400: bad *** (rejected ***)"

        where:
        call      | field           | sent
        "issue"   | "client_secret" | "client-secret"
        "issue"   | "assertion"     | "eyJ-assertion-value"
        "refresh" | "client_secret" | "client-secret"
        "refresh" | "refresh_token" | "jp1-refresh-value"
    }

    def "masks a secret that contains another secret"() {
        given: "a refresh token that contains the client secret, echoed in both error fields"
        respond(400, '{"error":"bad xxabcyy","error_description":"rejected xxabcyy"}')
        def credentials = new ServiceAccountCredentials("client-id", "abc", "sa@example", TestKeys.pkcs8Pem())
        def endpoint = create(
                tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), credentials: credentials)

        when:
        endpoint.refresh("xxabcyy", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.error == "bad ***"
        e.message == "Token request failed with HTTP 400: bad *** (rejected ***)"
    }

    def "#call masks the form-encoded #field when the error response echoes it"(String call, String field) {
        given: "a secret that changes when form-encoded, echoed encoded in both error fields"
        def secret = "a+b/c="
        def encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8)
        respond(400, '{"error":"bad ' + encoded + '","error_description":"rejected ' + encoded + '"}')
        def credentials = field == "client_secret"
                ? new ServiceAccountCredentials("client-id", secret, "sa@example", TestKeys.pkcs8Pem())
                : TestKeys.credentials()
        def endpoint = create(
                tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), credentials: credentials)

        when:
        call == "issue"
                ? endpoint.issue("jwt", SCOPES)
                : endpoint.refresh(field == "refresh_token" ? secret : "rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        encoded != secret
        e.error == "bad ***"
        e.message == "Token request failed with HTTP 400: bad *** (rejected ***)"
        !e.message.contains(encoded)
        !e.message.contains(secret)

        where:
        call      | field
        "issue"   | "client_secret"
        "refresh" | "client_secret"
        "refresh" | "refresh_token"
    }
}
