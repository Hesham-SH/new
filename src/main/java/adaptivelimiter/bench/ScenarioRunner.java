package adaptivelimiter.bench;

import adaptivelimiter.client.AdaptiveGdsClient;
import adaptivelimiter.client.BulkheadGdsClient;
import adaptivelimiter.client.BulkheadGuard;
import adaptivelimiter.client.FixedSemaphoreGdsClient;
import adaptivelimiter.client.GdsClient;
import adaptivelimiter.downstream.SimulatedDownstream;
import adaptivelimiter.limit.AdmissionController;
import adaptivelimiter.limit.AimdLimit;
import adaptivelimiter.limit.GradientLimit;
import adaptivelimiter.limit.LatencySampler;
import adaptivelimiter.limit.LimitAlgorithm;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Runs every strategy against one scenario and collects the results.
 *
 * <p>Each strategy gets a freshly constructed {@link SimulatedDownstream}. Sharing one would leak
 * state between runs in two ways that both matter: the rate limiter's schedule would carry over,
 * and — more importantly — the degradation clock starts when the downstream is created, so a
 * shared instance would have the later strategies begin their run after capacity had already
 * dropped. Same profile, same seed, independent instance: that is what makes the columns
 * comparable.
 *
 * <p>Strategies run sequentially rather than in parallel for the same reason. Four load generators
 * competing for four cores would measure the benchmark's own contention, not the controllers'.
 */
@ApplicationScoped
public class ScenarioRunner {

    /**
     * Sized to the healthy downstream's capacity — the value a load test against a well-behaved
     * dependency would produce, and therefore the value that ends up in a config file.
     */
    private static final int TUNED_POOL_SIZE = 40;

    private static final int ADAPTIVE_INITIAL = 20;
    private static final int ADAPTIVE_MIN = 4;
    private static final int ADAPTIVE_MAX = 400;

    private final BulkheadGuard bulkheadGuard;
    private final LiveMetrics liveMetrics;

    @Inject
    public ScenarioRunner(BulkheadGuard bulkheadGuard, LiveMetrics liveMetrics) {
        this.bulkheadGuard = bulkheadGuard;
        this.liveMetrics = liveMetrics;
    }

    public List<RunResult> run(Scenario scenario) throws InterruptedException {
        List<RunResult> results = new ArrayList<>();
        for (Function<SimulatedDownstream, GdsClient> factory : strategies(scenario)) {
            SimulatedDownstream downstream = new SimulatedDownstream(scenario.downstream());
            try (GdsClient client = factory.apply(downstream)) {
                liveMetrics.bind(client);
                results.add(LoadGenerator.run(client, downstream, scenario));
            } finally {
                liveMetrics.unbind();
            }
        }
        return results;
    }

    private List<Function<SimulatedDownstream, GdsClient>> strategies(Scenario scenario) {
        long timeout = scenario.requestTimeout().toNanos();
        long queueWait = scenario.queueWait().toNanos();
        return List.of(
                downstream -> new FixedSemaphoreGdsClient(
                        TUNED_POOL_SIZE, downstream, timeout, queueWait),
                downstream -> new BulkheadGdsClient(bulkheadGuard, downstream, timeout),
                downstream -> adaptive(downstream, timeout,
                        new AimdLimit(ADAPTIVE_INITIAL, ADAPTIVE_MIN, ADAPTIVE_MAX)),
                downstream -> adaptive(downstream, timeout,
                        new GradientLimit(ADAPTIVE_INITIAL, ADAPTIVE_MIN, ADAPTIVE_MAX)));
    }

    private static GdsClient adaptive(SimulatedDownstream downstream, long timeoutNanos,
                                      LimitAlgorithm algorithm) {
        AdmissionController controller = new AdmissionController(
                algorithm, new LatencySampler(), LatencySampler.ShedPercentile.P95, System::nanoTime);
        return new AdaptiveGdsClient(controller, downstream, timeoutNanos);
    }
}
