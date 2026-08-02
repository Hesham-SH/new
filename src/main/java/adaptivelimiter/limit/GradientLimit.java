package adaptivelimiter.limit;

import java.util.function.LongSupplier;

/**
 * A latency-gradient controller: it steers on <em>queueing delay</em> rather than on failures.
 *
 * <p>The idea comes from Little's Law. If a downstream serves requests in {@code rttNoLoad} when
 * unqueued, then observing a current round-trip of {@code rtt} means roughly
 * {@code rtt / rttNoLoad} of that time was spent waiting behind other work. The ratio
 *
 * <pre>gradient = rttNoLoad / rtt</pre>
 *
 * is therefore 1.0 when the downstream is idle and falls toward 0 as a queue forms. Multiplying the
 * limit by the gradient shrinks the window in proportion to the queue that is actually building,
 * so the controller backs off <em>before</em> requests start timing out — which is the whole
 * advantage over {@link AimdLimit}, whose only feedback signal is a drop that has already hurt a
 * caller.
 *
 * <p>Two details that matter more than they look:
 *
 * <ul>
 *   <li><b>{@code + sqrt(limit)} headroom.</b> A pure multiplicative rule has no way back up: at
 *       gradient 1.0 the limit is unchanged, so it can only ever shrink. The square-root term is a
 *       deliberate allowance for a small standing queue, and it is what lets the limit probe
 *       upward. It grows sublinearly so the queue cannot scale with the window.
 *   <li><b>Windowing on the mean RTT, not the minimum.</b> The minimum looks like the better
 *       choice — it is the observation least contaminated by queueing — and it is what the first
 *       version of this class used. Measurement showed why it is wrong here: the minimum of a
 *       sample from a heavy-tailed distribution is itself heavy-tailed and its expected value
 *       falls as the sample count rises, so it swings between windows for reasons that have
 *       nothing to do with load. Those swings manufacture spurious {@code gradient < 1} readings
 *       that cancel the probe term, and the limit stalls below the concurrency actually needed —
 *       shedding a quarter of all traffic at 60% utilisation. The window mean is a far more
 *       stable statistic and the controller behaves accordingly.
 * </ul>
 *
 * <p>{@code rttNoLoad} is a decaying minimum rather than an all-time one. An all-time minimum is a
 * trap: one unusually fast response early in the process pins the baseline forever, and every
 * later window looks congested by comparison. Letting it drift upward by a fixed percentage per
 * window means the controller re-learns the baseline if the downstream is genuinely, permanently
 * slower than it used to be.
 */
public final class GradientLimit implements LimitAlgorithm {

    /**
     * Per-window upward drift of the no-load baseline, so a stale fast sample cannot pin it
     * forever.
     *
     * <p>This constant sets how long the controller's memory is, and it is the most delicate
     * number in the class. Drift too slowly and a downstream that has become permanently slower is
     * judged against a baseline it can never meet again, so the limit is held down forever. Drift
     * too quickly and the baseline chases the very congestion it is supposed to detect: at 1% per
     * 100ms window — 10% per second, the first value used here — a sustained overload moved the
     * reference onto the congested latency within a few seconds, the gradient read 1.0, and the
     * controller sat happily at twice the downstream's capacity believing nothing was wrong.
     *
     * <p>0.05% per window is roughly 0.5% per second: fast enough to re-learn a genuine slowdown
     * over tens of seconds, slow enough that a burst of queueing cannot rewrite what "unloaded"
     * means.
     */
    private static final double RTT_NO_LOAD_DECAY = 1.0005;

    /** Floor on the gradient: never cut the limit by more than half in a single window. */
    private static final double MIN_GRADIENT = 0.5;

    private final int minLimit;
    private final int maxLimit;
    private final double smoothing;
    private final long windowNanos;
    private final int minWindowSamples;
    private final LongSupplier nanoClock;

    /**
     * The limit is carried as a double and only rounded on read.
     *
     * <p>Holding it as an int instead is a subtle trap that silently disables the controller: the
     * probe term is {@code smoothing * sqrt(limit)}, which at a limit of 5 with 0.2 smoothing is
     * an increase of 0.45 per window. Rounded back to an int every window that is exactly zero, so
     * the limit sticks at its starting value forever and never discovers the capacity above it.
     * Keeping the fractional part lets those increments accumulate across windows until they add
     * up to a whole permit.
     */
    private double limitEstimate;

    private volatile int limit;

