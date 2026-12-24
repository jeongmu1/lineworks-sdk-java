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
}
