package adaptivelimiter.limit;

import adaptivelimiter.limit.LatencySampler.ShedPercentile;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * The gate in front of a downstream: decides whether a request is admitted, and feeds every
 * completed request back into the {@link LimitAlgorithm} that sets the bound.
 *
 * <p>There is no queue. A request that cannot be admitted right now is rejected right now, and
 * that is a deliberate design choice rather than a simplification. A bounded wait queue converts
 * an overload into latency instead of removing it: callers sit in the queue burning their timeout
 * budget, and by the time they reach the downstream a good fraction of them are already dead work
 * whose response nobody is waiting for. Rejecting immediately keeps the signal honest — the
 * caller learns instantly that it should retry elsewhere, shed its own load, or degrade — and it
 * keeps the RTT samples clean, because a queued wait would be indistinguishable from downstream
 * slowness in the very measurement the controller steers on.
 *
 * <h2>Deadline-aware shedding</h2>
 *
 * <p>The deadline check runs <em>before</em> the capacity check, and that ordering is the point.
 * Under overload the scarce resource is downstream slots, so the worst thing to do is spend one on
 * a request that will miss its deadline regardless — the caller has already given up, the response
 * is discarded, and a request that could have succeeded was turned away to make room for it. This
 * is the "dead work" failure mode that makes an overloaded system's goodput collapse to near zero
 * while it stays busy at 100%. Checking the deadline first means capacity is only ever spent on
 * work that can still be useful.
 */
public final class AdmissionController {

    private final LimitAlgorithm algorithm;
    private final LatencySampler sampler;
    private final ShedPercentile shedPercentile;
    private final LongSupplier nanoClock;
    private final AtomicInteger inflight = new AtomicInteger();

    public AdmissionController(LimitAlgorithm algorithm) {
        this(algorithm, new LatencySampler(), ShedPercentile.P95, System::nanoTime);
    }

    public AdmissionController(LimitAlgorithm algorithm, LatencySampler sampler,
                               ShedPercentile shedPercentile, LongSupplier nanoClock) {
        this.algorithm = algorithm;
        this.sampler = sampler;
        this.shedPercentile = shedPercentile;
        this.nanoClock = nanoClock;
    }

    /**
     * Requests a slot for work that must finish by {@code deadlineNanos}.
     *
     * @param deadlineNanos absolute deadline on the same clock as {@link #nanoTime()}
     * @return a granted admission holding a {@link Permit}, or a rejection carrying its reason
     */
    public Admission tryAcquire(long deadlineNanos) {
        long now = nanoTime();

        if (wouldMissDeadline(now, deadlineNanos)) {
            return Admission.rejected(Outcome.SHED_DEADLINE);
        }
        if (!claimSlot()) {
            return Admission.rejected(Outcome.SHED_LIMIT);
        }
        return Admission.granted(new Permit(this, now));
    }

    /** Acquires a slot for work with no deadline — used by baselines that ignore budgets. */
    public Admission tryAcquire() {
        return tryAcquire(Long.MAX_VALUE);
    }

    private boolean wouldMissDeadline(long now, long deadlineNanos) {
        if (deadlineNanos == Long.MAX_VALUE) {
            return false;
        }
        long remainingBudget = deadlineNanos - now;
        if (remainingBudget <= 0) {
            // Already expired. This needs no estimate and must be checked before the cold-start
            // escape below, or a controller that has not yet seen a single sample would happily
            // admit work whose deadline passed before it arrived.
            return true;
        }

        LatencySampler.Snapshot recent = sampler.recent();
        if (recent.isEmpty()) {
            // No measurements yet, so no basis to predict. Admitting is the right call: refusing
            // on an unknown estimate would deadlock a cold start, since only admitted requests
            // can produce the samples the estimate needs.
            return false;
        }
        return recent.atPercentile(shedPercentile) > remainingBudget;
    }

    /**
     * Takes an in-flight slot if one is available under the current limit.
     *
     * <p>CAS loop rather than a {@link java.util.concurrent.Semaphore} because the bound is not
     * fixed — it moves under us on every sample. Re-reading {@code currentLimit()} inside the loop
     * means a limit that has just shrunk takes effect on the very next admission, with no permits
     * to hand back or reissue.
     */
    private boolean claimSlot() {
        while (true) {
            int current = inflight.get();
            if (current >= algorithm.currentLimit()) {
                return false;
            }
            if (inflight.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    void release(long rttNanos, boolean dropped) {
        // Read in-flight before decrementing so the algorithm sees the concurrency this request
        // actually experienced, not the count after it left.
        int inflightAtCompletion = inflight.get();
        if (!dropped) {
            sampler.record(rttNanos);
        }
        algorithm.onSample(rttNanos, inflightAtCompletion, dropped);
        inflight.decrementAndGet();
    }

    /** Gives the slot back without recording a sample; see {@link Permit#ignore()}. */
    void releaseWithoutSample() {
        inflight.decrementAndGet();
    }

    /**
     * The clock this controller measures against.
     *
     * <p>Public so callers can timestamp against the same source. Mixing clocks between the
     * component that sets deadlines and the component that enforces them is a subtle way to get
     * shedding decisions that are wrong by a constant offset, and it makes tests that inject a
     * fake clock impossible to write.
     */
    public long nanoTime() {
        return nanoClock.getAsLong();
    }

    public int currentLimit() {
        return algorithm.currentLimit();
    }

    public int inflight() {
        return inflight.get();
    }

    public LatencySampler sampler() {
        return sampler;
    }

    public String algorithmName() {
        return algorithm.name();
    }
}
