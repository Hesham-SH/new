package adaptivelimiter.client;

/**
 * One flight-search call, carrying the deadline it must finish by.
 * @param id monotonic identifier, useful when correlating benchmark output
 * @param route the search being performed, e.g. {@code CAI-DXB}
 * @param deadlineNanos absolute {@link System#nanoTime()} value by which the caller needs an
 *     answer
 */
public record SearchRequest(long id, String route, long deadlineNanos) {

    public long remainingBudgetNanos(long nowNanos) {
        return deadlineNanos - nowNanos;
    }
}
