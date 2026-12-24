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
        [field, value] << [["clientId", "clientSecret", "serviceAccountId", "privateKey"],
                           ["", "  ", "\n", "\u00A0", "\uFEFF", "\u3000", " \u2028\t"]].combinations()
    }

    def "rejects #field with leading or trailing whitespace #value.inspect() without exposing the value"(
            String field, String value) {
        when:
        create(field, value)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "$field must not have leading or trailing whitespace"
        !e.message.contains("s3cr3t")

        where:
        [field, value] << [["clientId", "clientSecret", "serviceAccountId"],
                           [" s3cr3t", "s3cr3t ", "s3cr3t\n", "s3cr3t\r\n", "\ts3cr3t", "\uFEFFs3cr3t", "s3cr3t\u00A0",
                            "s3cr3t\u3000", "s3cr3t\u2028"]].combinations()
    }

    def "accepts #field with whitespace inside"(String field) {
        when:
        def credentials = create(field, "s3cr3t value")

        then:
        credentials."$field"() == "s3cr3t value"

        where:
        field << ["clientId", "clientSecret", "serviceAccountId"]
    }

    def "accepts a private key with surrounding whitespace, as read from a file"() {
        given:
        def pem = "\n" + TestKeys.pkcs8Pem() + "\n"

        when:
        def credentials = create("privateKey", pem)

        then:
        credentials.privateKey() == pem
    }

    private static ServiceAccountCredentials create(String field, String value) {
        def values = [clientId: "client-id", clientSecret: "client-secret", serviceAccountId: "sa@example", privateKey: TestKeys.pkcs8Pem()]
        values[field] = value
        new ServiceAccountCredentials(values.clientId, values.clientSecret, values.serviceAccountId, values.privateKey)
    }
}
