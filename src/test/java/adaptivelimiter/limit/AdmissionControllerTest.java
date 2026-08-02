package adaptivelimiter.limit;

import static org.assertj.core.api.Assertions.assertThat;

import adaptivelimiter.limit.LatencySampler.ShedPercentile;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AdmissionControllerTest {

    private static final long WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private final MutableClock clock = new MutableClock();

    /** Captures what the controller feeds back, so release behaviour can be asserted directly. */
    private static final class RecordingLimit implements LimitAlgorithm {

        record Sample(long rttNanos, int inflight, boolean dropped) {
        }

        private final int limit;
        final List<Sample> samples = new CopyOnWriteArrayList<>();

        RecordingLimit(int limit) {
            this.limit = limit;
        }

        @Override
        public String name() {
            return "recording";
        }

        @Override
        public int currentLimit() {
            return limit;
        }

        @Override
        public void onSample(long rttNanos, int inflight, boolean dropped) {
            samples.add(new Sample(rttNanos, inflight, dropped));
        }
    }

    private AdmissionController controller(LimitAlgorithm algorithm, LatencySampler sampler) {
        return new AdmissionController(algorithm, sampler, ShedPercentile.P95, clock);
    }

    /** A sampler already holding a published snapshot of ~100ms responses. */
    private LatencySampler warmSampler() {
        LatencySampler sampler = new LatencySampler(WINDOW_NANOS, clock);
        for (int i = 0; i < 200; i++) {
            sampler.record(TimeUnit.MILLISECONDS.toNanos(100));
        }
        clock.advance(Duration.ofNanos(WINDOW_NANOS));
        sampler.recent(); // force the snapshot to publish
        return sampler;
    }

    @Test
    @DisplayName("admits up to the current limit and then sheds")
    void admitsUpToLimitThenSheds() {
        AdmissionController controller = controller(new FixedLimit(3), new LatencySampler());

        assertThat(controller.tryAcquire().isGranted()).isTrue();
        assertThat(controller.tryAcquire().isGranted()).isTrue();
        assertThat(controller.tryAcquire().isGranted()).isTrue();

        Admission fourth = controller.tryAcquire();
        assertThat(fourth.isGranted()).isFalse();
        assertThat(fourth.outcome()).isEqualTo(Outcome.SHED_LIMIT);
        assertThat(controller.inflight()).isEqualTo(3);
    }

    @Test
    @DisplayName("releasing a permit frees the slot")
    void releaseFreesSlot() {
        AdmissionController controller = controller(new FixedLimit(1), new LatencySampler());
        Admission first = controller.tryAcquire();
        assertThat(controller.tryAcquire().isGranted()).isFalse();

        first.permit().success();

        assertThat(controller.inflight()).isZero();
        assertThat(controller.tryAcquire().isGranted()).isTrue();
    }

    @Test
    @DisplayName("sheds work that cannot finish inside its remaining budget")
    void shedsWhenEstimatedServiceExceedsBudget() {
        AdmissionController controller = controller(new FixedLimit(10), warmSampler());

        // 20ms of budget against a p95 service time of ~100ms: this cannot make it.
        Admission admission = controller.tryAcquire(clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(20));

        assertThat(admission.isGranted()).isFalse();
        assertThat(admission.outcome()).isEqualTo(Outcome.SHED_DEADLINE);
        assertThat(controller.inflight()).isZero();
    }

    @Test
    @DisplayName("admits work with budget to spare")
    void admitsWhenBudgetIsSufficient() {
        AdmissionController controller = controller(new FixedLimit(10), warmSampler());

        Admission admission = controller.tryAcquire(clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(500));

        assertThat(admission.isGranted()).isTrue();
        assertThat(admission.outcome()).isEqualTo(Outcome.SUCCESS);
    }

    @Test
    @DisplayName("admits on a cold start rather than deadlocking on an unknown estimate")
    void admitsOnColdStart() {
        // With no samples there is no basis to predict service time, and only admitted requests
        // can produce samples — refusing here would mean never admitting anything.
        AdmissionController controller = controller(new FixedLimit(10), new LatencySampler(WINDOW_NANOS, clock));

        Admission admission = controller.tryAcquire(clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(1));

        assertThat(admission.isGranted()).isTrue();
    }

    @Test
    @DisplayName("sheds an already-expired deadline even before any samples exist")
    void shedsExpiredDeadlineOnColdStart() {
        AdmissionController controller = controller(new FixedLimit(10), new LatencySampler(WINDOW_NANOS, clock));

        Admission admission = controller.tryAcquire(clock.getAsLong() - 1);

        assertThat(admission.outcome()).isEqualTo(Outcome.SHED_DEADLINE);
    }

    @Test
    @DisplayName("checks the deadline before capacity, so doomed work never takes a slot")
    void deadlineIsCheckedBeforeCapacity() {
        // The ordering is the point of the whole component: when slots are scarce, the worst
        // thing to do is spend one on a request whose answer nobody is waiting for any more.
        AdmissionController controller = controller(new FixedLimit(1), warmSampler());
        controller.tryAcquire(); // fill the only slot

        Admission admission = controller.tryAcquire(clock.getAsLong() - 1);

        assertThat(admission.outcome())
                .as("expired work must be reported as a deadline shed, not a capacity shed")
                .isEqualTo(Outcome.SHED_DEADLINE);
    }

    @Test
    @DisplayName("never exceeds the limit under concurrent acquisition")
    void neverExceedsLimitUnderConcurrency() throws Exception {
        int limit = 8;
        AdmissionController controller = new AdmissionController(new FixedLimit(limit));
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger observedMax = new AtomicInteger();
        AtomicInteger granted = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int t = 0; t < 64; t++) {
                pool.execute(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < 500; i++) {
                        Admission admission = controller.tryAcquire();
                        if (!admission.isGranted()) {
                            continue;
                        }
                        granted.incrementAndGet();
                        int inside = concurrent.incrementAndGet();
                        observedMax.accumulateAndGet(inside, Math::max);
                        Thread.onSpinWait();
                        concurrent.decrementAndGet();
                        admission.permit().success();
                    }
                });
            }
            start.countDown();
        }

        assertThat(granted.get()).isPositive();
        assertThat(observedMax.get())
                .as("more requests were in flight than the limit permitted")
                .isLessThanOrEqualTo(limit);
        assertThat(controller.inflight()).isZero();
    }

    @Test
    @DisplayName("a successful permit feeds a positive sample")
    void successFeedsPositiveSample() {
        RecordingLimit algorithm = new RecordingLimit(4);
        AdmissionController controller = controller(algorithm, new LatencySampler(WINDOW_NANOS, clock));
        Admission admission = controller.tryAcquire();

        clock.advance(Duration.ofMillis(30));
        admission.permit().success();

        assertThat(algorithm.samples).hasSize(1);
        assertThat(algorithm.samples.getFirst().dropped()).isFalse();
        assertThat(algorithm.samples.getFirst().rttNanos())
                .isEqualTo(TimeUnit.MILLISECONDS.toNanos(30));
    }

    @Test
    @DisplayName("closing without an explicit outcome counts as a drop")
    void closeWithoutOutcomeCountsAsDrop() {
        // try-with-resources unwinding on an exception is exactly the case that reaches here, and
        // it is not a case where the request went well. Assuming success would push the limit up
        // during an outage.
        RecordingLimit algorithm = new RecordingLimit(4);
        AdmissionController controller = controller(algorithm, new LatencySampler(WINDOW_NANOS, clock));

        try (var permit = controller.tryAcquire().permit()) {
            assertThat(permit).isNotNull();
        }

        assertThat(algorithm.samples).hasSize(1);
        assertThat(algorithm.samples.getFirst().dropped()).isTrue();
        assertThat(controller.inflight()).isZero();
    }

    @Test
    @DisplayName("ignore() frees the slot without feeding the controller a signal")
    void ignoreFeedsNoSample() {
        // A 429 says the request rate is too high, which a concurrency limit cannot fix. Feeding
        // it in as a drop would shrink the window for a condition unrelated to queueing.
        RecordingLimit algorithm = new RecordingLimit(4);
        AdmissionController controller = controller(algorithm, new LatencySampler(WINDOW_NANOS, clock));
        Admission admission = controller.tryAcquire();

        admission.permit().ignore();

        assertThat(algorithm.samples).isEmpty();
        assertThat(controller.inflight()).isZero();
    }

    @Test
    @DisplayName("a permit releases exactly once however many times it is closed")
    void releaseIsIdempotent() {
        RecordingLimit algorithm = new RecordingLimit(4);
        AdmissionController controller = controller(algorithm, new LatencySampler(WINDOW_NANOS, clock));
        Permit permit = controller.tryAcquire().permit();

        permit.success();
        permit.close();
        permit.dropped();
        permit.ignore();

        assertThat(algorithm.samples).hasSize(1);
        assertThat(controller.inflight()).isZero();
    }

    @Test
    @DisplayName("reports the in-flight count including the request that is completing")
    void sampleIncludesCompletingRequest() {
        RecordingLimit algorithm = new RecordingLimit(8);
        AdmissionController controller = controller(algorithm, new LatencySampler(WINDOW_NANOS, clock));
        Admission first = controller.tryAcquire();
        controller.tryAcquire();
        controller.tryAcquire();

        first.permit().success();

        // The algorithm needs the concurrency the request actually experienced, not the count
        // left behind after it departed.
        assertThat(algorithm.samples.getFirst().inflight()).isEqualTo(3);
    }

    @Test
    @DisplayName("exposes the algorithm's limit and name")
    void exposesAlgorithmState() {
        AdmissionController controller = controller(new FixedLimit(7), new LatencySampler());

        assertThat(controller.currentLimit()).isEqualTo(7);
        assertThat(controller.algorithmName()).isEqualTo("fixed(7)");
    }
}
