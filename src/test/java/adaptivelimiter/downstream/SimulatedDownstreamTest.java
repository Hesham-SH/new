package adaptivelimiter.downstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SimulatedDownstreamTest {

    private static final long ONE_SECOND = TimeUnit.SECONDS.toNanos(1);

    /** Test clock; sigma is set to 0 throughout so service times are exactly the median. */
    private static final class FixedClock implements LongSupplier {
        private long nanos = 1_000_000_000L;

        void advance(Duration duration) {
            nanos += duration.toNanos();
        }

        @Override
        public long getAsLong() {
            return nanos;
        }
    }

    private static DownstreamProfile profile(int capacity, Duration median, double rateLimitRps,
                                             Duration degradeAfter, double degradeFactor) {
        return new DownstreamProfile("test", 1L, median, 0.0, capacity, 2.0,
                rateLimitRps, degradeAfter, degradeFactor);
    }

    /**
     * Runs two genuinely overlapping calls and returns the larger service time.
     *
     * <p>Overlap is established by waiting for the downstream to report the first call in flight
     * rather than by sleeping and hoping, so the second call is guaranteed to observe a
     * concurrency of two.
     */
    private static long maxServiceOfOverlappingPair(SimulatedDownstream downstream) throws Exception {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<DownstreamResponse> first = pool.submit(() -> downstream.call(ONE_SECOND));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (downstream.concurrent() < 1) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("first call never became visible in flight");
                }
                Thread.onSpinWait();
            }
            DownstreamResponse second = downstream.call(ONE_SECOND);
            return Math.max(first.get().serviceNanos(), second.serviceNanos());
        }
    }

    @Test
    @DisplayName("serves a call within capacity at the base service time")
    void servesWithinCapacity() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(
                profile(10, Duration.ofMillis(20), 0, null, 1.0));

        DownstreamResponse response = downstream.call(ONE_SECOND);

        assertThat(response.status()).isEqualTo(DownstreamResponse.Status.OK);
        assertThat(response.isOk()).isTrue();
        assertThat(response.serviceNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(20));
        assertThat(downstream.served()).isEqualTo(1);
        assertThat(downstream.concurrent()).isZero();
    }

    @Test
    @DisplayName("reports a timeout when service outlasts the caller's budget")
    void timesOutWhenServiceExceedsBudget() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(
                profile(10, Duration.ofMillis(200), 0, null, 1.0));

        DownstreamResponse response = downstream.call(TimeUnit.MILLISECONDS.toNanos(20));

        assertThat(response.status()).isEqualTo(DownstreamResponse.Status.TIMEOUT);
        // The reported service time is what it would have taken, which is the useful number: it
        // says how far past the budget the downstream actually was.
        assertThat(response.serviceNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(200));
        assertThat(downstream.served()).isZero();
    }

    @Test
    @DisplayName("service time inflates past the capacity cliff")
    void capacityCliffInflatesServiceTime() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(
                profile(1, Duration.ofMillis(50), 0, null, 1.0));

        long worst = maxServiceOfOverlappingPair(downstream);

        // Two concurrent against a capacity of one, with a quadratic exponent: 2^2 = 4x.
        assertThat(worst).isEqualTo(TimeUnit.MILLISECONDS.toNanos(200));
    }

    @Test
    @DisplayName("no inflation while concurrency stays within capacity")
    void noInflationWithinCapacity() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(
                profile(4, Duration.ofMillis(50), 0, null, 1.0));

        long worst = maxServiceOfOverlappingPair(downstream);

        assertThat(worst).isEqualTo(TimeUnit.MILLISECONDS.toNanos(50));
    }

    @Test
    @DisplayName("capacity drops once the degradation time is reached")
    void degradationReducesCapacity() throws Exception {
        FixedClock clock = new FixedClock();
        SimulatedDownstream downstream = new SimulatedDownstream(
                profile(4, Duration.ofMillis(50), 0, Duration.ofSeconds(10), 0.25), clock);

        assertThat(maxServiceOfOverlappingPair(downstream))
                .as("two concurrent calls sit inside the original capacity of four")
                .isEqualTo(TimeUnit.MILLISECONDS.toNanos(50));

        clock.advance(Duration.ofSeconds(11));

        // Capacity is now one, so the same two concurrent calls are over the cliff.
        assertThat(maxServiceOfOverlappingPair(downstream))
                .isEqualTo(TimeUnit.MILLISECONDS.toNanos(200));
    }

    @Test
    @DisplayName("the rate limiter admits a burst before it starts rejecting")
    void rateLimitAdmitsBurstThenRejects() throws Exception {
        // Without burst credit this degrades into a spacing limiter that rejects a large share of
        // legitimate traffic; the bucket must absorb a short run of back-to-back calls.
        FixedClock clock = new FixedClock();
        SimulatedDownstream downstream = new SimulatedDownstream(
                profile(100, Duration.ofMillis(1), 100, null, 1.0), clock);

        int accepted = 0;
        boolean sawRejection = false;
        for (int i = 0; i < 80; i++) {
            DownstreamResponse response = downstream.call(ONE_SECOND);
            if (response.status() == DownstreamResponse.Status.RATE_LIMITED) {
                sawRejection = true;
                break;
            }
            accepted++;
        }

        assertThat(accepted)
                .as("a burst of at least the bucket size must pass without rejection")
                .isGreaterThanOrEqualTo(50);
        assertThat(sawRejection)
                .as("the limiter must eventually reject once the burst credit is spent")
                .isTrue();
        assertThat(downstream.rateLimited()).isPositive();
    }

    @Test
    @DisplayName("an unlimited profile never rate-limits")
    void unlimitedProfileNeverRateLimits() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(
                profile(100, Duration.ofMillis(1), 0, null, 1.0));

        for (int i = 0; i < 200; i++) {
            assertThat(downstream.call(ONE_SECOND).isOk()).isTrue();
        }

        assertThat(downstream.rateLimited()).isZero();
    }

    @Test
    @DisplayName("rejects a profile that cannot describe a real service")
    void rejectsInvalidProfile() {
        assertThatThrownBy(() -> profile(0, Duration.ofMillis(1), 0, null, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile(4, Duration.ofMillis(1), 0, Duration.ofSeconds(1), 2.0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
