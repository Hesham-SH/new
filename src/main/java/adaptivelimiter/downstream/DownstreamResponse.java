package adaptivelimiter.downstream;

/**
 * One reply from the simulated downstream.
 * @param status how the call ended
 * @param serviceNanos service time the downstream would have taken, even on a timeout
 */
public record DownstreamResponse(Status status, long serviceNanos) {

    public enum Status {
        /** Served normally. */
        OK,
        /** Refused by the rate limiter — the HTTP 429 case. */
        RATE_LIMITED,
        /** Still running when the caller gave up. */
        TIMEOUT
    }

    public boolean isOk() {
        return status == Status.OK;
    }
}
