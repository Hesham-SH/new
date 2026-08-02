package adaptivelimiter.client;

import adaptivelimiter.downstream.DownstreamResponse;
import adaptivelimiter.downstream.SimulatedDownstream;
import adaptivelimiter.limit.Outcome;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Baseline one: a fixed pool with a bounded wait — what a connection pool or a sized thread pool
 * actually gives you.
 */
public final class FixedSemaphoreGdsClient implements GdsClient {

    private final Semaphore permits;
    private final int size;
    private final SimulatedDownstream downstream;
    private final long requestTimeoutNanos;
    private final long queueWaitNanos;

    public FixedSemaphoreGdsClient(int size, SimulatedDownstream downstream,
                                   long requestTimeoutNanos, long queueWaitNanos) {
        this.size = size;
        // Fair mode: without it a thread can be starved indefinitely under contention, which would
        // show up as tail latency caused by the benchmark rather than by the downstream.
        this.permits = new Semaphore(size, true);
        this.downstream = downstream;
        this.requestTimeoutNanos = requestTimeoutNanos;
        this.queueWaitNanos = queueWaitNanos;
    }

    @Override
    public String strategy() {
        return "fixed-pool(" + size + ")";
    }

    @Override
    public int currentLimit() {
        return size;
    }

    @Override
    public int inflight() {
        return size - permits.availablePermits();
    }

    @Override
    public CallResult call(SearchRequest request) {
        long start = System.nanoTime();
        boolean acquired = false;
        try {
            acquired = permits.tryAcquire(queueWaitNanos, TimeUnit.NANOSECONDS);
            if (!acquired) {
                return new CallResult(Outcome.SHED_LIMIT, System.nanoTime() - start);
            }

            // Note what is missing: no check of how much of the caller's budget the queue wait just
            // consumed. The request is sent regardless, even when there is no chance of answering
            // in time.
            DownstreamResponse response = downstream.call(requestTimeoutNanos);
            long completedAt = System.nanoTime();
            return new CallResult(
                    GdsClient.classify(response, completedAt, request.deadlineNanos()),
                    completedAt - start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CallResult(Outcome.DOWNSTREAM_ERROR, System.nanoTime() - start);
        } finally {
            if (acquired) {
                permits.release();
            }
        }
    }
}
