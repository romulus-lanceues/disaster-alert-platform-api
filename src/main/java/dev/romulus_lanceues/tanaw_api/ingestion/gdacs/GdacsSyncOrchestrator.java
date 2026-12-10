package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClientException;

import java.util.HashSet;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
class GdacsSyncOrchestrator {

    private final GdacsClient client;
    private final GdacsCyclonePersistence persistence;
    private final GdacsCatchUp catchUp;

    @Scheduled(fixedDelayString = "${gdacs.poll-interval}", initialDelayString = "${gdacs.initial-delay}")
    public void sync() {
        var recentPoll = pollRecentCyclones();
        try {
            catchUp.recover(recentPoll.savedEventIds(), recentPoll.complete());
        } catch (RestClientException | IllegalArgumentException | DataAccessException | TransactionException ex) {
            log.warn("GDACS catch-up did not complete ({}). Will retry on the next poll.", ex.getClass().getSimpleName());
        }
    }

    private RecentPoll pollRecentCyclones() {
        GdacsResponse response;
        try {
            response = client.fetchRecentCyclones();
        } catch (RestClientException ex) {
            log.warn("GDACS poll failed (exception={}, cause={}). Will retry on the next poll.",
                    ex.getClass().getSimpleName(), ex.getMostSpecificCause().getClass().getSimpleName());
            return new RecentPoll(Set.of(), false);
        }

        boolean complete = response.rejectedFeatureCount() == 0;
        log.info("GDACS poll discovered {} tropical cyclone feature(s)", response.features().size());
        if (!complete) {
            log.warn("GDACS poll skipped {} malformed feature(s). The next poll will fetch the feed again.",
                    response.rejectedFeatureCount());
        }

        Set<Long> savedEventIds = new HashSet<>();
        for (var feature : response.features()) {
            try {
                persistence.persist(feature);
                savedEventIds.add(feature.properties().eventId());
            } catch (IllegalArgumentException ex) {
                complete = false;
                log.warn("Skipped a GDACS cyclone feature with incomplete persistence data.");
            } catch (DataAccessException | TransactionException ex) {
                complete = false;
                log.warn("Could not persist a GDACS cyclone episode ({}).", ex.getClass().getSimpleName());
            }
        }
        return new RecentPoll(savedEventIds, complete);
    }

    private record RecentPoll(Set<Long> savedEventIds, boolean complete) {}
}
