package adaptivelimiter.client;

import adaptivelimiter.downstream.DownstreamResponse;
import adaptivelimiter.downstream.SimulatedDownstream;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.faulttolerance.Bulkhead;

/**
 * The off-the-shelf answer: MicroProfile / SmallRye {@code @Bulkhead}.
 *
 * <p>This is what most teams reach for, and for good reason — it is one annotation, it is already
 * on the classpath in a Quarkus service, and it does genuinely prevent a slow dependency from
 * consuming every thread in the process. The comparison in this project is not an argument that it
 * is wrong. It is an argument about where its limits are.
 *
 * <p>Two of those limits are visible right here in the source. {@link #MAX_CONCURRENT} has to be a
 * compile-time constant, so the value can never respond to what the downstream is doing — changing
 * it means a rebuild and a redeploy. And the annotation sees only a count of in-flight calls; it
 * has no access to latency, so it cannot distinguish a downstream that is healthy at 40 concurrent
 * requests from the same downstream after its capacity has quartered. Both look like "40 in
 * flight, under the limit, let it through".
 *
 * <p>Applied to a synchronous method, {@code @Bulkhead} rejects immediately when full rather than
 * queueing — which is the better behaviour of the two baselines here, and worth noting.
 */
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
