package io.github.jeongmu1.lineworks.auth

import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class HttpTokenEndpointTransportSpec extends HttpTokenEndpointSpecSupport {

    // Step 5: transport failures

    def "wraps a refused connection"() {
        when:
        create().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request could not be sent"
        e.cause instanceof IOException
    }

    def "wraps a body cut off before Content-Length"() {
        given: "a server that declares 100 bytes, sends the first 40 (through the access token), then drops the connection"
        respondCutOff(100, 40)

        when:
        endpoint().refresh("jp1-sent-refresh", SCOPES)

        then: "it is a transport failure, not a malformed 2xx response"
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request could not be sent"
        e.cause instanceof IOException

        and: "no message in the cause chain repeats the partial body or a sent secret"
        def messages = causeChain(e)*.message.findAll()
        messages.every { !it.contains("jp1-access") && !it.contains("jp1-sent-refresh") && !it.contains("client-secret") }
    }

    def "rejects a response body larger than the limit"() {
        given:
        respond(200, "x" * (HttpTokenEndpoint.MAX_RESPONSE_BYTES + 1))

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 200
        e.message == "Malformed token response (HTTP 200): body exceeds 65536 bytes"
    }

    def "keeps the status of an error response larger than the limit"() {
        given: "a proxy error page that repeats the request"
        respond(403, "x" * HttpTokenEndpoint.MAX_RESPONSE_BYTES + "client-secret")

        when:
        endpoint().refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 403
        e.error == null
        e.message == "Token request failed with HTTP 403"
    }

    def "stops reading a chunked body once it passes the limit and keeps the status #status"(
            int status, String message) {
        given: "a chunked body without Content-Length that the server keeps writing until the client hangs up"
        def aborted = respondChunkedUntilAborted(status)

        when:
        long started = System.nanoTime()
        endpoint(Duration.ofSeconds(5)).refresh("rt", SCOPES)

        then: "it stops at the limit instead of waiting for the body to end until the timeout"
        def e = thrown(LineWorksAuthException)
        e.status == status
        e.error == null
        e.message == message
        Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2)

        and: "the client closed the connection, so the server could not go on writing"
        aborted.await(5, TimeUnit.SECONDS)

        where:
        status | message
        200    | "Malformed token response (HTTP 200): body exceeds 65536 bytes"
        403    | "Token request failed with HTTP 403"
    }

    def "rejects a declared Content-Length larger than the limit without reading the body"() {
        given: "a server that declares a large body, sends one byte, then stalls"
        respondDeclaringAndStall(200, HttpTokenEndpoint.MAX_RESPONSE_BYTES + 1)

        when:
        long started = System.nanoTime()
        endpoint(Duration.ofSeconds(5)).refresh("rt", SCOPES)

        then: "it stops at the headers instead of waiting for the body until the timeout"
        def e = thrown(LineWorksAuthException)
        e.status == 200
        e.message == "Malformed token response (HTTP 200): body exceeds 65536 bytes"
        Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2)
    }

    def "accepts a response body of exactly the limit"() {
        given: "a valid token response padded with whitespace to the limit"
        def padding = " " * (HttpTokenEndpoint.MAX_RESPONSE_BYTES - OK_BODY.length())
        respond(200, "{" + padding + OK_BODY.substring(1))

        when:
        def issued = endpoint().refresh("rt", SCOPES)

        then:
        issued.token().accessToken() == "jp1-access"
    }

    def "wraps a runtime failure from the client"() {
        given: "a client whose exchange fails with a runtime exception, as a throwing cookie handler would"
        def failure = new IllegalStateException("cookie handler failed")

        when:
        create(httpClient: new FailingHttpClient(failure)).refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request failed"
        e.cause.is(failure)
    }

    def "wraps a runtime failure the client throws before returning a future"() {
        given: "a client whose executor rejects the exchange, so sendAsync throws instead of returning a future"
        def failure = new RejectedExecutionException("executor is shut down")

        when:
        create(httpClient: new FailingHttpClient(failure, true)).refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request failed"
        e.cause.is(failure)
    }

    def "wraps a cancelled future from the client"() {
        given: "a client that hands back a cancelled future"
        def failure = new CancellationException("exchange cancelled")

        when:
        create(httpClient: new FailingHttpClient(failure)).refresh("rt", SCOPES)

        then: "the original cancellation is in the cause chain; JDK 25 wraps it in a new CancellationException(\"get\")"
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.error == null
        e.message == "Token request failed"
        causes(e).any { it.is(failure) }
    }

    def "times out after the request timeout"() {
        given:
        respond(200, OK_BODY, Duration.ofSeconds(1))

        when:
        endpoint(Duration.ofMillis(200)).refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.message == "Token request timed out after PT0.2S"
        e.cause instanceof HttpTimeoutException
    }

    def "times out when the body stalls after the headers"() {
        given: "a server that sends the headers and part of the body, then stalls"
        respondAndStall()

        when:
        long started = System.nanoTime()
        endpoint(Duration.ofMillis(200)).refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.status == 0
        e.message == "Token request timed out after PT0.2S"
        e.cause instanceof HttpTimeoutException
        // The endpoint's own deadline fired, not the client's header timeout ("request timed out").
        e.cause.message == "Response not complete within PT0.2S"
        Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2)
    }

    def "restores the interrupt flag"() {
        given:
        respond(200, OK_BODY)
        def endpoint = endpoint()

        when:
        Thread.currentThread().interrupt()
        endpoint.refresh("rt", SCOPES)

        then:
        def e = thrown(LineWorksAuthException)
        e.message == "Token request was interrupted"
        e.cause instanceof InterruptedException
        Thread.interrupted()
    }
}
