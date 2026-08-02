package adaptivelimiter.bench;

import adaptivelimiter.limit.Outcome;
import java.util.List;
import java.util.Locale;

/**
 * Renders results as markdown, so a run's output can be pasted into the README unedited.
 *
 * <p>That is a deliberate constraint rather than a convenience. Numbers that have to be
 * transcribed by hand are numbers that can drift from what the code actually produces, and a
 * README claiming a speedup nobody can reproduce is worse than no README.
 */
public final class ResultsTable {

    private ResultsTable() {
    }

    public static String render(Scenario scenario, List<RunResult> results) {
        StringBuilder out = new StringBuilder();
        out.append("### Scenario: `").append(scenario.name()).append("`\n\n");
        out.append(describe(scenario)).append("\n\n");

        out.append("| strategy | goodput/s | p50 ms | p99 ms | p99.9 ms | shed % | wasted % | limit range |\n");
        out.append("|---|--:|--:|--:|--:|--:|--:|--:|\n");
        for (RunResult r : results) {
            out.append(String.format(Locale.ROOT,
                    "| `%s` | %.0f | %.0f | %.0f | %.0f | %.1f%% | %.1f%% | %d–%d |%n",
                    r.strategy(), r.goodputRps(), r.p50Millis(), r.p99Millis(), r.p999Millis(),
                    r.shedRate() * 100, r.wastedWorkRate() * 100, r.minLimit(), r.maxLimit()));
        }

        out.append("\n<details><summary>Outcome breakdown</summary>\n\n");
        out.append("| strategy | offered | success | late | timeout | error | shed (limit) | shed (deadline) |\n");
        out.append("|---|--:|--:|--:|--:|--:|--:|--:|\n");
        for (RunResult r : results) {
            out.append(String.format(Locale.ROOT,
                    "| `%s` | %d | %d | %d | %d | %d | %d | %d |%n",
                    r.strategy(), r.offered(),
                    r.count(Outcome.SUCCESS), r.count(Outcome.LATE), r.count(Outcome.TIMEOUT),
                    r.count(Outcome.DOWNSTREAM_ERROR),
                    r.count(Outcome.SHED_LIMIT), r.count(Outcome.SHED_DEADLINE)));
        }
        out.append("\n</details>\n");

        long worstLag = results.stream().mapToLong(RunResult::maxArrivalLagMillis).max().orElse(0);
        if (worstLag > 100) {
            out.append("\n> **Warning:** the load generator fell up to ").append(worstLag)
                    .append("ms behind schedule during this run, so it may have been the")
                    .append(" bottleneck rather than the strategy under test. Treat these numbers")
                    .append(" as indicative and re-run on a less contended machine.\n");
        }
        return out.toString();
    }

    private static String describe(Scenario s) {
        return String.format(Locale.ROOT,
                "Offered %.0f rps for %ds (after %ds warmup) against a downstream with capacity %d, "
                        + "%dms median latency%s. Deadline %dms, client timeout %dms.",
                s.targetRps(), s.duration().toSeconds(), s.warmup().toSeconds(),
                s.downstream().capacity(), s.downstream().medianLatency().toMillis(),
                s.downstream().degradeAfter() == null ? ""
                        : String.format(Locale.ROOT, ", losing %.0f%% of capacity at %ds",
                                (1 - s.downstream().degradeFactor()) * 100,
                                s.downstream().degradeAfter().toSeconds()),
                s.requestDeadline().toMillis(), s.requestTimeout().toMillis());
    }

    /** CSV of the limit time series, for plotting adaptation outside this project. */
    public static String renderLimitSeries(List<RunResult> results) {
        StringBuilder out = new StringBuilder("strategy,elapsed_ms,limit,inflight,downstream_concurrent\n");
        for (RunResult r : results) {
            for (LimitSample s : r.limitOverTime()) {
                out.append(String.format(Locale.ROOT, "%s,%d,%d,%d,%d%n",
                        r.strategy(), s.elapsedMillis(), s.limit(), s.inflight(),
                        s.downstreamConcurrent()));
            }
        }
        return out.toString();
    }
}
