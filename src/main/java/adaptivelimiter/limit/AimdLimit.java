package adaptivelimiter.limit;

/** Additive-increase / multiplicative-decrease, the congestion-control primitive from TCP Reno. */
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
