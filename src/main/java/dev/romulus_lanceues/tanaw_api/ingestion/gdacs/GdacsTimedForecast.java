package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

record GdacsTimedForecast(String sourceUrl, long eventId, long episodeId, String upstreamSource, Instant issuedAt,
                         List<Position> positions, Position issuePosition, List<Integer> verifiedLegEnds) {

    // Archived JTWC tracks extend to five days, with up to a day between positions.
    static final Duration MAX_SPAN = Duration.ofDays(7);
    private static final Duration MAX_STEP = Duration.ofDays(1);

    GdacsTimedForecast {
        Objects.requireNonNull(issuedAt, "Forecast issue time is required");
        positions = List.copyOf(positions);
        if (positions.isEmpty()) {
            throw new IllegalArgumentException("At least one forecast position is required");
        }
        // Each index identifies the destination in positions. Leg zero starts at issuance.
        verifiedLegEnds = List.copyOf(verifiedLegEnds);
        if (verifiedLegEnds.isEmpty() || (verifiedLegEnds.contains(0)
                && (issuePosition == null || !issuePosition.validAt().equals(issuedAt)))) {
            throw new IllegalArgumentException("Verified forecast legs require matching endpoints");
        }
        for (int index : verifiedLegEnds) {
            if (index < 0 || index >= positions.size()) {
                throw new IllegalArgumentException("Invalid forecast leg index");
            }
        }
        Instant previousTime = issuedAt;
        for (Position position : positions) {
            if (!position.validAt().isAfter(previousTime)) {
                throw new IllegalArgumentException("Forecast positions must have increasing valid times after issue time");
            }
            if (Duration.between(previousTime, position.validAt()).compareTo(MAX_STEP) > 0
                    || Duration.between(issuedAt, position.validAt()).compareTo(MAX_SPAN) > 0) {
                throw new IllegalArgumentException("Implausible GDACS forecast timeline");
            }
            previousTime = position.validAt();
        }
    }

    record Position(double longitude, double latitude, Instant validAt) {

        Position {
            if (!Double.isFinite(longitude) || longitude < -180 || longitude > 180
                    || !Double.isFinite(latitude) || latitude < -90 || latitude > 90) {
                throw new IllegalArgumentException("Forecast position has invalid coordinates");
            }
            Objects.requireNonNull(validAt, "Forecast position valid time is required");
        }
    }
}
