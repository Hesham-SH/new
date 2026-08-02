package adaptivelimiter.limit;

/**
 * A constant limit that ignores all feedback — the control in the experiment.
 *
 * <p>This is what a connection pool size, a thread pool bound, or {@code @Bulkhead(value = N)}
 * gives you. It is correct only for the load and downstream capacity it was tuned against, which
 * is why it silently becomes wrong the moment either one changes.
 */
public final class FixedLimit implements LimitAlgorithm {

    private final int limit;

    public FixedLimit(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1, got " + limit);
        }
        this.limit = limit;
    }

    @Override
    public String name() {
        return "fixed(" + limit + ")";
    }

    @Override
    public int currentLimit() {
        return limit;
    }

    @Override
    public void onSample(long rttNanos, int inflight, boolean dropped) {
        // Deliberately empty: that is the whole point of the baseline.
    }
}
