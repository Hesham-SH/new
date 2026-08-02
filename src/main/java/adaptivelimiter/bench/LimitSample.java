package adaptivelimiter.bench;

/**
 * A periodic reading of the controller's state, so a run can be shown as a time series rather than
 * a single number.
 *
 * <p>Summary statistics hide the behaviour that matters most here. Two strategies can post the
 * same p99 while one held a steady limit and the other oscillated wildly between 1 and 200; only
 * the series distinguishes them, and the difference is the whole question of whether a controller
 * is stable or merely lucky on average.
 *
 * @param elapsedMillis        time since the measurement window opened
 * @param limit                the concurrency limit in force
 * @param inflight             requests the client had in flight
 * @param downstreamConcurrent requests the downstream was actually serving — diverges from
 *                             {@code inflight} whenever the client's view is stale
 */
public record LimitSample(long elapsedMillis, int limit, int inflight, int downstreamConcurrent) {
}
