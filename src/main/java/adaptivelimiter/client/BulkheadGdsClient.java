package adaptivelimiter.client;

import adaptivelimiter.downstream.DownstreamResponse;
import adaptivelimiter.downstream.SimulatedDownstream;
import adaptivelimiter.limit.Outcome;
import org.eclipse.microprofile.faulttolerance.exceptions.BulkheadException;

/**
 * Baseline two: the same downstream behind SmallRye {@link BulkheadGuard}.
 *
 * <p>Calls go through the injected CDI bean rather than a direct object reference — the fault
 * tolerance interceptor only applies to a proxied invocation, so calling the guard's method
 * in-process would silently bypass the very annotation being measured.
 */
public final class BulkheadGdsClient implements GdsClient {

    private final BulkheadGuard guard;
    private final SimulatedDownstream downstream;
    private final long requestTimeoutNanos;

    public BulkheadGdsClient(BulkheadGuard guard, SimulatedDownstream downstream,
                             long requestTimeoutNanos) {
        this.guard = guard;
        this.downstream = downstream;
        this.requestTimeoutNanos = requestTimeoutNanos;
    }

    @Override
    public String strategy() {
        return "@Bulkhead(" + BulkheadGuard.MAX_CONCURRENT + ")";
    }

    @Override
    public int currentLimit() {
        return BulkheadGuard.MAX_CONCURRENT;
    }

    @Override
    public int inflight() {
        // SmallRye keeps the bulkhead's occupancy inside the interceptor; there is no public
        // handle on it, so the series shows the downstream's own concurrency for this strategy.
        return -1;
    }

    @Override
    public CallResult call(SearchRequest request) {
        long start = System.nanoTime();
        try {
            DownstreamResponse response = guard.call(downstream, requestTimeoutNanos);
            long completedAt = System.nanoTime();
            return new CallResult(
                    GdsClient.classify(response, completedAt, request.deadlineNanos()),
                    completedAt - start);
        } catch (BulkheadException e) {
            // Rejected because the bulkhead was full. Fast and cheap, but blind: the decision was
            // made on a count alone, with no view of the deadline this request was carrying or of
            // how slow the downstream had become.
            return new CallResult(Outcome.SHED_LIMIT, System.nanoTime() - start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CallResult(Outcome.DOWNSTREAM_ERROR, System.nanoTime() - start);
        }
    }
}
