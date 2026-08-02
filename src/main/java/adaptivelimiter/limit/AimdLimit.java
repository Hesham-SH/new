package adaptivelimiter.limit;

/**
 * Additive-increase / multiplicative-decrease, the congestion-control primitive from TCP Reno.
 *
 * <p>The limit climbs by one permit per <em>round trip</em> and is cut by a constant factor on any
 * drop. The asymmetry is the point — probing for more capacity is cheap and reversible,
 * overshooting it is expensive, so you climb slowly and retreat fast.
 *
 * <p>"Per round trip" is carried by TCP's congestion-avoidance rule, {@code cwnd += 1/cwnd} per
 * acknowledgement: with {@code limit} responses arriving per round trip, the increments sum to
 * exactly one permit per round trip regardless of throughput. Incrementing by a whole permit per
 * sample instead — the obvious reading of "additive increase", and what this class did first — ties
 * the growth rate to request volume rather than to feedback latency. Measured at 1600 rps it grew
 * the limit by roughly 900 permits per second, blew through the downstream's capacity to a limit of
 * 283, and drove service time past the client timeout; the resulting mass of timeouts collapsed it
 * back to the floor, and it oscillated between the two extremes for the rest of the run.
 *
 * <p>Growth is gated on {@code inflight * 2 >= limit}: without that gate an idle client would
 * ratchet its limit to the maximum during quiet periods purely because nothing was failing, and
 * then dump that entire limit onto the downstream the moment traffic arrived. A limit is only
 * meaningful evidence of capacity if the traffic actually exercised it.
 *
 * <p>AIMD's weakness, which motivates {@link GradientLimit}, is that it only learns from drops.
 * By the time requests are failing the downstream is already saturated and callers have already
 * eaten the latency; AIMD cannot see the queue building ahead of that.
 */
public final class AimdLimit implements LimitAlgorithm {

    private static final double DEFAULT_BACKOFF_RATIO = 0.9;

    private final int minLimit;
    private final int maxLimit;
    private final double backoffRatio;

    /** Carried as a double so sub-permit increments accumulate instead of rounding away. */
    private double limitEstimate;

    private volatile int limit;

    public AimdLimit(int initialLimit, int minLimit, int maxLimit) {
        this(initialLimit, minLimit, maxLimit, DEFAULT_BACKOFF_RATIO);
    }

    public AimdLimit(int initialLimit, int minLimit, int maxLimit, double backoffRatio) {
        if (minLimit < 1 || maxLimit < minLimit) {
            throw new IllegalArgumentException("require 1 <= minLimit <= maxLimit");
        }
        if (backoffRatio <= 0.0 || backoffRatio >= 1.0) {
            throw new IllegalArgumentException("backoffRatio must be in (0,1), got " + backoffRatio);
        }
        this.minLimit = minLimit;
        this.maxLimit = maxLimit;
        this.backoffRatio = backoffRatio;
        this.limitEstimate = clamp(initialLimit);
        this.limit = (int) Math.round(limitEstimate);
    }

    @Override
    public String name() {
        return "aimd";
    }

    @Override
    public int currentLimit() {
        return limit;
    }

    @Override
    public synchronized void onSample(long rttNanos, int inflight, boolean dropped) {
        if (dropped) {
            limitEstimate = clamp(limitEstimate * backoffRatio);
        } else if (inflight * 2 >= limitEstimate) {
            limitEstimate = clamp(limitEstimate + 1.0 / limitEstimate);
        }
        limit = (int) Math.round(limitEstimate);
    }

    private double clamp(double candidate) {
        return Math.max(minLimit, Math.min(maxLimit, candidate));
    }
}
