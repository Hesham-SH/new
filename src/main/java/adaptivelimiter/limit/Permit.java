package adaptivelimiter.limit;

import java.util.concurrent.atomic.AtomicBoolean;

/** A single acquired slot against the downstream. */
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

    /** Releases the slot without feeding the controller any signal at all. */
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
