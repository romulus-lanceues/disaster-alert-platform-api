package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClientException;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

@Service
@Slf4j
class GdacsCatchUp {

    private static final int SEARCH_WINDOW_DAYS = 7;
    private static final int INITIAL_LOOKBACK_DAYS = 3;

    private final GdacsClient client;
    private final GdacsCyclonePersistence persistence;
    private final GdacsCycloneRepository repository;
    private final Clock clock;
    private final Duration downtimeThreshold;

    GdacsCatchUp(GdacsClient client, GdacsCyclonePersistence persistence, GdacsCycloneRepository repository,
                 Clock clock, @Value("${gdacs.poll-interval}") Duration pollInterval) {
        this.client = client;
        this.persistence = persistence;
        this.repository = repository;
        this.clock = clock;
        this.downtimeThreshold = pollInterval.multipliedBy(2);
    }

    void recover(Set<Long> savedEventIds, boolean recentPollComplete) {
        var now = clock.instant().atOffset(ZoneOffset.UTC);
        Set<Long> handledEventIds = new HashSet<>(savedEventIds);
        recoverKnownStorms(handledEventIds);
        recoverMissedStorms(now, handledEventIds, recentPollComplete);
    }

    private void recoverKnownStorms(Set<Long> handledEventIds) {
        for (long eventId : repository.findPotentiallyActiveStorms()) {
            if (!handledEventIds.contains(eventId) && recoverStorm(eventId)) {
                handledEventIds.add(eventId);
            }
        }
    }

    private void recoverMissedStorms(OffsetDateTime now, Set<Long> handledEventIds, boolean recentPollComplete) {
        var checkpoint = repository.readSearchCheckpoint().orElse(null);

        if (checkpoint != null && Duration.between(checkpoint, now).compareTo(downtimeThreshold) < 0) {
            if (recentPollComplete) {
                repository.advanceSearchCheckpoint(checkpoint, now);
            }
            return;
        }

        var searchThrough = now;
        var searchStart = checkpoint;
        if (checkpoint == null) {
            searchThrough = repository.beginSearchBootstrap(now).orElse(null);
            if (searchThrough == null) {
                // Another instance published the initial checkpoint.
                return;
            }
            searchStart = searchThrough.minusDays(INITIAL_LOOKBACK_DAYS);
        }

        // Include the previous date and all UTC timestamps on the last day.
        LocalDate fromDate = searchStart.toLocalDate().minusDays(1);
        LocalDate lastDate = searchThrough.toLocalDate();
        LocalDate windowEnd = fromDate.plusDays(SEARCH_WINDOW_DAYS);
        boolean coversLastDate = !windowEnd.isBefore(lastDate);
        LocalDate toDate = coversLastDate ? lastDate.plusDays(1) : windowEnd;

        if (recoverDiscoveredStorms(discoverStorms(fromDate, toDate), handledEventIds)) {
            var coveredThrough = coversLastDate ? searchThrough : windowEnd.atStartOfDay().atOffset(ZoneOffset.UTC);
            repository.advanceSearchCheckpoint(checkpoint, coveredThrough);
        }
    }

    private boolean recoverDiscoveredStorms(Set<Long> discoveredStormIds, Set<Long> handledEventIds) {
        boolean windowComplete = true;
        for (long eventId : discoveredStormIds) {
            if (!handledEventIds.contains(eventId) && !recoverStorm(eventId)) {
                windowComplete = false;
            }
        }
        return windowComplete;
    }

    private boolean recoverStorm(long eventId) {
        try {
            var detail = client.fetchLatestCyclone(eventId);
            if (detail.isEmpty()) {
                log.warn("GDACS returned no detail for storm {}. Will retry.", eventId);
                return false;
            }
            persistence.persistRecovered(detail.get());
            return true;
        } catch (RestClientException | IllegalArgumentException | DataAccessException | TransactionException ex) {
            log.debug("Could not recover GDACS storm {} ({}).", eventId, ex.getClass().getSimpleName());
            return false;
        }
    }

    private Set<Long> discoverStorms(LocalDate fromDate, LocalDate toDate) {
        var scan = readSearchWindow(fromDate, toDate);
        // Offset pagination can skip a storm if an update moves it onto a page already read.
        if (scan.paginated() && !scan.eventIds().equals(readSearchWindow(fromDate, toDate).eventIds())) {
            throw new RestClientException("GDACS catch-up search changed between scans");
        }
        return scan.eventIds();
    }

    private SearchScan readSearchWindow(LocalDate fromDate, LocalDate toDate) {
        Set<Long> stormIds = new LinkedHashSet<>();
        Set<Set<Long>> fullPages = new HashSet<>();
        int pageSize = GdacsClient.MAX_SEARCH_PAGE_SIZE;
        for (int page = 1; ; page++) {
            var result = client.searchCyclones(fromDate, toDate, page, pageSize);
            stormIds.addAll(result.eventIds());
            if (result.upstreamFeatureCount() < pageSize) {
                return new SearchScan(stormIds, page > 1);
            }
            if (!fullPages.add(Set.copyOf(result.eventIds()))) {
                throw new RestClientException("GDACS catch-up search repeated a full page");
            }
        }
    }

    private record SearchScan(Set<Long> eventIds, boolean paginated) {}
}
