package io.github.jeongmu1.lineworks.auth

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

class HttpTokenEndpointExchangeSpec extends HttpTokenEndpointSpecSupport {

    // Step 2: request

    def "issue posts the jwt-bearer form"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().issue("signed-jwt", ["bot", "bot.read"] as LinkedHashSet)

        then:
        received.method == "POST"
        form(received.body) == [
                assertion    : "signed-jwt",
                grant_type   : "urn:ietf:params:oauth:grant-type:jwt-bearer",
                client_id    : "client-id",
                client_secret: "client-secret",
                scope        : "bot bot.read",
        ]
    }

    def "refresh posts the refresh_token form"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().refresh("old-refresh-token", SCOPES)

        then:
        received.method == "POST"
        form(received.body) == [
                refresh_token: "old-refresh-token",
                grant_type   : "refresh_token",
                client_id    : "client-id",
                client_secret: "client-secret",
        ]
    }

    def "sends form content type"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        received.contentType == "application/x-www-form-urlencoded"
    }

    def "url-encodes form values"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().issue("a+b=c&d e", ["bot"] as Set)

        then:
        !received.body.contains("a+b=c&d e")
        form(received.body).assertion == "a+b=c&d e"
    }

    // Step 3: success response

    def "parses the real token response"() {
        given:
        respond(200, OK_BODY)

        when:
        def issued = endpoint().issue("jwt", ["bot"] as Set)

        then:
        issued.token().accessToken() == "jp1-access"
        issued.refreshToken() == "jp1-refresh"
        issued.token().scopes() == ["bot"] as Set
        issued.token().expiresAt() == NOW.plusSeconds(3600)
    }

    def "accepts expires_in as #description"(String expiresIn, String description) {
        given:
        respond(200, '{"access_token":"at","expires_in":' + expiresIn + '}')

        expect:
        endpoint().refresh("rt", SCOPES).token().expiresAt() == NOW.plusSeconds(3600)

        where:
        expiresIn | description
        '"3600"'  | "string"
        '3600'    | "number"
    }

    def "#call rejects a token that expired #description"(String call, long elapsed, String description) {
        given: "expires_in of 1 second, and a clock that moves forward while the server handles the request"
        def now = new AtomicReference<Instant>(NOW)
        def clock = new Clock() {
            @Override ZoneId getZone() { ZoneOffset.UTC }
            @Override Clock withZone(ZoneId zone) { this }
            @Override Instant instant() { now.get() }
        }
        respond(200, '{"access_token":"at","scope":"bot","expires_in":"1"}', Duration.ZERO) {
            now.set(NOW.plusSeconds(elapsed))
        }

        when:
        exchange(create(tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), clock: clock), call, SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 200
        e.message == "Malformed token response (HTTP 200): token expired before the response was read"

        where:
        call      | elapsed | description
        "issue"   | 1       | "exactly when the response arrived"
        "issue"   | 2       | "before the response arrived"
        "refresh" | 1       | "exactly when the response arrived"
        "refresh" | 2       | "before the response arrived"
    }

    def "#call counts the expiry from when the request is sent, not from when the response arrives"(String call) {
        given: "a clock that moves 5 seconds forward while the server handles the request"
        def now = new AtomicReference<Instant>(NOW)
        def clock = new Clock() {
            @Override ZoneId getZone() { ZoneOffset.UTC }
            @Override Clock withZone(ZoneId zone) { this }
            @Override Instant instant() { now.get() }
        }
        respond(200, OK_BODY, Duration.ZERO) { now.set(NOW.plusSeconds(5)) }

        when:
        def issued = exchange(
                create(tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), clock: clock), call, SCOPES)

        then:
        issued.token().expiresAt() == NOW.plusSeconds(3600)

        where:
        call << ["issue", "refresh"]
    }

    def "refresh token is null when the response #description"(String refreshToken, String description) {
        given:
        def field = refreshToken == null ? '' : ',"refresh_token":' + refreshToken
        respond(200, '{"access_token":"at","scope":"bot","expires_in":"3600"' + field + '}')

        expect:
        endpoint().refresh("rt", SCOPES).refreshToken() == null

        where:
        refreshToken | description
        null         | "omits it"
        '""'         | "sends it empty"
        '"  "'       | "sends it blank"
        '"\\uFEFF"'   | "sends only a BOM"
        '"\\u00A0 "'  | "sends only a no-break space"
        '123'        | "sends a non-string"
    }

    def "issue sends the scopes in sorted order"() {
        given:
        respond(200, OK_BODY)

        when:
        endpoint().issue("jwt", ["user", "bot", "bot.read"] as LinkedHashSet)

        then:
        form(received.body).scope == "bot bot.read user"
    }

    def "splits a granted scope on any whitespace (#description)"(String scope, String description) {
        given:
        respond(200, OK_BODY.replace('"scope":"bot"', '"scope":"' + scope + '"'))

        when:
        def issued = endpoint().issue("jwt", ["bot", "user"] as Set)

        then:
        issued.token().scopes() == ["bot", "user"] as Set
        warnings.empty

        where:
        scope                | description
        "bot\\u3000user"     | "ideographic space"
        "bot\\u00A0user"     | "no-break space"
        " bot\\t\\tuser\\n" | "tabs and a newline"
    }

    def "splits a space-separated scope"() {
        given:
        respond(200, '{"access_token":"at","scope":"bot  bot.read","expires_in":"3600"}')

        expect:
        endpoint().refresh("rt", SCOPES).token().scopes() == ["bot", "bot.read"] as Set
    }

    def "#call uses the requested scopes without a warning when the response #description"(
            String call, String scope, String description) {
        given:
        def field = scope == null ? '' : ',"scope":' + scope
        respond(200, '{"access_token":"at","expires_in":"3600"' + field + '}')
        def requested = ["bot", "user.read"] as Set

        when:
        def issued = exchange(endpoint(), call, requested)

        then:
        issued.token().scopes() == requested
        warnings.isEmpty()

        where:
        call      | scope  | description
        "issue"   | null   | "omits scope"
        "issue"   | '""'   | "sends an empty scope"
        "issue"   | '"  "' | "sends a blank scope"
        "issue"   | '"\\uFEFF\\u00A0"' | "sends a BOM and a no-break space as scope"
        "issue"   | '123'  | "sends a non-string scope"
        "refresh" | null   | "omits scope"
        "refresh" | '""'   | "sends an empty scope"
        "refresh" | '"  "' | "sends a blank scope"
        "refresh" | '"\\uFEFF\\u00A0"' | "sends a BOM and a no-break space as scope"
        "refresh" | '123'  | "sends a non-string scope"
    }

    def "#call keeps the granted scopes without logging when they differ from the expected ones"(String call) {
        given: "the token manager compares the scopes and warns once it has released its lock"
        respond(200, '{"access_token":"at","expires_in":"3600","scope":"bot user.read"}')

        when:
        def issued = exchange(endpoint(), call, ["bot"] as Set)

        then:
        issued.token().scopes() == ["bot", "user.read"] as Set
        warnings.isEmpty()

        where:
        call << ["issue", "refresh"]
    }

    def "#call rejects null scopes"(String call) {
        when:
        exchange(create(), call, null)

        then:
        def e = thrown(NullPointerException)
        e.message == "scopes must not be null"

        where:
        call << ["issue", "refresh"]
    }

    def "rejects a 2xx response that is #description"(String body, String reason, String description) {
        given:
        respond(200, body)

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 200
        e.error == null
        e.message == "Malformed token response (HTTP 200): " + reason
        !e.message.contains("secret-at")
        !e.message.contains("secret-rt")
        e.cause == null

        where:
        body                                            | reason                      | description
        'not json'                                      | "body is not a JSON object" | "not JSON"
        '{"expires_in":"3600"}'                         | "missing access_token"      | "missing access_token"
        '{"access_token":"","expires_in":"3600"}'       | "missing access_token"      | "blank access_token"
        '{"access_token":"\\uFEFF","expires_in":"3600"}' | "missing access_token"    | "BOM-only access_token"
        '{"access_token":"\\u00A0\\u3000","expires_in":"3600"}' | "missing access_token" | "Unicode-space-only access_token"
        '{"access_token":"secret-at"}'                  | "missing expires_in"        | "missing expires_in"
        '{"access_token":"secret-at","expires_in":"x"}' | "invalid expires_in"        | "non-numeric expires_in"
        '{"access_token":"secret-at","expires_in":0}'   | "invalid expires_in"        | "zero expires_in"
        '{"access_token":"secret-at","expires_in":9223372036854775807}' | "invalid expires_in" | "overflowing expires_in"
        '{"access_token":"secret-at","expires_in":32000000000000000}'   | "invalid expires_in" | "expires_in past Instant.MAX"
        '{"access_token":"secret-at\\r\\n","expires_in":"3600"}'        | "access_token contains control characters" | "CR LF in access_token"
        '{"access_token":"secret\\nat","expires_in":"3600"}'            | "access_token contains control characters" | "LF inside access_token"
        '{"access_token":"secret-at\\u0000","expires_in":"3600"}'       | "access_token contains control characters" | "NUL in access_token"
        '{"access_token":"secret-at\\u007F","expires_in":"3600"}'       | "access_token contains control characters" | "DEL in access_token"
        '{"access_token":"ok","refresh_token":"secret-rt\\r\\n","expires_in":"3600"}' | "refresh_token contains control characters" | "CR LF in refresh_token"
        '{"access_token":"ok","refresh_token":"secret-rt\\u0085","expires_in":"3600"}'  | "refresh_token contains control characters" | "C1 control in refresh_token"
    }
}
