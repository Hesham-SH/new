package adaptivelimiter.limit;

import java.time.Duration;
import java.util.function.LongSupplier;

/** A nanosecond clock the test drives by hand. */
final class MutableClock implements LongSupplier {

    private long nanos;

    MutableClock() {
        this(1_000_000_000L);
    }

    MutableClock(long startNanos) {
        this.nanos = startNanos;
    }

    void advance(Duration duration) {
        nanos += duration.toNanos();
    }

    void advanceMillis(long millis) {
        nanos += millis * 1_000_000L;
    }

    @Override
    public long getAsLong() {
        return nanos;
    }
}
