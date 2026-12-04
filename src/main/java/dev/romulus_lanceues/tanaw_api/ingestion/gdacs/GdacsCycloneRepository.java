package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeatureProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class GdacsCycloneRepository {

    private final NamedParameterJdbcTemplate jdbc;

    UUID upsertStorm(GdacsFeatureProperties properties) {
        var parameters = new MapSqlParameterSource()
                .addValue("id", UUID.randomUUID())
                .addValue("externalId", properties.eventId().toString())
                .addValue("occurredAt", sourceTimestamp(properties.fromDate()))
                .addValue("sourceModifiedAt", sourceTimestamp(properties.dateModified()));

        // The upsert locks the storm row through the end of the ingestion transaction, including on replay.
        var updatedIds = jdbc.queryForList("""
                INSERT INTO disaster_events (id, source, external_id, disaster_type, occurred_at, source_updated_at)
                VALUES (:id, 'GDACS', :externalId, 'TYPHOON', :occurredAt, :sourceModifiedAt)
                ON CONFLICT (source, external_id) DO UPDATE
                    SET occurred_at = EXCLUDED.occurred_at,
                        source_updated_at = EXCLUDED.source_updated_at
                    WHERE disaster_events.disaster_type = 'TYPHOON'
                        AND disaster_events.source_updated_at < EXCLUDED.source_updated_at
                RETURNING id
                """, parameters, UUID.class);

        // Equal or older source metadata leaves the storm row untouched.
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

        int changedEpisodes = jdbc.update("""
                INSERT INTO typhoon_episode (id, disaster_event_id, gdacs_episode_id, upstream_source,
                    source_event_name, source_from_at, source_to_at, source_modified_at, geometry_url,
                    geometry_fetch_pending, raw_payload)
                VALUES (:id, :stormId, :episodeId, :upstreamSource, :eventName, :sourceFromAt, :sourceToAt,
                    :sourceModifiedAt, NULLIF(REGEXP_REPLACE(:geometryUrl, '^[[:space:]]+|[[:space:]]+$', '', 'g'), ''),
                    COALESCE(:geometryUrl ~ '[^[:space:]]', FALSE), CAST(:rawPayload AS JSONB))
                ON CONFLICT (disaster_event_id, upstream_source, gdacs_episode_id) DO UPDATE
                    SET source_event_name = EXCLUDED.source_event_name,
                        source_from_at = EXCLUDED.source_from_at,
                        source_to_at = EXCLUDED.source_to_at,
                        source_modified_at = EXCLUDED.source_modified_at,
                        geometry_url = EXCLUDED.geometry_url,
                        geometry_fetch_pending = typhoon_episode.geometry_fetch_pending
                            OR typhoon_episode.geometry_url IS DISTINCT FROM EXCLUDED.geometry_url,
                        raw_payload = EXCLUDED.raw_payload
                    WHERE EXCLUDED.geometry_url IS NOT NULL
                        AND (typhoon_episode.source_modified_at IS NULL
                            OR typhoon_episode.source_modified_at < EXCLUDED.source_modified_at
                            OR (typhoon_episode.source_modified_at = EXCLUDED.source_modified_at
                                AND NOT COALESCE(typhoon_episode.geometry_url ~ '[^[:space:]]', FALSE)))
                """, parameters);

        if (changedEpisodes > 0) {
            clearSupersededGeometryWork(stormId);
        }
    }

    private void clearSupersededGeometryWork(UUID stormId) {
        // Episode IDs order revisions even when their event metadata timestamps are identical.
        jdbc.update("""
                UPDATE typhoon_episode
                SET geometry_fetch_pending = FALSE
                WHERE disaster_event_id = :stormId
                  AND geometry_fetch_pending
                  AND id <> (
                      SELECT id FROM typhoon_episode
                      WHERE disaster_event_id = :stormId
                      ORDER BY gdacs_episode_id DESC, upstream_source ASC
                      LIMIT 1
                  )
                """, new MapSqlParameterSource("stormId", stormId));
    }

    private OffsetDateTime sourceTimestamp(LocalDateTime timestamp) {
        // Interpret offset-less GDACS dates as UTC, in line with the event reports.
        return timestamp == null ? null : timestamp.atOffset(ZoneOffset.UTC);
    }
}
