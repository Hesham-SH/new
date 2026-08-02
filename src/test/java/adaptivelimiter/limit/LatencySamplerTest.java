package adaptivelimiter.limit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import adaptivelimiter.limit.LatencySampler.ShedPercentile;
import adaptivelimiter.limit.LatencySampler.Snapshot;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LatencySamplerTest {

    private static final long WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    /** HdrHistogram at 3 significant digits; percentiles land within ~0.1% of the true value. */
    private static final long TOLERANCE_NANOS = TimeUnit.MICROSECONDS.toNanos(200);

    private final MutableClock clock = new MutableClock();
    private final LatencySampler sampler = new LatencySampler(WINDOW_NANOS, clock);

    private static long millis(long value) {
        return TimeUnit.MILLISECONDS.toNanos(value);
    }

    @Test
    @DisplayName("reports empty before anything is recorded")
    void emptyBeforeAnySamples() {
        Snapshot snapshot = sampler.recent();

        assertThat(snapshot.isEmpty()).isTrue();
        assertThat(snapshot.count()).isZero();
        assertThat(snapshot.p99Nanos()).isZero();
    }

    @Test
    @DisplayName("computes percentiles over everything recorded")
    void computesOverallPercentiles() {
        for (int i = 1; i <= 100; i++) {
            sampler.record(millis(i));
        }

        Snapshot snapshot = sampler.overall();

        assertThat(snapshot.count()).isEqualTo(100);
        assertThat(snapshot.minNanos()).isCloseTo(millis(1), within(TOLERANCE_NANOS));
        assertThat(snapshot.p50Nanos()).isCloseTo(millis(50), within(TOLERANCE_NANOS));
        assertThat(snapshot.p99Nanos()).isCloseTo(millis(99), within(TOLERANCE_NANOS));
        assertThat(snapshot.maxNanos()).isCloseTo(millis(100), within(TOLERANCE_NANOS));
    }

    @Test
    @DisplayName("holds the previous snapshot until the window elapses")
    void doesNotRefreshBeforeWindowElapses() {
        sampler.record(millis(50));

        // The admission path must not pay for a percentile computation per request, so the
        // snapshot is only recomputed on a window boundary.
        assertThat(sampler.recent().isEmpty()).isTrue();

        clock.advance(java.time.Duration.ofNanos(WINDOW_NANOS));

        assertThat(sampler.recent().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("each window reports only its own samples")
    void windowsDoNotAccumulate() {
        sampler.record(millis(10));
        clock.advance(java.time.Duration.ofNanos(WINDOW_NANOS));
        assertThat(sampler.recent().count()).isEqualTo(1);

        sampler.record(millis(20));
        sampler.record(millis(30));
        clock.advance(java.time.Duration.ofNanos(WINDOW_NANOS));

        Snapshot second = sampler.recent();
        assertThat(second.count()).isEqualTo(2);
        assertThat(second.minNanos()).isCloseTo(millis(20), within(TOLERANCE_NANOS));
    }

    @Test
    @DisplayName("overall keeps accumulating across windows")
    void overallSpansEveryWindow() {
        sampler.record(millis(10));
        clock.advance(java.time.Duration.ofNanos(WINDOW_NANOS));
        sampler.recent();
        sampler.record(millis(20));

        assertThat(sampler.overall().count()).isEqualTo(2);
    }

    @Test
    @DisplayName("ignores negative durations rather than corrupting the histogram")
    void ignoresNegativeSamples() {
        sampler.record(-1);
        clock.advance(java.time.Duration.ofNanos(WINDOW_NANOS));

        assertThat(sampler.recent().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("selects the configured shed percentile")
    void selectsShedPercentile() {
        for (int i = 1; i <= 100; i++) {
            sampler.record(millis(i));
        }
        Snapshot snapshot = sampler.overall();

        assertThat(snapshot.atPercentile(ShedPercentile.P50))
                .isCloseTo(millis(50), within(TOLERANCE_NANOS));
        assertThat(snapshot.atPercentile(ShedPercentile.P95))
                .isCloseTo(millis(95), within(TOLERANCE_NANOS));
        assertThat(snapshot.atPercentile(ShedPercentile.P99))
                .isCloseTo(millis(99), within(TOLERANCE_NANOS));
    }

    @Test
    @DisplayName("loses no samples when recorded concurrently")
    void recordsConcurrentlyWithoutLoss() throws Exception {
        int threads = 8;
        int perThread = 2000;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger failures = new AtomicInteger();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            sampler.record(millis(5));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failures.incrementAndGet();
                    }
                });
            }
            start.countDown();
        }

        assertThat(failures.get()).isZero();
        assertThat(sampler.overall().count()).isEqualTo((long) threads * perThread);
    }
}
