-- Detail can confirm inactivity before GDACS has supplied enough data to create a storm.
CREATE TABLE gdacs_inactive_detail_observation (
    event_id BIGINT PRIMARY KEY,
    episode_id BIGINT NOT NULL,
    upstream_source TEXT NOT NULL,
    modified_at TIMESTAMPTZ NOT NULL
);

ALTER TABLE typhoon_episode ADD COLUMN last_observed_modified_at TIMESTAMPTZ;

UPDATE typhoon_episode SET last_observed_modified_at = source_modified_at
WHERE source_modified_at IS NOT NULL;
