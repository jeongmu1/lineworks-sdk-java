package io.github.jeongmu1.lineworks.auth

import spock.util.time.MutableClock

import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.SimpleFormatter

class LineWorksTokenManagerLoggingSpec extends LineWorksTokenManagerSpecSupport {

    def "logs the cached-token warning after releasing the lock, so a handler that calls getToken() does not renew again"() {
        given:
        def clock = new MutableClock(NOW)
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def issueCalls = new AtomicInteger()
        def refreshCalls = new AtomicInteger()
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    if (issueCalls.incrementAndGet() == 1) return first
                    throw new LineWorksAuthException(503, "temporarily_unavailable", "try again")
                },
                refresh: { String refreshToken, Set<String> requested ->
                    refreshCalls.incrementAndGet()
                    throw new LineWorksAuthException(503, "temporarily_unavailable", "try again")
                }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])
        def handler = new CallingHandler(manager)

        when: "inside the margin, every renewal fails and the warning handler asks for a token"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56)
        JUL_LOGGER.addHandler(handler)
        def token = manager.getToken()

        then: "one refresh and no reissue; the handler runs outside the lock and gets the kept token"
        token == first.token()
        refreshCalls.get() == 1
        issueCalls.get() == 1
        handler.lockHeld == [false]
        handler.results == [first.token()]

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "logs the margin warning once after releasing the lock, even when its handler calls getToken()"() {
        given: "a margin longer than the token lifetime, so each call renews"
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK, margin: Duration.ofHours(2)])
        def handler = new CallingHandler(manager)
        JUL_LOGGER.addHandler(handler)

        when:
        def token = manager.getToken()

        then: "the handler's call gets the stored token without renewing while the messages are written"
        1 * endpoint.issue(_, _) >> first
        0 * endpoint._
        token == first.token()
        handler.lockHeld == [false]
        handler.results == [first.token()]

        and:
        warnings.size() == 1
        warnings[0].message.startsWith("Refresh margin")

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "does not renew again when a log handler calls getToken() while the messages of a failed renewal are written"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def issueFailure = new LineWorksAuthException(400, "invalid_request", "client_id or client_secret is not valid.")
        def handler = new CallingHandler(manager, Level.FINE)
        def level = JUL_LOGGER.level

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "at the safety margin, the refresh and the reissue fail, and the DEBUG handler asks for a token"
        JUL_LOGGER.level = Level.FINE
        JUL_LOGGER.addHandler(handler)
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        manager.getToken()

        then: "one refresh and one reissue; the caller gets the failure"
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(401, "unauthorized_client", "bad refresh token") }
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        def e = thrown(LineWorksAuthException)
        e.is(issueFailure)

        and: "the handler's call gets a copy of that failure instead of renewing"
        handler.lockHeld == [false]
        handler.results.size() == 1
        with(handler.results[0] as LineWorksAuthException) {
            cause.is(issueFailure)
            status == 400
            error == "invalid_request"
        }

        cleanup:
        JUL_LOGGER.removeHandler(handler)
        JUL_LOGGER.level = level
    }

    def "gives a log handler the failure of the renewal being logged, not an earlier one"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def earlier = new LineWorksAuthException(503, "temporarily_unavailable", "try again")
        def interrupted = new LineWorksAuthException("Token request was interrupted", new InterruptedException())
        def handler = new CallingHandler(manager, Level.FINE)
        def level = JUL_LOGGER.level

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "at the safety margin, the refresh fails with a transient error: the last failure is stored"
        JUL_LOGGER.level = Level.FINE
        JUL_LOGGER.addHandler(handler)
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        failureOf { manager.getToken() }

        then: "the refresh token is kept, and nothing is logged"
        1 * endpoint.refresh("rt-1", _) >> { throw earlier }
        0 * endpoint.issue(_, _)
        handler.results.isEmpty()

        when: "after the retry interval, the next refresh fails and its reissue is interrupted, which is not stored"
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(31)
        def thrownByCall = failureOf { manager.getToken() }
        def interruptKept = Thread.interrupted()

        then: "the handler of this call gets a copy of the interrupt, not of the earlier failure"
        1 * endpoint.refresh("rt-1", _) >> { throw new LineWorksAuthException(401, "unauthorized_client", "bad") }
        1 * endpoint.issue(_, _) >> {
            Thread.currentThread().interrupt()
            throw interrupted
        }
        thrownByCall.is(interrupted)
        interruptKept
        handler.results.size() == 1
        (handler.results[0] as LineWorksAuthException).cause.is(interrupted)

        cleanup:
        JUL_LOGGER.removeHandler(handler)
        JUL_LOGGER.level = level
        Thread.interrupted()
    }

    def "warns after releasing the lock when the granted scopes differ from the #basis ones"(
            String basis, Set<String> firstScopes, Set<String> secondScopes, String expected) {
        given:
        def clock = new MutableClock(NOW)
        def first = new IssuedToken(new AccessToken("at-1", firstScopes, NOW + Duration.ofHours(1)), "rt-1")
        def second = new IssuedToken(new AccessToken("at-2", secondScopes, NOW + Duration.ofHours(2)), "rt-2")
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, scopes: ["bot", "user.read"] as Set])
        def handler = new CallingHandler(manager)
        JUL_LOGGER.addHandler(handler)

        when: "a token is issued, then refreshed inside the margin"
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()

        then:
        1 * endpoint.issue(_, ["bot", "user.read"] as Set) >> first
        1 * endpoint.refresh("rt-1", firstScopes) >> second
        0 * endpoint._

        and: "one warning with counts only, logged outside the lock; the handler gets the cached token"
        warnings.collect { new SimpleFormatter().formatMessage(it) } == [expected]
        handler.lockHeld == [false]
        handler.results.every { it instanceof AccessToken }

        cleanup:
        JUL_LOGGER.removeHandler(handler)

        where:
        basis                | firstScopes                       | secondScopes             | expected
        "requested"          | ["bot"] as Set                    | ["bot"] as Set           | "Granted scopes differ from requested scopes (1 granted, 2 requested)"
        "previously granted" | ["bot", "user.read"] as Set       | ["bot"] as Set           | "Granted scopes differ from previously granted scopes (1 granted, 2 previously granted)"
    }

    def "never logs scope values, even a token a response repeated as a scope"() {
        given:
        def clock = new MutableClock(NOW)
        def firstScopes = ["bot", "at-1-secret", "client-secret"] as Set
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        manager.getToken()
        clock.instant = NOW + Duration.ofMinutes(56)
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> new IssuedToken(new AccessToken("at-1-secret", firstScopes, NOW + Duration.ofHours(1)), "rt-1")
        1 * endpoint.refresh("rt-1", firstScopes) >> new IssuedToken(
                new AccessToken("at-2", ["bot", "user.read"] as Set, NOW + Duration.ofHours(2)), "rt-2")

        and: "both warnings give counts only"
        def messages = warnings.collect { new SimpleFormatter().formatMessage(it) }
        messages == ["Granted scopes differ from requested scopes (3 granted, 1 requested)",
                     "Granted scopes differ from previously granted scopes (2 granted, 3 previously granted)"]
        messages.every { !it.contains("secret") }
    }

    def "does not warn when the granted scopes match the requested ones in a different order"() {
        given:
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK, scopes: ["bot", "user.read"] as LinkedHashSet])

        when:
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> new IssuedToken(
                new AccessToken("at-1", ["user.read", "bot"] as LinkedHashSet, NOW + Duration.ofHours(1)), "rt-1")
        warnings.isEmpty()
    }

    def "returns the renewed token and logs the rest when a log handler throws"() {
        given: "a renewal that logs two warnings, and a handler that throws on the first"
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: CLOCK, margin: Duration.ofHours(2),
                              scopes  : ["bot", "user.read"] as Set])
        def renewed = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def published = []
        def handler = new ThrowingHandler(published)
        JUL_LOGGER.addHandler(handler)

        when:
        def token = manager.getToken()

        then: "the handler's failure does not replace the token, and the second warning is still logged"
        1 * endpoint.issue(_, _) >> renewed
        token == renewed.token()
        published.size() == 2

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "throws the renewal failure unchanged when a log handler throws"() {
        given: "a refresh that fails and logs at DEBUG, then a reissue that fails too"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def refreshFailure = new LineWorksAuthException(401, "unauthorized_client", "bad refresh token")
        def issueFailure = new LineWorksAuthException(400, "invalid_request", "client_id or client_secret is not valid.")
        def published = []
        def handler = new ThrowingHandler(published)
        def level = JUL_LOGGER.level

        when: "the first call issues a token"
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofHours(1))

        when: "at the safety margin, every renewal fails while the handler throws"
        JUL_LOGGER.level = Level.FINE
        JUL_LOGGER.addHandler(handler)
        clock.instant = NOW + Duration.ofMinutes(59).plusSeconds(30)
        manager.getToken()

        then: "the caller gets the renewal failure; the handler's exception is not attached to that shared object"
        1 * endpoint.refresh("rt-1", _) >> { throw refreshFailure }
        1 * endpoint.issue(_, _) >> { throw issueFailure }
        def e = thrown(LineWorksAuthException)
        e.is(issueFailure)
        published.size() == 1
        e.suppressed as List == [refreshFailure]

        cleanup:
        JUL_LOGGER.removeHandler(handler)
        JUL_LOGGER.level = level
    }

    def "does not renew again when getToken() is called on the renewing thread (#description)"(
            boolean cached, Closure check, String description) {
        given: "an endpoint that calls getToken() from inside its request, as a synchronous log handler might"
        def clock = new MutableClock(NOW)
        def first = issued("at-1", "rt-1", NOW + Duration.ofHours(1))
        def second = issued("at-2", "rt-2", NOW + Duration.ofHours(2))
        def requests = new AtomicInteger()
        def nested = []
        LineWorksTokenManager manager
        Closure callBack = {
            // Cut the recursion the unguarded code runs into, so a failing run ends quickly.
            if (requests.incrementAndGet() > 3) throw new IllegalStateException("recursed")
            try {
                nested << manager.getToken()
            } catch (RuntimeException e) {
                nested << e
            }
        }
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    if (!cached) callBack()
                    first
                },
                refresh: { String refreshToken, Set<String> requested ->
                    callBack()
                    second
                }
        ] as TokenEndpoint
        manager = create([endpoint: endpoint, clock: clock])

        when:
        if (cached) {
            manager.getToken()
            clock.instant = NOW + Duration.ofMinutes(56)
        }
        def token = manager.getToken()

        then: "one request; the nested call does not send another"
        token == (cached ? second : first).token()
        requests.get() == 1
        nested.size() == 1
        check(nested[0], first.token())

        where:
        description                                  | cached | check
        "returns the usable cached token"            | true   | { result, cachedToken -> result == cachedToken }
        "throws when there is no usable cached token" | false  | { result, cachedToken ->
            result instanceof IllegalStateException
                    && result.message == "getToken() was called while this thread renews the token or logs about it," +
                    " for example from a log handler, and there is no usable cached token"
        }
    }
}
