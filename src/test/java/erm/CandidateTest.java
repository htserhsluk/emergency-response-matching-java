package erm;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class CandidateTest {
    @Test void choosesClosestAcrossShardsAndBreaksTiesById() {
        var candidates = List.of(new Candidate("a", 800), new Candidate("z", 1), new Candidate("b", 1));
        assertThat(candidates.stream().min(Candidate::compareTo).orElseThrow().resourceId()).isEqualTo("b");
    }

    @Test void searchesExactFirstThenWidensAndStopsAtTheCap() {
        assertThat(Candidate.nextRadius(0)).hasValue(1000);
        assertThat(Candidate.nextRadius(5000)).hasValue(10000);
        assertThat(Candidate.nextRadius(2500000)).hasValue(4000000);
        assertThat(Candidate.nextRadius(4000000)).isEmpty();
    }

    @Test void rejectsInvalidDistancesBeforeReservation() {
        assertThatCode(() -> new Candidate("a", 4000000)).doesNotThrowAnyException();
        for (double invalid : new double[]{4000000.1, -1, Double.NaN}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new Candidate("a", invalid));
        }
    }
}
