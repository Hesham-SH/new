package adaptivelimiter.limit;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * A nanosecond clock the test drives by hand.
 *
 * <p>Every time-dependent component here takes its clock as a {@link LongSupplier} for this
 * reason. The alternative — sleeping for real until a window elapses — produces tests that are
 * slow, and worse, flaky: a window boundary missed by a millisecond under CI load turns a
 * deterministic assertion into an intermittent failure. Controlling time makes window arithmetic
 * exact.
 */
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
