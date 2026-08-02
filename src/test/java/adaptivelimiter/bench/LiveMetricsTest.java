package adaptivelimiter.bench;

import static org.assertj.core.api.Assertions.assertThat;

import adaptivelimiter.client.CallResult;
import adaptivelimiter.client.GdsClient;
import adaptivelimiter.client.SearchRequest;
import adaptivelimiter.limit.Outcome;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@QuarkusTest
class LiveMetricsTest {

    @Inject
    MeterRegistry registry;

    @Inject
    LiveMetrics liveMetrics;

    private record StubClient(int limit, int inflight) implements GdsClient {
        @Override
        public String strategy() {
            return "stub";
        }

        @Override
        public CallResult call(SearchRequest request) {
            return new CallResult(Outcome.SUCCESS, 0);
        }

        @Override
        public int currentLimit() {
            return limit;
        }

        @Override
        public int inflight() {
            return inflight;
        }
    }

    @AfterEach
    void unbind() {
        liveMetrics.unbind();
    }

    @Test
    @DisplayName("registers the limiter gauges at startup")
    void registersGauges() {
        assertThat(registry.find("limiter.limit").gauge()).isNotNull();
        assertThat(registry.find("limiter.inflight").gauge()).isNotNull();
    }

    @Test
    @DisplayName("reports the bound client's live state")
    void reportsBoundClientState() {
        liveMetrics.bind(new StubClient(37, 12));

        assertThat(gauge("limiter.limit").value()).isEqualTo(37.0);
        assertThat(gauge("limiter.inflight").value()).isEqualTo(12.0);
    }

    @Test
    @DisplayName("follows the client rather than caching a value")
    void followsTheClientLive() {
        // The gauge holds a reference and reads through it, so a limit that moves between scrapes
        // is reported accurately. A copied value would go stale exactly when things are moving.
        liveMetrics.bind(new StubClient(10, 1));
        assertThat(gauge("limiter.limit").value()).isEqualTo(10.0);

        liveMetrics.bind(new StubClient(90, 44));
        assertThat(gauge("limiter.limit").value()).isEqualTo(90.0);
    }

    @Test
    @DisplayName("reports NaN when no run is in progress")
    void reportsNaNWhenIdle() {
        // NaN rather than zero: zero is a real limit that would read as "the limiter is blocking
        // everything". Micrometer omits NaN samples from a scrape, which is the correct
        // representation of "no current value".
        liveMetrics.unbind();

        assertThat(gauge("limiter.limit").value()).isNaN();
        assertThat(gauge("limiter.inflight").value()).isNaN();
    }

    private Gauge gauge(String name) {
        Gauge gauge = registry.find(name).gauge();
        assertThat(gauge).as("gauge %s is not registered", name).isNotNull();
        return gauge;
    }
}
