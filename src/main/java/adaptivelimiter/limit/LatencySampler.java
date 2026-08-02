package adaptivelimiter.limit;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

/**
 * Records round-trip times and publishes rolling percentile snapshots.
 *
 * <p>Percentiles come from HdrHistogram rather than a sorted sample buffer for one reason that
 * matters at this scale: recording is lock-free and allocation-free, so the measurement itself
 * does not perturb the thing being measured. A naive {@code List<Long>} of every RTT would add
 * allocation and contention to the exact hot path whose tail latency we are trying to observe.
 *
 * <p>The read path is deliberately not a histogram query. {@link #recent()} returns a
 * pre-computed immutable {@link Snapshot} published through a volatile field, refreshed at most
 * once per window. Admission decisions consult this on every single request, so it has to be a
 * field read — computing a percentile per admission would cost more than the work being admitted.
 */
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

    /**
     * The most recent window's percentiles, refreshing first if the window has expired.
     *
     * <p>Cheap enough for the admission path: the common case is a volatile read plus one
     * timestamp comparison.
     */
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

    /**
     * Percentiles over every sample recorded since construction, for end-of-run reporting.
     *
     * <p>Note this folds in any samples still sitting in the current interval.
     */
    public synchronized Snapshot overall() {
        intervalRecycle = recorder.getIntervalHistogram(intervalRecycle);
        cumulative.add(intervalRecycle);
        recent = Snapshot.of(intervalRecycle);
        return Snapshot.of(cumulative);
    }

    /**
     * An immutable read of a latency distribution. All values are nanoseconds; {@code count == 0}
     * means nothing was recorded and every percentile is 0.
     */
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

    /**
     * Which percentile the admission controller should treat as "how long this call will take".
     *
     * <p>This is a genuine tradeoff, not a tuning detail. Estimating with p50 is optimistic — half
     * of all admitted calls take longer than the estimate, so requests get admitted that go on to
     * miss their deadline anyway, and the slot they consumed is wasted. Estimating with p99 is
     * conservative — almost every admitted call makes its deadline, but requests get shed that
     * would comfortably have succeeded. p95 is the default because wasting a downstream slot
     * during overload is more expensive than turning away a request that had little margin.
     */
    public enum ShedPercentile { P50, P95, P99 }
}
