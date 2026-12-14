package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;

import java.time.Clock;
import java.time.OffsetDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
class GdacsGeometryWorker {

    private static final int BATCH_SIZE = 16;

    private final GdacsClient client;
    private final GdacsCycloneRepository repository;
    private final GdacsCyclonePersistence persistence;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${gdacs.geometry-poll-interval}",
            initialDelayString = "${gdacs.geometry-initial-delay}")
    public void fetchPending() {
        for (var request : repository.findPendingGeometry(BATCH_SIZE)) {
            try {
                if (repository.isGeometryPending(request)) {
                    fetch(request);
                }
            } catch (DataAccessException | TransactionException ex) {
                log.warn("Could not update GDACS geometry work for storm {}, episode {} ({}).",
                        request.eventId(), request.gdacsEpisodeId(), ex.getClass().getSimpleName());
            }
        }
        for (var request : repository.findDueBulletins(OffsetDateTime.now(clock), BATCH_SIZE)) {
            try {
                var geometry = persistence.prepareBulletinRetry(request, OffsetDateTime.now(clock));
                if (geometry != null) {
                    var forecast = fetchBulletin(request, geometry);
                    persistence.storeRetriedBulletin(request, geometry, forecast, OffsetDateTime.now(clock));
                }
            } catch (DataAccessException | TransactionException | RestClientException | JacksonException ex) {
                log.warn("Could not retry GDACS bulletin for storm {}, episode {} ({}).",
                        request.eventId(), request.gdacsEpisodeId(), ex.getClass().getSimpleName());
            }
        }
    }

    private GdacsTimedForecast fetchBulletin(GdacsGeometryRequest request, GdacsEpisodeGeometry geometry) {
        try {
            return client.fetchTimedForecast(request, geometry).orElse(null);
        } catch (RestClientException ex) {
            log.warn("Could not fetch the GDACS bulletin for storm {}, episode {} ({}).",
                    request.eventId(), request.gdacsEpisodeId(), ex.getClass().getSimpleName());
            return null;
        }
    }

    private void fetch(GdacsGeometryRequest request) {
        GdacsEpisodeGeometry geometry;
        try {
            geometry = client.fetchGeometry(request);
        } catch (RestClientException ex) {
            persistence.recordGeometryFailure(request, OffsetDateTime.now(clock));
            log.warn("GDACS geometry fetch failed for storm {}, episode {} (exception={}, cause={}). Will retry while current.",
                    request.eventId(), request.gdacsEpisodeId(), ex.getClass().getSimpleName(),
                    ex.getMostSpecificCause().getClass().getSimpleName());
            return;
        }
        var forecast = fetchBulletin(request, geometry);
        try {
            persistence.storeGeometry(request, geometry, forecast, OffsetDateTime.now(clock));
        } catch (DataAccessException | TransactionException ex) {
            log.warn("Could not store GDACS geometry for storm {}, episode {} ({}).",
                    request.eventId(), request.gdacsEpisodeId(), ex.getClass().getSimpleName());
            // Record retry order separately, after the payload write has rolled back.
            persistence.recordGeometryFailure(request, OffsetDateTime.now(clock));
        }
    }
}
