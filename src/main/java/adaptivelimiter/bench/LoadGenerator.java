package adaptivelimiter.bench;

import adaptivelimiter.client.CallResult;
import adaptivelimiter.client.GdsClient;
import adaptivelimiter.client.SearchRequest;
import adaptivelimiter.downstream.SimulatedDownstream;
import adaptivelimiter.limit.LatencySampler;
import adaptivelimiter.limit.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Generates load against one strategy and measures what came back.
 *
 * <h2>Open model, and why it is the only honest choice here</h2>
 *
 * <p>Arrivals are scheduled from a fixed timetable — exponentially distributed inter-arrival times
 * at the target rate — and fire whether or not previous requests have completed. The obvious
 * alternative, a pool of N worker threads each looping "send, wait for reply, send again", is a
 * <em>closed</em> model, and it cannot measure what this project is about.
 *
 * <p>The reason is coordinated omission. In a closed model, a system that slows down
 * automatically receives less traffic, because every worker is stuck waiting instead of sending.
 * The offered load quietly drops to match whatever the system can handle, the queue never grows,
 * and the measured latency looks fine. That is not what happens in production: real users and
 * upstream services keep arriving at their own rate regardless of how the downstream feels, and it
 * is precisely that mismatch — arrivals continuing while service slows — that produces collapse.
 * A closed-loop generator would hide the exact failure this benchmark exists to demonstrate.
 *
 * <p>The cost of the open model is that the generator can itself fall behind, so
 * {@link RunResult#maxArrivalLagMillis()} records the worst gap between an arrival's scheduled and
 * actual time. If that number is large the run says more about the machine than about the strategy,
 * and it is reported rather than hidden.
 */
public final class LoadGenerator {

    private static final String[] ROUTES = {"CAI-DXB", "CAI-ATH", "DXB-LHR", "ATH-FCO", "AMM-CAI"};
    private static final Duration SAMPLE_INTERVAL = Duration.ofMillis(250);

    private LoadGenerator() {
    }

    public static RunResult run(GdsClient client, SimulatedDownstream downstream, Scenario scenario)
            throws InterruptedException {

        Map<Outcome, LongAdder> counts = new EnumMap<>(Outcome.class);
        for (Outcome outcome : Outcome.values()) {
            counts.put(outcome, new LongAdder());
        }
        // A window wide enough that it never rolls: we want the whole run, read once at the end.
        LatencySampler latency = new LatencySampler(Long.MAX_VALUE, System::nanoTime);
        LongAdder offered = new LongAdder();
        AtomicLong maxLagNanos = new AtomicLong();
        Queue<LimitSample> samples = new ConcurrentLinkedQueue<>();

        long start = System.nanoTime();
        long measureFrom = start + scenario.warmup().toNanos();
        long end = measureFrom + scenario.duration().toNanos();

        Thread sampler = startSampler(client, downstream, samples, measureFrom, end);

        SplittableRandom arrivals = new SplittableRandom(scenario.seed());
        double meanInterArrivalNanos = 1_000_000_000.0 / scenario.targetRps();
        long deadlineOffset = scenario.requestDeadline().toNanos();
        long requestId = 0;
        long scheduled = start;

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            while (true) {
                long now = System.nanoTime();
                if (scheduled > now) {
                    Thread.sleep(Duration.ofNanos(scheduled - now));
                    now = System.nanoTime();
                }
                if (now >= end) {
                    break;
                }
                recordLag(maxLagNanos, now - scheduled);

                // The deadline is anchored to the scheduled arrival, not to the moment the task
                // happens to start. Anchoring it to the actual start would silently hand extra
                // budget to a request the generator was late in issuing.
                long id = requestId++;
                SearchRequest request = new SearchRequest(
                        id, ROUTES[(int) (id % ROUTES.length)], scheduled + deadlineOffset);
                boolean measured = now >= measureFrom;

                workers.execute(() -> {
                    CallResult result = client.call(request);
                    if (!measured) {
                        return;
                    }
                    counts.get(result.outcome()).increment();
                    if (!result.outcome().isShed()) {
                        latency.record(result.latencyNanos());
                    }
                });
                if (measured) {
                    offered.increment();
                }

                scheduled += nextInterArrivalNanos(arrivals, meanInterArrivalNanos);
            }
        } // close() blocks until every submitted call has finished

        sampler.interrupt();
        sampler.join();

        double durationSeconds = (System.nanoTime() - measureFrom) / 1_000_000_000.0;
        return new RunResult(
                client.strategy(),
                scenario.name(),
                offered.sum(),
                toCounts(counts),
                durationSeconds,
                latency.overall(),
                List.copyOf(samples),
                maxLagNanos.get() / 1_000_000);
    }

    /**
     * Exponentially distributed gaps, i.e. a Poisson arrival process — the standard model for
     * independent callers. Evenly spaced arrivals would be a gentler, less realistic test: real
     * traffic clusters, and clustering is what fills queues.
     */
    private static long nextInterArrivalNanos(SplittableRandom random, double meanNanos) {
        double uniform = Math.max(random.nextDouble(), 1e-12);
        return (long) (-Math.log(uniform) * meanNanos);
    }

    private static void recordLag(AtomicLong maxLagNanos, long lagNanos) {
        maxLagNanos.accumulateAndGet(Math.max(lagNanos, 0), Math::max);
    }

    private static Thread startSampler(GdsClient client, SimulatedDownstream downstream,
                                       Queue<LimitSample> samples, long measureFrom, long end) {
        return Thread.ofVirtual().name("limit-sampler").start(() -> {
            try {
                while (System.nanoTime() < end) {
                    Thread.sleep(SAMPLE_INTERVAL);
                    long now = System.nanoTime();
                    if (now < measureFrom || now >= end) {
                        continue;
                    }
                    samples.add(new LimitSample(
                            (now - measureFrom) / 1_000_000,
                            client.currentLimit(),
                            client.inflight(),
                            downstream.concurrent()));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static Map<Outcome, Long> toCounts(Map<Outcome, LongAdder> counts) {
        Map<Outcome, Long> result = new EnumMap<>(Outcome.class);
        counts.forEach((outcome, adder) -> result.put(outcome, adder.sum()));
        return Map.copyOf(result);
    }
}
