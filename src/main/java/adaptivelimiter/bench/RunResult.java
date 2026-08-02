package adaptivelimiter.bench;

import adaptivelimiter.limit.LatencySampler;
import adaptivelimiter.limit.Outcome;
import java.util.List;
import java.util.Map;

/**
 * The measured result of running one strategy against one scenario.
 * @param maxArrivalLagMillis worst gap between an arrival's scheduled and actual time; a
 *     large value means the generator, not the system under test, was the bottleneck
 */
public record RunResult(
        String strategy,
        String scenario,
        long offered,
        Map<Outcome, Long> outcomes,
        double durationSeconds,
        LatencySampler.Snapshot answeredLatency,
        List<LimitSample> limitOverTime,
        long maxArrivalLagMillis) {

    public long count(Outcome outcome) {
        return outcomes.getOrDefault(outcome, 0L);
    }

    /** Requests admitted and answered, whether or not the answer arrived in time. */
    public long answered() {
        return count(Outcome.SUCCESS) + count(Outcome.LATE)
                + count(Outcome.TIMEOUT) + count(Outcome.DOWNSTREAM_ERROR);
    }

    public long shed() {
        return count(Outcome.SHED_LIMIT) + count(Outcome.SHED_DEADLINE);
    }

    /** Offered load actually generated, in requests/second. */
    public double offeredRps() {
        return offered / durationSeconds;
    }

    /**
     * The only throughput number that matters: correct answers delivered before their deadline,
     * per second.
     */
    public double goodputRps() {
        return count(Outcome.SUCCESS) / durationSeconds;
    }

    /** Fraction of offered requests refused without being attempted. */
    public double shedRate() {
        return offered == 0 ? 0 : (double) shed() / offered;
    }

    /**
     * Fraction of offered requests that consumed downstream capacity and produced nothing useful:
     * answers that arrived too late, timeouts, and errors.
     */
    public double wastedWorkRate() {
        long wasted = count(Outcome.LATE) + count(Outcome.TIMEOUT) + count(Outcome.DOWNSTREAM_ERROR);
        return offered == 0 ? 0 : (double) wasted / offered;
    }

    public double p50Millis() {
        return answeredLatency.p50Nanos() / 1_000_000.0;
    }

    public double p99Millis() {
        return answeredLatency.p99Nanos() / 1_000_000.0;
    }

    public double p999Millis() {
        return answeredLatency.p999Nanos() / 1_000_000.0;
    }

    public int minLimit() {
        return limitOverTime.stream().mapToInt(LimitSample::limit).min().orElse(0);
    }

    public int maxLimit() {
        return limitOverTime.stream().mapToInt(LimitSample::limit).max().orElse(0);
    }
}
