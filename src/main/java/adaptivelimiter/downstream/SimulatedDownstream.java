package adaptivelimiter.downstream;

import java.time.Duration;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** A stand-in for a slow, rate-limited third-party API. */
public final class SimulatedDownstream {

    private final DownstreamProfile profile;
    private final LongSupplier nanoClock;
    private final long startNanos;
    private final AtomicInteger concurrent = new AtomicInteger();
    private final AtomicLong seedCounter;
    private final ThreadLocal<SplittableRandom> random;
    private final RateLimit rateLimit;

    private final AtomicLong served = new AtomicLong();
    private final AtomicLong rateLimited = new AtomicLong();

    public SimulatedDownstream(DownstreamProfile profile) {
        this(profile, System::nanoTime);
    }

    public SimulatedDownstream(DownstreamProfile profile, LongSupplier nanoClock) {
        this.profile = profile;
        this.nanoClock = nanoClock;
        this.startNanos = nanoClock.getAsLong();
        this.seedCounter = new AtomicLong(profile.seed());
        // Each calling thread gets its own generator derived from the profile seed: SplittableRandom
        // is not thread-safe, and sharing one behind a lock would serialise the callers we are
        // trying to run concurrently.
        this.random = ThreadLocal.withInitial(
                () -> new SplittableRandom(seedCounter.getAndIncrement()));
        this.rateLimit = profile.rateLimitRps() > 0
                ? new RateLimit(profile.rateLimitRps(), startNanos)
                : null;
    }

    /**
     * Issues one call, blocking the calling thread for the simulated service time.
     * @param timeoutNanos how long the caller is willing to wait before giving up
     */
    public DownstreamResponse call(long timeoutNanos) throws InterruptedException {
        long now = nanoClock.getAsLong();
        if (rateLimit != null && !rateLimit.tryAcquire(now)) {
            rateLimited.incrementAndGet();
            return new DownstreamResponse(DownstreamResponse.Status.RATE_LIMITED, 0L);
        }

        int concurrentNow = concurrent.incrementAndGet();
        try {
            long serviceNanos = serviceTimeNanos(concurrentNow, now);
            boolean timedOut = serviceNanos > timeoutNanos;

            // On timeout the caller stops waiting, but note the simulated server also stops
            // working here. A real server keeps burning capacity on a response nobody will read,
            // so this model is kinder to the client than reality — which makes any advantage the
            // adaptive limiter shows a conservative estimate rather than an inflated one.
            sleepNanos(Math.min(serviceNanos, timeoutNanos));

            if (timedOut) {
                return new DownstreamResponse(DownstreamResponse.Status.TIMEOUT, serviceNanos);
            }
            served.incrementAndGet();
            return new DownstreamResponse(DownstreamResponse.Status.OK, serviceNanos);
        } finally {
            concurrent.decrementAndGet();
        }
    }

    private long serviceTimeNanos(int concurrentNow, long now) {
        // Lognormal: median * exp(sigma * N(0,1)). Chosen over a normal distribution because
        // service times cannot be negative and real RPC latency has a long right tail.
        double base = profile.medianLatencyNanos()
                * Math.exp(profile.sigma() * random.get().nextGaussian());

        int capacity = effectiveCapacity(now);
        if (concurrentNow > capacity) {
            base *= Math.pow((double) concurrentNow / capacity, profile.cliffExponent());
        }
        return (long) base;
    }

    private int effectiveCapacity(long now) {
        Duration degradeAfter = profile.degradeAfter();
        if (degradeAfter == null || now - startNanos < degradeAfter.toNanos()) {
            return profile.capacity();
        }
        return Math.max(1, (int) (profile.capacity() * profile.degradeFactor()));
    }

    private static void sleepNanos(long nanos) throws InterruptedException {
        if (nanos > 0) {
            Thread.sleep(Duration.ofNanos(nanos));
        }
    }

    public int concurrent() {
        return concurrent.get();
    }

    public long served() {
        return served.get();
    }

    public long rateLimited() {
        return rateLimited.get();
    }

    public DownstreamProfile profile() {
        return profile;
    }

    /**
     * A virtual-scheduling rate limiter: instead of refilling a bucket it tracks the earliest time
     * the next request may proceed, which needs one atomic and no background timer.
     */
    private static final class RateLimit {

        /** Credit the bucket may bank while idle, expressed in requests. */
        private static final int BURST_REQUESTS = 50;

        private final long intervalNanos;
        private final long burstNanos;
        private final AtomicLong nextAllowedNanos;

        RateLimit(double rps, long startNanos) {
            this.intervalNanos = (long) (1_000_000_000L / rps);
            this.burstNanos = intervalNanos * BURST_REQUESTS;
            this.nextAllowedNanos = new AtomicLong(startNanos);
        }

        boolean tryAcquire(long now) {
            while (true) {
                long next = nextAllowedNanos.get();
                if (now < next - burstNanos) {
                    return false;
                }
                // Clamping to now - burstNanos caps how much credit an idle period can bank, so a
                // quiet minute cannot be cashed in as one unbounded burst.
                long candidate = Math.max(next, now - burstNanos) + intervalNanos;
                if (nextAllowedNanos.compareAndSet(next, candidate)) {
                    return true;
                }
            }
        }
    }
}
