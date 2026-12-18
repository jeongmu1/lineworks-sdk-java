package io.github.jeongmu1.lineworks.auth

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Test clock that only moves when {@link #advance} is called. */
class MutableClock extends Clock {

    private Instant now

    MutableClock(Instant start) {
        this.now = start
    }

    void advance(Duration duration) {
        now = now + duration
    }

    @Override
    ZoneId getZone() {
        ZoneOffset.UTC
    }

    @Override
    Clock withZone(ZoneId zone) {
        this
    }

    @Override
    Instant instant() {
        now
    }
}
