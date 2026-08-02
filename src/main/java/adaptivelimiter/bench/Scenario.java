package adaptivelimiter.bench;

import adaptivelimiter.downstream.DownstreamProfile;
import java.time.Duration;

/**
 * One experiment: a downstream, an offered load, and the deadline every request carries.
 *
 * @param name            label used in output
 * @param downstream      the dependency being called
 * @param targetRps       offered load in requests/second — offered, not achieved; the whole point
 *                        is to see what each strategy does when this exceeds what the downstream
 *                        can absorb
 * @param duration        measurement window
 * @param warmup          discarded prefix, long enough for adaptive strategies to find their
 *                        working limit and for the JIT to settle. Measuring during warmup would
 *                        penalise the adaptive strategies for the cost of learning, which is real
 *                        but is not what steady-state numbers are meant to show
 * @param requestDeadline how long a caller will wait before the answer is worthless
 * @param requestTimeout  how long a client waits before abandoning a call
 * @param queueWait       how long the fixed-pool baseline will queue for a permit
 * @param seed            seeds the arrival process
 */
public record Scenario(
        String name,
        DownstreamProfile downstream,
        double targetRps,
        Duration duration,
        Duration warmup,
        Duration requestDeadline,
        Duration requestTimeout,
        Duration queueWait,
        long seed) {

    /**
     * 600 rps against a downstream that saturates near 1000 — comfortably inside capacity.
     *
     * <p>Every strategy should look fine here, and that is the point of including it. A comparison
     * that only shows the adaptive limiter winning under stress is incomplete: the question a
     * reviewer should ask is what the extra machinery costs when nothing is wrong, and this
     * scenario is where that gets answered.
     */
    public static Scenario steady() {
        return new Scenario("steady", DownstreamProfile.healthy(), 600,
                Duration.ofSeconds(30), Duration.ofSeconds(5),
                Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(250), 7L);
    }

    /**
     * 1600 rps against the same ~1000 rps downstream: 60% more work than it can absorb, for the
     * entire run. This is where queueing strategies convert an overload into universal latency.
     */
    public static Scenario overload() {
        return new Scenario("overload", DownstreamProfile.healthy(), 1600,
                Duration.ofSeconds(30), Duration.ofSeconds(5),
                Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(250), 11L);
    }

    /**
     * 600 rps — well within capacity — until twenty seconds in, when the downstream quietly loses
     * three quarters of it and saturates at 250 rps instead of 1000.
     *
     * <p>The most realistic of the three and the one a fixed limit cannot survive: the pool size
     * that was correct at deploy time is now four times too large, nothing announced the change,
     * and the only evidence available to the client is that responses got slower.
     */
    public static Scenario capacityLoss() {
        return new Scenario("capacity-loss", DownstreamProfile.degradingMidRun(), 600,
                Duration.ofSeconds(40), Duration.ofSeconds(5),
                Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(250), 13L);
    }

    public static java.util.List<Scenario> all() {
        return java.util.List.of(steady(), overload(), capacityLoss());
    }

    public static Scenario byName(String name) {
        return all().stream()
                .filter(s -> s.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown scenario: " + name));
    }
}
