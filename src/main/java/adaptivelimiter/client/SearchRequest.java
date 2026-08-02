package adaptivelimiter.client;

/**
 * One flight-search call, carrying the deadline it must finish by.
 *
 * <p>The deadline is absolute rather than a duration because that is what makes it composable
 * across a call chain. A budget expressed as "500ms" restarts at every hop, so a request crossing
 * four services can legitimately take two seconds while every hop believes it honoured its
 * timeout. An absolute deadline propagated from the edge shrinks as it travels, which is what lets
 * a downstream hop notice there is no time left and refuse the work instead of starting it.
 *
 * @param id            monotonic identifier, useful when correlating benchmark output
 * @param route         the search being performed, e.g. {@code CAI-DXB}
 * @param deadlineNanos absolute {@link System#nanoTime()} value by which the caller needs an answer
 */
public record SearchRequest(long id, String route, long deadlineNanos) {

    public long remainingBudgetNanos(long nowNanos) {
        return deadlineNanos - nowNanos;
    }
}
