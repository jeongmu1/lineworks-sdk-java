package io.github.jeongmu1.lineworks.auth

import spock.util.time.MutableClock

import java.time.Duration
import java.util.logging.SimpleFormatter

class LineWorksTokenManagerShortTokenSpec extends LineWorksTokenManagerSpecSupport {

    def "backs off #gaps between renewals while each token comes back with #description, and returns it meanwhile"(
            Duration life, List<Long> gaps, String description) {
        given: "an endpoint whose every token lives no longer than the 30-second safety margin"
        def clock = new MutableClock(NOW)
        def requests = []
        def count = 0
        def next = {
            requests << clock.instant()
            count++
            issued("at-$count", "rt-$count", clock.instant() + life)
        }
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> next() },
                refresh: { String refreshToken, Set<String> requested -> next() }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when: "a caller asks for a token every 100 ms for 20 seconds"
        def outcomes = []
        for (def at = NOW; at < NOW + Duration.ofSeconds(20); at += Duration.ofMillis(100)) {
            clock.instant = at
            outcomes << outcomeOf { manager.getToken() }
        }

        then: "requests only when the delay has passed, doubling from retryInterval"
        (1..<requests.size()).collect { Duration.between(requests[it - 1], requests[it]).seconds } == gaps

        and: "every call gets the latest token"
        outcomes.every { it instanceof AccessToken }

