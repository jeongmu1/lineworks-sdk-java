package io.github.jeongmu1.lineworks.auth;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class HttpTokenEndpoint implements TokenEndpoint {

    static final URI DEFAULT_URI = URI.create("https://auth.worksmobile.com/oauth2/v2.0/token");
    static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private static final System.Logger LOGGER = System.getLogger(HttpTokenEndpoint.class.getName());

    /**
     * The largest response body read, in bytes. A token response is under 1 KiB; the limit keeps a misdirected
     * {@code tokenUri} or a misbehaving proxy from filling the heap.
     */
    static final int MAX_RESPONSE_BYTES = 64 * 1024;

    /** Form fields that carry a credential or a token and must never appear in an exception. */
    private static final List<String> SECRET_FIELDS = List.of("client_secret", "assertion", "refresh_token");

    /**
     * The longest connect or request timeout. Near {@link Long#MAX_VALUE} milliseconds the JDK overflows while
     * computing the deadline and terminates the HttpClient, which breaks every other user of a shared client.
     */
    static final Duration MAX_TIMEOUT = Duration.ofMinutes(10);

    private final HttpClient httpClient;
    private final URI uri;
    private final String clientId;
    private final String clientSecret;
    private final Duration requestTimeout;
    private final Clock clock;

    HttpTokenEndpoint(
            HttpClient httpClient,
            URI uri,
            ServiceAccountCredentials credentials,
            Duration requestTimeout,
            Clock clock) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.uri = requireHttpUri(uri);
        Objects.requireNonNull(credentials, "credentials must not be null");
        // Keep only what the token request needs, not the private key.
        this.clientId = credentials.clientId();
        this.clientSecret = credentials.clientSecret();
        this.requestTimeout = Checks.requireAtMost(
                Checks.requirePositive(requestTimeout, "requestTimeout"), MAX_TIMEOUT, "requestTimeout");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Creates an endpoint with its own HTTP client.
     *
     * @param credentials the app credentials; only the Client ID and Client Secret are used
     * @param uri the token endpoint URI
     * @param connectTimeout the maximum time to establish a connection
     * @param requestTimeout the maximum time to wait for a response
     * @param clock the clock used to compute the token expiry, counted from when the request is sent
     * @return a new endpoint
     * @throws NullPointerException if any argument is {@code null}
     * @throws IllegalArgumentException if {@code uri} is not an absolute https URI or an http URI to a loopback
     *     host, its port is outside 1-65535, or a timeout is not positive or is longer than 10 minutes
     */
    static HttpTokenEndpoint create(
            ServiceAccountCredentials credentials,
            URI uri,
            Duration connectTimeout,
            Duration requestTimeout,
            Clock clock) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Checks.requireAtMost(
                        Checks.requirePositive(connectTimeout, "connectTimeout"), MAX_TIMEOUT, "connectTimeout"))
                .build();
        return new HttpTokenEndpoint(httpClient, uri, credentials, requestTimeout, clock);
    }

    /**
     * Creates an endpoint that sends requests with the given HTTP client.
     *
     * @param credentials the app credentials; only the Client ID and Client Secret are used
     * @param uri the token endpoint URI
     * @param httpClient the HTTP client; its own connect timeout applies, and it must not follow redirects
     * @param requestTimeout the maximum time to wait for a response
     * @param clock the clock used to compute the token expiry, counted from when the request is sent
     * @return a new endpoint
     * @throws NullPointerException if any argument is {@code null}
     * @throws IllegalArgumentException if {@code uri} is not an absolute https URI or an http URI to a loopback
     *     host, its port is outside 1-65535, the timeout is not positive or is longer than 10 minutes, or {@code httpClient} follows
     *     redirects or has a connect timeout longer than 10 minutes
     */
    static HttpTokenEndpoint withHttpClient(
            ServiceAccountCredentials credentials,
            URI uri,
            HttpClient httpClient,
            Duration requestTimeout,
            Clock clock) {
        Objects.requireNonNull(httpClient, "httpClient must not be null");
        // A 307 or 308 makes the client resend the POST body, with the client secret and tokens, to the new location.
        if (httpClient.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException(
                    "httpClient must not follow redirects: a redirect would resend the client secret and tokens");
        }
        httpClient
                .connectTimeout()
                .ifPresent(timeout -> Checks.requireAtMost(timeout, MAX_TIMEOUT, "httpClient connect timeout"));
        return new HttpTokenEndpoint(httpClient, uri, credentials, requestTimeout, clock);
    }

    private static URI requireHttpUri(URI uri) {
        Objects.requireNonNull(uri, "tokenUri must not be null");
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("tokenUri must be an absolute http or https URI");
        }
        try {
            // Run the HTTP client's own URI check now, so a URI it cannot send (such as http:token, which has no
            // host) fails at configuration instead of on the first token request.
            HttpRequest.newBuilder(uri);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("tokenUri must be an absolute http or https URI", e);
        }
        // URI accepts any port number; the HTTP client would fail only on the first request with "port out of range".
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("tokenUri port must be between 1 and 65535");
        }
        // Plain http would send the client secret and tokens in clear text; allow it only for a local mock server.
        if ("http".equalsIgnoreCase(scheme) && !isLoopback(uri.getHost())) {
            throw new IllegalArgumentException("tokenUri must use https unless it points to a loopback host");
        }
        return uri;
    }

    /** Checks the host text only, so configuration never waits on a DNS lookup. */
    private static boolean isLoopback(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost")
                || h.matches("127(\\.\\d{1,3}){3}")
                || h.equals("[::1]")
                || h.equals("[0:0:0:0:0:0:0:1]");
    }

    @Override
    public IssuedToken issue(String assertion, Set<String> scopes) {
        Checks.requireText(assertion, "assertion");
        Objects.requireNonNull(scopes, "scopes must not be null");
        Map<String, String> form = form("urn:ietf:params:oauth:grant-type:jwt-bearer");
        form.put("assertion", assertion);
        // Sorted, so the request body does not change between runs; Set.copyOf has no stable order.
        form.put("scope", scopes.stream().sorted().collect(Collectors.joining(" ")));
        return exchange(form, scopes, "requested");
    }

    @Override
    public IssuedToken refresh(String refreshToken, Set<String> scopes) {
        Checks.requireText(refreshToken, "refreshToken");
        Objects.requireNonNull(scopes, "scopes must not be null");
        Map<String, String> form = form("refresh_token");
        form.put("refresh_token", refreshToken);
        return exchange(form, scopes, "previously granted");
    }

    /** Starts a form with the fields every grant shares. */
    private Map<String, String> form(String grantType) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", grantType);
        form.put("client_id", clientId);
        form.put("client_secret", clientSecret);
        return form;
    }

    /**
     * Sends the form. {@code expectedScopes} become the token's scopes when the response omits them;
     * {@code expectedBasis} names where they came from in the scope mismatch warning.
     */
    private IssuedToken exchange(Map<String, String> form, Set<String> expectedScopes, String expectedBasis) {
        // expires_in counts from when the server generated the response, which is after this instant.
        Instant requestedAt = clock.instant();
        HttpResponse<String> response = send(form);
        if (response.statusCode() / 100 != 2) {
            throw toException(response, form);
        }
        return toIssuedToken(response, expectedScopes, expectedBasis, requestedAt);
    }

    private HttpResponse<String> send(Map<String, String> form) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encode(form)))
                .build();
        // HttpRequest.timeout() stops at the response headers; the deadline on get() also covers the body.
        CompletableFuture<HttpResponse<String>> future;
        try {
            future = httpClient.sendAsync(
                    request,
                    info -> new LimitedBodySubscriber(
                            info.headers().firstValueAsLong("Content-Length").orElse(-1)));
        } catch (RuntimeException e) {
            // A supplied client may throw instead of returning a failed future, e.g. when its executor rejects.
            throw toSendException(e);
        }
        try {
            return future.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            // Match the cause the client reports when its own header timeout fires first.
            HttpTimeoutException timeout = new HttpTimeoutException("Response not complete within " + requestTimeout);
            timeout.initCause(e);
            throw new LineWorksAuthException("Token request timed out after " + requestTimeout, timeout);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new LineWorksAuthException("Token request was interrupted", e);
        } catch (ExecutionException e) {
            throw toSendException(e.getCause());
        } catch (CancellationException e) {
            // A supplied client may hand back a cancelled future; get() throws that directly, not wrapped.
            throw toSendException(e);
        }
    }

    private RuntimeException toSendException(Throwable cause) {
        if (cause instanceof HttpTimeoutException) {
            return new LineWorksAuthException("Token request timed out after " + requestTimeout, cause);
        }
        if (cause instanceof IOException) {
            return new LineWorksAuthException("Token request could not be sent", cause);
        }
        // A runtime failure, such as one from a supplied client's cookie handler, is wrapped too, so the caller
        // can still fall back to a new token or to the cached one.
        if (cause instanceof Error error) {
            throw error;
        }
        return new LineWorksAuthException("Token request failed", cause);
    }

    private IssuedToken toIssuedToken(
            HttpResponse<String> response, Set<String> expectedScopes, String expectedBasis, Instant requestedAt) {
        if (response.body() == null) {
            throw malformed(response, "body exceeds " + MAX_RESPONSE_BYTES + " bytes");
        }
        Map<String, Object> json;
        try {
            json = Json.parseObject(response.body());
        } catch (IllegalArgumentException e) {
            throw malformed(response, "body is not a JSON object");
        }
        if (!(json.get("access_token") instanceof String accessToken) || Checks.isBlank(accessToken)) {
            throw malformed(response, "missing access_token");
        }
        // Checked here as well as in AccessToken, so a broken token is reported as a malformed response.
        if (Checks.hasControl(accessToken)) {
            throw malformed(response, "access_token contains control characters");
        }
        long expiresIn = expiresIn(response, json.get("expires_in"));
        // A blank refresh_token is treated like an absent one: the caller keeps its current refresh token.
        String refreshToken =
                json.get("refresh_token") instanceof String value && !Checks.isBlank(value) ? value : null;
        if (refreshToken != null && Checks.hasControl(refreshToken)) {
            throw malformed(response, "refresh_token contains control characters");
        }
        // A blank scope is treated like an absent one: the token keeps the expected scopes.
        Set<String> scopes = json.get("scope") instanceof String value && !Checks.isBlank(value)
                ? grantedScopes(splitScopes(value), expectedScopes, expectedBasis)
                : expectedScopes;
        Instant expiresAt;
        try {
            expiresAt = requestedAt.plusSeconds(expiresIn);
        } catch (ArithmeticException | DateTimeException e) {
            // A positive expires_in can still be too large for an Instant.
            throw malformed(response, "invalid expires_in");
        }
        // A short expires_in and a slow response can leave a token that expired before it arrived. Failing here lets
        // the caller fall back to a new JWT or the cached token instead of handing out an expired one.
        if (!expiresAt.isAfter(clock.instant())) {
            throw malformed(response, "token expired before the response was read");
        }
        AccessToken token = new AccessToken(accessToken, scopes, expiresAt);
        return new IssuedToken(token, refreshToken);
    }

    private static long expiresIn(HttpResponse<String> response, Object value) {
        if (value == null) {
            throw malformed(response, "missing expires_in");
        }
        try {
            long seconds = Long.parseLong(value.toString());
            if (seconds > 0) {
                return seconds;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw malformed(response, "invalid expires_in");
    }

    /**
     * Trusts the server's scopes, but warns when they differ from the expected ones. The warning gives only the
     * counts: scope values come from the server, earlier ones included, and may repeat a secret or a token.
     */
    private static Set<String> grantedScopes(Set<String> granted, Set<String> expected, String expectedBasis) {
        if (!granted.equals(expected)) {
            LOGGER.log(
                    System.Logger.Level.WARNING,
                    "Granted scopes differ from {0} scopes ({1} granted, {2} {0})",
                    expectedBasis,
                    granted.size(),
                    expected.size());
        }
        return granted;
    }

    private static Set<String> splitScopes(String scope) {
        return Checks.splitOnSpace(scope).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Maps a non-2xx response. A body that is not a JSON object, or that was dropped for exceeding
     * {@link #MAX_RESPONSE_BYTES}, leaves error and description empty.
     */
    private static LineWorksAuthException toException(HttpResponse<String> response, Map<String, String> form) {
        Map<String, Object> json;
        try {
            json = response.body() == null ? Map.of() : Json.parseObject(response.body());
        } catch (IllegalArgumentException e) {
            json = Map.of();
        }
        String error = json.get("error") instanceof String value ? value : null;
        String description = json.get("error_description") instanceof String value ? value : null;
        List<String> secrets = secretsOf(form);
        return new LineWorksAuthException(response.statusCode(), mask(error, secrets), mask(description, secrets));
    }

    /** The secret values this request sent; an absent field gives {@code null}, which {@link #mask} skips. */
    private static List<String> secretsOf(Map<String, String> form) {
        return SECRET_FIELDS.stream().map(form::get).toList();
    }

    /**
     * Replaces every secret with {@code ***}: the server may repeat a value in its response, raw or form-encoded as
     * it was sent, which would otherwise reach the exception message and the logs. {@code null} or empty secrets are
     * skipped.
     */
    private static String mask(String text, Collection<String> values) {
        if (text == null) return null;
        // Longest first: masking a shorter value first could break up a longer one that contains it, such as a
        // refresh token that contains the client secret or the encoded form of a value, and leave its other parts.
        List<String> secrets = values.stream()
                .filter(value -> value != null && !value.isEmpty())
                .flatMap(value -> Stream.of(value, URLEncoder.encode(value, StandardCharsets.UTF_8)))
                .distinct()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
        String masked = text;
        for (String secret : secrets) {
            masked = masked.replace(secret, "***");
        }
        return masked;
    }

    /** A 2xx response that cannot be turned into a token. The body is never included because it may hold tokens. */
    private static LineWorksAuthException malformed(HttpResponse<String> response, String reason) {
        return LineWorksAuthException.malformedResponse(response.statusCode(), reason);
    }

    /**
     * Collects the body as UTF-8, the encoding JSON requires. Once the body is declared or grows past
     * {@link #MAX_RESPONSE_BYTES}, it stops reading and completes with a {@code null} body, so the caller still sees
     * the status code. It completes inside the response future, so the deadline on get() still covers the whole body.
     */
    private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<String> {
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final long declaredLength;
        private Flow.Subscription subscription;

        /** @param declaredLength the Content-Length of the response, or -1 if it has none */
        LimitedBodySubscriber(long declaredLength) {
            this.declaredLength = declaredLength;
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (declaredLength > MAX_RESPONSE_BYTES) {
                drop();
                return;
            }
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - body.size()) {
                    drop();
                    return;
                }
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                body.write(bytes, 0, bytes.length);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(body.toString(StandardCharsets.UTF_8));
        }

        private void drop() {
            subscription.cancel();
            result.complete(null);
        }
    }

    private static String encode(Map<String, String> form) {
        return form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
