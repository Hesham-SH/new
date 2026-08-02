package adaptivelimiter.limit;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

/** Records round-trip times and publishes rolling percentile snapshots. */
public final class LatencySampler {

    /** Percentiles are tracked in microseconds; 1 hour is far beyond any sane RPC timeout. */
    private static final long MAX_TRACKABLE_MICROS = TimeUnit.HOURS.toMicros(1);
    private static final int SIGNIFICANT_DIGITS = 3;

    private final Recorder recorder = new Recorder(MAX_TRACKABLE_MICROS, SIGNIFICANT_DIGITS);
    private final Histogram cumulative = new Histogram(MAX_TRACKABLE_MICROS, SIGNIFICANT_DIGITS);
    private final long windowNanos;
    private final LongSupplier nanoClock;
    private final AtomicLong lastRefreshNanos;

    private volatile Snapshot recent = Snapshot.EMPTY;

    /** Reused between refreshes so interval reads do not allocate a histogram each time. */
    private Histogram intervalRecycle;

    public LatencySampler() {
        this(250_000_000L, System::nanoTime);
    }

    public LatencySampler(long windowNanos, LongSupplier nanoClock) {
        this.windowNanos = windowNanos;
        this.nanoClock = nanoClock;
        this.lastRefreshNanos = new AtomicLong(nanoClock.getAsLong());
    }

    /** Records one round-trip time. Safe to call concurrently from any number of threads. */
    public void record(long rttNanos) {
        if (rttNanos < 0) {
            return;
        }
        recorder.recordValue(Math.min(TimeUnit.NANOSECONDS.toMicros(rttNanos), MAX_TRACKABLE_MICROS));
    }

    /** The most recent window's percentiles, refreshing first if the window has expired. */
    public Snapshot recent() {
        long now = nanoClock.getAsLong();
        long last = lastRefreshNanos.get();
        if (now - last >= windowNanos && lastRefreshNanos.compareAndSet(last, now)) {
            // Exactly one thread wins the CAS and pays for the refresh; the rest read the
            // previous snapshot for a few more microseconds, which is harmless.
            refresh();
        }
        return recent;
    }

    private synchronized void refresh() {
        intervalRecycle = recorder.getIntervalHistogram(intervalRecycle);
        cumulative.add(intervalRecycle);
        recent = Snapshot.of(intervalRecycle);
    }

    /** Percentiles over every sample recorded since construction, for end-of-run reporting. */
    public synchronized Snapshot overall() {
        intervalRecycle = recorder.getIntervalHistogram(intervalRecycle);
        cumulative.add(intervalRecycle);
        recent = Snapshot.of(intervalRecycle);
        return Snapshot.of(cumulative);
    }

    /** An immutable read of a latency distribution. */
    public record Snapshot(long count, long minNanos, long p50Nanos, long p95Nanos,
                           long p99Nanos, long p999Nanos, long maxNanos) {

        public static final Snapshot EMPTY = new Snapshot(0, 0, 0, 0, 0, 0, 0);

        static Snapshot of(Histogram h) {
            if (h.getTotalCount() == 0) {
                return EMPTY;
            }
            return new Snapshot(
                    h.getTotalCount(),
                    micros(h.getMinValue()),
                    micros(h.getValueAtPercentile(50.0)),
                    micros(h.getValueAtPercentile(95.0)),
                    micros(h.getValueAtPercentile(99.0)),
                    micros(h.getValueAtPercentile(99.9)),
                    micros(h.getMaxValue()));
        }

        private static long micros(long value) {
            return TimeUnit.MICROSECONDS.toNanos(value);
        }

        public boolean isEmpty() {
            return count == 0;
        }

        /** The percentile used as the service-time estimate when shedding on deadlines. */
        public long atPercentile(ShedPercentile percentile) {
            return switch (percentile) {
                case P50 -> p50Nanos;
                case P95 -> p95Nanos;
                case P99 -> p99Nanos;
            };
        }
    }

    /** Which percentile the admission controller should treat as "how long this call will take". */
    public enum ShedPercentile { P50, P95, P99 }
}
