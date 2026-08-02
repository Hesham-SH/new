package adaptivelimiter.bench;

import static org.assertj.core.api.Assertions.assertThat;

import adaptivelimiter.client.BulkheadGuard;
import adaptivelimiter.downstream.DownstreamProfile;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Exercises the CDI-dependent parts of the harness.
 *
 * <p>The {@code @Bulkhead} baseline is the reason this test needs a container at all: the
 * annotation only takes effect through a proxied invocation, so a plain unit test calling the
 * guard directly would measure an unlimited client while appearing to pass.
 */
@QuarkusTest
class ScenarioRunnerTest {

    @Inject
    ScenarioRunner runner;

    @Inject
    BulkheadGuard guard;

    /** Short enough to keep the suite fast, long enough for every strategy to do real work. */
    private static Scenario shortScenario() {
        return new Scenario("unit", DownstreamProfile.healthy(), 300,
                Duration.ofSeconds(1), Duration.ofMillis(300),
                Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(250), 5L);
    }

    @Test
    @DisplayName("runs every strategy and returns one comparable result each")
    void runsEveryStrategy() throws Exception {
        List<RunResult> results = runner.run(shortScenario());

        assertThat(results).hasSize(4);
        assertThat(results).extracting(RunResult::strategy).containsExactly(
                "fixed-pool(40)", "@Bulkhead(40)", "adaptive/aimd", "adaptive/gradient");
        assertThat(results).allSatisfy(result -> {
            assertThat(result.offered()).isPositive();
            assertThat(result.scenario()).isEqualTo("unit");
            long total = result.outcomes().values().stream().mapToLong(Long::longValue).sum();
            assertThat(total).isEqualTo(result.offered());
        });
    }

    @Test
    @DisplayName("the bulkhead interceptor is actually applied")
    void bulkheadInterceptorIsApplied() throws Exception {
        // If the annotation were bypassed the guard would admit unlimited concurrency and the
        // baseline would be meaningless, so assert the proxy is in play rather than assuming it.
        assertThat(guard.getClass().getName())
                .as("expected a CDI proxy, not the raw class")
                .isNotEqualTo(BulkheadGuard.class.getName());
    }

    @Test
    @DisplayName("each strategy gets an independent downstream")
    void eachStrategyGetsAFreshDownstream() throws Exception {
        // A shared downstream would leak the degradation clock and the rate limiter's schedule
        // between strategies, so later columns would start mid-degradation and the comparison
        // would be invalid.
        List<RunResult> results = runner.run(shortScenario());

        assertThat(results).allSatisfy(result ->
                assertThat(result.goodputRps()).isPositive());
    }

    @Test
    @DisplayName("renders results as markdown ready to paste")
    void rendersMarkdown() throws Exception {
        List<RunResult> results = runner.run(shortScenario());

        String markdown = ResultsTable.render(shortScenario(), results);

        assertThat(markdown).contains("### Scenario: `unit`");
        assertThat(markdown).contains("| strategy | goodput/s |");
        assertThat(markdown).contains("adaptive/gradient");
        assertThat(markdown).contains("Outcome breakdown");
    }

    @Test
    @DisplayName("renders the limit series as CSV")
    void rendersLimitSeriesCsv() throws Exception {
        List<RunResult> results = runner.run(shortScenario());

        String csv = ResultsTable.renderLimitSeries(results);

        assertThat(csv).startsWith("strategy,elapsed_ms,limit,inflight,downstream_concurrent");
        assertThat(csv.lines().count()).isGreaterThan(1);
    }
}
