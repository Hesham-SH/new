package adaptivelimiter.limit;

/**
 * What happened to one request.
 *
 * <p>The two shed reasons are kept apart on purpose. {@link #SHED_LIMIT} means the controller had
 * no capacity to give; {@link #SHED_DEADLINE} means it had capacity but the request could not have
 * finished in time anyway. They look identical to the caller — both are a fast rejection — but
 * they mean opposite things operationally. A run dominated by {@code SHED_LIMIT} says the
 * downstream is the bottleneck; one dominated by {@code SHED_DEADLINE} says callers are arriving
 * with budgets too small for the service time, and no amount of extra downstream capacity will
 * fix it. Collapsing them into a generic "rejected" counter throws that diagnosis away.
 */
public enum Outcome {

    /** Admitted and completed successfully within its deadline. */
    SUCCESS,

    /** Admitted and completed successfully, but only after its deadline had passed. */
    LATE,

    /** Refused before acquiring a slot: no capacity available under the current limit. */
    SHED_LIMIT,

    /** Refused before acquiring a slot: the estimated service time exceeded the remaining budget. */
    SHED_DEADLINE,

    /** Admitted, but the call did not return before the client gave up. */
    TIMEOUT,

    /** Admitted, but the downstream returned an error (including rate-limit rejections). */
    DOWNSTREAM_ERROR;

    /** True for outcomes where a downstream slot was consumed. */
    public boolean consumedCapacity() {
        return this == SUCCESS || this == LATE || this == TIMEOUT || this == DOWNSTREAM_ERROR;
    }

    /** True only for work that was actually useful to the caller — the metric that matters. */
    public boolean isGoodput() {
        return this == SUCCESS;
    }

    public boolean isShed() {
        return this == SHED_LIMIT || this == SHED_DEADLINE;
    }
}
