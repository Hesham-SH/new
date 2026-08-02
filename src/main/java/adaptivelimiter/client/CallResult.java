package adaptivelimiter.client;

import adaptivelimiter.limit.Outcome;

/**
 * What one call cost and how it ended.
 *
 * <p>{@code latencyNanos} is measured from the moment the request entered the client, not from the
 * moment it reached the downstream. Time spent queued or waiting for a permit is latency the
 * caller experienced, and excluding it would flatter exactly the strategies that queue.
 */
public record CallResult(Outcome outcome, long latencyNanos) {
}
