package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClientException;

@Service
@RequiredArgsConstructor
@Slf4j
class GdacsSyncOrchestrator {

    private final GdacsClient client;
    private final GdacsCyclonePersistence persistence;

    @Scheduled(fixedDelayString = "${gdacs.poll-interval}", initialDelayString = "${gdacs.initial-delay}")
    public void sync() {
        try {
            var response = client.fetchRecentCyclones();
            log.info("GDACS poll discovered {} tropical cyclone feature(s)", response.features().size());
            if (response.rejectedFeatureCount() > 0) {
                log.warn("GDACS poll skipped {} malformed feature(s). The next poll will fetch the feed again.",
                        response.rejectedFeatureCount());
            }
            for (var feature : response.features()) {
                try {
                    persistence.persist(feature);
                } catch (IllegalArgumentException ex) {
                    log.warn("Skipped a GDACS cyclone feature with incomplete persistence data.");
                } catch (DataAccessException | TransactionException ex) {
                    log.warn("Could not persist a GDACS cyclone episode ({}).", ex.getClass().getSimpleName());
                }
            }
        } catch (RestClientException ex) {
            log.warn("GDACS poll failed ({}). Will retry on the next poll.", ex.getClass().getSimpleName());
        }
    }
}
