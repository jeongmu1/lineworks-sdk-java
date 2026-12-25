package io.github.jeongmu1.lineworks.auth

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.temporal.ChronoUnit

class HttpTokenEndpointConfigSpec extends HttpTokenEndpointSpecSupport {

    // Step 1: constructor validation

    def "rejects null #field"(String field) {
        when:
        create([(field): null])

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["httpClient", "tokenUri", "credentials", "requestTimeout", "clock"]
    }

    def "rejects non-positive request timeout (#description)"(Duration timeout, String description) {
        when:
        create([requestTimeout: timeout])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "requestTimeout must be positive"

        where:
        timeout                | description
        Duration.ZERO          | "zero"
        Duration.ofSeconds(-1) | "negative"
    }

    def "rejects a request timeout longer than 10 minutes (#description)"(Duration timeout, String description) {
        when:
        create([requestTimeout: timeout])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "requestTimeout must be at most 10 minutes"

        where:
        timeout                             | description
        Duration.ofMinutes(10).plusNanos(1) | "by one nanosecond"
        Duration.ofMillis(Long.MAX_VALUE)   | "Long.MAX_VALUE milliseconds"
        Duration.ofSeconds(Long.MAX_VALUE)  | "Long.MAX_VALUE seconds"
        ChronoUnit.FOREVER.duration         | "forever"
    }

    def "sends a request with a request timeout of exactly 10 minutes and leaves a shared client usable"() {
        given:
        respond(200, OK_BODY)
        def uri = URI.create("http://127.0.0.1:${server.address.port}/token")
        def shared = HttpClient.newHttpClient()

        when:
        def issued = create([httpClient: shared, tokenUri: uri, requestTimeout: Duration.ofMinutes(10)]).refresh("rt", SCOPES)
        def other = shared.send(HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.ofString("")).build(),
                HttpResponse.BodyHandlers.ofString())

