package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClientException;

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
        try {
            persistence.storeGeometry(request, geometry, OffsetDateTime.now(clock));
        } catch (DataAccessException | TransactionException ex) {
            log.warn("Could not store GDACS geometry for storm {}, episode {} ({}).",
                    request.eventId(), request.gdacsEpisodeId(), ex.getClass().getSimpleName());
            // Record retry order separately, after the payload write has rolled back.
            persistence.recordGeometryFailure(request, OffsetDateTime.now(clock));
        }
    }
}
