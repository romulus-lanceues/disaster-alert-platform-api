ALTER TABLE typhoon_episode
    ADD COLUMN geometry_fetch_pending BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_pending_typhoon_geometry_url
        CHECK (NOT geometry_fetch_pending OR COALESCE(geometry_url ~ '[^[:space:]]', FALSE));

WITH latest_episodes AS (
    SELECT DISTINCT ON (disaster_event_id) id
    FROM typhoon_episode
    ORDER BY disaster_event_id, gdacs_episode_id DESC, upstream_source ASC
)
UPDATE typhoon_episode episode
SET geometry_fetch_pending = TRUE
FROM latest_episodes latest
WHERE episode.id = latest.id
  AND episode.geometry_url ~ '[^[:space:]]';
