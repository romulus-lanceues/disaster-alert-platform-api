package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.alert.rule.AlertRule;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;

@Repository
class GdacsForecastMatchRepository {

    private static final Duration ADVISORY_HORIZON = Duration.ofHours(48);
    private static final double ADVISORY_RADIUS_KM = 300;
    private static final Duration PROXIMITY_HORIZON = Duration.ofHours(24);

    private static final GeometryFactory GEOMETRY_FACTORY = new GeometryFactory();
    private static final String MATCHES = """
            WITH legs AS (
                SELECT kind, start_at, end_at, lo, hi, ST_GeogFromText(track) AS track
                FROM (VALUES %s) AS evidence(kind, start_at, end_at, track, lo, hi)
            ), segments AS MATERIALIZED (
                SELECT kind, start_at, end_at,
                    CASE WHEN lo = 0 AND hi = 1 THEN track
                         ELSE ST_LineSubstring(track, lo, hi) END AS track
                FROM legs
            ), matches AS (
                SELECT DISTINCT ON (ar.id, segment.kind) ar.id AS rule_id, segment.kind,
                    segment.start_at, segment.end_at, segment.track, l.location,
                    policy.radius_meters,
                    ST_Distance(l.location, segment.track) AS distance_meters
                FROM alert_rules ar
                JOIN locations l ON l.id = ar.location_id
                JOIN users u ON u.id = l.user_id
                CROSS JOIN segments segment
                CROSS JOIN LATERAL (
                    SELECT CASE WHEN segment.kind = 'ADVISORY' THEN :radiusMeters
                                WHEN ar.radius_km BETWEEN 0 AND :maxRadiusKm THEN ar.radius_km * 1000
                            END AS radius_meters
                ) policy
                WHERE ar.disaster_type = 'TYPHOON' AND ar.enabled AND u.status = 'ACTIVE'
                    AND policy.radius_meters IS NOT NULL
                    AND ST_DWithin(l.location, segment.track, policy.radius_meters)
                ORDER BY ar.id, segment.kind, distance_meters, segment.start_at, segment.end_at
            )
            """;

    private final NamedParameterJdbcTemplate jdbc;

    GdacsForecastMatchRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<UUID> findMatchingRuleIds(GdacsTimedForecast forecast, Instant evaluatedAt, Duration horizon,
                                   double radiusKm) {
        var query = matchingQuery(forecast, evaluatedAt, horizon, radiusKm, false);
        if (query == null) {
            return List.of();
        }
        return jdbc.queryForList(query.sql() + "SELECT rule_id FROM matches", query.parameters(), UUID.class);
    }

    void recordObservations(GdacsGeometryRequest revision, GdacsTimedForecast forecast, OffsetDateTime evaluatedAt) {
        var query = matchingQuery(forecast, evaluatedAt.toInstant(), ADVISORY_HORIZON, ADVISORY_RADIUS_KM, true);
        if (query == null) {
            return;
        }
        jdbc.update(query.sql() + """
                INSERT INTO gdacs_forecast_observation (
                    episode_id, geometry_source_modified_at, alert_rule_id, forecast_source_url, forecast_issued_at,
                    evaluated_at, window_end_at, radius_meters, segment_start_at, segment_end_at, segment,
                    distance_meters, observation_kind, closest_approach_at
                )
                SELECT :episodeId, :modifiedAt, rule_id, :sourceUrl, :issuedAt, :evaluatedAt,
                    CASE WHEN kind = 'PROXIMITY' THEN :proximityEnd ELSE :advisoryEnd END,
                    radius_meters, start_at, end_at, track, distance_meters, kind,
                    CASE WHEN ST_GeometryType(track::geometry) = 'ST_Point' THEN start_at
                         ELSE start_at + (end_at - start_at) * ST_LineLocatePoint(track, location) END
                FROM matches
                ON CONFLICT (episode_id, geometry_source_modified_at, alert_rule_id, observation_kind) DO NOTHING
                """, query.parameters().addValue("episodeId", revision.episodeId())
                .addValue("modifiedAt", revision.sourceModifiedAt())
                .addValue("sourceUrl", forecast.sourceUrl())
                .addValue("issuedAt", forecast.issuedAt().atOffset(ZoneOffset.UTC))
                .addValue("evaluatedAt", evaluatedAt)
                .addValue("advisoryEnd", evaluatedAt.plus(ADVISORY_HORIZON))
                .addValue("proximityEnd", evaluatedAt.plus(PROXIMITY_HORIZON)));
    }

