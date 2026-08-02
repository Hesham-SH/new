package adaptivelimiter.downstream;

import java.time.Duration;

/**
 * The behaviour of a simulated third-party API.
 *
 * <p>Modelled on the GDS and airline APIs this project is a stand-in for: tens to hundreds of
 * milliseconds of base latency, a long right tail, a hard requests-per-second cap enforced with
 * HTTP 429, and a concurrency level past which the service does not refuse work but simply gets
 * slower — the failure mode that actually hurts, because nothing tells the client to stop.
 *
 * @param name              label used in benchmark output
 * @param seed              seeds the latency draws, so the distribution is reproducible run to run
 * @param medianLatency     median service time at zero queueing
 * @param sigma             lognormal shape parameter; larger means a longer tail
 * @param capacity          concurrent requests served without queueing delay
 * @param cliffExponent     how sharply latency grows past {@code capacity}; see
 *                          {@link SimulatedDownstream}
 * @param rateLimitRps      hard cap in requests/second, rejected with 429; {@code <= 0} disables
 * @param degradeAfter      when capacity drops mid-run; {@code null} means never
 * @param degradeFactor     multiplier applied to capacity after {@code degradeAfter}
 */
public record DownstreamProfile(
        String name,
        long seed,
        Duration medianLatency,
        double sigma,
        int capacity,
        double cliffExponent,
        double rateLimitRps,
        Duration degradeAfter,
        double degradeFactor) {

    public DownstreamProfile {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        if (sigma < 0) {
            throw new IllegalArgumentException("sigma must be >= 0");
        }
        if (degradeAfter != null && (degradeFactor <= 0 || degradeFactor > 1)) {
            throw new IllegalArgumentException("degradeFactor must be in (0,1]");
        }
    }

    /**
     * A healthy travel-search backend: 40ms median, moderate tail, comfortable with 40 concurrent
     * calls.
     *
     * <p>By Little's Law those two numbers set the interesting threshold: 40 concurrent requests
     * at 40ms each is 40 / 0.04 = <b>1000 rps</b> before queueing begins. Every scenario is
     * positioned relative to that figure.
     *
     * <p>The 1500 rps rate cap is deliberately set <em>above</em> it so that queueing, not the
     * rate limiter, is what binds. An earlier version capped at 400 rps and the mistake was
     * instructive: every strategy spent its time collecting 429s, the latency distribution was
     * dominated by instant rejections, and the benchmark measured the rate limiter rather than
     * anything about concurrency control. The cap is kept, rather than removed, because a real
     * GDS has one — but it has to sit where it does not mask the effect under study.
     */
    public static DownstreamProfile healthy() {
        return new DownstreamProfile("healthy", 42L, Duration.ofMillis(40), 0.35,
                40, 2.0, 1500, null, 1.0);
    }

    /**
     * The same backend, but at 20 seconds its usable capacity falls to a quarter — a neighbouring
     * tenant arrives, a cache is cleared, a node is lost. Nothing announces the change; the only
     * evidence available to a client is that responses got slower.
     */
    public static DownstreamProfile degradingMidRun() {
        return new DownstreamProfile("degrading", 42L, Duration.ofMillis(40), 0.35,
                40, 2.0, 1500, Duration.ofSeconds(20), 0.25);
    }

    public long medianLatencyNanos() {
        return medianLatency.toNanos();
    }
}
