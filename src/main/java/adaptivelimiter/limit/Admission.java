package adaptivelimiter.limit;

/** The result of asking for a slot: either a {@link Permit}, or the reason there isn't one. */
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
