CREATE TABLE pagasa_issuance (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    publisher TEXT NOT NULL DEFAULT 'PAGASA' CHECK (publisher = 'PAGASA'),
    product_type TEXT NOT NULL CHECK (product_type IN ('ADVISORY', 'BULLETIN')),
    local_name TEXT,
    international_name TEXT,
    issue_number INTEGER NOT NULL CHECK (issue_number > 0),
    issued_at TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ CHECK (valid_until > issued_at),
    statement TEXT,
    sha256 TEXT NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    review_status TEXT NOT NULL DEFAULT 'PENDING' CHECK (review_status IN ('PENDING', 'APPROVED', 'REJECTED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (product_type, sha256),
    CHECK ((product_type = 'ADVISORY' AND international_name IS NOT NULL AND statement IS NOT NULL)
        OR (product_type = 'BULLETIN' AND local_name IS NOT NULL AND statement IS NULL))
);

-- A successfully parsed bulletin with no rows explicitly declared no active signals.
CREATE TABLE pagasa_wind_signal (
    issuance_id BIGINT NOT NULL REFERENCES pagasa_issuance,
    signal_level SMALLINT NOT NULL CHECK (signal_level BETWEEN 1 AND 5),
    affected_areas TEXT NOT NULL CHECK (btrim(affected_areas) <> ''),
    PRIMARY KEY (issuance_id, signal_level)
);

-- Keep one association per URL and revision, even when a URL reverts to older bytes.
CREATE SEQUENCE pagasa_source_observation;
CREATE TABLE pagasa_document_source (
    issuance_id BIGINT NOT NULL REFERENCES pagasa_issuance,
    source_url TEXT NOT NULL,
    etag TEXT,
    last_modified TEXT,
    observation BIGINT NOT NULL DEFAULT nextval('pagasa_source_observation'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (issuance_id, source_url)
);

ALTER SEQUENCE pagasa_source_observation OWNED BY pagasa_document_source.observation;
CREATE INDEX pagasa_latest_source ON pagasa_document_source (source_url, observation DESC);
