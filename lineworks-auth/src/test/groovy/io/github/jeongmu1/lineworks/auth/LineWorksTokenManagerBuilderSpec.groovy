package io.github.jeongmu1.lineworks.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.time.Duration

class LineWorksTokenManagerBuilderSpec extends LineWorksTokenManagerSpecSupport {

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
        field << ["credentials", "scopes", "margin", "safetyMargin", "retryInterval", "maxRetryInterval", "tokenUri", "connectTimeout", "requestTimeout", "clock",
                  "httpClient"]
    }

    def "rejects connectTimeout combined with httpClient"() {
        when:
        create([httpClient: HttpClient.newHttpClient(), connectTimeout: Duration.ofSeconds(3)])

        then:
        def e = thrown(IllegalStateException)
        e.message == "connectTimeout cannot be combined with httpClient; set the connect timeout on the HttpClient"
    }

    def "rejects an httpClient that follows redirects"() {
        when:
        create([httpClient: HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "httpClient must not follow redirects: a redirect would resend the client secret and tokens"
    }

    def "passes httpClient and requestTimeout to the endpoint"() {
        given:
        def httpClient = HttpClient.newHttpClient()

        when:
        def manager = create([httpClient    : httpClient,
                              tokenUri      : URI.create("https://example.com/token"),
                              requestTimeout: Duration.ofSeconds(3)])

        then:
        def endpoint = manager.@endpoint as HttpTokenEndpoint
        endpoint.@httpClient.is(httpClient)
        endpoint.@requestTimeout == Duration.ofSeconds(3)
    }

    def "passes connectTimeout and requestTimeout to the endpoint it creates"() {
        when:
        def manager = create([connectTimeout: Duration.ofSeconds(2), requestTimeout: Duration.ofSeconds(3)])

        then:
        def endpoint = manager.@endpoint as HttpTokenEndpoint
        endpoint.@httpClient.connectTimeout() == Optional.of(Duration.ofSeconds(2))
        endpoint.@requestTimeout == Duration.ofSeconds(3)
    }

    def "uses the default timeouts when none is set"() {
        when:
        def endpoint = create().@endpoint as HttpTokenEndpoint

        then:
        endpoint.@httpClient.connectTimeout() == Optional.of(HttpTokenEndpoint.DEFAULT_CONNECT_TIMEOUT)
        endpoint.@requestTimeout == HttpTokenEndpoint.DEFAULT_REQUEST_TIMEOUT
    }

    def "sends token requests through the given httpClient"() {
        given: "a server that answers like the token endpoint"
        def server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            def body = '{"access_token":"at-1","refresh_token":"rt-1","scope":"bot","token_type":"Bearer","expires_in":"3600"}'
                    .getBytes(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.length)
            exchange.responseBody.withCloseable { it.write(body) }
        }
        server.start()

        and: "a client that reaches it only as a proxy; nothing listens on the token URI's own port"
        def httpClient = HttpClient.newBuilder()
                .proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", server.address.port)))
                .build()
        def manager = create([httpClient: httpClient,
                              tokenUri  : URI.create("http://localhost:1/token"),
                              clock     : CLOCK])

        when:
        def token = manager.getToken()

        then:
        token.accessToken() == "at-1"

        cleanup:
        server?.stop(0)
    }

    def "rejects non-positive #field (#description)"(String field, Duration value, String description) {
        when:
        create([(field): value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "$field must be positive"

        where:
        field              | value                  | description
        "margin"           | Duration.ZERO          | "zero"
        "margin"           | Duration.ofSeconds(-1) | "negative"
        "safetyMargin"     | Duration.ZERO          | "zero"
        "safetyMargin"     | Duration.ofSeconds(-1) | "negative"
        "retryInterval"    | Duration.ZERO          | "zero"
        "retryInterval"    | Duration.ofSeconds(-1) | "negative"
        "maxRetryInterval" | Duration.ZERO          | "zero"
        "maxRetryInterval" | Duration.ofSeconds(-1) | "negative"
        "connectTimeout"   | Duration.ZERO          | "zero"
        "connectTimeout"   | Duration.ofSeconds(-1) | "negative"
        "requestTimeout"   | Duration.ZERO          | "zero"
        "requestTimeout"   | Duration.ofSeconds(-1) | "negative"
    }

    def "rejects retryInterval greater than maxRetryInterval"() {
        when:
        create([retryInterval: Duration.ofMinutes(10), maxRetryInterval: Duration.ofMinutes(10).minusNanos(1)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "retryInterval must not be greater than maxRetryInterval"
    }

    def "accepts retryInterval equal to maxRetryInterval, or longer than the default maxRetryInterval when that is raised"() {
        when:
        create([retryInterval: Duration.ofMinutes(10), maxRetryInterval: Duration.ofMinutes(10)])
        create([retryInterval: Duration.ofMinutes(10), maxRetryInterval: Duration.ofHours(1)])

        then:
        noExceptionThrown()
    }

    def "accepts retryInterval longer than 5 minutes when maxRetryInterval is not set"() {
        when:
        create([retryInterval: Duration.ofMinutes(5).plusNanos(1)])
        create([retryInterval: Duration.ofHours(1)])

        then:
        noExceptionThrown()
    }

    def "rejects #field longer than 10 minutes"(String field) {
        when:
        create([(field): Duration.ofMinutes(10).plusNanos(1)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "$field must be at most 10 minutes"

        where:
        field << ["connectTimeout", "requestTimeout"]
    }

    def "rejects an httpClient whose connect timeout is longer than 10 minutes"() {
        when:
        create([httpClient: HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(Long.MAX_VALUE)).build()])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "httpClient connect timeout must be at most 10 minutes"
    }

    def "rejects tokenUri #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri must be an absolute http or https URI"

        where:
        uri << ["/oauth2/v2.0/token", "ftp://example.com/token", "http:token", "http:///token"]
    }

    def "rejects tokenUri with an out-of-range port"() {
        when:
        create([tokenUri: URI.create("https://example.com:65536/token")])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri port must be between 1 and 65535"
    }

    def "rejects empty scopes"() {
        when:
        create([scopes: Set.of()])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "scopes must not be empty"
    }

    def "rejects scopes that are only whitespace (#scopes.inspect())"(Set<String> scopes) {
        when:
        create([scopes: scopes])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "scopes must not be empty"

        where:
        scopes << [[""] as Set, ["", " ", "\n"] as Set, ["\u3000\uFEFF"] as Set]
    }

    def "rejects scopes containing null"() {
        when:
        create([scopes: ["bot", null] as Set])

        then:
        def e = thrown(NullPointerException)
        e.message == "scopes must not contain null"
    }

    def "rejects a scope with a control character (#description)"(String scope, String shown, String description) {
        when:
        create([scopes: ["bot", scope] as Set])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "scopes must not contain control characters: \"$shown\""

        where:
        scope            | shown             | description
        "bot\u0000"      | "bot\\u0000"      | "NUL"
        "user\u007Fx"    | "user\\u007Fx"    | "DEL"
        "\u0085bot.read" | "\\u0085bot.read" | "C1 control"
    }

    def "splits, trims and dedupes configured scopes #scopes.inspect()"(Set<String> scopes, Set<String> sent) {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, scopes: scopes])

        when:
        manager.getToken()

        then:
        1 * endpoint.issue(_, sent) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        where:
        scopes                                 | sent
        ["bot user"] as Set                    | ["bot", "user"] as Set
        ["bot\n", "bot"] as Set                | ["bot"] as Set
        ["bot\u3000user\u00A0bot.read"] as Set | ["bot", "user", "bot.read"] as Set
        ["", "bot"] as Set                     | ["bot"] as Set
        [" bot.read ", "\uFEFFbot"] as Set     | ["bot", "bot.read"] as Set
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

    def "rejects safetyMargin longer than 30 minutes (#description)"(Duration margin, Duration safetyMargin, String description) {
        when:
        create([margin: margin, safetyMargin: safetyMargin])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "safetyMargin must not be longer than 30 minutes"

        where:
        margin                | safetyMargin                          | description
        Duration.ofHours(1)   | Duration.ofMinutes(30).plusNanos(1)   | "1 ns over"
        Duration.ofHours(2)   | Duration.ofHours(1)                   | "the shortest token lifetime"
        LineWorksTokenManager.DEFAULT_MARGIN | Duration.ofMinutes(31) | "also not less than margin"
    }

    def "accepts a 30-minute safetyMargin"() {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, margin: Duration.ofHours(1), safetyMargin: Duration.ofMinutes(30)])

        when:
        def token = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        token.accessToken() == "at-1"
    }
}
