package adaptivelimiter.bench;

import adaptivelimiter.client.GdsClient;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.function.ToIntFunction;

/** Publishes the running strategy's limit and in-flight count to {@code /q/metrics}. */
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