        where:
        description                                        | life                   | gaps
        "20 seconds"                                       | Duration.ofSeconds(20) | [1, 2, 4, 8]
        "30 seconds, the safety margin"                    | Duration.ofSeconds(30) | [1, 2, 4, 8]
    }

    def "spaces requests #gaps ms apart when each token comes back with #description"(
            Duration before, Duration life, Duration after, List<Long> gaps, String description) {
        given: "an endpoint that takes #before before it reads its clock and #after after it"
        def clock = new MutableClock(NOW)
        def requests = []
        def count = 0
        def next = {
            requests << clock.instant()
            count++
            clock.instant = clock.instant() + before
            def token = issued("at-$count", "rt-$count", clock.instant() + life)
            clock.instant = clock.instant() + after
            token
        }
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> next() },
                refresh: { String refreshToken, Set<String> requested -> next() }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when: "a caller asks for a token every 100 ms for 20 seconds"
        def outcomes = []
        while (clock.instant() < NOW + Duration.ofSeconds(20)) {
            outcomes << outcomeOf { manager.getToken() }
            clock.instant = clock.instant() + Duration.ofMillis(100)
        }

        then:
        (1..<requests.size()).collect { Duration.between(requests[it - 1], requests[it]).toMillis() } == gaps

        and: "every call gets the latest token"
        outcomes.every { it instanceof AccessToken }

        where:
        description                                                      | before                | life                   | after                 | gaps
        "the safety margin left, read 1 second after the request starts" | Duration.ofSeconds(1) | Duration.ofSeconds(30) | Duration.ZERO         | [2000, 3000, 5000, 9000]
        "29 seconds left, after a response that takes 2 seconds"        | Duration.ZERO         | Duration.ofSeconds(31) | Duration.ofSeconds(2) | [3000, 4000, 6000]
        "1 second more than the safety margin left: no delay"            | Duration.ZERO         | Duration.ofSeconds(31) | Duration.ZERO         | [1000] * 19
    }

    def "sends one request when a token that came back inside the safety margin expires during the delay"() {
        given: "a 10-second retry interval and an endpoint whose tokens live 5 seconds"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock, retryInterval: Duration.ofSeconds(10)])

        when:
        def first = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(5))
        first.accessToken() == "at-1"

        when: "inside the delay, before the token expires"
        clock.instant = NOW + Duration.ofSeconds(4)
        def kept = manager.getToken()

        then: "the token, without a request"
        0 * endpoint._
        kept.accessToken() == "at-1"

        when: "inside the delay, after the token expired"
        clock.instant = NOW + Duration.ofSeconds(6)
        def renewed = manager.getToken()
        def again = manager.getToken()

        then: "one request, and the next call gets its token"
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofSeconds(11))
        0 * endpoint._
        renewed.accessToken() == "at-2"
        again.accessToken() == "at-2"
    }

    def "throws without a request during the delay after the endpoint returned a token that has already expired"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when: "the token expires at the moment it was requested"
        def first = manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW)

        when: "the calls during the delay"
        clock.instant = NOW + Duration.ofMillis(500)
        def next = failureOf { manager.getToken() }

        then: "no request; a failure that says why"
        0 * endpoint._
        next instanceof LineWorksAuthException
        next.status == 0
        next.cause == null
        next.message == "The token endpoint returned a token that expires within the safety margin PT30S; next" +
                " renewal in PT0.5S"

        when: "after the delay"
        clock.instant = NOW + Duration.ofSeconds(1)
        def renewed = manager.getToken()

        then:
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofHours(1))
        renewed.accessToken() == "at-2"
        first.accessToken() == "at-1"
    }

    def "stops delaying once a token comes back with a normal lifetime"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when: "a short token, then after the delay a normal one"
        manager.getToken()
        clock.instant = NOW + Duration.ofSeconds(1)
        manager.getToken()

        then:
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(20))
        1 * endpoint.refresh("rt-1", _) >> issued("at-2", "rt-2", NOW + Duration.ofSeconds(1) + Duration.ofHours(1))

        when: "the normal token reaches its margin"
        clock.instant = NOW + Duration.ofSeconds(1) + Duration.ofMinutes(56)
        def renewed = manager.getToken()

        then: "it is renewed at once"
        1 * endpoint.refresh("rt-2", _) >> issued("at-3", "rt-3", clock.instant() + Duration.ofHours(1))
        renewed.accessToken() == "at-3"
    }

    def "returns a short-lived token that has not expired when the renewal after its delay fails"() {
        given: "a token that lives 20 seconds"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(20))
        manager.getToken()

        when: "after the delay, the refresh fails"
        clock.instant = NOW + Duration.ofMillis(1500)
        def kept = manager.getToken()

        then: "the token, with 18.5 seconds left, instead of the failure"
        1 * endpoint.refresh("rt-1", _) >> { throw unavailable() }
        kept.accessToken() == "at-1"
    }

    def "returns a short-lived token that has not expired after its refresh token is rejected and the reissue fails"() {
        given: "a token that lives 20 seconds"
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        manager.getToken()
        clock.instant = NOW + Duration.ofMillis(1500)
        def kept = manager.getToken()

        then: "after the delay the refresh token is rejected and the reissue fails, so the token is kept without it"
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(20))
        1 * endpoint.refresh("rt-1", _) >> {
            throw new LineWorksAuthException(401, "unauthorized_client", "Failed to get access token from request.")
        }
        1 * endpoint.issue(_, _) >> { throw unavailable() }
        kept.accessToken() == "at-1"
    }

    def "sends no request during the delay after a token that expired before its response arrived"() {
        given: "an endpoint whose token lives 1 second, read before a response that takes 2 seconds"
        def clock = new MutableClock(NOW)
        def count = 0
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    count++
                    def token = issued("at-$count", "rt-$count", clock.instant() + Duration.ofSeconds(1))
                    clock.instant = clock.instant() + Duration.ofSeconds(2)
                    token
                },
                refresh: { String refreshToken, Set<String> requested -> throw new AssertionError("no refresh expected") }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        outcomeOf { manager.getToken() }
        clock.instant = clock.instant() + Duration.ofMillis(100)
        def next = outcomeOf { manager.getToken() }

        then: "one request, and the next call waits for the delay without an early request"
        count == 1
        next instanceof LineWorksAuthException
        next.message.startsWith("The token endpoint returned a token that expires within the safety margin PT30S")
    }

    def "warns with the time the token has left when it comes back"() {
        given: "an endpoint whose token lives 31 seconds, read before a response that takes 2 seconds"
        def clock = new MutableClock(NOW)
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested ->
                    def token = issued("at-1", "rt-1", clock.instant() + Duration.ofSeconds(31))
                    clock.instant = clock.instant() + Duration.ofSeconds(2)
                    token
                },
                refresh: { String refreshToken, Set<String> requested -> throw new AssertionError("no refresh expected") }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        manager.getToken()

        then: "29 seconds, not the 31-second lifetime"
        def shortLived = warnings.findAll { it.message.startsWith("The token endpoint returned a token") }
        shortLived.size() == 1
        new SimpleFormatter().formatMessage(shortLived[0]).startsWith(
                "The token endpoint returned a token that expires in PT29S, within the safety margin PT30S")
    }

    def "returns a short-lived token that has not expired to a log handler that calls getToken()"() {
        given:
        def clock = new MutableClock(NOW)
        def endpoint = Mock(TokenEndpoint)
        def manager = create([endpoint: endpoint, clock: clock])
        def handler = new CallingHandler(manager)
        JUL_LOGGER.addHandler(handler)

        when: "the first token lives 20 seconds, so its warning is logged"
        def token = manager.getToken()

        then: "the handler's call gets that token"
        1 * endpoint.issue(_, _) >> issued("at-1", "rt-1", NOW + Duration.ofSeconds(20))
        0 * endpoint._
        token.accessToken() == "at-1"
        !handler.results.empty
        handler.results.every { it == token }

        cleanup:
        JUL_LOGGER.removeHandler(handler)
    }

    def "warns once when a token comes back inside the safety margin"() {
        given:
        def clock = new MutableClock(NOW)
        def count = 0
        TokenEndpoint endpoint = [
                issue  : { String assertion, Set<String> requested -> issued("at-${++count}", "rt", clock.instant() + Duration.ofSeconds(20)) },
                refresh: { String refreshToken, Set<String> requested -> issued("at-${++count}", "rt", clock.instant() + Duration.ofSeconds(20)) }
        ] as TokenEndpoint
        def manager = create([endpoint: endpoint, clock: clock])

        when:
        manager.getToken()
        clock.instant = NOW + Duration.ofSeconds(1)
        manager.getToken()

        then:
        count == 2
        def shortLived = warnings.findAll { it.message.startsWith("The token endpoint returned a token") }
        shortLived.size() == 1
        new SimpleFormatter().formatMessage(shortLived[0]) == "The token endpoint returned a token that expires in PT20S," +
                " within the safety margin PT30S; renewals are delayed and the token is returned until it expires"
    }
}
