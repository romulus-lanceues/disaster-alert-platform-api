package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.disaster.DisasterEventNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
class GdacsEpisodeGeometryService {

    private final GdacsCycloneRepository repository;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public GdacsEpisodeGeometryResponse getGeometry(long eventId, long episodeId, String upstreamSource) {
        var episode = repository.findEpisodeGeometry(eventId, episodeId, upstreamSource)
                .orElseThrow(() -> new DisasterEventNotFoundException("GDACS typhoon episode not found."));
        var revision = episode.savedRevision();
        var geometry = readStoredGeometry(episode);

        // GeoJSON track labels are available for display, but do not give valid times for the positions.
        return new GdacsEpisodeGeometryResponse(episode.disasterEventId(), eventId, episodeId, upstreamSource,
                episode.fetchPending(), toInstant(episode.fetchedAt()), toInstant(revision.sourceModifiedAt()),
                toInstant(episode.lastObservedModifiedAt()), geometry != null && episode.matchesLatestObservation(),
                false, geometry == null ? List.of() : geometry.observedTrack(),
                geometry == null ? List.of() : geometry.forecastTrack());
    }

    private GdacsEpisodeGeometry readStoredGeometry(GdacsCycloneRepository.StoredEpisodeGeometry episode) {
        if (episode.payload() == null) {
            return null;
        }
        try {
            return GdacsEpisodeGeometry.parse(objectMapper.readTree(episode.payload()), episode.savedRevision());
        } catch (JacksonException | RestClientException ex) {
            log.warn("Could not read stored GDACS geometry for episode {} ({}).",
                    episode.savedRevision().episodeId(), ex.getClass().getSimpleName());
            return null;
        }
    }

    private Instant toInstant(OffsetDateTime timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
