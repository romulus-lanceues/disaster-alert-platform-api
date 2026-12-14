ALTER TABLE typhoon_episode
    ADD COLUMN timed_forecast_payload JSONB,
    ADD COLUMN bulletin_retry_at TIMESTAMPTZ;

-- V22 may have completed the current geometry before bulletin work existed.
WITH latest AS (
    SELECT DISTINCT ON (disaster_event_id) id
    FROM typhoon_episode
    ORDER BY disaster_event_id, gdacs_episode_id DESC, upstream_source ASC
)
UPDATE typhoon_episode e
SET bulletin_retry_at = CURRENT_TIMESTAMP,
    -- Keep completed V22 geometry ready if the same inactive episode becomes current again.
    geometry_fetch_paused = (storm.gdacs_status_episode_id = e.gdacs_episode_id
        AND storm.gdacs_status_source = e.upstream_source AND storm.gdacs_current IS FALSE) IS TRUE
FROM latest, typhoon storm, disaster_events event
WHERE e.id = latest.id AND e.disaster_event_id = storm.disaster_event_id
  AND event.id = e.disaster_event_id AND event.source = 'GDACS'
  AND e.upstream_source = 'JTWC' AND NOT e.geometry_fetch_pending AND NOT e.geometry_fetch_paused
  AND e.geometry_source_url = e.geometry_url AND e.geometry_source_modified_at = e.source_modified_at
  AND e.last_observed_modified_at = e.source_modified_at
  AND e.geometry_payload @> '{"features":[{"properties":{"forecast":true},"geometry":{"type":"LineString"}}]}'
  AND (storm.gdacs_status_episode_id IS NULL OR storm.gdacs_status_episode_id < e.gdacs_episode_id
       OR (storm.gdacs_status_episode_id = e.gdacs_episode_id
           AND (storm.gdacs_status_source > e.upstream_source
                OR (storm.gdacs_status_source = e.upstream_source
                    AND (storm.gdacs_status_modified_at IS NULL OR storm.gdacs_status_modified_at <= e.source_modified_at)))));

CREATE INDEX idx_due_gdacs_bulletins ON typhoon_episode (bulletin_retry_at, id)
    WHERE bulletin_retry_at IS NOT NULL;

CREATE TABLE gdacs_forecast_revision (
    episode_id UUID NOT NULL REFERENCES typhoon_episode(id) ON DELETE CASCADE,
    geometry_source_modified_at TIMESTAMPTZ NOT NULL,
    timed_forecast_payload JSONB NOT NULL,
    PRIMARY KEY (episode_id, geometry_source_modified_at)
);

CREATE TABLE gdacs_forecast_observation (
    episode_id UUID NOT NULL REFERENCES typhoon_episode(id) ON DELETE CASCADE,
    geometry_source_modified_at TIMESTAMPTZ NOT NULL,
    alert_rule_id UUID NOT NULL REFERENCES alert_rules(id) ON DELETE CASCADE,
    observation_kind TEXT NOT NULL CHECK (observation_kind IN ('ADVISORY', 'PROXIMITY')),
    forecast_source_url TEXT NOT NULL,
    forecast_issued_at TIMESTAMPTZ NOT NULL,
    evaluated_at TIMESTAMPTZ NOT NULL,
    window_end_at TIMESTAMPTZ NOT NULL,
    radius_meters DOUBLE PRECISION NOT NULL,
    segment_start_at TIMESTAMPTZ NOT NULL,
    segment_end_at TIMESTAMPTZ NOT NULL,
    segment GEOGRAPHY(Geometry, 4326) NOT NULL,
    distance_meters DOUBLE PRECISION NOT NULL,
    closest_approach_at TIMESTAMPTZ NOT NULL,
    lead_seconds DOUBLE PRECISION GENERATED ALWAYS AS
        (EXTRACT(EPOCH FROM (closest_approach_at - evaluated_at))) STORED,
    PRIMARY KEY (episode_id, geometry_source_modified_at, alert_rule_id, observation_kind),
    CONSTRAINT gdacs_observation_approach CHECK (
        evaluated_at <= segment_start_at AND segment_end_at <= window_end_at
        AND closest_approach_at BETWEEN segment_start_at AND segment_end_at
    )
);

CREATE INDEX idx_gdacs_forecast_observation_rule ON gdacs_forecast_observation (alert_rule_id);
