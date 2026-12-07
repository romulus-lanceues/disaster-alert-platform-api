CREATE TABLE gdacs_search_checkpoint (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    covered_through TIMESTAMPTZ,
    bootstrap_started_at TIMESTAMPTZ,

    CONSTRAINT gdacs_search_checkpoint_state_check
        CHECK ((covered_through IS NULL) <> (bootstrap_started_at IS NULL))
);

ALTER TABLE typhoon
    ADD COLUMN gdacs_current BOOLEAN,
    ADD COLUMN gdacs_status_episode_id BIGINT,
    ADD COLUMN gdacs_status_source TEXT,
    ADD COLUMN gdacs_status_modified_at TIMESTAMPTZ,
    ADD COLUMN gdacs_status_from_detail BOOLEAN NOT NULL DEFAULT FALSE;

-- Keep cancelled work resumable only when the same advisory becomes current again.
ALTER TABLE typhoon_episode ADD COLUMN geometry_fetch_paused BOOLEAN NOT NULL DEFAULT FALSE;

WITH latest_episodes AS (
    SELECT DISTINCT ON (disaster_event_id) disaster_event_id, gdacs_episode_id, upstream_source,
        source_modified_at, raw_payload #> '{properties,iscurrent}' AS current_status
    FROM typhoon_episode
    ORDER BY disaster_event_id, gdacs_episode_id DESC, upstream_source ASC
)
UPDATE typhoon storm
SET gdacs_current = CAST(latest.current_status AS BOOLEAN),
    gdacs_status_episode_id = latest.gdacs_episode_id,
    gdacs_status_source = latest.upstream_source,
    gdacs_status_modified_at = latest.source_modified_at
FROM latest_episodes latest
WHERE storm.disaster_event_id = latest.disaster_event_id
  AND jsonb_typeof(latest.current_status) = 'boolean';

UPDATE typhoon_episode episode
SET geometry_fetch_pending = FALSE, geometry_fetch_paused = TRUE
FROM typhoon storm
WHERE episode.disaster_event_id = storm.disaster_event_id
  AND episode.gdacs_episode_id = storm.gdacs_status_episode_id
  AND episode.upstream_source = storm.gdacs_status_source
  AND storm.gdacs_current IS FALSE
  AND episode.geometry_fetch_pending;
