package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class ForecastBacktest {

    record Policy(int horizonHours, int radiusKm, int delayHours) {
        static List<Policy> grid() {
            var policies = new ArrayList<Policy>();
            for (int delay : List.of(0, 3)) {
                for (int horizon : List.of(12, 24, 36, 48)) {
                    for (int radius : List.of(50, 100, 150, 200, 250, 300)) {
                        policies.add(new Policy(horizon, radius, delay));
                    }
                }
            }
            return policies;
        }

        String csv() {
            return horizonHours + "," + radiusKm + "," + delayHours;
        }
    }

    enum Outcome { EARLY, LATE, MISSED, FALSE_POSITIVE, TRUE_NEGATIVE }

    // A null warning is only valid for a documented no-signal control.
    record Decision(String storm, String site, Instant warning, Instant firstMatch, long episode, int repeats) {
        Outcome outcome() {
            if (warning == null) {
                return firstMatch == null ? Outcome.TRUE_NEGATIVE : Outcome.FALSE_POSITIVE;
            }
            if (firstMatch == null) {
                return Outcome.MISSED;
            }
            return firstMatch.isBefore(warning) ? Outcome.EARLY : Outcome.LATE;
        }

        String csv() {
            return String.join(",", storm, site, warning == null ? "" : warning.toString(),
                    firstMatch == null ? "" : firstMatch.toString(), firstMatch == null ? "" : Long.toString(episode),
                    outcome().name(), Integer.toString(repeats));
        }
    }

    record Score(int early, int late, int missed, int falsePositives, int trueNegatives, int repeats,
                 String recall, String precision, String medianLeadHours) {
        static Score calculate(List<Decision> decisions) {
            int late = 0, missed = 0, falsePositives = 0, trueNegatives = 0, repeats = 0;
            var leads = new ArrayList<Long>();
            for (var decision : decisions) {
                repeats += decision.repeats();
                switch (decision.outcome()) {
                    case EARLY -> leads.add(Duration.between(decision.firstMatch(), decision.warning()).toSeconds());
                    case LATE -> late++;
                    case MISSED -> missed++;
                    case FALSE_POSITIVE -> falsePositives++;
                    case TRUE_NEGATIVE -> trueNegatives++;
                }
            }
            leads.sort(Long::compare);
            int early = leads.size();
            String median = early == 0 ? "" : decimal((leads.get((early - 1) / 2) + leads.get(early / 2)) / 7200.0);
            return new Score(early, late, missed, falsePositives, trueNegatives, repeats,
                    ratio(early, early + late + missed), ratio(early, early + late + falsePositives), median);
        }

        private static String ratio(int successes, int total) {
            return total == 0 ? "" : decimal((double) successes / total);
        }

        String csv() {
            return early + "," + late + "," + missed + "," + falsePositives + "," + trueNegatives + ","
                    + repeats + "," + recall + "," + precision + "," + medianLeadHours;
        }
    }

    static String decimal(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }
}
