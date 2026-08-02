package adaptivelimiter.client;

import adaptivelimiter.downstream.DownstreamResponse;
import adaptivelimiter.downstream.SimulatedDownstream;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.faulttolerance.Bulkhead;

/** The off-the-shelf answer: MicroProfile / SmallRye {@code @Bulkhead}. */
@ApplicationScoped
public class BulkheadGuard {

    /**
     * Sized to the healthy downstream's capacity, the value a load test against a well-behaved
     * dependency would produce.
     */
    public static final int MAX_CONCURRENT = 40;

    @Bulkhead(MAX_CONCURRENT)
    public DownstreamResponse call(SimulatedDownstream downstream, long timeoutNanos)
            throws InterruptedException {
        return downstream.call(timeoutNanos);
    }
}
