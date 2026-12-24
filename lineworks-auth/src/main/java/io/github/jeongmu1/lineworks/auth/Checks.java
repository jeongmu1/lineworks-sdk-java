package io.github.jeongmu1.lineworks.auth;

import java.time.Duration;
import java.util.Objects;

/** Argument checks shared within this package. Messages name the argument but never include its value. */
final class Checks {

    private Checks() {}

    /**
     * Returns whether a code point counts as whitespace in this package: Java whitespace, Unicode space separators
     * (such as U+00A0 and U+3000) and the byte order mark U+FEFF. {@link String#strip()} and {@link String#isBlank()}
     * miss the last two kinds, which arrive from files saved with a BOM or text copied from a web page.
     *
     * @param codePoint the code point to test
     * @return {@code true} if it is whitespace
     */
    static boolean isSpace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == '\uFEFF';
    }

    /**
     * Requires a non-null string that has a character other than whitespace, as defined by {@link #isSpace(int)}.
     *
     * @param value the value to check
     * @param name the argument name used in the exception message
     * @return {@code value}
     * @throws NullPointerException if {@code value} is {@code null}
     * @throws IllegalArgumentException if {@code value} is blank
     */
    static String requireText(String value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.codePoints().allMatch(Checks::isSpace)) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    /**
     * Requires a non-blank string that neither starts nor ends with whitespace, as defined by {@link #isSpace(int)}.
     *
     * @param value the value to check
     * @param name the argument name used in the exception message
     * @return {@code value}
     * @throws NullPointerException if {@code value} is {@code null}
     * @throws IllegalArgumentException if {@code value} is blank or has leading or trailing whitespace
     */
    static String requireTrimmed(String value, String name) {
        requireText(value, name);
        if (isSpace(value.codePointAt(0)) || isSpace(value.codePointBefore(value.length()))) {
            throw new IllegalArgumentException(name + " must not have leading or trailing whitespace");
        }
        return value;
    }

    /**
     * Requires a positive duration.
     *
     * @param value the value to check
     * @param name the argument name used in the exception message
     * @return {@code value}
     * @throws NullPointerException if {@code value} is {@code null}
     * @throws IllegalArgumentException if {@code value} is zero or negative
     */
    static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /**
     * Requires a duration no longer than {@code max}.
     *
     * @param value the value to check
     * @param max the longest allowed duration
     * @param name the argument name used in the exception message
     * @return {@code value}
     * @throws NullPointerException if {@code value} is {@code null}
     * @throws IllegalArgumentException if {@code value} is longer than {@code max}
     */
    static Duration requireAtMost(Duration value, Duration max, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.compareTo(max) > 0) {
            throw new IllegalArgumentException(name + " must be at most " + describe(max));
        }
        return value;
    }

    /** Formats whole minutes as {@code "10 minutes"} and any other duration in ISO-8601, such as {@code PT1M30S}. */
    private static String describe(Duration duration) {
        Duration minutes = Duration.ofMinutes(duration.toMinutes());
        if (!minutes.equals(duration)) {
            return duration.toString();
        }
        return duration.toMinutes() == 1 ? "1 minute" : duration.toMinutes() + " minutes";
    }
}
