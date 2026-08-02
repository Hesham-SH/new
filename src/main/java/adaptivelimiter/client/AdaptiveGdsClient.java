package adaptivelimiter.client;

import adaptivelimiter.downstream.DownstreamResponse;
import adaptivelimiter.downstream.SimulatedDownstream;
import adaptivelimiter.limit.Admission;
import adaptivelimiter.limit.AdmissionController;
import adaptivelimiter.limit.Outcome;
import adaptivelimiter.limit.Permit;

/** The strategy under test: an adaptive concurrency limit plus deadline-aware shedding. */
public final class AdaptiveGdsClient implements GdsClient {

    private final AdmissionController controller;
    private final SimulatedDownstream downstream;
    private final long requestTimeoutNanos;

    public AdaptiveGdsClient(AdmissionController controller, SimulatedDownstream downstream,
                             long requestTimeoutNanos) {
        this.controller = controller;
        this.downstream = downstream;
        this.requestTimeoutNanos = requestTimeoutNanos;
    }

    @Override
    public String strategy() {
        return "adaptive/" + controller.algorithmName();
    }

    @Override
    public CallResult call(SearchRequest request) {
        long start = controller.nanoTime();

        Admission admission = controller.tryAcquire(request.deadlineNanos());
        if (!admission.isGranted()) {
            // Rejected before touching the downstream, so this costs the caller almost nothing —
            // which is the point: a fast no leaves them time to do something else.
            return new CallResult(admission.outcome(), controller.nanoTime() - start);
        }

        Permit permit = admission.permit();
        try {
            // Never wait past the deadline: time spent after it has expired is wasted by
            // definition, and holding the slot open would deny it to a request that could still
            // be served.
            long budget = Math.min(requestTimeoutNanos,
                    request.remainingBudgetNanos(controller.nanoTime()));
            DownstreamResponse response = downstream.call(budget);
            long completedAt = controller.nanoTime();

            Outcome outcome = GdsClient.classify(response, completedAt, request.deadlineNanos());
            switch (response.status()) {
                case OK -> permit.success();
                // A 429 is a statement about rate, not about queueing — see Permit.ignore().
                case RATE_LIMITED -> permit.ignore();
                case TIMEOUT -> permit.dropped();
            }
            return new CallResult(outcome, completedAt - start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            permit.dropped();
            return new CallResult(Outcome.DOWNSTREAM_ERROR, controller.nanoTime() - start);
        } finally {
            // No-op once success()/dropped() has run; present so an unexpected throw still
            // releases the slot rather than leaking capacity for the rest of the run.
            permit.close();
        }
    }

    @Override
    public int currentLimit() {
        return controller.currentLimit();
    }

    @Override
    public int inflight() {
        return controller.inflight();
    }

    public AdmissionController controller() {
        return controller;
    }
}
