package adaptivelimiter.client;

import adaptivelimiter.downstream.DownstreamResponse;
import adaptivelimiter.limit.Outcome;

/** A client that calls the simulated GDS behind some concurrency-control strategy. */
public interface GdsClient extends AutoCloseable {

    /** Label used in benchmark output. */
    String strategy();

    CallResult call(SearchRequest request);

    @Override
    default void close() {
    }

    /** The concurrency limit currently in force, for time-series output. */
    int currentLimit();

    /** Requests the client believes are in flight, or -1 if the strategy cannot tell. */
    default int inflight() {
        return -1;
    }

    /**
     * Maps a downstream reply to an outcome, treating an on-time answer and a late one as
     * different results.
     */
    static Outcome classify(DownstreamResponse response, long completedAtNanos, long deadlineNanos) {
        return switch (response.status()) {
            case OK -> completedAtNanos > deadlineNanos ? Outcome.LATE : Outcome.SUCCESS;
            case RATE_LIMITED -> Outcome.DOWNSTREAM_ERROR;
            case TIMEOUT -> Outcome.TIMEOUT;
        };
    }
}
