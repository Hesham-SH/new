package adaptivelimiter.client;

import adaptivelimiter.downstream.DownstreamResponse;
import adaptivelimiter.limit.Outcome;

/**
 * A client that calls the simulated GDS behind some concurrency-control strategy.
 *
 * <p>The three implementations differ only in how they decide whether to let a request through,
 * which is what makes them comparable: same downstream, same load, same measurement.
 */
public interface GdsClient extends AutoCloseable {

    /** Label used in benchmark output. */
    String strategy();

    CallResult call(SearchRequest request);

    @Override
    default void close() {
    }

    /**
     * The concurrency limit currently in force, for time-series output. Constant for the
     * baselines — which is precisely what the series is meant to show.
     */
    int currentLimit();

    /** Requests the client believes are in flight, or -1 if the strategy cannot tell. */
    default int inflight() {
        return -1;
    }

    /**
     * Maps a downstream reply to an outcome, treating an on-time answer and a late one as
     * different results.
     *
     * <p>A response that arrives after its deadline is not a success. The caller has already given
     * up on it, so the work was wasted even though nothing errored — counting it as a success is
     * how a system can report a 99% success rate while its users see timeouts.
     */
    static Outcome classify(DownstreamResponse response, long completedAtNanos, long deadlineNanos) {
        return switch (response.status()) {
            case OK -> completedAtNanos > deadlineNanos ? Outcome.LATE : Outcome.SUCCESS;
            case RATE_LIMITED -> Outcome.DOWNSTREAM_ERROR;
            case TIMEOUT -> Outcome.TIMEOUT;
        };
    }
}
