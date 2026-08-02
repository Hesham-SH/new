package adaptivelimiter.bench;

import adaptivelimiter.client.GdsClient;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.function.ToIntFunction;

/**
 * Publishes the running strategy's limit and in-flight count to {@code /q/metrics}.
 *
 * <p>Exists so adaptation can be watched live rather than only read off a summary afterwards.
 * Scraping {@code limiter_limit} while a scenario runs is the quickest way to see the difference
 * the project is about: a flat line for the baselines, and a curve that drops and recovers for the
 * adaptive strategies when the downstream loses capacity.
 *
 * <p>The gauges hold a reference to whichever client is currently running rather than a copied
 * value, because a gauge that is only updated when someone remembers to call a setter reports
 * stale numbers precisely when things are moving fastest.
 */
@ApplicationScoped
public class LiveMetrics {

    private volatile GdsClient active;

    @Inject
    public LiveMetrics(MeterRegistry registry) {
        Gauge.builder("limiter.limit", this, m -> m.read(GdsClient::currentLimit))
                .description("Concurrency limit currently in force")
                .register(registry);
        Gauge.builder("limiter.inflight", this, m -> m.read(GdsClient::inflight))
                .description("Requests in flight to the downstream")
                .register(registry);
    }

    public void bind(GdsClient client) {
        this.active = client;
    }

    public void unbind() {
        this.active = null;
    }

    private double read(ToIntFunction<GdsClient> reader) {
        GdsClient client = active;
        return client == null ? Double.NaN : reader.applyAsInt(client);
    }
}
