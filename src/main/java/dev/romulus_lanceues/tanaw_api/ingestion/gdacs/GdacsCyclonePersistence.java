package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class GdacsCyclonePersistence {

    private final GdacsCycloneRepository repository;

    @Transactional
    public void persist(GdacsFeature feature) {
        var properties = feature.properties();
        if (properties == null || !"TC".equals(properties.eventType()) || properties.eventId() == null
                || properties.episodeId() == null || properties.source() == null || properties.source().isBlank()
                || properties.fromDate() == null || properties.dateModified() == null
                || feature.rawPayload() == null || feature.rawPayload().isBlank()) {
            throw new IllegalArgumentException("GDACS cyclone feature is missing required persistence data");
        }

        var stormId = repository.upsertStorm(properties);
        repository.upsertEpisode(stormId, feature);
    }
}