    private MatchQuery matchingQuery(GdacsTimedForecast forecast, Instant evaluatedAt, Duration horizon,
                                     double radiusKm, boolean includeProximity) {
        if (horizon.isZero() || horizon.isNegative() || !Double.isFinite(radiusKm) || radiusKm < 0 || radiusKm > AlertRule.MAX_RADIUS_KM) {
            throw new IllegalArgumentException("Invalid forecast horizon or radius");
        }
        if (forecast.issuedAt().isAfter(evaluatedAt)) {
            return null;
        }
        var segments = segmentsInWindow(forecast, evaluatedAt, evaluatedAt.plus(horizon));
        if (segments.isEmpty()) {
            return null;
        }
        var parameters = new MapSqlParameterSource("radiusMeters", radiusKm * 1000)
                .addValue("maxRadiusKm", AlertRule.MAX_RADIUS_KM);
        var values = new StringJoiner(", ");
        appendSegments(values, parameters, "ADVISORY", segments);
        if (includeProximity) {
            appendSegments(values, parameters, "PROXIMITY",
                    segmentsInWindow(forecast, evaluatedAt, evaluatedAt.plus(PROXIMITY_HORIZON)));
        }
        return new MatchQuery(MATCHES.formatted(values), parameters);
    }

    private void appendSegments(StringJoiner values, MapSqlParameterSource parameters, String kind,
                                List<Segment> segments) {
        for (int index = 0; index < segments.size(); index++) {
            var segment = segments.get(index);
            String key = kind + index;
            values.add("""
                    (CAST(:kind%1$s AS text), CAST(:start%1$s AS timestamptz),
                     CAST(:end%1$s AS timestamptz), CAST(:track%1$s AS text),
                     CAST(:lo%1$s AS float8), CAST(:hi%1$s AS float8))
                    """.formatted(key));
            parameters.addValue("kind" + key, kind);
            parameters.addValue("start" + key, segment.start().atOffset(ZoneOffset.UTC))
                    .addValue("end" + key, segment.end().atOffset(ZoneOffset.UTC))
                    .addValue("track" + key, segment.track())
                    .addValue("lo" + key, segment.lo())
                    .addValue("hi" + key, segment.hi());
        }
    }

    private List<Segment> segmentsInWindow(GdacsTimedForecast forecast, Instant start, Instant end) {
        var positions = forecast.positions();
        var segments = new ArrayList<Segment>();
        for (int index : forecast.verifiedLegEnds()) {
            var from = index == 0 ? forecast.issuePosition() : positions.get(index - 1);
            var to = positions.get(index);
            if (from.validAt().isAfter(end)) {
                continue;
            }
            if (to.validAt().isBefore(start)) {
                continue;
            }
            var segmentStart = from.validAt().isBefore(start) ? start : from.validAt();
            var segmentEnd = to.validAt().isAfter(end) ? end : to.validAt();
            var origin = new Coordinate(from.longitude(), from.latitude());
            var destination = new Coordinate(to.longitude(), to.latitude());
            if (origin.equals2D(destination)) {
                segments.add(new Segment(segmentStart, segmentEnd,
                        "SRID=4326;" + GEOMETRY_FACTORY.createPoint(origin).toText(), 0, 1));
                continue;
            }
            // Clip the original geography in PostGIS so a shorter window follows the same geodesic.
            var line = GEOMETRY_FACTORY.createLineString(new Coordinate[]{origin, destination});
            double duration = Duration.between(from.validAt(), to.validAt()).toNanos();
            segments.add(new Segment(segmentStart, segmentEnd, "SRID=4326;" + line.toText(),
                    Duration.between(from.validAt(), segmentStart).toNanos() / duration,
                    Duration.between(from.validAt(), segmentEnd).toNanos() / duration));
        }
        return segments;
    }

    private record MatchQuery(String sql, MapSqlParameterSource parameters) {}

    private record Segment(Instant start, Instant end, String track, double lo, double hi) {}
}
