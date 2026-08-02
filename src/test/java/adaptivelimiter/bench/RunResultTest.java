package adaptivelimiter.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import adaptivelimiter.limit.LatencySampler;
import adaptivelimiter.limit.Outcome;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RunResultTest {

    private static RunResult result(long success, long late, long timeout, long error,
                                    long shedLimit, long shedDeadline) {
        Map<Outcome, Long> outcomes = new EnumMap<>(Outcome.class);
        outcomes.put(Outcome.SUCCESS, success);
        outcomes.put(Outcome.LATE, late);
        outcomes.put(Outcome.TIMEOUT, timeout);
        outcomes.put(Outcome.DOWNSTREAM_ERROR, error);
        outcomes.put(Outcome.SHED_LIMIT, shedLimit);
        outcomes.put(Outcome.SHED_DEADLINE, shedDeadline);
        long offered = success + late + timeout + error + shedLimit + shedDeadline;
        return new RunResult("s", "sc", offered, outcomes, 10.0, LatencySampler.Snapshot.EMPTY,
                List.of(new LimitSample(0, 12, 3, 3), new LimitSample(250, 40, 9, 9)),
                0);
    }

    @Test
    @DisplayName("goodput counts only answers delivered before their deadline")
    void goodputExcludesLateAnswers() {
        // A late answer is not a success: the caller has already given up, so counting it is how a
        // system reports 99% success while its users see timeouts.
        RunResult r = result(500, 300, 0, 0, 0, 0);

        assertThat(r.goodputRps()).isEqualTo(50.0);
        assertThat(r.answered()).isEqualTo(800);
    }

    @Test
    @DisplayName("wasted work covers everything that consumed capacity and helped nobody")
    void wastedWorkCountsLateTimeoutAndError() {
        RunResult r = result(600, 100, 200, 100, 0, 0);

        assertThat(r.wastedWorkRate()).isCloseTo(0.4, within(1e-9));
    }

    @Test
    @DisplayName("shedding is reported separately from wasted work")
    void shedIsSeparateFromWaste() {
        // Shedding is cheap and deliberate; wasted work is expensive and accidental. Collapsing
        // them would hide the difference between a controller working and one failing.
        RunResult r = result(500, 0, 0, 0, 400, 100);

        assertThat(r.shed()).isEqualTo(500);
        assertThat(r.shedRate()).isCloseTo(0.5, within(1e-9));
        assertThat(r.wastedWorkRate()).isZero();
    }

    @Test
    @DisplayName("reports the range the limit moved through")
    void reportsLimitRange() {
        RunResult r = result(100, 0, 0, 0, 0, 0);

        assertThat(r.minLimit()).isEqualTo(12);
        assertThat(r.maxLimit()).isEqualTo(40);
    }

    @Test
    @DisplayName("handles a run that offered nothing without dividing by zero")
    void handlesEmptyRun() {
        RunResult r = result(0, 0, 0, 0, 0, 0);

        assertThat(r.shedRate()).isZero();
        assertThat(r.wastedWorkRate()).isZero();
        assertThat(r.goodputRps()).isZero();
    }
}
