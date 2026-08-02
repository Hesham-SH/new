package adaptivelimiter.bench;

import static org.assertj.core.api.Assertions.assertThat;

import adaptivelimiter.client.AdaptiveGdsClient;
import adaptivelimiter.client.FixedSemaphoreGdsClient;
import adaptivelimiter.client.GdsClient;
import adaptivelimiter.downstream.DownstreamProfile;
import adaptivelimiter.downstream.SimulatedDownstream;
import adaptivelimiter.limit.AdmissionController;
import adaptivelimiter.limit.GradientLimit;
import adaptivelimiter.limit.Outcome;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LoadGeneratorTest {

    private static Scenario scenario(double rps, Duration duration, Duration warmup) {
        return new Scenario("unit", DownstreamProfile.healthy(), rps, duration, warmup,
                Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(250), 3L);
    }

    private static GdsClient fixedPool(SimulatedDownstream downstream) {
        return new FixedSemaphoreGdsClient(40, downstream,
                TimeUnit.SECONDS.toNanos(1), TimeUnit.MILLISECONDS.toNanos(250));
    }

    @Test
    @DisplayName("every offered request is accounted for by exactly one outcome")
    void everyRequestIsAccountedFor() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(DownstreamProfile.healthy());
        Scenario scenario = scenario(200, Duration.ofSeconds(1), Duration.ZERO);

        RunResult result = LoadGenerator.run(fixedPool(downstream), downstream, scenario);

        long totalOutcomes = result.outcomes().values().stream().mapToLong(Long::longValue).sum();
        assertThat(totalOutcomes)
                .as("outcome counts must sum to the offered load, or the numbers mean nothing")
                .isEqualTo(result.offered());
        assertThat(result.offered()).isPositive();
    }

    @Test
    @DisplayName("generates roughly the requested rate")
    void generatesRoughlyTheRequestedRate() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(DownstreamProfile.healthy());
        Scenario scenario = scenario(200, Duration.ofSeconds(2), Duration.ZERO);

        RunResult result = LoadGenerator.run(fixedPool(downstream), downstream, scenario);

        // Poisson arrivals and timer granularity make this approximate by nature; the assertion is
        // wide enough to survive a loaded CI box but tight enough to catch a broken arrival loop.
        assertThat(result.offeredRps()).isBetween(120.0, 280.0);
        assertThat(result.durationSeconds()).isBetween(1.5, 3.5);
    }

    @Test
    @DisplayName("warmup traffic is generated but excluded from the measurement")
    void warmupIsExcludedFromMeasurement() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(DownstreamProfile.healthy());
        Scenario scenario = scenario(200, Duration.ofSeconds(1), Duration.ofSeconds(1));

        RunResult result = LoadGenerator.run(fixedPool(downstream), downstream, scenario);

        // Two seconds of traffic is produced, one second of it measured. Counting the warmup would
        // charge the adaptive strategies for the cost of learning their limit.
        assertThat(result.offered()).isLessThan(350);
        assertThat(downstream.served()).isGreaterThan(result.offered());
    }

    @Test
    @DisplayName("a healthy downstream under light load produces near-total goodput")
    void healthyDownstreamProducesGoodput() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(DownstreamProfile.healthy());
        Scenario scenario = scenario(200, Duration.ofSeconds(2), Duration.ofMillis(500));

        RunResult result = LoadGenerator.run(fixedPool(downstream), downstream, scenario);

        assertThat(result.count(Outcome.SUCCESS)).isGreaterThan(result.offered() * 9 / 10);
        assertThat(result.shed()).isZero();
        assertThat(result.wastedWorkRate()).isLessThan(0.05);
    }

    @Test
    @DisplayName("records the limit as a time series")
    void recordsLimitTimeSeries() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(DownstreamProfile.healthy());
        AdmissionController controller =
                new AdmissionController(new GradientLimit(20, 4, 200));
        GdsClient client = new AdaptiveGdsClient(controller, downstream, TimeUnit.SECONDS.toNanos(1));
        Scenario scenario = scenario(200, Duration.ofSeconds(2), Duration.ZERO);

        RunResult result = LoadGenerator.run(client, downstream, scenario);

        assertThat(result.limitOverTime()).isNotEmpty();
        assertThat(result.limitOverTime()).allSatisfy(sample -> {
            assertThat(sample.limit()).isPositive();
            assertThat(sample.elapsedMillis()).isNotNegative();
        });
        assertThat(result.strategy()).isEqualTo("adaptive/gradient");
    }

    @Test
    @DisplayName("reports how far behind schedule the generator fell")
    void reportsArrivalLag() throws Exception {
        SimulatedDownstream downstream = new SimulatedDownstream(DownstreamProfile.healthy());
        Scenario scenario = scenario(200, Duration.ofSeconds(1), Duration.ZERO);

        RunResult result = LoadGenerator.run(fixedPool(downstream), downstream, scenario);

        // The value itself depends on the machine; what matters is that it is measured at all, so
        // a run where the generator was the bottleneck cannot be mistaken for a valid result.
        assertThat(result.maxArrivalLagMillis()).isNotNegative();
    }
}
