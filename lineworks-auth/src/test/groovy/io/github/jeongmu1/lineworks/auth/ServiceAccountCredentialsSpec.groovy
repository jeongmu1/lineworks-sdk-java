package io.github.jeongmu1.lineworks.auth

import spock.lang.Specification

class ServiceAccountCredentialsSpec extends Specification {

    def "toString does not expose secrets"() {
        when:
        def text = TestKeys.credentials().toString()

        then:
        text.contains("client-id")
        text.contains("sa@example")
        !text.contains("client-secret")
        !text.contains("PRIVATE KEY")
    }

    def "rejects null #field"(String field) {
        when:
        create(field, null)

        then:
        def e = thrown(NullPointerException)
        e.message == "$field must not be null"

        where:
        field << ["clientId", "clientSecret", "serviceAccountId", "privateKey"]
    }

    def "rejects blank #field"(String field, String value) {
        when:
        create(field, value)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "$field must not be blank"

        where:
        [field, value] << [["clientId", "clientSecret", "serviceAccountId", "privateKey"], ["", "  ", "\n"]].combinations()
    }

    private static ServiceAccountCredentials create(String field, String value) {
        def values = [clientId: "client-id", clientSecret: "client-secret", serviceAccountId: "sa@example", privateKey: TestKeys.pkcs8Pem()]
        values[field] = value
        new ServiceAccountCredentials(values.clientId, values.clientSecret, values.serviceAccountId, values.privateKey)
    }
}
