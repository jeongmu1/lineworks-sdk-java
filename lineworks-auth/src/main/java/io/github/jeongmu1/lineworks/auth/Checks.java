package io.github.jeongmu1.lineworks.auth;

import java.time.Duration;
import java.util.Objects;

/** Argument checks shared within this package. Messages name the argument but never include its value. */
final class Checks {

    private Checks() {}

    /**
     * Requires a non-null, non-blank string.
     *
     * @param value the value to check
     * @param name the argument name used in the exception message
     * @return {@code value}
     * @throws NullPointerException if {@code value} is {@code null}
     * @throws IllegalArgumentException if {@code value} is blank
     */
    static String requireText(String value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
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