    // Window accumulator; all access is guarded by the monitor of this object.
    private long windowStartNanos;
    private long windowRttSumNanos;
    private int windowSuccesses;
    private int windowSamples;
    private int windowMaxInflight;
    private boolean windowDropped;
    private long rttNoLoadNanos = Long.MAX_VALUE;

    public GradientLimit(int initialLimit, int minLimit, int maxLimit) {
        this(initialLimit, minLimit, maxLimit, 0.2, 100_000_000L, 5, System::nanoTime);
    }

    /**
     * @param smoothing        weight of each new estimate, in (0,1]; lower reacts slower but is
     *                         steadier under noisy samples
     * @param windowNanos      minimum time an aggregation window covers
     * @param minWindowSamples minimum samples before a window may close, so low traffic does not
     *                         produce updates from one or two unrepresentative requests
     */
    public GradientLimit(int initialLimit, int minLimit, int maxLimit, double smoothing,
                         long windowNanos, int minWindowSamples, LongSupplier nanoClock) {
        if (minLimit < 1 || maxLimit < minLimit) {
            throw new IllegalArgumentException("require 1 <= minLimit <= maxLimit");
        }
        if (smoothing <= 0.0 || smoothing > 1.0) {
            throw new IllegalArgumentException("smoothing must be in (0,1], got " + smoothing);
        }
        this.minLimit = minLimit;
        this.maxLimit = maxLimit;
        this.smoothing = smoothing;
        this.windowNanos = windowNanos;
        this.minWindowSamples = minWindowSamples;
        this.nanoClock = nanoClock;
        this.limitEstimate = clamp(initialLimit);
        this.limit = (int) Math.round(limitEstimate);
        this.windowStartNanos = nanoClock.getAsLong();
    }

    @Override
    public String name() {
        return "gradient";
    }

    @Override
    public int currentLimit() {
        return limit;
    }

    @Override
    public synchronized void onSample(long rttNanos, int inflight, boolean dropped) {
        windowSamples++;
        windowMaxInflight = Math.max(windowMaxInflight, inflight);
        if (dropped) {
            windowDropped = true;
        } else {
            windowRttSumNanos += rttNanos;
            windowSuccesses++;
        }

        long now = nanoClock.getAsLong();
        if (now - windowStartNanos < windowNanos || windowSamples < minWindowSamples) {
            return;
        }
        updateLimit();
        resetWindow(now);
    }

    private void updateLimit() {
        double current = limitEstimate;
        double estimate;

        if (windowDropped) {
            // A drop means the queue already overflowed somewhere; the gradient is too late to
            // help, so fall back to a multiplicative cut.
            estimate = current * MIN_GRADIENT;
        } else if (windowSuccesses == 0) {
            return; // No successful samples to learn from — hold the current limit.
        } else {
            long windowMeanRtt = windowRttSumNanos / windowSuccesses;
            updateNoLoadBaseline(windowMeanRtt);

            // Only treat this window as evidence about capacity if the traffic actually pushed
            // against the limit. Otherwise a quiet window would grant free headroom.
            if (windowMaxInflight * 2 < current) {
                return;
            }
            double gradient = Math.max(MIN_GRADIENT,
                    Math.min(1.0, (double) rttNoLoadNanos / windowMeanRtt));
            estimate = current * gradient + Math.sqrt(current);
        }

        limitEstimate = clamp(current * (1 - smoothing) + estimate * smoothing);
        limit = (int) Math.round(limitEstimate);
    }

    private void updateNoLoadBaseline(long windowMeanRtt) {
        if (rttNoLoadNanos == Long.MAX_VALUE || windowMeanRtt < rttNoLoadNanos) {
            rttNoLoadNanos = windowMeanRtt;
        } else {
            // Drift upward slowly, but never past what we just measured.
            rttNoLoadNanos = Math.min(windowMeanRtt, (long) (rttNoLoadNanos * RTT_NO_LOAD_DECAY));
        }
    }

    private void resetWindow(long now) {
        windowStartNanos = now;
        windowRttSumNanos = 0;
        windowSuccesses = 0;
        windowSamples = 0;
        windowMaxInflight = 0;
        windowDropped = false;
    }

    /** Exposed for tests and diagnostics: the current no-load baseline, or -1 if not yet learned. */
    public synchronized long rttNoLoadNanos() {
        return rttNoLoadNanos == Long.MAX_VALUE ? -1 : rttNoLoadNanos;
    }

    private double clamp(double candidate) {
        return Math.max(minLimit, Math.min(maxLimit, candidate));
    }
}
