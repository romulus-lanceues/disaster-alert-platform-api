package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeatureProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class GdacsCycloneRepository {

    private static final String SUPERSEDING_EPISODE = """
            (gdacs_episode_id > :episodeId
                OR (gdacs_episode_id = :episodeId
                    AND (upstream_source < :upstreamSource
                        OR (upstream_source = :upstreamSource AND last_observed_modified_at > :modifiedAt))))
            """;

    private static final String PENDING_GEOMETRY_REVISION = """
            id = :id AND geometry_fetch_pending AND geometry_url = :url
                AND source_modified_at IS NOT DISTINCT FROM :modifiedAt
            """;

    private final NamedParameterJdbcTemplate jdbc;

    Optional<StoredEpisodeGeometry> findEpisodeGeometry(long eventId, long episodeId, String upstreamSource) {
        return jdbc.query("""
                SELECT episode.id, episode.disaster_event_id, episode.geometry_payload::text AS geometry_payload,
                    episode.timed_forecast_payload::text AS timed_forecast_payload,
                    episode.geometry_fetch_pending, episode.geometry_fetched_at, episode.geometry_source_url,
                    episode.geometry_source_modified_at, episode.last_observed_modified_at,
                    episode.geometry_source_modified_at IS NOT NULL
                        AND episode.geometry_source_modified_at = episode.last_observed_modified_at
                        AND episode.geometry_source_url = episode.geometry_url AS matches_latest_observation
                FROM disaster_events event
                JOIN typhoon_episode episode ON episode.disaster_event_id = event.id
                WHERE event.source = 'GDACS' AND event.disaster_type = 'TYPHOON'
                    AND event.external_id = :externalId AND episode.gdacs_episode_id = :episodeId
                    AND episode.upstream_source = :upstreamSource
                """, new MapSqlParameterSource("externalId", Long.toString(eventId))
                .addValue("episodeId", episodeId).addValue("upstreamSource", upstreamSource),
                (rs, row) -> new StoredEpisodeGeometry(rs.getObject("disaster_event_id", UUID.class),
                        rs.getString("geometry_payload"), rs.getString("timed_forecast_payload"),
                        rs.getBoolean("geometry_fetch_pending"),
                        rs.getObject("geometry_fetched_at", OffsetDateTime.class),
                        rs.getObject("last_observed_modified_at", OffsetDateTime.class),
                        rs.getBoolean("matches_latest_observation"),
                        new GdacsGeometryRequest(rs.getObject("id", UUID.class), eventId, episodeId, upstreamSource,
                                rs.getString("geometry_source_url"),
                                rs.getObject("geometry_source_modified_at", OffsetDateTime.class))))
                .stream().findFirst();
    }

    record StoredEpisodeGeometry(UUID disasterEventId, String payload, String timedForecastPayload,
                                 boolean fetchPending, OffsetDateTime fetchedAt,
                                 OffsetDateTime lastObservedModifiedAt, boolean matchesLatestObservation,
                                 GdacsGeometryRequest savedRevision) {}

    List<GdacsGeometryRequest> findPendingGeometry(int limit) {
        return jdbc.query("""
                SELECT episode.id, event.external_id, episode.gdacs_episode_id, episode.upstream_source,
                    episode.geometry_url, episode.source_modified_at
                FROM typhoon_episode episode
                JOIN disaster_events event ON event.id = episode.disaster_event_id
                WHERE episode.geometry_fetch_pending AND event.source = 'GDACS'
                ORDER BY episode.geometry_attempted_at ASC NULLS FIRST, episode.id
                LIMIT :limit
                """, new MapSqlParameterSource("limit", limit), (rs, row) -> new GdacsGeometryRequest(
                rs.getObject("id", UUID.class), Long.parseLong(rs.getString("external_id")),
                rs.getLong("gdacs_episode_id"), rs.getString("upstream_source"), rs.getString("geometry_url"),
                rs.getObject("source_modified_at", OffsetDateTime.class)));
    }

    List<GdacsGeometryRequest> findDueBulletins(OffsetDateTime now, int limit) {
        return jdbc.query("""
                SELECT episode.id, event.external_id, episode.gdacs_episode_id, episode.upstream_source,
                    episode.geometry_url, episode.source_modified_at
                FROM typhoon_episode episode
                JOIN disaster_events event ON event.id = episode.disaster_event_id
                WHERE episode.bulletin_retry_at <= :now AND NOT episode.geometry_fetch_paused
                  AND event.source = 'GDACS'
                ORDER BY episode.bulletin_retry_at, episode.id
                LIMIT :limit
                """, new MapSqlParameterSource("now", now).addValue("limit", limit),
                (rs, row) -> new GdacsGeometryRequest(rs.getObject("id", UUID.class),
                        Long.parseLong(rs.getString("external_id")), rs.getLong("gdacs_episode_id"),
                        rs.getString("upstream_source"), rs.getString("geometry_url"),
                        rs.getObject("source_modified_at", OffsetDateTime.class)));
    }

    Optional<String> takeDueForecast(GdacsGeometryRequest request, OffsetDateTime now) {
        return jdbc.queryForList("""
                UPDATE typhoon_episode SET bulletin_retry_at = NULL
                WHERE id = :id AND bulletin_retry_at <= :now AND NOT geometry_fetch_paused
                  AND timed_forecast_payload IS NOT NULL
                  AND geometry_source_url = :url AND geometry_source_modified_at = :modifiedAt
                  AND last_observed_modified_at = :modifiedAt
                RETURNING timed_forecast_payload::text
                """, geometryRevision(request).addValue("now", now), String.class).stream().findFirst();
    }

    Optional<String> findDueBulletinGeometry(GdacsGeometryRequest request, OffsetDateTime now) {
        return jdbc.queryForList("""
                SELECT geometry_payload::text FROM typhoon_episode
                WHERE id = :id AND bulletin_retry_at <= :now
                  AND NOT geometry_fetch_paused AND timed_forecast_payload IS NULL
                  AND geometry_source_url = :url AND geometry_source_modified_at = :modifiedAt
                  AND last_observed_modified_at = :modifiedAt
                """, geometryRevision(request).addValue("now", now), String.class).stream().findFirst();
    }

    boolean storeBulletinRetry(GdacsGeometryRequest request, String forecast, OffsetDateTime evaluatedAt,
                               OffsetDateTime retryAt) {
        return jdbc.update("""
                UPDATE typhoon_episode
                SET timed_forecast_payload = CAST(:forecast AS JSONB), bulletin_retry_at = :retryAt
                WHERE id = :id AND bulletin_retry_at <= :evaluatedAt
                  AND NOT geometry_fetch_paused AND timed_forecast_payload IS NULL
                  AND geometry_source_url = :url AND geometry_source_modified_at = :modifiedAt
                  AND last_observed_modified_at = :modifiedAt
                """, geometryRevision(request).addValue("forecast", forecast, Types.VARCHAR)
                .addValue("evaluatedAt", evaluatedAt)
                .addValue("retryAt", retryAt, Types.TIMESTAMP_WITH_TIMEZONE)) == 1;
    }

    void retainForecast(GdacsGeometryRequest request) {
        jdbc.update("""
                INSERT INTO gdacs_forecast_revision (episode_id, geometry_source_modified_at, timed_forecast_payload)
                SELECT id, geometry_source_modified_at, timed_forecast_payload
                FROM typhoon_episode WHERE id = :id AND geometry_source_modified_at = :modifiedAt
                """, geometryRevision(request));
    }

    boolean isGeometryPending(GdacsGeometryRequest request) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM typhoon_episode WHERE %s)
                """.formatted(PENDING_GEOMETRY_REVISION), geometryRevision(request), Boolean.class));
    }

    boolean storeGeometry(GdacsGeometryRequest request, GdacsEpisodeGeometry geometry, String timedForecastPayload,
                          OffsetDateTime fetchedAt, OffsetDateTime retryAt) {
        return jdbc.queryForList("""
                UPDATE typhoon_episode SET geometry_payload = CAST(:payload AS JSONB),
                    timed_forecast_payload = CAST(:timedForecast AS JSONB),
                    geometry_fetched_at = :at, geometry_source_url = :url,
                    geometry_source_modified_at = :modifiedAt, geometry_attempted_at = :at,
                    bulletin_retry_at = CASE WHEN last_observed_modified_at = :modifiedAt THEN CAST(:retryAt AS timestamptz) END,
                    geometry_fetch_pending = FALSE
                WHERE %s
                RETURNING geometry_source_modified_at = last_observed_modified_at
                """.formatted(PENDING_GEOMETRY_REVISION), geometryRevision(request)
                .addValue("retryAt", retryAt, Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("at", fetchedAt).addValue("payload", geometry.payload().toString())
                .addValue("timedForecast", timedForecastPayload, Types.VARCHAR), Boolean.class)
                .contains(Boolean.TRUE);
    }

    void recordGeometryFailure(GdacsGeometryRequest request, OffsetDateTime attemptedAt) {
        jdbc.update("""
                UPDATE typhoon_episode SET geometry_attempted_at = :at
                WHERE %s
                """.formatted(PENDING_GEOMETRY_REVISION), geometryRevision(request).addValue("at", attemptedAt));
    }

    private MapSqlParameterSource geometryRevision(GdacsGeometryRequest request) {
        return new MapSqlParameterSource("id", request.episodeId())
                .addValue("url", request.url())
                .addValue("modifiedAt", request.sourceModifiedAt(), Types.TIMESTAMP_WITH_TIMEZONE);
    }

    List<Long> findPotentiallyActiveStorms() {
        return jdbc.query("""
                SELECT storm.external_id
                FROM disaster_events storm
                JOIN typhoon ON typhoon.disaster_event_id = storm.id
                WHERE storm.source = 'GDACS' AND storm.disaster_type = 'TYPHOON'
                  AND (
                      typhoon.gdacs_current IS DISTINCT FROM FALSE
                      OR EXISTS (
                          SELECT 1 FROM typhoon_episode
                          WHERE disaster_event_id = storm.id
                            AND (gdacs_episode_id > typhoon.gdacs_status_episode_id
                                OR (gdacs_episode_id = typhoon.gdacs_status_episode_id
                                    AND (upstream_source < typhoon.gdacs_status_source
                                        OR (upstream_source = typhoon.gdacs_status_source
                                            AND last_observed_modified_at > typhoon.gdacs_status_modified_at))))
                      )
                  )
                """, (rs, row) -> Long.parseLong(rs.getString("external_id")));
    }

    void lockEvent(long eventId) {
        // A storm row may not exist yet, so serialize all GDACS writes by external ID.
        jdbc.query("""
                SELECT pg_advisory_xact_lock(hashtextextended('tanaw.gdacs.cyclone:' || CAST(:eventId AS text), 0))
                """, new MapSqlParameterSource("eventId", eventId), rs -> null);
    }

    Optional<UUID> lockStorm(long eventId) {
        return jdbc.queryForList("""
                SELECT id FROM disaster_events
                WHERE source = 'GDACS' AND external_id = :externalId AND disaster_type = 'TYPHOON'
                FOR UPDATE
                """, new MapSqlParameterSource("externalId", Long.toString(eventId)), UUID.class)
                .stream().findFirst();
    }

    void deferInactiveObservation(GdacsFeatureProperties properties) {
        jdbc.update("""
                INSERT INTO gdacs_inactive_detail_observation (event_id, episode_id, upstream_source, modified_at)
                VALUES (:eventId, :episodeId, :upstreamSource, :modifiedAt)
                ON CONFLICT (event_id) DO UPDATE SET episode_id = EXCLUDED.episode_id,
                    upstream_source = EXCLUDED.upstream_source, modified_at = EXCLUDED.modified_at
                WHERE gdacs_inactive_detail_observation.episode_id < EXCLUDED.episode_id
                   OR (gdacs_inactive_detail_observation.episode_id = EXCLUDED.episode_id
                       AND (gdacs_inactive_detail_observation.upstream_source > EXCLUDED.upstream_source
                           OR (gdacs_inactive_detail_observation.upstream_source = EXCLUDED.upstream_source
                               AND gdacs_inactive_detail_observation.modified_at < EXCLUDED.modified_at)))
                """, episodeRevision(properties).addValue("eventId", properties.eventId()));
    }

    boolean isSupersededByDeferredInactiveObservation(GdacsFeatureProperties properties) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM gdacs_inactive_detail_observation WHERE event_id = :eventId
                      AND (episode_id > :episodeId OR (episode_id = :episodeId
                          AND (upstream_source < :upstreamSource
                              OR (upstream_source = :upstreamSource AND modified_at > :modifiedAt))))
                )
                """, episodeRevision(properties).addValue("eventId", properties.eventId()), Boolean.class));
    }

    void applyDeferredInactiveObservation(UUID stormId, long eventId) {
        // Consume the observation only when the storm has durably incorporated its status.
        jdbc.update("""
                WITH applied AS (
                    UPDATE typhoon SET gdacs_current = FALSE,
                        gdacs_status_episode_id = observation.episode_id,
                        gdacs_status_source = observation.upstream_source,
                        gdacs_status_modified_at = observation.modified_at,
                        gdacs_status_from_detail = TRUE
                    FROM gdacs_inactive_detail_observation observation
                    WHERE disaster_event_id = :stormId AND observation.event_id = :eventId
                    RETURNING observation.event_id
                )
                DELETE FROM gdacs_inactive_detail_observation observation USING applied
                WHERE observation.event_id = applied.event_id
                """, new MapSqlParameterSource("stormId", stormId).addValue("eventId", eventId));
    }

    Optional<OffsetDateTime> readSearchCheckpoint() {
        return jdbc.queryForList("""
                SELECT covered_through FROM gdacs_search_checkpoint WHERE covered_through IS NOT NULL
                """, new MapSqlParameterSource(), OffsetDateTime.class).stream().findFirst();
    }

    Optional<OffsetDateTime> beginSearchBootstrap(OffsetDateTime now) {
        jdbc.update("""
                INSERT INTO gdacs_search_checkpoint (bootstrap_started_at) VALUES (:now)
                ON CONFLICT (singleton) DO NOTHING
                """, new MapSqlParameterSource("now", now));
        return jdbc.queryForList("""
                SELECT bootstrap_started_at FROM gdacs_search_checkpoint WHERE bootstrap_started_at IS NOT NULL
                """, new MapSqlParameterSource(), OffsetDateTime.class).stream().findFirst();
    }

    void advanceSearchCheckpoint(OffsetDateTime expected, OffsetDateTime next) {
        if (expected == null) {
            jdbc.update("""
                    INSERT INTO gdacs_search_checkpoint (covered_through) VALUES (:next)
                    ON CONFLICT (singleton) DO UPDATE SET covered_through = EXCLUDED.covered_through,
                        bootstrap_started_at = NULL
                    WHERE gdacs_search_checkpoint.covered_through IS NULL
                    """, new MapSqlParameterSource("next", next));
            return;
        }
        jdbc.update("""
                UPDATE gdacs_search_checkpoint SET covered_through = :next
                WHERE covered_through = :expected AND covered_through < :next
                """, new MapSqlParameterSource().addValue("next", next).addValue("expected", expected));
    }

    UUID upsertStorm(GdacsFeatureProperties properties, boolean recovering) {
        UUID newId = UUID.randomUUID();
        var parameters = new MapSqlParameterSource()
                .addValue("id", newId)
                .addValue("externalId", properties.eventId().toString())
                .addValue("occurredAt", sourceTimestamp(properties.fromDate()))
                .addValue("sourceModifiedAt", sourceTimestamp(properties.dateModified()))
                .addValue("recovering", recovering);

        // The upsert locks the storm row, even when metadata will be updated in a separate statement.
        var updatedIds = jdbc.queryForList("""
                INSERT INTO disaster_events (id, source, external_id, disaster_type, occurred_at, source_updated_at)
                VALUES (:id, 'GDACS', :externalId, 'TYPHOON', :occurredAt, :sourceModifiedAt)
                ON CONFLICT (source, external_id) DO UPDATE
                    SET occurred_at = EXCLUDED.occurred_at,
                        source_updated_at = EXCLUDED.source_updated_at
                    WHERE disaster_events.disaster_type = 'TYPHOON'
                        AND NOT :recovering
                        AND disaster_events.source_updated_at < EXCLUDED.source_updated_at
                RETURNING id
                """, parameters, UUID.class);

        UUID stormId = updatedIds.isEmpty() ? jdbc.queryForObject("""
                SELECT id FROM disaster_events
                WHERE source = 'GDACS' AND external_id = :externalId AND disaster_type = 'TYPHOON'
                """, parameters, UUID.class) : updatedIds.getFirst();

        jdbc.update("""
                INSERT INTO typhoon (disaster_event_id) VALUES (:stormId)
                ON CONFLICT (disaster_event_id) DO NOTHING
                """, new MapSqlParameterSource("stormId", stormId));
        return stormId;
    }

    void updateRecoveredStormMetadata(UUID stormId, GdacsFeatureProperties properties) {
        jdbc.update("""
                UPDATE disaster_events SET occurred_at = :occurredAt, source_updated_at = :sourceModifiedAt
                WHERE id = :stormId AND source_updated_at < :sourceModifiedAt
                """, new MapSqlParameterSource("stormId", stormId)
                .addValue("occurredAt", sourceTimestamp(properties.fromDate()))
                .addValue("sourceModifiedAt", sourceTimestamp(properties.dateModified())));
    }

    void upsertEpisode(UUID stormId, GdacsFeature feature) {
        var properties = feature.properties();
        var parameters = new MapSqlParameterSource()
                .addValue("id", UUID.randomUUID())
                .addValue("stormId", stormId)
                .addValue("episodeId", properties.episodeId())
                .addValue("upstreamSource", properties.source())
                .addValue("eventName", properties.eventName())
                .addValue("sourceFromAt", sourceTimestamp(properties.fromDate()))
                .addValue("sourceToAt", sourceTimestamp(properties.toDate()))
                .addValue("sourceModifiedAt", sourceTimestamp(properties.dateModified()))
                .addValue("geometryUrl", properties.url() == null ? null : properties.url().geometry())
                .addValue("rawPayload", feature.rawPayload());

        int stored = jdbc.update("""
                INSERT INTO typhoon_episode (id, disaster_event_id, gdacs_episode_id, upstream_source,
                    source_event_name, source_from_at, source_to_at, source_modified_at, geometry_url,
                    geometry_fetch_pending, raw_payload, last_observed_modified_at)
                VALUES (:id, :stormId, :episodeId, :upstreamSource, :eventName, :sourceFromAt, :sourceToAt,
                    :sourceModifiedAt, NULLIF(REGEXP_REPLACE(:geometryUrl, '^[[:space:]]+|[[:space:]]+$', '', 'g'), ''),
                    COALESCE(:geometryUrl ~ '[^[:space:]]', FALSE), CAST(:rawPayload AS JSONB), :sourceModifiedAt)
                ON CONFLICT (disaster_event_id, upstream_source, gdacs_episode_id) DO UPDATE
                    SET source_event_name = EXCLUDED.source_event_name,
                        source_from_at = EXCLUDED.source_from_at,
                        source_to_at = EXCLUDED.source_to_at,
                        source_modified_at = EXCLUDED.source_modified_at,
                        last_observed_modified_at = GREATEST(typhoon_episode.last_observed_modified_at,
                            EXCLUDED.last_observed_modified_at),
                        geometry_url = EXCLUDED.geometry_url,
                        geometry_fetch_pending = TRUE,
                        geometry_attempted_at = NULL, bulletin_retry_at = NULL,
                        raw_payload = EXCLUDED.raw_payload
                    WHERE EXCLUDED.geometry_url IS NOT NULL
                        AND (typhoon_episode.source_modified_at IS NULL
                            OR typhoon_episode.source_modified_at < EXCLUDED.source_modified_at
                            OR (typhoon_episode.source_modified_at = EXCLUDED.source_modified_at
                                 AND (NOT COALESCE(typhoon_episode.geometry_url ~ '[^[:space:]]', FALSE)
                                     -- Recover a failed same-revision URL while keeping completed work stable.
                                     OR (typhoon_episode.geometry_url <> EXCLUDED.geometry_url
                                         -- Paused bulletin work already has geometry for this revision.
                                         AND typhoon_episode.bulletin_retry_at IS NULL
                                         AND typhoon_episode.geometry_attempted_at IS NOT NULL
                                         AND (typhoon_episode.geometry_fetch_pending
                                             OR typhoon_episode.geometry_fetch_paused)))))
                """, parameters);
        if (stored == 0) {
            // A geometry-less revision advances observation time without replacing the stored payload.
            advanceEpisodeObservation(stormId, properties);
        }
    }

    void advanceEpisodeObservation(UUID stormId, GdacsFeatureProperties properties) {
        jdbc.update("""
                UPDATE typhoon_episode SET last_observed_modified_at = :modifiedAt, bulletin_retry_at = NULL
                WHERE disaster_event_id = :stormId AND gdacs_episode_id = :episodeId
                  AND upstream_source = :upstreamSource
                  AND (last_observed_modified_at IS NULL OR last_observed_modified_at < :modifiedAt)
                """, episodeRevision(properties).addValue("stormId", stormId));
    }

    boolean isSuperseded(UUID stormId, GdacsFeatureProperties properties) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM typhoon_episode WHERE disaster_event_id = :stormId
                      AND %s
                ) OR EXISTS (
                    SELECT 1 FROM typhoon WHERE disaster_event_id = :stormId
                      AND (gdacs_status_episode_id > :episodeId
                          OR (gdacs_status_episode_id = :episodeId
                              AND (gdacs_status_source < :upstreamSource
                                  OR (gdacs_status_source = :upstreamSource
                                      AND gdacs_status_modified_at > :modifiedAt))))
                )
                """.formatted(SUPERSEDING_EPISODE), episodeRevision(properties).addValue("stormId", stormId),
                Boolean.class));
    }

    boolean recordCurrentObservation(UUID stormId, GdacsFeatureProperties properties, boolean fromDetail) {
        // GDACS can reuse a timestamp for different episodes and for live and detail responses.
        // Order by episode first and prefer a detail response over the cached live feed on an exact tie.
        return jdbc.update("""
                UPDATE typhoon SET gdacs_current = :currentStatus,
                    gdacs_status_episode_id = :episodeId, gdacs_status_source = :upstreamSource,
                    gdacs_status_modified_at = :modifiedAt, gdacs_status_from_detail = :fromDetail
                WHERE disaster_event_id = :stormId
                  AND NOT EXISTS (
                      SELECT 1 FROM typhoon_episode WHERE disaster_event_id = :stormId AND %s
                  )
                  AND CASE
                      WHEN gdacs_status_episode_id IS NULL THEN TRUE
                      WHEN gdacs_status_episode_id <> :episodeId THEN gdacs_status_episode_id < :episodeId
                      WHEN gdacs_status_source IS DISTINCT FROM :upstreamSource
                          THEN gdacs_status_source > :upstreamSource
                      WHEN gdacs_status_modified_at IS NULL THEN TRUE
                      WHEN gdacs_status_modified_at <> :modifiedAt THEN gdacs_status_modified_at < :modifiedAt
                      ELSE :fromDetail OR NOT gdacs_status_from_detail
                  END
                """.formatted(SUPERSEDING_EPISODE), episodeRevision(properties)
                .addValue("stormId", stormId)
                .addValue("currentStatus", properties.current())
                .addValue("fromDetail", fromDetail)) > 0;
    }

    private MapSqlParameterSource episodeRevision(GdacsFeatureProperties properties) {
        return new MapSqlParameterSource()
                .addValue("episodeId", properties.episodeId())
                .addValue("upstreamSource", properties.source())
                .addValue("modifiedAt", sourceTimestamp(properties.dateModified()));
    }

    void reconcileGeometryEligibility(UUID stormId) {
        // Pause only an inactive current episode's existing work. Superseded work cannot resume.
        jdbc.update("""
                WITH latest_episode AS (
                    SELECT id FROM typhoon_episode
                    WHERE disaster_event_id = :stormId
                    ORDER BY gdacs_episode_id DESC, upstream_source ASC
                    LIMIT 1
                ), geometry_work AS (
                    SELECT episode.id,
                        CASE
                            WHEN episode.id <> latest.id THEN 'cancelled'
                            WHEN storm.gdacs_status_episode_id > episode.gdacs_episode_id THEN 'cancelled'
                            WHEN storm.gdacs_status_episode_id = episode.gdacs_episode_id
                                AND storm.gdacs_status_source < episode.upstream_source THEN 'cancelled'
                            WHEN storm.gdacs_status_episode_id = episode.gdacs_episode_id
                                AND storm.gdacs_status_source = episode.upstream_source
                                AND storm.gdacs_current IS NOT NULL
                                THEN CASE WHEN storm.gdacs_current THEN 'pending' ELSE 'paused' END
                            WHEN episode.geometry_fetch_pending OR episode.bulletin_retry_at IS NOT NULL THEN 'pending'
                            ELSE 'cancelled'
                        END AS desired_state
                    FROM typhoon_episode episode
                    JOIN typhoon storm ON storm.disaster_event_id = episode.disaster_event_id
                    CROSS JOIN latest_episode latest
                    WHERE episode.disaster_event_id = :stormId
                      AND (episode.geometry_fetch_pending OR episode.geometry_fetch_paused OR episode.bulletin_retry_at IS NOT NULL)
                )
                UPDATE typhoon_episode episode
                SET bulletin_retry_at = CASE WHEN work.desired_state <> 'cancelled' THEN episode.bulletin_retry_at END,
                    geometry_fetch_pending = work.desired_state = 'pending' AND episode.bulletin_retry_at IS NULL,
                    geometry_fetch_paused = work.desired_state = 'paused'
                FROM geometry_work work
                WHERE episode.id = work.id
                  AND (episode.geometry_fetch_pending OR (episode.bulletin_retry_at IS NOT NULL AND NOT episode.geometry_fetch_paused),
                       episode.geometry_fetch_paused)
                      IS DISTINCT FROM (work.desired_state = 'pending', work.desired_state = 'paused')
                """, new MapSqlParameterSource("stormId", stormId));
    }

    private OffsetDateTime sourceTimestamp(LocalDateTime timestamp) {
        // Interpret offset-less GDACS dates as UTC, in line with the event reports.
        return timestamp == null ? null : timestamp.atOffset(ZoneOffset.UTC);
    }
}
