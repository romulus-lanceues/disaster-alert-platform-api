package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import java.time.OffsetDateTime;
import java.util.UUID;

record GdacsGeometryRequest(UUID episodeId, long eventId, long gdacsEpisodeId, String upstreamSource,
                            String url, OffsetDateTime sourceModifiedAt) {}
