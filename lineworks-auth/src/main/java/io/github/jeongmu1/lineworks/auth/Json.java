package io.github.jeongmu1.lineworks.auth;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Minimal JSON support for this package: parses flat objects, such as token endpoint responses, and quotes strings,
 * such as JWT claim values.
 *
 * <p>Values may be strings, numbers ({@link Long}, or {@link BigDecimal} for fractions, exponents and values outside
 * the {@code long} range), booleans or {@code null}. Nested objects and arrays are rejected. Error messages give the
 * position only, never the input, because responses carry tokens.
 */
final class Json {

    private final String input;
    private int pos;

    private Json(String input) {
        this.input = input;
    }

    /**
     * Parses a flat JSON object.
     *
     * @param json the JSON text
     * @return an unmodifiable map in document order; a repeated key keeps its last value
     * @throws NullPointerException if {@code json} is {@code null}
     * @throws IllegalArgumentException if {@code json} is not a flat JSON object
     */
    static Map<String, Object> parseObject(String json) {
        Objects.requireNonNull(json, "json must not be null");
        Json parser = new Json(json);
        parser.skipWhitespace();
        Map<String, Object> object = parser.readObject();
        parser.skipWhitespace();
        if (parser.pos != json.length()) {
            throw parser.error("unexpected content after the object");
        }
        return Collections.unmodifiableMap(object);
    }

    /**
     * Returns {@code value} as a JSON string literal, including the surrounding quotes.
     *
     * <p>Escapes {@code "}, {@code \} and control characters below U+0020; other characters are kept as is.
     *
     * @param value the string to quote
     * @return the JSON string literal
     * @throws NullPointerException if {@code value} is {@code null}
     */
    static String quote(String value) {
        Objects.requireNonNull(value, "value must not be null");
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private Map<String, Object> readObject() {
        expect('{');
        Map<String, Object> object = new LinkedHashMap<>();
        skipWhitespace();
        if (peek() == '}') {
            pos++;
            return object;
        }
        while (true) {
            skipWhitespace();
            String key = readString();
            skipWhitespace();
            expect(':');
            skipWhitespace();
            object.put(key, readValue());
            skipWhitespace();
            char c = next();
            if (c == '}') {
                return object;
            }
            if (c != ',') {
                pos--;
                throw error("expected ',' or '}'");
            }
        }
    }

    private Object readValue() {
        char c = peek();
        if (c == '"') {
            return readString();
        }
        if (c == '{' || c == '[') {
            throw error("nested objects and arrays are not supported");
        }
        if (c == '-' || isDigit(c)) {
            return readNumber();
        }
        if (input.startsWith("true", pos)) {
            pos += 4;
            return Boolean.TRUE;
        }
        if (input.startsWith("false", pos)) {
            pos += 5;
            return Boolean.FALSE;
        }
        if (input.startsWith("null", pos)) {
            pos += 4;
            return null;
        }
        throw error("unexpected value");
    }

    private String readString() {
        expect('"');
        StringBuilder out = new StringBuilder();
        while (true) {
            char c = next();
            if (c == '"') {
                return out.toString();
            }
            if (c == '\\') {
                out.append(readEscape());
            } else if (c < 0x20) {
                pos--;
                throw error("control character in string");
            } else {
                out.append(c);
            }
        }
    }

    private char readEscape() {
        char c = next();
        switch (c) {
            case '"', '\\', '/' -> {
                return c;
            }
            case 'b' -> {
                return '\b';
            }
            case 'f' -> {
                return '\f';
            }
            case 'n' -> {
                return '\n';
            }
            case 'r' -> {
                return '\r';
            }
            case 't' -> {
                return '\t';
            }
            case 'u' -> {
                return readUnicodeEscape();
            }
            default -> {
                pos--;
                throw error("invalid escape");
            }
        }
    }

    private char readUnicodeEscape() {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            int digit = hexValue(next());
            if (digit < 0) {
                pos--;
                throw error("invalid unicode escape");
            }
            value = value * 16 + digit;
        }
        return (char) value;
    }

    private Object readNumber() {
        int start = pos;
        boolean integral = true;
        if (peek() == '-') {
            pos++;
        }
        readIntegerPart();
        if (pos < input.length() && input.charAt(pos) == '.') {
            integral = false;
            pos++;
            readDigits();
        }
        if (pos < input.length() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
            integral = false;
            pos++;
            if (pos < input.length() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) {
                pos++;
            }
            readDigits();
        }
        String text = input.substring(start, pos);
        if (integral) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                return new BigDecimal(text);
            }
        }
        return new BigDecimal(text);
    }

    // RFC 8259 allows no leading zeros: the integer part is a single 0 or starts with 1-9.
    private void readIntegerPart() {
        if (pos < input.length() && input.charAt(pos) == '0') {
            pos++;
            return;
        }
        readDigits();
    }

    private void readDigits() {
        if (pos >= input.length() || !isDigit(input.charAt(pos))) {
            throw error("expected a digit");
        }
        while (pos < input.length() && isDigit(input.charAt(pos))) {
            pos++;
        }
    }

    private void skipWhitespace() {
        while (pos < input.length()) {
            char c = input.charAt(pos);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                return;
            }
            pos++;
        }
    }

    private void expect(char expected) {
        if (peek() != expected) {
            throw error("expected '" + expected + "'");
        }
        pos++;
    }

    private char peek() {
        if (pos >= input.length()) {
            throw error("unexpected end of input");
        }
        return input.charAt(pos);
    }

    private char next() {
        char c = peek();
        pos++;
        return c;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    // ASCII only: Character.digit also accepts digits from other scripts, such as fullwidth letters.
    private static int hexValue(char c) {
        if (isDigit(c)) return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private IllegalArgumentException error(String reason) {
        return new IllegalArgumentException("Invalid JSON at index " + pos + ": " + reason);
    }
}
