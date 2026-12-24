package io.github.jeongmu1.lineworks.auth;

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Argument checks shared within this package. Messages name the argument and never include a credential or a token;
 * only a scope, which is not secret, is quoted.
 */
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
     * Removes leading and trailing whitespace, as defined by {@link #isSpace(int)}. Unlike {@link String#strip()},
     * it also removes U+00A0 and a byte order mark.
     *
     * @param text the text to strip
     * @return the text without surrounding whitespace
     */
    static String strip(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isSpace(text.codePointAt(start))) {
            start += Character.charCount(text.codePointAt(start));
        }
        while (end > start && isSpace(text.codePointBefore(end))) {
            end -= Character.charCount(text.codePointBefore(end));
        }
        return text.substring(start, end);
    }

    /**
     * Removes every whitespace character, as defined by {@link #isSpace(int)}.
     *
     * @param text the text to clean
     * @return the text without whitespace
     */
    static String removeSpaces(String text) {
        StringBuilder kept = new StringBuilder(text.length());
        text.codePoints().filter(codePoint -> !isSpace(codePoint)).forEach(kept::appendCodePoint);
        return kept.toString();
    }

    /**
     * Returns whether text is empty or only whitespace, as defined by {@link #isSpace(int)}. Unlike
     * {@link String#isBlank()}, a no-break space or a byte order mark alone is blank too.
     *
     * @param text the text to test
     * @return {@code true} if it has no character other than whitespace
     */
    static boolean isBlank(String text) {
        return text.codePoints().allMatch(Checks::isSpace);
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
        if (isBlank(value)) {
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
     * Returns whether text contains a control character: C0, DEL or C1, as {@link Character#isISOControl(int)}
     * defines them.
     *
     * @param text the text to test
     * @return {@code true} if it contains a control character
     */
    static boolean hasControl(String text) {
        return text.codePoints().anyMatch(Character::isISOControl);
    }

    /**
     * Splits text on whitespace, as defined by {@link #isSpace(int)}, dropping empty parts.
     *
     * @param text the text to split
     * @return the parts, in order
     */
    static Stream<String> splitOnSpace(String text) {
        Stream.Builder<String> parts = Stream.builder();
        StringBuilder part = new StringBuilder();
        text.codePoints().forEach(codePoint -> {
            if (!isSpace(codePoint)) {
                part.appendCodePoint(codePoint);
            } else if (!part.isEmpty()) {
                parts.add(part.toString());
                part.setLength(0);
            }
        });
        if (!part.isEmpty()) parts.add(part.toString());
        return parts.build();
    }

    /**
     * Normalizes configured scopes: splits each element on whitespace, as defined by {@link #isSpace(int)}, and
     * removes empty parts and duplicates. {@code "bot user"} becomes {@code bot} and {@code user}.
     *
     * @param scopes the configured scopes
     * @return an immutable set of the scopes
     * @throws NullPointerException if {@code scopes} or an element is {@code null}
     * @throws IllegalArgumentException if a scope contains a control character, or no scope is left
     */
    static Set<String> normalizeScopes(Collection<String> scopes) {
        Objects.requireNonNull(scopes, "scopes must not be null");
        Set<String> normalized = new HashSet<>();
        for (String scope : scopes) {
            Objects.requireNonNull(scope, "scopes must not contain null");
            splitOnSpace(scope).forEach(part -> {
                if (hasControl(part)) {
                    throw new IllegalArgumentException(
                            "scopes must not contain control characters: \"" + escapeControls(part) + "\"");
                }
                normalized.add(part);
            });
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("scopes must not be empty");
        }
        return Set.copyOf(normalized);
    }

    /** Writes each control character as a Java Unicode escape, so a message stays on one readable line. */
    private static String escapeControls(String text) {
        StringBuilder escaped = new StringBuilder();
        text.codePoints().forEach(codePoint -> {
            if (Character.isISOControl(codePoint)) {
                escaped.append(String.format("\\u%04X", codePoint));
            } else {
                escaped.appendCodePoint(codePoint);
            }
        });
        return escaped.toString();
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
