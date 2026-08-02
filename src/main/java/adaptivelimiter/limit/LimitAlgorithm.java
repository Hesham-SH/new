package adaptivelimiter.limit;

/**
 * A congestion-control policy that decides how many requests may be in flight to a downstream at
 * any moment.
 */
public interface LimitAlgorithm {

    /** Human-readable name, used in benchmark output. */
    String name();

    /** The number of requests currently permitted to be in flight. */
    int currentLimit();

    /**
     * Feeds one completed request back into the controller.
     * @param rttNanos wall-clock round-trip time of the request
     * @param inflight number of requests in flight at the moment this one completed, including
     *     it
     * @param dropped true if the request failed, timed out, or was rejected by the downstream
     *     —
     */
    void onSample(long rttNanos, int inflight, boolean dropped);
}
