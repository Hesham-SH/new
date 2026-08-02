package adaptivelimiter.limit;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A single acquired slot against the downstream. Released exactly once.
 *
 * <p>Closing without an explicit {@link #success()} or {@link #dropped()} is treated as a drop.
 * That default is chosen rather than the friendlier "assume success" because the path that reaches
 * it is an exception unwinding through a try-with-resources — precisely the case where the request
 * did <em>not</em> go well. Defaulting to success there would feed a fabricated healthy sample
 * into the controller during an outage and push the limit up while the downstream was failing,
 * which is the exact opposite of what a congestion controller must do.
 */
public final class Permit implements AutoCloseable {

    private final AdmissionController controller;
    private final long startNanos;
    private final AtomicBoolean released = new AtomicBoolean();

    Permit(AdmissionController controller, long startNanos) {
        this.controller = controller;
        this.startNanos = startNanos;
    }

    /** Reports a healthy response; its round-trip time becomes a positive sample. */
    public void success() {
        release(false);
    }

    /** Reports a timeout or overload failure — the signal to back off. */
    public void dropped() {
        release(true);
    }

    /**
     * Releases the slot without feeding the controller any signal at all.
     *
     * <p>For outcomes that say nothing about congestion. A rate-limit rejection is the motivating
     * case: HTTP 429 means "you are sending too many requests per second", which is a statement
     * about rate, not about queueing. Treating it as a drop makes a concurrency controller shrink
     * its window in response to a condition that a smaller window cannot fix — the requests keep
     * arriving at the same rate, so the rejections simply move from the server to the client while
     * goodput falls. Rate limits need a rate limiter; concurrency limits answer a different
     * question, and conflating the two makes both worse.
     */
    public void ignore() {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        controller.releaseWithoutSample();
    }

    /** Releases the slot as a drop if neither {@link #success()} nor {@link #dropped()} ran. */
    @Override
    public void close() {
        release(true);
    }

    private void release(boolean dropped) {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        controller.release(controller.nanoTime() - startNanos, dropped);
    }
}
