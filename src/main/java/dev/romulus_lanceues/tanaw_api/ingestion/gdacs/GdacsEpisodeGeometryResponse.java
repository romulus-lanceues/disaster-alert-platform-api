package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record GdacsEpisodeGeometryResponse(UUID disasterEventId, long gdacsEventId, long gdacsEpisodeId,
                                          String upstreamSource, boolean geometryFetchPending,
                                          Instant geometryFetchedAt, Instant geometrySourceModifiedAt,
                                          Instant lastObservedModifiedAt, boolean geometryMatchesLatestObservation,
                                          boolean forecastValidTimesVerified, List<JsonNode> observedTrack,
                                          List<JsonNode> forecastTrack) {}
