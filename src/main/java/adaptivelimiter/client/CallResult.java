package adaptivelimiter.client;

import adaptivelimiter.limit.Outcome;

/** What one call cost and how it ended. */
public record CallResult(Outcome outcome, long latencyNanos) {
}
