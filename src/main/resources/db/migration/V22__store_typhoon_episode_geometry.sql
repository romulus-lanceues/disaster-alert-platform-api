ALTER TABLE typhoon_episode
    ADD COLUMN geometry_payload JSONB,
    ADD COLUMN geometry_fetched_at TIMESTAMPTZ,
    ADD COLUMN geometry_source_url TEXT,
    ADD COLUMN geometry_source_modified_at TIMESTAMPTZ,
    ADD COLUMN geometry_attempted_at TIMESTAMPTZ;

CREATE INDEX idx_pending_typhoon_geometry
    ON typhoon_episode (geometry_attempted_at ASC NULLS FIRST, id)
    WHERE geometry_fetch_pending;
