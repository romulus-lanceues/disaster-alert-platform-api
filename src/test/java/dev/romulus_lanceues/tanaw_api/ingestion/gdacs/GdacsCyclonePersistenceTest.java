package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.auth.TestJwtFactory;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.GdacsClient.SearchPage;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsResponse;
import dev.romulus_lanceues.tanaw_api.ingestion.usgs.UsgsSyncOrchestrator;
import dev.romulus_lanceues.tanaw_api.notification.destination.NotificationTestCryptoConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

@SpringBootTest(properties = "security.jwt.secret=" + TestJwtFactory.DEFAULT_SECRET)
@Import(NotificationTestCryptoConfig.class)
@Testcontainers
class GdacsCyclonePersistenceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("postgis/postgis:18-3.6").asCompatibleSubstituteFor("postgres"));

    @Autowired
    private GdacsSyncOrchestrator orchestrator;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private GdacsCycloneRepository repository;

    @Autowired
    private GdacsCyclonePersistence persistence;

    @MockitoBean
    private GdacsClient client;

    @MockitoBean
    private UsgsSyncOrchestrator usgsSyncOrchestrator;

    @BeforeEach
    void defaultHistoricalSearchToAnEmptyPage() {
        given(client.searchCyclones(any(), any(), anyInt(), anyInt()))
                .willReturn(new SearchPage(List.of(), 0));
    }

    @Test
    void persistsLateEpisodesAndReusesTheStormAndEpisodeOnReplay() throws IOException {
        var episode38 = episode(38);
        var episode19 = episode(19);
        given(client.fetchRecentCyclones()).willReturn(
                new GdacsResponse(List.of(episode38), 1, 0),
                new GdacsResponse(List.of(episode19), 1, 0),
                new GdacsResponse(List.of(episode38), 1, 0));

        orchestrator.sync();
        UUID stormId = jdbc.queryForObject("""
                SELECT id FROM disaster_events
                WHERE source = 'GDACS' AND external_id = '1001234' AND disaster_type = 'TYPHOON'
                """, UUID.class);
        UUID episodeId = jdbc.queryForObject("""
                SELECT id FROM typhoon_episode WHERE disaster_event_id = ? AND gdacs_episode_id = 38
                """, UUID.class, stormId);

        orchestrator.sync();
        orchestrator.sync();

        assertThat(jdbc.queryForList("SELECT disaster_event_id FROM typhoon WHERE disaster_event_id = ?",
                UUID.class, stormId))
                .containsExactly(stormId);
        assertThat(jdbc.queryForList("""
                SELECT gdacs_episode_id FROM typhoon_episode WHERE disaster_event_id = ?
                """, Long.class, stormId)).containsExactlyInAnyOrder(19L, 38L);
        assertThat(pendingGeometryEpisodes("1001234")).containsExactly(38L);
        assertThat(jdbc.queryForObject("""
                SELECT id FROM typhoon_episode WHERE disaster_event_id = ? AND gdacs_episode_id = 38
                """, UUID.class, stormId)).isEqualTo(episodeId);
        assertThat(jdbc.queryForObject("""
                SELECT raw_payload #>> '{properties,eventname}' FROM typhoon_episode WHERE id = ?
                """, String.class, episodeId)).isEqualTo("FUNG-WONG-25");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications", Long.class)).isZero();
    }

    @Test
    void usesTheCorrectedStormStartDateFromNewerMetadata() throws IOException {
        var original = episode(38, properties -> properties.put("eventid", 1001235));
        var correction = episode(39, properties -> {
            properties.put("eventid", 1001235);
            properties.put("fromdate", "2025-11-04T12:00:00");
            properties.put("datemodified", "2026-02-12T15:18:59.037");
        });
        given(client.fetchRecentCyclones()).willReturn(
                new GdacsResponse(List.of(original), 1, 0),
                new GdacsResponse(List.of(correction), 1, 0),
                new GdacsResponse(List.of(original), 1, 0));

        orchestrator.sync();
        orchestrator.sync();
        orchestrator.sync();

        assertThat(jdbc.queryForObject("""
                SELECT occurred_at FROM disaster_events WHERE source = 'GDACS' AND external_id = '1001235'
                """, OffsetDateTime.class)).isEqualTo(OffsetDateTime.parse("2025-11-04T12:00:00Z"));
    }

    @Test
    void fillsMissingGeometryAndProtectsNewerEpisodeGeometryFromReplay() throws IOException {
        var original = episode(38, properties -> {
            properties.put("eventid", 1001236);
            ((ObjectNode) properties.path("url")).put("geometry", " \t\r\n");
        });
        var filled = episode(38, properties -> properties.put("eventid", 1001236));
        var metadataRevision = episode(38, properties -> {
            properties.put("eventid", 1001236);
            properties.put("datemodified", "2026-02-11T16:18:59.037");
        });
        var correction = episode(38, properties -> {
            properties.put("eventid", 1001236);
            properties.put("datemodified", "2026-02-12T15:18:59.037");
            var urls = (ObjectNode) properties.path("url");
            urls.put("geometry", urls.path("geometry").asString() + "&polygontype=track");
        });
        var newerWithoutGeometry = episode(38, properties -> {
            properties.put("eventid", 1001236);
            properties.put("datemodified", "2026-02-13T15:18:59.037");
            ((ObjectNode) properties.path("url")).put("geometry", "\t\n");
        });
        given(client.fetchRecentCyclones()).willReturn(
                new GdacsResponse(List.of(original), 1, 0),
                new GdacsResponse(List.of(filled), 1, 0),
                new GdacsResponse(List.of(metadataRevision), 1, 0),
                new GdacsResponse(List.of(correction), 1, 0),
                new GdacsResponse(List.of(filled, newerWithoutGeometry), 2, 0));

        orchestrator.sync();
        UUID episodeId = jdbc.queryForObject("""
                SELECT e.id FROM typhoon_episode e
                JOIN disaster_events d ON d.id = e.disaster_event_id
                WHERE d.source = 'GDACS' AND d.external_id = '1001236'
                """, UUID.class);
        assertThat(geometryUrl(episodeId)).isNull();
        assertThat(pendingGeometryEpisodes("1001236")).isEmpty();

        // V18 allowed a whitespace-only URL to be stored before pending work was tracked.
        jdbc.update("UPDATE typhoon_episode SET geometry_url = ? WHERE id = ?", "\t\n", episodeId);
        orchestrator.sync();
        assertThat(geometryUrl(episodeId)).isEqualTo(filled.properties().url().geometry());
        assertThat(pendingGeometryEpisodes("1001236")).containsExactly(38L);

        jdbc.update("UPDATE typhoon_episode SET geometry_fetch_pending = FALSE WHERE id = ?", episodeId);
        orchestrator.sync();
        // GDACS can replace the episode geometry while keeping the same URL.
        assertThat(geometryUrl(episodeId)).isEqualTo(filled.properties().url().geometry());
        assertThat(pendingGeometryEpisodes("1001236")).containsExactly(38L);
        assertThat(jdbc.queryForObject("SELECT source_modified_at FROM typhoon_episode WHERE id = ?",
                OffsetDateTime.class, episodeId)).isEqualTo(OffsetDateTime.parse("2026-02-11T16:18:59.037Z"));
        orchestrator.sync();
        orchestrator.sync();

        assertThat(pendingGeometryEpisodes("1001236")).containsExactly(38L);
        assertThat(geometryUrl(episodeId)).isEqualTo(correction.properties().url().geometry());
        assertThat(jdbc.queryForObject("""
                SELECT raw_payload #>> '{properties,url,geometry}' FROM typhoon_episode WHERE id = ?
                """, String.class, episodeId)).isEqualTo(correction.properties().url().geometry());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications", Long.class)).isZero();
    }

    @Test
    void supersedesPendingGeometryEvenIfTheSuccessorHasNoUrl() throws IOException {
        var original = episode(38, properties -> properties.put("eventid", 1001237));
        var successorWithoutUrl = episode(39, properties -> {
            properties.put("eventid", 1001237);
            ((ObjectNode) properties.path("url")).remove("geometry");
        });
        var olderCorrection = episode(38, properties -> {
            properties.put("eventid", 1001237);
            properties.put("datemodified", "2026-02-13T15:18:59.037");
            var urls = (ObjectNode) properties.path("url");
            urls.put("geometry", urls.path("geometry").asString() + "&polygontype=track");
        });
        var successorWithUrl = episode(39, properties -> properties.put("eventid", 1001237));
        given(client.fetchRecentCyclones()).willReturn(
                new GdacsResponse(List.of(original), 1, 0),
                new GdacsResponse(List.of(successorWithoutUrl), 1, 0),
                new GdacsResponse(List.of(olderCorrection), 1, 0),
                new GdacsResponse(List.of(successorWithUrl), 1, 0));

        orchestrator.sync();
        assertThat(pendingGeometryEpisodes("1001237")).containsExactly(38L);
        orchestrator.sync();
        assertThat(pendingGeometryEpisodes("1001237")).isEmpty();
        orchestrator.sync();
        assertThat(pendingGeometryEpisodes("1001237")).isEmpty();
        orchestrator.sync();
        assertThat(pendingGeometryEpisodes("1001237")).containsExactly(39L);
    }

    private List<Long> pendingGeometryEpisodes(String eventId) {
        return jdbc.queryForList("""
                SELECT e.gdacs_episode_id FROM typhoon_episode e
                JOIN disaster_events d ON d.id = e.disaster_event_id
                WHERE d.source = 'GDACS' AND d.external_id = ? AND e.geometry_fetch_pending
                """, Long.class, eventId);
    }

    @Test
    void recoversKnownCurrentStormsAndStopsLookingUpConfirmedInactiveStorms() throws IOException {
        var latest = currentEpisode(1001240L, 41, true);
        var inactive = currentEpisode(1001240L, 42, false);
        var alreadySuperseded = currentEpisode(1001240L, 39, true);
        persistence.persist(currentEpisode(1001240L, 40, true));
        given(client.fetchLatestCyclone(1001240L)).willReturn(
                Optional.of(latest), Optional.of(alreadySuperseded), Optional.of(inactive));
        var catchUp = catchUpAt(OffsetDateTime.parse("2025-11-12T12:00:00Z"));

        try {
            catchUp.recover(Set.of(), false);
            catchUp.recover(Set.of(), false);
            assertThat(pendingGeometryEpisodes("1001240")).containsExactly(41L);

            catchUp.recover(Set.of(), false);
            assertThat(pendingGeometryEpisodes("1001240")).isEmpty();
            persistence.persist(latest);
            catchUp.recover(Set.of(), false);

            then(client).should(times(3)).fetchLatestCyclone(1001240L);
            assertThat(storedEpisodes("1001240")).containsExactly(40L, 41L);
            assertThat(pendingGeometryEpisodes("1001240")).isEmpty();
            assertThat(jdbc.queryForObject("""
                    SELECT e.geometry_url FROM typhoon_episode e
                    JOIN disaster_events d ON d.id = e.disaster_event_id
                    WHERE d.source = 'GDACS' AND d.external_id = '1001240' AND e.gdacs_episode_id = 41
                    """, String.class)).isEqualTo(latest.properties().url().geometry());
        } finally {
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = '1001240'");
        }
    }

    @Test
    void recoversAReactivatedEpisodeWithoutAGeometryOrTimestampChange() throws IOException {
        var inactive = currentEpisode(1001250L, 40, false);
        var reactivated = episode(40, properties -> {
            properties.put("eventid", 1001250L);
            properties.put("iscurrent", true);
            ((ObjectNode) properties.path("url")).remove("geometry");
        });
        var successor = currentEpisode(1001250L, 41, true);
        var catchUp = catchUpAt(OffsetDateTime.parse("2025-11-12T12:00:00Z"));
        given(client.fetchLatestCyclone(1001250L)).willReturn(Optional.of(successor));

        try {
            persistence.persist(inactive);
            assertThat(pendingGeometryEpisodes("1001250")).isEmpty();
            persistence.persist(reactivated);
            assertThat(pendingGeometryEpisodes("1001250")).containsExactly(40L);
            catchUp.recover(Set.of(), false);

            then(client).should().fetchLatestCyclone(1001250L);
            assertThat(storedEpisodes("1001250")).containsExactly(40L, 41L);
            assertThat(pendingGeometryEpisodes("1001250")).containsExactly(41L);
        } finally {
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = '1001250'");
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = {false, true})
    void recoversKnownStormsWhoseLatestEpisodeOmitsStatus(Boolean earlierStatus) throws IOException {
        long eventId = 1001253L;
        var unknownStatus = episode(41, properties -> properties.put("eventid", eventId));
        var latest = currentEpisode(eventId, 42, true);
        given(client.fetchLatestCyclone(eventId)).willReturn(Optional.of(latest));

        try {
            if (earlierStatus != null) {
                persistence.persist(currentEpisode(eventId, 40, earlierStatus));
            }
            persistence.persist(unknownStatus);
            catchUpAt(OffsetDateTime.parse("2025-11-12T12:00:00Z")).recover(Set.of(), false);

            assertThat(storedEpisodes("1001253")).contains(42L);
            assertThat(pendingGeometryEpisodes("1001253")).containsExactly(42L);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = '1001253'");
        }
    }

    @Test
    void retriesTheSameInitialWindowAfterRestartAcrossUtcMidnight() throws IOException {
        var firstAttempt = OffsetDateTime.parse("2025-11-12T23:55:00Z");
        var restart = OffsetDateTime.parse("2025-11-13T00:10:00Z");
        var from = LocalDate.parse("2025-11-08");
        var to = LocalDate.parse("2025-11-13");
        long eventId = 1001254L;
        var latest = currentEpisode(eventId, 41, true);
        given(client.searchCyclones(from, to, 1, 100))
                .willReturn(new SearchPage(List.of(eventId), 1));
        given(client.fetchLatestCyclone(eventId)).willReturn(Optional.empty(), Optional.of(latest));

        try {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            catchUpAt(firstAttempt, Duration.ofDays(2)).recover(Set.of(), true);
            assertThat(repository.readSearchCheckpoint()).isEmpty();
            assertThat(storedEpisodes("1001254")).isEmpty();

            catchUpAt(restart, Duration.ofDays(2)).recover(Set.of(), true);
            then(client).should(times(2)).searchCyclones(from, to, 1, 100);
            then(client).should(times(2)).fetchLatestCyclone(eventId);
            assertThat(storedEpisodes("1001254")).containsExactly(41L);
            assertThat(pendingGeometryEpisodes("1001254")).containsExactly(41L);
            assertThat(repository.readSearchCheckpoint()).contains(firstAttempt);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = '1001254'");
        }
    }

    @Test
    void overlappingInitialSearchesShareTheWindowAndALateCompletionPreservesNewerCoverage() throws Exception {
        var firstAttempt = OffsetDateTime.parse("2025-11-12T23:55:00Z");
        var overlappingAttempt = OffsetDateTime.parse("2025-11-13T00:10:00Z");
        var from = LocalDate.parse("2025-11-08");
        var to = LocalDate.parse("2025-11-13");
        var firstSearchStarted = new CountDownLatch(1);
        var finishFirstSearch = new CountDownLatch(1);

        given(client.searchCyclones(from, to, 1, 100))
                .willAnswer(invocation -> {
                    firstSearchStarted.countDown();
                    if (!finishFirstSearch.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("First historical search was not released");
                    }
                    return new SearchPage(List.of(), 0);
                })
                .willReturn(new SearchPage(List.of(), 0));

        jdbc.update("DELETE FROM gdacs_search_checkpoint");
        try (var executor = Executors.newSingleThreadExecutor()) {
            var firstWorker = executor.submit(() -> catchUpAt(firstAttempt).recover(Set.of(), true));
            try {
                assertThat(firstSearchStarted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(repository.readSearchCheckpoint()).isEmpty();

                catchUpAt(overlappingAttempt).recover(Set.of(), true);
                assertThat(repository.readSearchCheckpoint()).contains(firstAttempt);
                repository.advanceSearchCheckpoint(firstAttempt, overlappingAttempt);
            } finally {
                finishFirstSearch.countDown();
            }
            firstWorker.get(10, TimeUnit.SECONDS);

            then(client).should(times(2)).searchCyclones(from, to, 1, 100);
            assertThat(repository.readSearchCheckpoint()).contains(overlappingAttempt);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
        }
    }

    @Test
    void rejectsOlderActiveDetailWithoutOverwritingMetadataAndAcceptsEqualTimeReactivation() throws IOException {
        long eventId = 1001257L;
        var original = statusDetail(eventId, 41, true, "2025-11-12T09:00:00");
        var inactive = statusDetail(eventId, 42, false, "2025-11-12T11:00:00");
        var staleActive = statusDetail(eventId, 42, true, "2025-11-12T10:00:00");
        var reactivated = statusDetail(eventId, 42, true, "2025-11-12T11:00:00");
        String storedModifiedAtQuery = """
                SELECT source_updated_at FROM disaster_events WHERE source = 'GDACS' AND external_id = ?
                """;

        try {
            persistence.persist(original);
            persistence.persistRecovered(inactive);
            persistence.persistRecovered(staleActive);

            assertThat(storedEpisodes("1001257")).containsExactly(41L);
            assertThat(pendingGeometryEpisodes("1001257")).isEmpty();
            assertThat(jdbc.queryForObject(storedModifiedAtQuery, OffsetDateTime.class, "1001257"))
                    .isEqualTo(OffsetDateTime.parse("2025-11-12T09:00:00Z"));

            persistence.persistRecovered(reactivated);

            assertThat(storedEpisodes("1001257")).containsExactly(41L, 42L);
            assertThat(pendingGeometryEpisodes("1001257")).containsExactly(42L);
            assertThat(jdbc.queryForObject(storedModifiedAtQuery, OffsetDateTime.class, "1001257"))
                    .isEqualTo(OffsetDateTime.parse("2025-11-12T11:00:00Z"));
        } finally {
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = '1001257'");
        }
    }

    @ParameterizedTest
    @CsvSource({"true, true", "false, true", "true, false", "false, false"})
    void rechecksSameEpisodeRevisionWithMissingStatusAndIgnoresStaleInactiveDetail(
            boolean initiallyCurrent, boolean revisedWithGeometry) throws IOException {
        long eventId = 1001263L;
        var now = OffsetDateTime.parse("2025-11-12T13:00:00Z");
        var original = statusDetail(eventId, 42, initiallyCurrent, "2025-11-12T09:00:00");
        var revisedWithoutStatus = episode(42, properties -> {
            properties.put("eventid", eventId);
            properties.put("datemodified", "2025-11-12T11:00:00");
            if (!revisedWithGeometry) {
                ((ObjectNode) properties.path("url")).remove("geometry");
            }
        });
        var staleInactive = statusDetail(eventId, 42, false, "2025-11-12T10:00:00");
        var latest = statusDetail(eventId, 42, true, "2025-11-12T12:00:00");
        String storedStatusTimeQuery = """
                SELECT t.gdacs_status_modified_at FROM typhoon t
                JOIN disaster_events d ON d.id = t.disaster_event_id
                WHERE d.source = 'GDACS' AND d.external_id = ?
                """;
        given(client.fetchLatestCyclone(eventId)).willReturn(Optional.of(staleInactive), Optional.of(latest));

        try {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            repository.advanceSearchCheckpoint(null, now);
            persistence.persist(original);
            persistence.persist(revisedWithoutStatus);

            catchUpAt(now).recover(Set.of(), false);

            then(client).should().fetchLatestCyclone(eventId);
            assertThat(jdbc.queryForObject(storedStatusTimeQuery, OffsetDateTime.class, "1001263"))
                    .isEqualTo(OffsetDateTime.parse("2025-11-12T09:00:00Z"));
            assertThat(pendingGeometryEpisodes("1001263"))
                    .containsExactlyElementsOf(initiallyCurrent ? List.of(42L) : List.of());
            assertStoredEpisodeMatches(revisedWithGeometry ? revisedWithoutStatus : original);

            catchUpAt(now).recover(Set.of(), false);

            then(client).should(times(2)).fetchLatestCyclone(eventId);
            assertThat(jdbc.queryForObject(storedStatusTimeQuery, OffsetDateTime.class, "1001263"))
                    .isEqualTo(OffsetDateTime.parse("2025-11-12T12:00:00Z"));
            assertThat(storedEpisodes("1001263")).containsExactly(42L);
            assertThat(pendingGeometryEpisodes("1001263")).containsExactly(42L);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = '1001263'");
        }
    }

    @Test
    void backfillsOlderGeometryWithoutLosingTheLatestObservedRevision() throws IOException {
        long eventId = 1001264L;
        String id = Long.toString(eventId);
        var original = episode(42, properties -> {
            properties.put("eventid", eventId);
            properties.put("iscurrent", true);
            properties.put("datemodified", "2025-11-12T09:00:00");
            ((ObjectNode) properties.path("url")).remove("geometry");
        });
        var latestWithoutGeometry = episode(42, properties -> {
            properties.put("eventid", eventId);
            properties.put("datemodified", "2025-11-12T11:00:00");
            ((ObjectNode) properties.path("url")).remove("geometry");
        });
        var geometryBackfill = statusDetail(eventId, 42, true, "2025-11-12T10:00:00");
        var staleInactive = statusDetail(eventId, 42, false, "2025-11-12T10:00:00");

        try {
            persistence.persist(original);
            persistence.persist(latestWithoutGeometry);
            persistence.persist(geometryBackfill);
            persistence.persistRecovered(staleInactive);

            assertStoredEpisodeMatches(geometryBackfill);
            assertThat(pendingGeometryEpisodes(id)).containsExactly(42L);
        } finally {
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = ?", id);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void newerInactiveDiscoveryWinsBeforeFirstStormWrite(boolean inactiveHasStartDate) throws Exception {
        long eventId = 1001265L;
        String id = Long.toString(eventId);
        var now = OffsetDateTime.parse("2025-11-12T12:00:00Z");
        var olderActive = statusDetail(eventId, 41, true, "2025-11-12T10:00:00");
        var newerInactive = episode(42, properties -> {
            properties.put("eventid", eventId);
            properties.put("iscurrent", false);
            properties.put("datemodified", "2025-11-12T11:00:00");
            if (!inactiveHasStartDate) {
                properties.remove("fromdate");
            }
        });
        var latestActive = statusDetail(eventId, 43, true, "2025-11-12T12:30:00");
        var olderLookupStarted = new CountDownLatch(1);
        var releaseOlderLookup = new CountDownLatch(1);
        given(client.searchCyclones(now.toLocalDate().minusDays(4), now.toLocalDate().plusDays(1), 1, 100))
                .willReturn(new SearchPage(List.of(eventId), 1));
        given(client.searchCyclones(now.toLocalDate().minusDays(1), now.toLocalDate().plusDays(1), 1, 100))
                .willReturn(new SearchPage(List.of(eventId), 1));
        given(client.fetchLatestCyclone(eventId)).willAnswer(invocation -> {
            olderLookupStarted.countDown();
            if (!releaseOlderLookup.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Older detail lookup was not released");
            }
            return Optional.of(olderActive);
        }).willReturn(Optional.of(newerInactive), Optional.of(latestActive));

        jdbc.update("DELETE FROM gdacs_search_checkpoint");
        try (var worker = Executors.newSingleThreadExecutor()) {
            var olderPoll = worker.submit(() -> catchUpAt(now).recover(Set.of(), true));
            try {
                assertThat(olderLookupStarted.await(10, TimeUnit.SECONDS)).isTrue();
                catchUpAt(now.plusMinutes(15)).recover(Set.of(), true);
                assertThat(repository.readSearchCheckpoint()).contains(now);
                assertThat(storedEpisodes(id)).isEmpty();
            } finally {
                releaseOlderLookup.countDown();
            }
            olderPoll.get(10, TimeUnit.SECONDS);

            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM disaster_events WHERE source = 'GDACS' AND external_id = ?
                    """, Long.class, id)).isZero();
            assertThat(pendingGeometryEpisodes(id)).isEmpty();

            catchUpAt(now.plusHours(1)).recover(Set.of(), true);
            then(client).should(times(3)).fetchLatestCyclone(eventId);
            assertThat(storedEpisodes(id)).containsExactly(43L);
            assertThat(pendingGeometryEpisodes(id)).containsExactly(43L);
            assertThat(repository.readSearchCheckpoint()).contains(now.plusHours(1));

            persistence.persistRecovered(newerInactive);
            assertThat(pendingGeometryEpisodes(id)).containsExactly(43L);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = ?", id);
            jdbc.update("DELETE FROM gdacs_inactive_detail_observation WHERE event_id = ?", eventId);
        }
    }

    @Test
    void projectsThePreviouslyRecoveredInactiveStatusWhenAnOlderRecentEpisodeMaterializesTheStorm()
            throws IOException {
        long eventId = 1001266L;
        String id = Long.toString(eventId);
        var olderActive = statusDetail(eventId, 41, true, "2025-11-12T10:00:00");
        var newerInactive = statusDetail(eventId, 42, false, "2025-11-12T11:00:00");
        var latestActive = statusDetail(eventId, 43, true, "2025-11-12T12:00:00");

        try {
            persistence.persistRecovered(newerInactive);
            persistence.persist(olderActive);

            assertThat(storedEpisodes(id)).containsExactly(41L);
            assertThat(repository.findPotentiallyActiveStorms()).doesNotContain(eventId);
            assertThat(pendingGeometryEpisodes(id)).isEmpty();

            persistence.persistRecovered(latestActive);
            assertThat(storedEpisodes(id)).containsExactly(41L, 43L);
            assertThat(pendingGeometryEpisodes(id)).containsExactly(43L);
        } finally {
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = ?", id);
            jdbc.update("DELETE FROM gdacs_inactive_detail_observation WHERE event_id = ?", eventId);
        }
    }

    @Test
    void recoversAllStormsWhenTwoSearchesReturnTheSameIdsOnDifferentPages() throws IOException {
        var checkpoint = OffsetDateTime.parse("2025-11-06T10:00:00Z");
        var now = OffsetDateTime.parse("2025-11-12T12:00:00Z");
        var from = LocalDate.parse("2025-11-05");
        var to = LocalDate.parse("2025-11-13");
        given(client.searchCyclones(from, to, 1, 100))
                .willReturn(new SearchPage(List.of(1001258L, 1001259L), 100),
                        new SearchPage(List.of(1001260L, 1001258L), 100));
        given(client.searchCyclones(from, to, 2, 100))
                .willReturn(new SearchPage(List.of(1001260L), 1), new SearchPage(List.of(1001259L), 1));
        given(client.fetchLatestCyclone(1001258L)).willReturn(Optional.of(currentEpisode(1001258L, 11, true)));
        given(client.fetchLatestCyclone(1001259L)).willReturn(Optional.of(currentEpisode(1001259L, 12, true)));
        given(client.fetchLatestCyclone(1001260L)).willReturn(Optional.of(currentEpisode(1001260L, 13, true)));

        try {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            repository.advanceSearchCheckpoint(null, checkpoint);
            catchUpAt(now).recover(Set.of(), true);

            assertThat(repository.readSearchCheckpoint()).contains(now);
            assertThat(storedEpisodes("1001258")).containsExactly(11L);
            assertThat(storedEpisodes("1001259")).containsExactly(12L);
            assertThat(storedEpisodes("1001260")).containsExactly(13L);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id IN ('1001258','1001259','1001260')");
        }
    }

    @Test
    void rejectsARepeatedFullPageWhenItsStormIdsAreReordered() {
        var checkpoint = OffsetDateTime.parse("2025-11-06T10:00:00Z");
        var now = OffsetDateTime.parse("2025-11-12T12:00:00Z");
        var from = LocalDate.parse("2025-11-05");
        var to = LocalDate.parse("2025-11-13");
        given(client.searchCyclones(from, to, 1, 100))
                .willReturn(new SearchPage(List.of(1001261L, 1001262L), 100));
        given(client.searchCyclones(from, to, 2, 100))
                .willReturn(new SearchPage(List.of(1001262L, 1001261L), 100));

        try {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            repository.advanceSearchCheckpoint(null, checkpoint);
            assertThatThrownBy(() -> catchUpAt(now).recover(Set.of(), true))
                    .isInstanceOf(RestClientException.class)
                    .hasMessageContaining("repeated");
            assertThat(repository.readSearchCheckpoint()).contains(checkpoint);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
        }
    }

    @Test
    void keepsCheckpointWhenAnEventMovesOntoAnAlreadyReadPage() throws IOException {
        var checkpoint = OffsetDateTime.parse("2025-11-06T10:00:00Z");
        var now = OffsetDateTime.parse("2025-11-12T12:00:00Z");
        var from = LocalDate.parse("2025-11-05");
        var to = LocalDate.parse("2025-11-13");
        var displaced = currentEpisode(1001255L, 10, true);
        var moved = currentEpisode(1001256L, 21, true);
        given(client.searchCyclones(from, to, 1, 100))
                .willReturn(new SearchPage(List.of(1001255L), 100), new SearchPage(List.of(1001256L), 100));
        given(client.searchCyclones(from, to, 2, 100))
                .willReturn(new SearchPage(List.of(1001255L), 1));
        given(client.fetchLatestCyclone(1001255L)).willReturn(Optional.of(displaced));
        given(client.fetchLatestCyclone(1001256L)).willReturn(Optional.of(moved));

        try {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            repository.advanceSearchCheckpoint(null, checkpoint);
            assertThatThrownBy(() -> catchUpAt(now).recover(Set.of(), true))
                    .isInstanceOf(RestClientException.class)
                    .hasMessageContaining("changed");
            assertThat(repository.readSearchCheckpoint()).contains(checkpoint);

            catchUpAt(now).recover(Set.of(), true);
            assertThat(storedEpisodes("1001255")).containsExactly(10L);
            assertThat(storedEpisodes("1001256")).containsExactly(21L);
            assertThat(repository.readSearchCheckpoint()).contains(now);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id IN ('1001255', '1001256')");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scheduledPollRecoversKnownAndMissedStormsWhenRecentFeedIsUnreliable(boolean recentFeedUnavailable)
            throws IOException {
        var checkpoint = OffsetDateTime.parse("2025-11-06T10:00:00Z");
        var now = OffsetDateTime.parse("2025-11-12T00:05:00Z");
        var known = currentEpisode(1001251L, 40, true);
        var updated = currentEpisode(1001251L, 41, true);
        var missed = currentEpisode(1001252L, 21, true);
        var unpersistable = episode(20, properties -> {
            properties.put("eventid", 1001252L);
            properties.remove("source");
        });
        if (recentFeedUnavailable) {
            given(client.fetchRecentCyclones()).willThrow(new ResourceAccessException("recent feed unavailable"));
        } else {
            given(client.fetchRecentCyclones()).willReturn(new GdacsResponse(List.of(unpersistable), 2, 1));
        }
        given(client.fetchLatestCyclone(1001251L)).willReturn(Optional.of(updated));
        given(client.fetchLatestCyclone(1001252L)).willReturn(Optional.of(missed));
        given(client.searchCyclones(LocalDate.parse("2025-11-05"), LocalDate.parse("2025-11-13"), 1, 100))
                .willReturn(new SearchPage(List.of(1001252L), 1));
        var scheduledPoll = new GdacsSyncOrchestrator(client, persistence, catchUpAt(now));

        try {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            repository.advanceSearchCheckpoint(null, checkpoint);
            persistence.persist(known);
            scheduledPoll.sync();

            assertThat(storedEpisodes("1001251")).containsExactly(40L, 41L);
            assertThat(storedEpisodes("1001252")).containsExactly(21L);
            assertThat(repository.readSearchCheckpoint()).contains(now);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id IN ('1001251', '1001252')");
        }
    }

    @Test
    void retriesAnInterruptedWindowAndSavesOnlyLatestCurrentEpisodesAcrossTheBoundary() throws IOException {
        var checkpoint = OffsetDateTime.parse("2025-11-04T10:00:00Z");
        var now = OffsetDateTime.parse("2025-11-11T12:00:00Z");
        var fromDate = LocalDate.parse("2025-11-03");
        var windowEnd = LocalDate.parse("2025-11-10");
        var endedStorm = currentEpisode(1001243L, 10, false);
        var inactiveStorm = currentEpisode(1001244L, 1, false);
        var latest = currentEpisode(1001241L, 38, true);
        var secondPageLatest = currentEpisode(1001242L, 33, true);
        jdbc.update("DELETE FROM gdacs_search_checkpoint");
        repository.advanceSearchCheckpoint(null, checkpoint);
        given(client.searchCyclones(fromDate, windowEnd, 1, 100))
                .willReturn(new SearchPage(List.of(1001245L, 1001241L), 100));
        given(client.searchCyclones(fromDate, windowEnd, 2, 100))
                .willThrow(new ResourceAccessException("interrupted page"))
                .willReturn(new SearchPage(List.of(1001241L, 1001242L, 1001243L, 1001244L), 4));
        given(client.fetchLatestCyclone(1001241L))
                .willThrow(new ResourceAccessException("detail temporarily unavailable"))
                .willReturn(Optional.of(latest));
        given(client.fetchLatestCyclone(1001242L)).willReturn(Optional.of(secondPageLatest));
        given(client.fetchLatestCyclone(1001243L)).willReturn(Optional.of(endedStorm));
        given(client.fetchLatestCyclone(1001244L)).willReturn(Optional.of(inactiveStorm));
        given(client.fetchLatestCyclone(1001245L)).willReturn(Optional.of(currentEpisode(1001245L, 12, false)));

        try {
            assertThatThrownBy(() -> catchUpAt(now).recover(Set.of(), true))
                    .isInstanceOf(ResourceAccessException.class);
            assertThat(repository.readSearchCheckpoint()).contains(checkpoint);
            assertThat(storedEpisodes("1001241")).isEmpty();

            catchUpAt(now).recover(Set.of(), true);
            assertThat(repository.readSearchCheckpoint()).contains(checkpoint);
            assertThat(storedEpisodes("1001241")).isEmpty();
            assertThat(storedEpisodes("1001242")).containsExactly(33L);

            catchUpAt(now).recover(Set.of(), true);
            assertThat(repository.readSearchCheckpoint()).contains(windowEnd.atStartOfDay().atOffset(ZoneOffset.UTC));
            then(client).should(times(5)).searchCyclones(fromDate, windowEnd, 1, 100);
            then(client).should(times(2)).fetchLatestCyclone(1001241L);

            given(client.searchCyclones(windowEnd.minusDays(1), now.toLocalDate().plusDays(1), 1, 100))
                    .willReturn(new SearchPage(List.of(1001241L), 1));
            catchUpAt(now).recover(Set.of(secondPageLatest.properties().eventId()), true);
            assertThat(repository.readSearchCheckpoint()).contains(now);
            then(client).should(times(3)).fetchLatestCyclone(1001241L);

            assertThat(storedEpisodes("1001241")).containsExactly(38L);
            assertThat(storedEpisodes("1001242")).containsExactly(33L);
            assertThat(storedEpisodes("1001243")).isEmpty();
            assertThat(storedEpisodes("1001245")).isEmpty();
            assertThat(pendingGeometryEpisodes("1001241")).containsExactly(38L);
            then(client).should(times(2)).fetchLatestCyclone(1001244L);
        } finally {
            jdbc.update("DELETE FROM gdacs_search_checkpoint");
            jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id IN ('1001241','1001242')");
        }
    }

    private GdacsCatchUp catchUpAt(OffsetDateTime now) {
        return catchUpAt(now, Duration.ofMinutes(15));
    }

    private GdacsCatchUp catchUpAt(OffsetDateTime now, Duration pollInterval) {
        return new GdacsCatchUp(client, persistence, repository, Clock.fixed(now.toInstant(), ZoneOffset.UTC), pollInterval);
    }

    private GdacsFeature currentEpisode(long eventId, long episodeId, boolean current) throws IOException {
        return episode(episodeId, properties -> {
            properties.put("eventid", eventId);
            properties.put("iscurrent", current);
        });
    }

    private GdacsFeature statusDetail(long eventId, long episodeId, boolean current, String modifiedAt)
            throws IOException {
        return episode(episodeId, properties -> {
            properties.put("eventid", eventId);
            properties.put("iscurrent", current);
            properties.put("datemodified", modifiedAt);
        });
    }

    private List<Long> storedEpisodes(String eventId) {
        return jdbc.queryForList("""
                SELECT e.gdacs_episode_id FROM typhoon_episode e
                JOIN disaster_events d ON d.id = e.disaster_event_id
                WHERE d.source = 'GDACS' AND d.external_id = ?
                ORDER BY e.gdacs_episode_id
                """, Long.class, eventId);
    }

    private void assertStoredEpisodeMatches(GdacsFeature feature) {
        var properties = feature.properties();
        assertThat(jdbc.queryForObject("""
                SELECT e.geometry_url = ? AND e.raw_payload = CAST(? AS jsonb) AND e.source_modified_at = ?
                FROM typhoon_episode e JOIN disaster_events d ON d.id = e.disaster_event_id
                WHERE d.source = 'GDACS' AND d.external_id = ? AND e.gdacs_episode_id = ?
                """, Boolean.class, properties.url().geometry(), feature.rawPayload(),
                properties.dateModified().atOffset(ZoneOffset.UTC), properties.eventId().toString(),
                properties.episodeId())).isTrue();
    }

    private String geometryUrl(UUID episodeId) {
        return jdbc.queryForObject("SELECT geometry_url FROM typhoon_episode WHERE id = ?", String.class, episodeId);
    }

    private GdacsFeature episode(long episodeId) throws IOException {
        return episode(episodeId, properties -> {});
    }

    private GdacsFeature episode(long episodeId, Consumer<ObjectNode> customizeProperties) throws IOException {
        var mapper = JsonMapper.builder().findAndAddModules().build();
        try (var stream = new ClassPathResource("gdacs/uwan-event-list.json").getInputStream()) {
            var feature = mapper.readTree(stream).path("features").get(0);
            var properties = (ObjectNode) feature.path("properties");
            properties.put("episodeid", episodeId);
            var urls = (ObjectNode) properties.path("url");
            urls.put("geometry", urls.path("geometry").asString().replace("episodeid=38", "episodeid=" + episodeId));
            customizeProperties.accept(properties);
            var parsed = mapper.treeToValue(feature, GdacsFeature.class);
            return new GdacsFeature(parsed.properties(), parsed.geometry(), feature.toString());
        }
    }
}