        then:
        issued.token().accessToken() == "jp1-access"
        other.statusCode() == 200
    }

    def "rejects plain http to the non-loopback host #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri must use https unless it points to a loopback host"

        where:
        uri << ["http://example.com/token", "http://10.0.0.1/token", "http://127.example.com/token"]
    }

    def "accepts plain http to the loopback host #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        noExceptionThrown()

        where:
        uri << ["http://localhost:8080/token", "http://LOCALHOST/token", "http://127.0.0.1:1/token",
                "http://[::1]:8080/token"]
    }

    def "rejects uri #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri must be an absolute http or https URI"

        where:
        uri << ["/oauth2/v2.0/token", "ftp://example.com/token", "http:token", "http:///token"]
    }

    def "accepts an https uri"() {
        when:
        create([tokenUri: URI.create("https://auth.worksmobile.com/oauth2/v2.0/token")])

        then:
        noExceptionThrown()
    }

    def "rejects tokenUri with port #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "tokenUri port must be between 1 and 65535"

        where:
        uri << ["https://example.com:0/token", "https://example.com:65536/token", "https://example.com:99999/token",
                "http://127.0.0.1:0/token"]
    }

    def "accepts tokenUri with port #uri"(String uri) {
        when:
        create([tokenUri: URI.create(uri)])

        then:
        noExceptionThrown()

        where:
        uri << ["https://example.com:1/token", "https://example.com:65535/token", "https://example.com/token",
                "https://example.com:/token"]
    }

    // Step 1b: factory

    def "create posts to the given uri with the credentials' client id and secret"() {
        given:
        respond(200, OK_BODY)
        def uri = URI.create("http://127.0.0.1:${server.address.port}/token")

        when:
        def issued = HttpTokenEndpoint.create(
                TestKeys.credentials(), uri, Duration.ofSeconds(5), Duration.ofSeconds(5), CLOCK).refresh("rt", SCOPES)

        then:
        form(received.body).client_id == "client-id"
        form(received.body).client_secret == "client-secret"
        issued.token().accessToken() == "jp1-access"
    }

    def "withHttpClient rejects a client that follows redirects (#redirect)"(HttpClient.Redirect redirect) {
        given:
        def httpClient = HttpClient.newBuilder().followRedirects(redirect).build()

        when:
        HttpTokenEndpoint.withHttpClient(TestKeys.credentials(), TOKEN_URI, httpClient, Duration.ofSeconds(5), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "httpClient must not follow redirects: a redirect would resend the client secret and tokens"

        where:
        redirect << [HttpClient.Redirect.NORMAL, HttpClient.Redirect.ALWAYS]
    }

    def "withHttpClient accepts a client that never follows redirects"() {
        given:
        def httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

        when:
        HttpTokenEndpoint.withHttpClient(TestKeys.credentials(), TOKEN_URI, httpClient, Duration.ofSeconds(5), CLOCK)

        then:
        noExceptionThrown()
    }

    def "withHttpClient rejects a client whose connect timeout is longer than 10 minutes (#description)"(
            Duration timeout, String description) {
        given:
        def httpClient = HttpClient.newBuilder().connectTimeout(timeout).build()

        when:
        HttpTokenEndpoint.withHttpClient(TestKeys.credentials(), TOKEN_URI, httpClient, Duration.ofSeconds(5), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "httpClient connect timeout must be at most 10 minutes"

        where:
        timeout                             | description
        Duration.ofMinutes(10).plusNanos(1) | "by one nanosecond"
        Duration.ofSeconds(Long.MAX_VALUE)  | "Long.MAX_VALUE seconds"
        ChronoUnit.FOREVER.duration         | "forever"
    }

    def "withHttpClient accepts a client #description"(HttpClient httpClient, String description) {
        when:
        HttpTokenEndpoint.withHttpClient(TestKeys.credentials(), TOKEN_URI, httpClient, Duration.ofSeconds(5), CLOCK)

        then:
        noExceptionThrown()

        where:
        httpClient                                                             | description
        HttpClient.newHttpClient()                                             | "without a connect timeout"
        HttpClient.newBuilder().connectTimeout(Duration.ofMinutes(10)).build() | "with a connect timeout of exactly 10 minutes"
    }

    def "create rejects null #field"(String field) {
        given:
        def args = [credentials   : TestKeys.credentials(), tokenUri: TOKEN_URI,
                    connectTimeout: Duration.ofSeconds(5), requestTimeout: Duration.ofSeconds(5)]
        args[field] = null

        when:
        HttpTokenEndpoint.create(args.credentials, args.tokenUri, args.connectTimeout, args.requestTimeout, CLOCK)

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["credentials", "tokenUri", "connectTimeout", "requestTimeout"]
    }

    def "create rejects non-positive connect timeout (#description)"(Duration timeout, String description) {
        when:
        HttpTokenEndpoint.create(TestKeys.credentials(), TOKEN_URI, timeout, Duration.ofSeconds(5), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "connectTimeout must be positive"

        where:
        timeout                | description
        Duration.ZERO          | "zero"
        Duration.ofSeconds(-1) | "negative"
    }

    def "create rejects a connect timeout longer than 10 minutes (#description)"(Duration timeout, String description) {
        when:
        HttpTokenEndpoint.create(TestKeys.credentials(), TOKEN_URI, timeout, Duration.ofSeconds(5), CLOCK)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "connectTimeout must be at most 10 minutes"

        where:
        timeout                             | description
        Duration.ofMinutes(10).plusNanos(1) | "by one nanosecond"
        Duration.ofSeconds(Long.MAX_VALUE)  | "Long.MAX_VALUE seconds"
        ChronoUnit.FOREVER.duration         | "forever"
    }

    def "create sends a request with a connect timeout of exactly 10 minutes"() {
        given:
        respond(200, OK_BODY)
        def uri = URI.create("http://127.0.0.1:${server.address.port}/token")

        when:
        def issued = HttpTokenEndpoint.create(
                TestKeys.credentials(), uri, Duration.ofMinutes(10), Duration.ofSeconds(5), CLOCK).refresh("rt", SCOPES)

        then:
        issued.token().accessToken() == "jp1-access"
    }
}
