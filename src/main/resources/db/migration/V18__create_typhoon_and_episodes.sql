CREATE TABLE typhoon (
    disaster_event_id UUID PRIMARY KEY,
    disaster_type VARCHAR(30) NOT NULL DEFAULT 'TYPHOON',

    CONSTRAINT chk_typhoon_type CHECK (disaster_type = 'TYPHOON'),
    CONSTRAINT fk_typhoon_event FOREIGN KEY (disaster_event_id, disaster_type)
        REFERENCES disaster_events (id, disaster_type) ON DELETE CASCADE
);

CREATE TABLE typhoon_episode (
    id UUID PRIMARY KEY,
    disaster_event_id UUID NOT NULL REFERENCES typhoon (disaster_event_id) ON DELETE CASCADE,
    gdacs_episode_id BIGINT NOT NULL,
    upstream_source TEXT NOT NULL,
    source_event_name TEXT,
    source_from_at TIMESTAMPTZ,
    source_to_at TIMESTAMPTZ,
    source_modified_at TIMESTAMPTZ,
    geometry_url TEXT,
    raw_payload JSONB NOT NULL,

    CONSTRAINT uk_typhoon_episode_source UNIQUE (disaster_event_id, upstream_source, gdacs_episode_id)
);
