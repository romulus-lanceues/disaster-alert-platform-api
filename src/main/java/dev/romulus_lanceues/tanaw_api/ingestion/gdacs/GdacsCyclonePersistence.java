package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeatureProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.OffsetDateTime;

@Service
@RequiredArgsConstructor
class GdacsCyclonePersistence {

    private static final Duration BULLETIN_RETRY_DELAY = Duration.ofMinutes(5);

    private final GdacsCycloneRepository repository;
    private final GdacsForecastMatchRepository forecastMatches;
    private final ObjectMapper objectMapper;

    @Transactional
    public void storeGeometry(GdacsGeometryRequest request, GdacsEpisodeGeometry geometry, GdacsTimedForecast forecast,
                              OffsetDateTime fetchedAt) {
        // Serialize with episode discovery, then recheck the queued revision after the HTTP request.
        repository.lockEvent(request.eventId());
        boolean savedLatestRevision = repository.storeGeometry(request, geometry,
                forecast == null ? null : objectMapper.writeValueAsString(forecast), fetchedAt,
                nextRetry(request, geometry, forecast, fetchedAt));
        if (savedLatestRevision && forecast != null) {
            recordForecast(request, forecast, fetchedAt);
        }
    }

    @Transactional
    public GdacsEpisodeGeometry prepareBulletinRetry(GdacsGeometryRequest request, OffsetDateTime now) {
        repository.lockEvent(request.eventId());
        // A bulletin received before issue is already verified. Consume it and match atomically.
        var deferred = repository.takeDueForecast(request, now);
        if (deferred.isPresent()) {
            var forecast = objectMapper.readValue(deferred.get(), GdacsTimedForecast.class);
            forecastMatches.recordObservations(request, forecast, now);
            return null;
        }
        return repository.findDueBulletinGeometry(request, now)
                .map(payload -> GdacsEpisodeGeometry.parse(objectMapper.readTree(payload), request))
                .orElse(null);
    }

    @Transactional
    public void storeRetriedBulletin(GdacsGeometryRequest request, GdacsEpisodeGeometry geometry,
                                     GdacsTimedForecast forecast, OffsetDateTime evaluatedAt) {
        repository.lockEvent(request.eventId());
        boolean saved = repository.storeBulletinRetry(request,
                forecast == null ? null : objectMapper.writeValueAsString(forecast), evaluatedAt,
                nextRetry(request, geometry, forecast, evaluatedAt));
        if (saved && forecast != null) {
            recordForecast(request, forecast, evaluatedAt);
        }
    }

    private OffsetDateTime nextRetry(GdacsGeometryRequest request, GdacsEpisodeGeometry geometry,
                                     GdacsTimedForecast forecast, OffsetDateTime now) {
        if (forecast != null) {
            return forecast.issuedAt().isAfter(now.toInstant()) ? forecast.issuedAt().atOffset(now.getOffset()) : null;
        }
        return GdacsClient.supportsBulletin(request, geometry)
                ? now.plus(BULLETIN_RETRY_DELAY) : null;
    }

    private void recordForecast(GdacsGeometryRequest request, GdacsTimedForecast forecast, OffsetDateTime now) {
        repository.retainForecast(request);
        forecastMatches.recordObservations(request, forecast, now);
    }

    @Transactional
    public void recordGeometryFailure(GdacsGeometryRequest request, OffsetDateTime attemptedAt) {
        repository.lockEvent(request.eventId());
        repository.recordGeometryFailure(request, attemptedAt);
    }

    @Transactional
    public void persist(GdacsFeature feature) {
        var properties = validatedObservation(feature);
        repository.lockEvent(properties.eventId());
        persistEpisode(feature, properties, false);
    }

    @Transactional
    public void persistRecovered(GdacsFeature feature) {
        var properties = validatedObservation(feature);
        if (properties.current() == null) {
            throw new IllegalArgumentException("GDACS cyclone detail is missing its current status");
        }
        repository.lockEvent(properties.eventId());
        if (properties.current()) {
            if (repository.isSupersededByDeferredInactiveObservation(properties)) {
                return;
            }
            persistEpisode(feature, properties, true);
            return;
        }
        // Keep an inactive observation even if no storm has been created yet.
        repository.lockStorm(properties.eventId()).ifPresentOrElse(stormId -> {
            if (repository.recordCurrentObservation(stormId, properties, true)) {
                repository.advanceEpisodeObservation(stormId, properties);
            }
            repository.reconcileGeometryEligibility(stormId);
        }, () -> repository.deferInactiveObservation(properties));
    }

    private GdacsFeatureProperties validatedObservation(GdacsFeature feature) {
        var properties = feature.properties();
        if (properties == null || !"TC".equals(properties.eventType()) || properties.eventId() == null
                || properties.episodeId() == null || properties.source() == null || properties.source().isBlank()
                || properties.dateModified() == null) {
            throw new IllegalArgumentException("GDACS cyclone feature is missing required observation data");
        }

        return properties;
    }

    private void persistEpisode(GdacsFeature feature, GdacsFeatureProperties properties, boolean recovering) {
        if (properties.fromDate() == null || feature.rawPayload() == null || feature.rawPayload().isBlank()) {
            throw new IllegalArgumentException("GDACS cyclone feature is missing required persistence data");
        }
        var stormId = repository.upsertStorm(properties, recovering);
        repository.applyDeferredInactiveObservation(stormId, properties.eventId());
        if (recovering) {
            // Check status with a fresh snapshot after the upsert has acquired the storm lock.
            if (repository.isSuperseded(stormId, properties)) {
                return;
            }
            repository.updateRecoveredStormMetadata(stormId, properties);
        }

        repository.upsertEpisode(stormId, feature);
        if (properties.current() != null) {
            repository.recordCurrentObservation(stormId, properties, recovering);
        }
        repository.reconcileGeometryEligibility(stormId);
    }
}
