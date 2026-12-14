package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.ForecastBacktest.Decision;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.ForecastBacktest.Score;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ForecastBacktestTest {

    @Test
    void onlyStrictlyEarlierFirstMatchesEarnLeadTime() {
        var warning = Instant.parse("2025-11-07T09:00:00Z");
        var score = Score.calculate(List.of(
                new Decision("A", "one", warning, warning.minusSeconds(3600), 1, 3),
                new Decision("A", "two", warning, warning.minusSeconds(14400), 1, 0),
                new Decision("A", "three", warning, warning, 2, 0),
                new Decision("A", "four", warning, warning.plusSeconds(1), 2, 0),
                new Decision("A", "five", warning, null, 0, 0),
                new Decision("A", "six", null, warning, 2, 1),
                new Decision("A", "seven", null, null, 0, 0)));

        assertThat(score).isEqualTo(new Score(2, 2, 1, 1, 1, 4, "0.4000", "0.4000", "2.5000"));
    }

    @Test
    void leavesUndefinedMetricsBlank() {
        var score = Score.calculate(List.of(new Decision("A", "one", null, null, 0, 0)));
        assertThat(score).isEqualTo(new Score(0, 0, 0, 0, 1, 0, "", "", ""));
    }
}
