package adaptivelimiter.limit;

/**
 * A congestion-control policy that decides how many requests may be in flight to a downstream
 * at any moment.
 *
 * <p>The limit is not configured, it is <em>discovered</em>: every completed request feeds a
 * latency sample back into the algorithm, which raises the limit while the downstream looks
 * healthy and lowers it when latency inflates or requests are dropped. This is the same feedback
 * loop TCP uses for congestion windows, applied to an RPC client.
 *
 * <p>Implementations must be safe for concurrent {@link #onSample} calls, and {@link #currentLimit}
 * must be cheap — it is read on every admission decision.
 */
public interface LimitAlgorithm {

    /** Human-readable name, used in benchmark output. */
    String name();

    /** The number of requests currently permitted to be in flight. */
    int currentLimit();

    /**
     * Feeds one completed request back into the controller.
     *
     * @param rttNanos wall-clock round-trip time of the request
     * @param inflight number of requests in flight at the moment this one completed, including it
     * @param dropped  true if the request failed, timed out, or was rejected by the downstream —
     *                 the signal that the current limit is too high
     */
    void onSample(long rttNanos, int inflight, boolean dropped);
}
