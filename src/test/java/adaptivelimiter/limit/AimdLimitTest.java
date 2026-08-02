package adaptivelimiter.limit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AimdLimitTest {

    private static final long RTT = TimeUnit.MILLISECONDS.toNanos(40);

    /** Feeds successful samples with in-flight high enough to keep the saturation gate open. */
    private static void succeed(AimdLimit limit, int count) {
        for (int i = 0; i < count; i++) {
            limit.onSample(RTT, Integer.MAX_VALUE / 2, false);
        }
    }

    @Test
    @DisplayName("climbs exactly one permit per round trip, not one per response")
    void climbsOnePermitPerRoundTrip() {
        AimdLimit limit = new AimdLimit(10, 1, 1000);

        // At a limit of 10, one round trip is 10 responses.
        succeed(limit, 10);

        assertThat(limit.currentLimit()).isEqualTo(11);
    }

    @Test
    @DisplayName("growth rate is independent of throughput")
    void growthRateIsIndependentOfThroughput() {
        // The defect this pins: incrementing per response made growth proportional to request
        // volume, so the same elapsed time produced wildly different limits at different rates.
        // Under the per-round-trip rule, N round trips give +N permits whatever the rate.
        AimdLimit limit = new AimdLimit(20, 1, 1000);

        int roundTrips = 5;
        for (int trip = 0; trip < roundTrips; trip++) {
            succeed(limit, limit.currentLimit());
        }

        assertThat(limit.currentLimit()).isEqualTo(20 + roundTrips);
    }

    @Test
    @DisplayName("regression: sub-permit increments accumulate instead of rounding away")
    void subPermitIncrementsAccumulate() {
        // Held as an int, each +1/limit increment rounded straight back to the starting value and
        // the limit could never climb. Five responses at a limit of 5 is one round trip: +1.
        AimdLimit limit = new AimdLimit(5, 4, 1000);

        succeed(limit, 5);

        assertThat(limit.currentLimit()).isEqualTo(6);
    }

    @Test
    @DisplayName("cuts the limit multiplicatively on a drop")
    void cutsMultiplicativelyOnDrop() {
        AimdLimit limit = new AimdLimit(100, 1, 1000, 0.9);

        limit.onSample(RTT, 100, true);

        assertThat(limit.currentLimit()).isEqualTo(90);
    }

    @Test
    @DisplayName("retreats faster than it climbs")
    void retreatsFasterThanItClimbs() {
        AimdLimit limit = new AimdLimit(100, 1, 1000, 0.9);

        succeed(limit, 100);          // one full round trip of successes
        int afterClimb = limit.currentLimit();
        limit.onSample(RTT, 100, true);   // a single drop
        int afterDrop = limit.currentLimit();

        assertThat(afterClimb - 100).isEqualTo(1);
        assertThat(afterClimb - afterDrop).isGreaterThan(9);
    }

    @Test
    @DisplayName("does not grow while traffic leaves the limit unused")
    void doesNotGrowWhenNotSaturated() {
        AimdLimit limit = new AimdLimit(50, 1, 1000);

        // Two in flight against a limit of 50 is no evidence the downstream could take more.
        for (int i = 0; i < 500; i++) {
            limit.onSample(RTT, 2, false);
        }

        assertThat(limit.currentLimit()).isEqualTo(50);
    }

    @Test
    @DisplayName("stays within its floor and ceiling")
    void respectsBounds() {
        AimdLimit floored = new AimdLimit(10, 8, 1000, 0.5);
        for (int i = 0; i < 50; i++) {
            floored.onSample(RTT, 10, true);
        }
        assertThat(floored.currentLimit()).isEqualTo(8);

        AimdLimit capped = new AimdLimit(10, 1, 12);
        succeed(capped, 5000);
        assertThat(capped.currentLimit()).isEqualTo(12);
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new AimdLimit(10, 0, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AimdLimit(10, 50, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AimdLimit(10, 1, 100, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
