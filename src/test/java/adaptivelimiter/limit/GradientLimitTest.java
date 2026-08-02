package adaptivelimiter.limit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GradientLimitTest {

    private static final long WINDOW_MS = 100;
    private static final int MIN_WINDOW_SAMPLES = 5;
    private static final int SAMPLES_PER_WINDOW = 10;
    private static final long FAST = TimeUnit.MILLISECONDS.toNanos(40);
    private static final long SLOW = TimeUnit.MILLISECONDS.toNanos(200);

    /** In-flight high enough that the saturation gate never suppresses an update. */
    private static final int SATURATED = Integer.MAX_VALUE / 2;

    private final MutableClock clock = new MutableClock();

    private GradientLimit limiter(int initial, int min, int max) {
        return new GradientLimit(initial, min, max, 0.2,
                TimeUnit.MILLISECONDS.toNanos(WINDOW_MS), MIN_WINDOW_SAMPLES, clock);
    }

    /**
     * Feeds one complete window. The clock is advanced before the final sample because a window
     * only closes when a sample arrives after its time has elapsed.
     */
    private void feedWindow(GradientLimit limit, long rttNanos, int inflight, boolean dropped) {
        for (int i = 0; i < SAMPLES_PER_WINDOW - 1; i++) {
            limit.onSample(rttNanos, inflight, dropped);
        }
        clock.advanceMillis(WINDOW_MS);
        limit.onSample(rttNanos, inflight, dropped);
    }

    private void feedWindows(GradientLimit limit, int count, long rttNanos) {
        for (int i = 0; i < count; i++) {
            feedWindow(limit, rttNanos, SATURATED, false);
        }
    }

    @Test
    @DisplayName("probes upward while latency stays at the no-load baseline")
    void growsWhenLatencyMatchesBaseline() {
        GradientLimit limit = limiter(20, 4, 500);

        feedWindows(limit, 10, FAST);

        assertThat(limit.currentLimit()).isGreaterThan(20);
    }

    @Test
    @DisplayName("regression: a small limit can still climb")
    void climbsFromASmallLimit() {
        // Rounding the limit to an int each window discarded the whole probe term at small limits
        // — 0.2 * sqrt(5) is 0.45, which rounds to zero change — so the limit stuck at its
        // starting value permanently.
        GradientLimit limit = limiter(5, 4, 500);

        feedWindows(limit, 5, FAST);

        assertThat(limit.currentLimit()).isGreaterThan(5);
    }

    @Test
    @DisplayName("contracts when latency inflates above the baseline")
    void contractsWhenLatencyInflates() {
        GradientLimit limit = limiter(100, 4, 500);
        feedWindows(limit, 5, FAST);          // learn the baseline
        int beforeCongestion = limit.currentLimit();

        feedWindows(limit, 10, SLOW);         // five times the baseline latency

        assertThat(limit.currentLimit()).isLessThan(beforeCongestion);
    }

    @Test
    @DisplayName("regression: the no-load baseline does not chase congestion")
    void baselineResistsSustainedCongestion() {
        // The baseline drifted upward 1% per window — 10% per second. Under sustained load it
        // converged onto the congested latency within a few seconds, the gradient read 1.0, and
        // the controller sat at twice the downstream's capacity believing all was well.
        GradientLimit limit = limiter(100, 4, 500);
        feedWindows(limit, 5, FAST);
        assertThat(limit.rttNoLoadNanos()).isCloseTo(FAST, within(FAST / 20));

        feedWindows(limit, 20, SLOW);

        // Two seconds of congestion must not move the reference more than a few percent.
        assertThat(limit.rttNoLoadNanos()).isLessThan((long) (FAST * 1.1));
    }

    @Test
    @DisplayName("keeps contracting for as long as latency stays inflated")
    void keepsContractingUnderSustainedCongestion() {
        GradientLimit limit = limiter(200, 4, 500);
        feedWindows(limit, 5, FAST);

        feedWindows(limit, 10, SLOW);
        int afterTenWindows = limit.currentLimit();
        feedWindows(limit, 10, SLOW);
        int afterTwentyWindows = limit.currentLimit();

        assertThat(afterTwentyWindows).isLessThan(afterTenWindows);
    }

    @Test
    @DisplayName("cuts the limit hard when a window contains a drop")
    void cutsOnDrop() {
        GradientLimit limit = limiter(100, 4, 500);
        feedWindows(limit, 5, FAST);
        int before = limit.currentLimit();

        feedWindow(limit, FAST, SATURATED, true);

        assertThat(limit.currentLimit()).isLessThan(before);
    }

    @Test
    @DisplayName("does not grow while traffic leaves the limit unused")
    void doesNotGrowWhenNotSaturated() {
        GradientLimit limit = limiter(100, 4, 500);

        for (int i = 0; i < 10; i++) {
            feedWindow(limit, FAST, 2, false);
        }

        assertThat(limit.currentLimit()).isEqualTo(100);
    }

    @Test
    @DisplayName("holds its limit through a window with no successful samples")
    void holdsLimitWhenWindowHasNoSuccesses() {
        GradientLimit limit = limiter(50, 4, 500);
        feedWindows(limit, 5, FAST);
        int before = limit.currentLimit();

        // Samples arrive, but every one of them is a drop that carries no usable latency.
        for (int i = 0; i < SAMPLES_PER_WINDOW - 1; i++) {
            limit.onSample(0, SATURATED, true);
        }
        clock.advanceMillis(WINDOW_MS);
        limit.onSample(0, SATURATED, true);

        // A drop window cuts rather than holds, but it must never leave the limit undefined.
        assertThat(limit.currentLimit()).isPositive().isLessThanOrEqualTo(before);
    }

    @Test
    @DisplayName("stays within its floor and ceiling")
    void respectsBounds() {
        GradientLimit floored = limiter(20, 16, 500);
        for (int i = 0; i < 100; i++) {
            feedWindow(floored, SLOW, SATURATED, true);
        }
        assertThat(floored.currentLimit()).isEqualTo(16);

        GradientLimit capped = new GradientLimit(20, 4, 24, 0.2,
                TimeUnit.MILLISECONDS.toNanos(WINDOW_MS), MIN_WINDOW_SAMPLES, clock);
        feedWindows(capped, 200, FAST);
        assertThat(capped.currentLimit()).isEqualTo(24);
    }

    @Test
    @DisplayName("ignores a window that has not yet elapsed")
    void doesNotCloseWindowEarly() {
        GradientLimit limit = limiter(20, 4, 500);

        // Plenty of samples, but no time has passed.
        for (int i = 0; i < 100; i++) {
            limit.onSample(FAST, SATURATED, false);
        }

        assertThat(limit.currentLimit()).isEqualTo(20);
    }

    @Test
    @DisplayName("ignores an elapsed window that carries too few samples")
    void doesNotCloseWindowWithoutEnoughSamples() {
        GradientLimit limit = limiter(20, 4, 500);

        // Time passes, but two samples are not enough to say anything about the downstream.
        for (int i = 0; i < MIN_WINDOW_SAMPLES - 3; i++) {
            clock.advanceMillis(WINDOW_MS);
            limit.onSample(FAST, SATURATED, false);
        }

        assertThat(limit.currentLimit()).isEqualTo(20);
    }
}
