package adaptivelimiter.limit;

/**
 * The result of asking for a slot: either a {@link Permit}, or the reason there isn't one.
 *
 * <p>Modelled as a small value rather than {@code Optional<Permit>} so the rejection reason
 * survives. {@code Optional.empty()} would force the caller to guess why it was turned away, and
 * the distinction between "out of capacity" and "would have missed its deadline" is the most
 * useful signal this component produces.
 */
public record Admission(Outcome outcome, Permit permit) {

    static Admission granted(Permit permit) {
        return new Admission(Outcome.SUCCESS, permit);
    }

    static Admission rejected(Outcome reason) {
        return new Admission(reason, null);
    }

    public boolean isGranted() {
        return permit != null;
    }
}
