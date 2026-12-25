package io.github.jeongmu1.lineworks.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import spock.lang.Specification

/**
 * Shared fields, setup and helpers for the {@link HttpTokenEndpoint} specs, one spec per behavior:
 * <ul>
 *   <li>{@link HttpTokenEndpointConfigSpec}: constructor and factory checks (timeouts, {@code tokenUri},
 *       {@code withHttpClient})</li>
 *   <li>{@link HttpTokenEndpointExchangeSpec}: request forms, response parsing, {@code expires_in}, scopes,
 *       malformed 2xx</li>
 *   <li>{@link HttpTokenEndpointErrorSpec}: error body mapping (OAuth and API format), secret masking</li>
 *   <li>{@link HttpTokenEndpointTransportSpec}: connection failures, response size limit, timeouts, interrupts</li>
 * </ul>
 */
abstract class HttpTokenEndpointSpecSupport extends Specification {

    static final Instant NOW = Instant.parse("2026-12-18T00:00:00Z")
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC)
    static final URI TOKEN_URI = URI.create("http://127.0.0.1:1/token")
    static final Set<String> SCOPES = ["bot"] as Set
    static final Logger JUL_LOGGER = Logger.getLogger(HttpTokenEndpoint.name)
    static final Map DEFAULTS = [
            httpClient    : HttpClient.newHttpClient(),
            tokenUri      : TOKEN_URI,
            credentials   : TestKeys.credentials(),
            requestTimeout: Duration.ofSeconds(5),
            clock         : CLOCK,
    ]

    static final String OK_BODY =
            '{"access_token":"jp1-access","refresh_token":"jp1-refresh","scope":"bot","token_type":"Bearer","expires_in":"3600"}'
    static final String ERROR_BODY =
            '{"error_description":"client_id or client_secret is not valid.","error":"invalid_request","error_uri":"See document on https://developers.worksmobile.com/docs/auth-oauth"}'

    HttpServer server
    Map<String, String> received = [:]
    /** Released in cleanup so a stalled handler from {@link #respondAndStall} lets the server stop. */
    CountDownLatch stalled = new CountDownLatch(1)
    List<String> warnings = []
    Handler warningHandler = new Handler() {
        @Override
        void publish(LogRecord record) {
            if (record.level == Level.WARNING) warnings << new SimpleFormatter().formatMessage(record)
        }

        @Override
        void flush() {}

        @Override
        void close() {}
    }

    def setup() {
        JUL_LOGGER.addHandler(warningHandler)
    }

    def cleanup() {
        JUL_LOGGER.removeHandler(warningHandler)
        stalled.countDown()
        server?.stop(0)
    }

    // Helpers

    /** Returns the causes of {@code thrown}, nearest first. */
    static List<Throwable> causes(Throwable thrown) {
        def chain = []
        for (def cause = thrown.cause; cause != null && !chain.any { it.is(cause) }; cause = cause.cause) {
            chain << cause
        }
        chain
    }

    /** Calls {@code issue} or {@code refresh} with the given scopes. */
    static IssuedToken exchange(HttpTokenEndpoint endpoint, String call, Set<String> scopes) {
        call == "issue" ? endpoint.issue("jwt", scopes) : endpoint.refresh("rt", scopes)
    }

    /** Creates an endpoint from {@link #DEFAULTS}, replacing the given arguments. */
    static HttpTokenEndpoint create(Map overrides = [:]) {
        def args = DEFAULTS + overrides
        new HttpTokenEndpoint(args.httpClient, args.tokenUri, args.credentials, args.requestTimeout, args.clock)
    }

    /** Creates an endpoint that calls the server started by {@link #respond}. */
    HttpTokenEndpoint endpoint(Duration timeout = Duration.ofSeconds(5)) {
        create(tokenUri: URI.create("http://127.0.0.1:${server.address.port}/token"), requestTimeout: timeout)
    }

    /** Starts a server that records the request and answers with the given status and body after {@code delay}. */
    void respond(int status, String body, Duration delay = Duration.ZERO, Closure onRequest = {}) {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            Thread.sleep(delay.toMillis())
            onRequest()
            received.method = exchange.requestMethod
            received.contentType = exchange.requestHeaders.getFirst("Content-Type")
            received.body = new String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8)
            def bytes = body.getBytes(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.length)
            exchange.responseBody.withCloseable { it.write(bytes) }
        }
        server.start()
    }

    /**
     * Starts a server that writes a chunked body, without Content-Length, in 8 KiB writes for up to 5 seconds or until
     * the spec ends. The returned latch is released when a write fails, which happens only once the client closes
     * the connection: a client that kept reading and discarding the body would let the writes go on.
     */
    CountDownLatch respondChunkedUntilAborted(int status) {
        def aborted = new CountDownLatch(1)
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            // A length of 0 makes HttpServer send the body chunked.
            exchange.sendResponseHeaders(status, 0)
            def chunk = ("x" * 8192).getBytes(StandardCharsets.UTF_8)
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            try {
                while (System.nanoTime() < deadline && stalled.count > 0) {
                    exchange.responseBody.write(chunk)
                    exchange.responseBody.flush()
                }
                exchange.close()
            } catch (IOException ignored) {
                aborted.countDown()
            }
        }
        server.start()
        aborted
    }

    /** Starts a server that sends the headers and the first byte of a body, then stalls until the spec ends. */
    void respondAndStall() {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write("{".getBytes(StandardCharsets.UTF_8))
            exchange.responseBody.flush()
            stalled.await(5, TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
    }

    /**
     * A client whose every exchange fails with the given failure: as a failed future, or thrown from
     * {@code sendAsync} itself when {@code thrown} is set. A Groovy map coercion cannot stand in here: its proxy is
     * defined in the java.net.http class loader, which cannot see Groovy.
     */
    static class FailingHttpClient extends HttpClient {
        final Throwable failure
        final boolean thrown

        FailingHttpClient(Throwable failure, boolean thrown = false) {
            this.failure = failure
            this.thrown = thrown
        }

        @Override
        <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            fail()
        }

        @Override
        <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) {
            fail()
        }

        private <T> CompletableFuture<T> fail() {
            if (thrown) {
                throw failure
            }
            CompletableFuture.failedFuture(failure)
        }

        @Override
        <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException()
        }

        @Override Optional<CookieHandler> cookieHandler() { Optional.empty() }
        @Override Optional<Duration> connectTimeout() { Optional.empty() }
        @Override HttpClient.Redirect followRedirects() { HttpClient.Redirect.NEVER }
        @Override Optional<ProxySelector> proxy() { Optional.empty() }
        @Override SSLContext sslContext() { SSLContext.getDefault() }
        @Override SSLParameters sslParameters() { new SSLParameters() }
        @Override Optional<Authenticator> authenticator() { Optional.empty() }
        @Override HttpClient.Version version() { HttpClient.Version.HTTP_1_1 }
        @Override Optional<Executor> executor() { Optional.empty() }
    }

    /** Starts a server that declares a body of {@code length} bytes, sends one byte, then stalls until the spec ends. */
    void respondDeclaringAndStall(int status, long length) {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, length)
            exchange.responseBody.write("{".getBytes(StandardCharsets.UTF_8))
            exchange.responseBody.flush()
            stalled.await(5, TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
    }

    /**
     * Starts a server that declares a body of {@code length} bytes, sends the first {@code sent} bytes of a valid token
     * response, then drops the connection. Closing the exchange alone leaves the keep-alive socket open, so the server
     * is stopped as well.
     */
    void respondCutOff(long length, int sent) {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { HttpExchange exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, length)
            exchange.responseBody.write(OK_BODY.substring(0, sent).getBytes(StandardCharsets.UTF_8))
            exchange.responseBody.flush()
            exchange.close()
            server.stop(0)
        }
        server.start()
    }

    /** The throwable and its causes, outermost first. */
    static List<Throwable> causeChain(Throwable throwable) {
        def chain = []
        for (def t = throwable; t != null && !chain.contains(t); t = t.cause) chain << t
        chain
    }

    /** Decodes an application/x-www-form-urlencoded body. */
    static Map<String, String> form(String body) {
        body.split("&").collectEntries { pair ->
            def (k, v) = pair.split("=", 2)
            [(URLDecoder.decode(k, StandardCharsets.UTF_8)): URLDecoder.decode(v, StandardCharsets.UTF_8)]
        }
    }
}
