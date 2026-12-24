package io.github.jeongmu1.lineworks.auth

import spock.lang.Specification

class JsonSpec extends Specification {

    def "parses a real token response"() {
        given:
        def json = '{"access_token":"jp1AAA","refresh_token":"jp1BBB","scope":"bot","token_type":"Bearer","expires_in":"3600"}'

        expect:
        Json.parseObject(json) == [
                access_token : "jp1AAA",
                refresh_token: "jp1BBB",
                scope        : "bot",
                token_type   : "Bearer",
                expires_in   : "3600",
        ]
    }

    def "parses a real error response"() {
        given:
        def json = '{"error_description":"client_id or client_secret is not valid.","error":"invalid_request","error_uri":"See document on https://developers.worksmobile.com/docs/auth-oauth"}'

        when:
        def map = Json.parseObject(json)

        then:
        map.error == "invalid_request"
        map.error_description == "client_id or client_secret is not valid."
    }

    def "decodes string escape #description"(String escaped, String decoded, String description) {
        expect:
        Json.parseObject('{"v":"' + escaped + '"}').v == decoded

        where:
        escaped    | decoded | description
        '\\"'      | '"'     | "quote"
        '\\\\'     | '\\'    | "backslash"
        '\\/'      | '/'     | "slash"
        '\\n'      | '\n'    | "newline"
        '\\t'      | '\t'    | "tab"
        '\\r'      | '\r'    | "carriage return"
        '\\b'      | '\b'    | "backspace"
        '\\f'      | '\f'    | "form feed"
        '\\u00e9'  | 'é'     | "unicode lowercase hex"
        '\\uAC00'  | '가'     | "unicode uppercase hex"
        '\\u004F'  | 'O'     | "unicode ascii letter"
    }

    def "reads number #text as #type.simpleName"(String text, Object value, Class<?> type) {
        when:
        def parsed = Json.parseObject('{"n":' + text + '}').n

        then:
        parsed == value
        type.isInstance(parsed)

        where:
        text                   | value                                  | type
        "3600"                 | 3600L                                  | Long
        "-1"                   | -1L                                    | Long
        "0"                    | 0L                                     | Long
        "-0"                   | 0L                                     | Long
        "0.5"                  | new BigDecimal("0.5")                  | BigDecimal
        "1.5"                  | new BigDecimal("1.5")                  | BigDecimal
        "1e3"                  | new BigDecimal("1e3")                  | BigDecimal
        "99999999999999999999" | new BigDecimal("99999999999999999999") | BigDecimal
    }

    def "reads literals"() {
        when:
        def map = Json.parseObject('{"t":true,"f":false,"n":null}')

        then:
        map.t == true
        map.f == false
        map.containsKey("n")
        map.n == null
    }

    def "allows whitespace between tokens and an empty object"() {
        expect:
        Json.parseObject(' \n{ "a" :\t"b" ,\r\n "c": 1 }\n ') == [a: "b", c: 1L]
        Json.parseObject("{}") == [:]
    }

    def "keeps the last value of a repeated key"() {
        expect:
        Json.parseObject('{"a":1,"a":2}') == [a: 2L]
    }

    def "returns an unmodifiable map"() {
        when:
        Json.parseObject('{"a":1}').put("b", 2)

        then:
        thrown(UnsupportedOperationException)
    }

    def "rejects #description"(String json, String description) {
        when:
        Json.parseObject(json)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith("Invalid JSON at index ")

        where:
        json                   | description
        ''                     | "empty input"
        '[]'                   | "an array at top level"
        '"x"'                  | "a string at top level"
        '{"a":{"b":1}}'        | "a nested object"
        '{"a":[1]}'            | "an array value"
        '{"a":1} x'            | "trailing content"
        '{"a" 1}'              | "a missing colon"
        '{"a":}'               | "a missing value"
        '{"a":1,}'             | "a trailing comma"
        '{"a":1 "b":2}'        | "a missing comma"
        '{"a":"x'              | "an unterminated string"
        '{"a":"\\x"}'          | "an invalid escape"
        '{"a":"\\u12G4"}'      | "an invalid unicode escape"
        '{"a":"\\u004\uFF26"}' | "a fullwidth hex digit in a unicode escape"
        '{"a":"\\u\u0660\u0660\u0664F"}' | "an Arabic-Indic digit in a unicode escape"
        '{"a":"x\ny"}'         | "a raw control character"
        '{"a":-}'              | "a lone minus"
        '{"a":1.}'             | "a fraction without digits"
        '{"a":01}'             | "a leading zero"
        '{"a":-01}'            | "a negative leading zero"
        '{"a":00}'             | "a double zero"
        '{"a":tru}'            | "a misspelled literal"
        '{a:1}'                | "an unquoted key"
    }

    def "error message does not echo the input"() {
        when:
        Json.parseObject('{"access_token":"secret-token-value"')

        then:
        def e = thrown(IllegalArgumentException)
        !e.message.contains("secret-token-value")
    }

    def "quote escapes #description"(String value, String expected, String description) {
        expect:
        Json.quote(value) == expected

        where:
        value     | expected              | description
        "plain"   | '"plain"'             | "nothing in plain text"
        ""        | '""'                  | "nothing in an empty string"
        'a"b'     | '"a\\"b"'             | "a quote"
        'a\\b'    | '"a\\\\b"'            | "a backslash"
        "a\nb\tc" | '"a\\u000ab\\u0009c"' | "control characters as unicode escapes"
        "\u0000"  | '"\\u0000"'           | "the null character"
        "한글 é"    | '"한글 é"'              | "nothing in non-ASCII text"
    }

    def "quoted values parse back to the original"(String value) {
        expect:
        Json.parseObject('{"v":' + Json.quote(value) + '}').v == value

        where:
        value << ["plain", 'a"b', 'a\\b', "a\nb\u001fc", "한글"]
    }

    def "quote rejects null"() {
        when:
        Json.quote(null)

        then:
        def e = thrown(NullPointerException)
        e.message == "value must not be null"
    }

    def "rejects null input"() {
        when:
        Json.parseObject(null)

        then:
        thrown(NullPointerException)
    }
}
