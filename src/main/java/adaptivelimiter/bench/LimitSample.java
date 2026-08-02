package adaptivelimiter.bench;

/**
 * A periodic reading of the controller's state, so a run can be shown as a time series rather than
 * a single number.
 * @param elapsedMillis time since the measurement window opened
 * @param limit the concurrency limit in force
 * @param inflight requests the client had in flight
 * @param downstreamConcurrent requests the downstream was actually serving — diverges from
 */
public record LimitSample(long elapsedMillis, int limit, int inflight, int downstreamConcurrent) {
}
