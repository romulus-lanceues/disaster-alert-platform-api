package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

@Service
@RequiredArgsConstructor
@Slf4j
class GdacsSyncOrchestrator {

    private final GdacsClient client;

    @Scheduled(fixedDelayString = "${gdacs.poll-interval}", initialDelayString = "${gdacs.poll-interval}")
    public void sync() {
        try {
            var response = client.fetchRecentCyclones();
            log.info("GDACS poll discovered {} tropical cyclone feature(s)", response.features().size());
            if (response.rejectedFeatureCount() > 0) {
                log.warn("GDACS poll skipped {} malformed feature(s). The next poll will fetch the feed again.",
                        response.rejectedFeatureCount());
            }
        } catch (RestClientException ex) {
            log.warn("GDACS poll failed ({}). Will retry on the next poll.", ex.getClass().getSimpleName());
        }
    }
}
