package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import com.sun.net.httpserver.HttpServer;
import dev.romulus_lanceues.tanaw_api.auth.TestJwtFactory;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.usgs.UsgsSyncOrchestrator;
import dev.romulus_lanceues.tanaw_api.notification.destination.NotificationTestCryptoConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

@SpringBootTest(properties = {
        "security.jwt.secret=" + TestJwtFactory.DEFAULT_SECRET,
        "gdacs.initial-delay=PT24H",
        "gdacs.geometry-initial-delay=PT24H"
})
@Import(NotificationTestCryptoConfig.class)
@Testcontainers
class GdacsGeometryWorkerTest {

    private static final long EVENT_ID = 1001234;
    private static final long ANOTHER_EVENT_ID = 1001235;
    private static final long FIRST_EPISODE = 19;
    private static final long NEXT_EPISODE = 20;
    private static final OffsetDateTime FETCH_TIME = OffsetDateTime.parse("2026-02-11T16:00:00Z");
    private static final OffsetDateTime REPLAY_TIME = OffsetDateTime.parse("2025-11-08T18:05:00Z");
    private static final JsonMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("postgis/postgis:18-3.6").asCompatibleSubstituteFor("postgres"));

    @Autowired
    private GdacsCyclonePersistence persistence;

    @Autowired
    private GdacsCycloneRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private GdacsClient client;

    @MockitoBean
    private UsgsSyncOrchestrator usgsSyncOrchestrator;

    @AfterEach
    void clearStorms() {
        jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id IN (?, ?)",
                Long.toString(EVENT_ID), Long.toString(ANOTHER_EVENT_ID));
        jdbc.update("DELETE FROM users WHERE email = 'gdacs-observation@example.com'");
        jdbc.update("DELETE FROM geographic_areas WHERE psgc_code = '9999999999'");
    }

    @Test
    void recordsTheClosestForecastSegmentOnceAfterAnInterruptedFetch() throws IOException {
        UUID ruleId = saveObservationRule();
        var episode = episode(FIRST_EPISODE);
        var geometry = new GdacsEpisodeGeometry(geometryPayload(), List.of(), List.of());
        given(client.fetchGeometry(any()))
                .willThrow(new ResourceAccessException("interrupted fetch")).willReturn(geometry);
        given(client.fetchTimedForecast(any(), any())).willReturn(Optional.of(timedForecast()));
        persistence.persist(episode);

        workerAt(REPLAY_TIME).fetchPending();
        var restartedWorker = workerAt(REPLAY_TIME.plusMinutes(1));
        restartedWorker.fetchPending();
        persistence.persist(episode);
        restartedWorker.fetchPending();

        var decision = jdbc.queryForMap("""
                SELECT alert_rule_id, observation_kind, radius_meters, lead_seconds,
                    ST_AsText(segment::geometry) AS track, distance_meters
                FROM gdacs_forecast_observation
                """);
        assertThat(decision).containsEntry("alert_rule_id", ruleId)
                .containsEntry("observation_kind", "ADVISORY")
                .containsEntry("radius_meters", 300000.0)
                .containsEntry("lead_seconds", 12 * 3600.0 - 6 * 60)
                .containsEntry("track", "LINESTRING(123.5 14.9,120.8 16.3)")
                .containsEntry("distance_meters", 0.0);
        assertThat(jdbc.queryForObject("SELECT forecast_issued_at FROM gdacs_forecast_observation",
                OffsetDateTime.class)).isEqualTo(REPLAY_TIME.minusMinutes(5));
        assertThat(jdbc.queryForObject("SELECT segment_start_at FROM gdacs_forecast_observation",
                OffsetDateTime.class)).isEqualTo(REPLAY_TIME.minusMinutes(5).plusHours(12));
        assertThat(jdbc.queryForObject("SELECT segment_end_at FROM gdacs_forecast_observation",
                OffsetDateTime.class)).isEqualTo(REPLAY_TIME.minusMinutes(5).plusHours(24));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM alerts", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications", Long.class)).isZero();
    }

    @Test
    void savesOlderGeometryWithoutMatchingAfterANewerObservationArrivesWithoutAUrl() throws IOException {
        saveObservationRule();
        var newer = episode(EVENT_ID, FIRST_EPISODE, "2026-02-11T15:30:00");
        var newerPayload = (ObjectNode) MAPPER.readTree(newer.rawPayload());
        ((ObjectNode) newerPayload.path("properties").path("url")).remove("geometry");
        var updated = new GdacsFeature(MAPPER.treeToValue(newerPayload, GdacsFeature.class).properties(),
                newer.geometry(), newerPayload.toString());
        var geometry = new GdacsEpisodeGeometry(geometryPayload(), List.of(), List.of());
        persistence.persist(episode(FIRST_EPISODE));
        given(client.fetchGeometry(any())).willAnswer(call -> {
            persistence.persist(updated);
            return geometry;
        });
        given(client.fetchTimedForecast(any(), any())).willReturn(Optional.of(timedForecast()));

        workerAt(REPLAY_TIME).fetchPending();

        var saved = repository.findEpisodeGeometry(EVENT_ID, FIRST_EPISODE, "JTWC").orElseThrow();
        assertThat(saved.payload()).isNotNull();
        assertThat(saved.matchesLatestObservation()).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdacs_forecast_observation", Long.class)).isZero();
    }

    @Test
    void savesVerifiedTimesWithGeometryAndClearsThemWhenAReplacementBulletinIsUnavailable() throws IOException {
        var forecast = timedForecast();
        given(client.fetchGeometry(any())).willAnswer(call -> {
            GdacsGeometryRequest request = call.getArgument(0);
            var payload = geometryPayload();
            for (JsonNode feature : payload.path("features")) {
                ((ObjectNode) feature.path("properties")).put("datemodified",
                        request.sourceModifiedAt().toLocalDateTime().toString());
            }
            return GdacsEpisodeGeometry.parse(payload, request);
        });
        given(client.fetchTimedForecast(any(), any())).willReturn(Optional.of(forecast)).willReturn(Optional.empty());
        persistence.persist(episode(FIRST_EPISODE));

        workerAt(FETCH_TIME).fetchPending();

        var saved = repository.findEpisodeGeometry(EVENT_ID, FIRST_EPISODE, "JTWC").orElseThrow();
        assertThat(MAPPER.readValue(saved.timedForecastPayload(), GdacsTimedForecast.class)).isEqualTo(forecast);
        assertThat(forecast.positions().getFirst().validAt()).isEqualTo(Instant.parse("2025-11-09T06:00:00Z"));

        persistence.persist(episode(EVENT_ID, FIRST_EPISODE, "2026-02-11T15:30:00"));
        workerAt(FETCH_TIME.plusMinutes(1)).fetchPending();

        var replacement = repository.findEpisodeGeometry(EVENT_ID, FIRST_EPISODE, "JTWC").orElseThrow();
        assertThat(replacement.payload()).isNotNull();
        assertThat(replacement.matchesLatestObservation()).isTrue();
        assertThat(replacement.fetchPending()).isFalse();
        assertThat(replacement.timedForecastPayload()).isNull();
    }

    @Test
    void retriesAnInterruptedFetchAfterRestartAndPersistsTheEpisodeEvidenceOnce() throws IOException {
        var episode = episode(FIRST_EPISODE);
        var payload = geometryPayload();
        given(client.fetchGeometry(any()))
                .willThrow(new ResourceAccessException("interrupted fetch"))
                .willReturn(new GdacsEpisodeGeometry(payload, List.of(), List.of()));
        persistence.persist(episode);

        workerAt(FETCH_TIME).fetchPending();

        assertThat(pending(FIRST_EPISODE)).isTrue();
        assertThat(storedPayload(FIRST_EPISODE)).isNull();
        assertThat(jdbc.queryForObject("""
                SELECT geometry_attempted_at FROM typhoon_episode WHERE gdacs_episode_id = ?
                """, OffsetDateTime.class, FIRST_EPISODE)).isEqualTo(FETCH_TIME);

        var restartedWorker = workerAt(FETCH_TIME.plusHours(1));
        restartedWorker.fetchPending();
        persistence.persist(episode);
        restartedWorker.fetchPending();

        assertThat(pending(FIRST_EPISODE)).isFalse();
        assertThat(MAPPER.readTree(storedPayload(FIRST_EPISODE))).isEqualTo(payload);
        assertThat(jdbc.queryForObject("""
                SELECT geometry_source_url FROM typhoon_episode WHERE gdacs_episode_id = ?
                """, String.class, FIRST_EPISODE)).isEqualTo(episode.properties().url().geometry());
        assertThat(jdbc.queryForObject("""
                SELECT geometry_fetched_at FROM typhoon_episode WHERE gdacs_episode_id = ?
                """, OffsetDateTime.class, FIRST_EPISODE)).isEqualTo(FETCH_TIME.plusHours(1));
        assertThat(jdbc.queryForObject("""
                SELECT geometry_source_modified_at FROM typhoon_episode WHERE gdacs_episode_id = ?
                """, OffsetDateTime.class, FIRST_EPISODE))
                .isEqualTo(episode.properties().dateModified().atOffset(ZoneOffset.UTC));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications", Long.class)).isZero();
        then(client).should(times(2)).fetchGeometry(any());
    }

    @ParameterizedTest
    @ValueSource(longs = {FIRST_EPISODE, NEXT_EPISODE})
    void discardsAnInFlightResponseIfANewerRevisionCommitsDuringTheFetch(long revisedEpisodeId) throws Exception {
        saveObservationRule();
        given(client.fetchTimedForecast(any(), any())).willReturn(Optional.of(timedForecast()));
        var payload = geometryPayload();
        var oldEpisode = episode(FIRST_EPISODE);
        var newEpisode = episode(EVENT_ID, revisedEpisodeId, "2026-02-11T15:30:00");
        var requestArrived = new CountDownLatch(1);
        var releaseResponse = new CountDownLatch(1);
        given(client.fetchGeometry(any())).willAnswer(call -> {
            requestArrived.countDown();
            if (!releaseResponse.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("test did not release the geometry response");
            }
            return new GdacsEpisodeGeometry(payload, List.of(), List.of());
        });
        persistence.persist(oldEpisode);

        try (var workerThread = Executors.newSingleThreadExecutor()) {
            var fetch = workerThread.submit(workerAt(REPLAY_TIME)::fetchPending);
            try {
                assertThat(requestArrived.await(10, TimeUnit.SECONDS)).isTrue();
                persistence.persist(newEpisode);
            } finally {
                releaseResponse.countDown();
            }
            fetch.get(10, TimeUnit.SECONDS);
        }

        assertThat(storedPayload(FIRST_EPISODE)).isNull();
        assertThat(pending(revisedEpisodeId)).isTrue();
        assertThat(storedPayload(revisedEpisodeId)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdacs_forecast_observation", Long.class)).isZero();
        if (revisedEpisodeId != FIRST_EPISODE) {
            assertThat(pending(FIRST_EPISODE)).isFalse();
        }
    }

    @Test
    void skipsPendingWorkThatWasSupersededBeforeItsHttpRequestStarted() throws IOException {
        var payload = geometryPayload();
        var firstStorm = episode(FIRST_EPISODE);
        var secondStorm = episode(ANOTHER_EVENT_ID, FIRST_EPISODE, "2026-02-11T15:18:59.037");
        var secondStormRevision = episode(ANOTHER_EVENT_ID, NEXT_EPISODE, "2026-02-11T15:30:00");
        persistence.persist(firstStorm);
        persistence.persist(secondStorm);
        // Unattempted work sorts first, so the superseding update arrives before the second request.
        jdbc.update("""
                UPDATE typhoon_episode SET geometry_attempted_at = ?
                WHERE disaster_event_id = (SELECT id FROM disaster_events WHERE source = 'GDACS' AND external_id = ?)
                """, FETCH_TIME.minusMinutes(10), Long.toString(ANOTHER_EVENT_ID));
        given(client.fetchGeometry(any())).willAnswer(call -> {
            GdacsGeometryRequest request = call.getArgument(0);
            assertThat(request.eventId()).isEqualTo(EVENT_ID);
            persistence.persist(secondStormRevision);
            return new GdacsEpisodeGeometry(payload, List.of(), List.of());
        });

        workerAt(FETCH_TIME).fetchPending();

        then(client).should(times(1)).fetchGeometry(any());
        assertThat(pending(NEXT_EPISODE)).isTrue();
    }

    @Test
    void rejectsASchemeLessUrlWithoutBlockingAnotherStorm() throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/gdacsapi";
            String geometryPath = "/api/polygons/getgeometry";
            String secondQuery = "eventtype=TC&eventid=" + ANOTHER_EVENT_ID + "&episodeid=" + NEXT_EPISODE;
            String secondStormUrl = baseUrl + geometryPath + "?" + secondQuery;
            var secondStormPayload = geometryPayload();
            for (var feature : secondStormPayload.path("features")) {
                var properties = (ObjectNode) feature.path("properties");
                properties.put("eventid", ANOTHER_EVENT_ID);
                properties.put("episodeid", NEXT_EPISODE);
            }
            byte[] responseBody = secondStormPayload.toString().getBytes(StandardCharsets.UTF_8);
            server.createContext("/gdacsapi" + geometryPath, exchange -> {
                try (exchange) {
                    if (!secondQuery.equals(exchange.getRequestURI().getRawQuery())) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    exchange.sendResponseHeaders(200, responseBody.length);
                    exchange.getResponseBody().write(responseBody);
                }
            });
            server.start();
            var geometryClient = new GdacsClient(MAPPER,
                    new GdacsProperties(baseUrl, Duration.ofSeconds(5), Duration.ofSeconds(5)));
            var firstStorm = episode(FIRST_EPISODE);
            String firstStormUrl = firstStorm.properties().url().geometry();
            var badObservation = withGeometryUrl(firstStorm, firstStormUrl.substring("https:".length()));
            persistence.persist(badObservation);
            persistence.persist(withGeometryUrl(
                    episode(ANOTHER_EVENT_ID, NEXT_EPISODE, "2026-02-11T15:18:59.037"), secondStormUrl));
            // Unattempted work sorts first, so the worker must get past the bad URL.
            jdbc.update("UPDATE typhoon_episode SET geometry_attempted_at = ? WHERE gdacs_episode_id = ?",
                    FETCH_TIME.minusMinutes(10), NEXT_EPISODE);
            var worker = new GdacsGeometryWorker(geometryClient, repository, persistence,
                    Clock.fixed(FETCH_TIME.toInstant(), ZoneOffset.UTC));

            worker.fetchPending();

            assertThat(pending(FIRST_EPISODE)).isTrue();
            assertThat(storedPayload(FIRST_EPISODE)).isNull();
            assertThat(jdbc.queryForObject("SELECT geometry_attempted_at FROM typhoon_episode WHERE gdacs_episode_id = ?",
                    OffsetDateTime.class, FIRST_EPISODE)).isEqualTo(FETCH_TIME);
            assertThat(pending(NEXT_EPISODE)).isFalse();
            assertThat(MAPPER.readTree(storedPayload(NEXT_EPISODE))).isEqualTo(MAPPER.readTree(responseBody));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void acceptsACorrectedUrlAfterFailureAndKeepsItOnSameRevisionReplays() throws IOException {
        var correctedObservation = episode(FIRST_EPISODE);
        var originalObservation = withGeometryUrl(correctedObservation,
                correctedObservation.properties().url().geometry() + "&polygontype=track");
        var payload = geometryPayload();
        given(client.fetchGeometry(any())).willAnswer(call -> {
            GdacsGeometryRequest request = call.getArgument(0);
            if (request.url().equals(originalObservation.properties().url().geometry())) {
                throw new ResourceAccessException("geometry endpoint unavailable");
            }
            assertThat(request.url()).isEqualTo(correctedObservation.properties().url().geometry());
            return new GdacsEpisodeGeometry(payload, List.of(), List.of());
        });
        persistence.persist(originalObservation);
        workerAt(FETCH_TIME).fetchPending();
        assertThat(pending(FIRST_EPISODE)).isTrue();

        persistence.persist(correctedObservation);
        persistence.persist(originalObservation);
        workerAt(FETCH_TIME.plusMinutes(1)).fetchPending();
        assertThat(pending(FIRST_EPISODE)).isFalse();
        assertThat(MAPPER.readTree(storedPayload(FIRST_EPISODE))).isEqualTo(payload);

        persistence.persist(correctedObservation);
        persistence.persist(originalObservation);
        workerAt(FETCH_TIME.plusMinutes(2)).fetchPending();
        assertThat(pending(FIRST_EPISODE)).isFalse();
        assertThat(jdbc.queryForObject("SELECT geometry_url FROM typhoon_episode WHERE gdacs_episode_id = ?",
                String.class, FIRST_EPISODE)).isEqualTo(correctedObservation.properties().url().geometry());
        then(client).should(times(2)).fetchGeometry(any());
    }

    @Test
    void processesAnotherStormAfterAFullBatchOfGeometryWritesIsRejected() throws IOException {
        long firstRejectedEventId = 1001300;
        int rejectedBatchSize = 16;
        var acceptedPayload = (ObjectNode) geometryPayload();
        var rejectedPayload = acceptedPayload.deepCopy().put("storageTest", "reject");
        given(client.fetchGeometry(any())).willAnswer(call -> {
            GdacsGeometryRequest request = call.getArgument(0);
            return new GdacsEpisodeGeometry(
                    request.eventId() == ANOTHER_EVENT_ID ? acceptedPayload : rejectedPayload, List.of(), List.of());
        });
        jdbc.execute("""
                ALTER TABLE typhoon_episode ADD CONSTRAINT reject_test_geometry_payload
                CHECK ((geometry_payload ->> 'storageTest') IS DISTINCT FROM 'reject')
                """);
        try {
            for (int i = 0; i < rejectedBatchSize; i++) {
                persistence.persist(episode(firstRejectedEventId + i, FIRST_EPISODE, "2026-02-11T15:18:59.037"));
            }
            persistence.persist(episode(ANOTHER_EVENT_ID, NEXT_EPISODE, "2026-02-11T15:18:59.037"));
            // Previously attempted healthy work sorts behind the first batch of unattempted requests.
            jdbc.update("UPDATE typhoon_episode SET geometry_attempted_at = ? WHERE gdacs_episode_id = ?",
                    FETCH_TIME.minusMinutes(1), NEXT_EPISODE);

            workerAt(FETCH_TIME).fetchPending();

            assertThat(pending(NEXT_EPISODE)).isTrue();
            assertThat(jdbc.queryForList("""
                    SELECT geometry_attempted_at FROM typhoon_episode
                    WHERE gdacs_episode_id = ? AND geometry_fetch_pending AND geometry_payload IS NULL
                    """, OffsetDateTime.class, FIRST_EPISODE)).hasSize(rejectedBatchSize).containsOnly(FETCH_TIME);

            workerAt(FETCH_TIME.plusMinutes(1)).fetchPending();

            assertThat(pending(NEXT_EPISODE)).isFalse();
            assertThat(MAPPER.readTree(storedPayload(NEXT_EPISODE))).isEqualTo(acceptedPayload);
        } finally {
            jdbc.execute("ALTER TABLE typhoon_episode DROP CONSTRAINT reject_test_geometry_payload");
            for (int i = 0; i < rejectedBatchSize; i++) {
                jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = ?",
                        Long.toString(firstRejectedEventId + i));
            }
        }
    }

    private GdacsFeature withGeometryUrl(GdacsFeature episode, String url) {
        var raw = MAPPER.readTree(episode.rawPayload());
        ((ObjectNode) raw.path("properties").path("url")).put("geometry", url);
        var changed = MAPPER.treeToValue(raw, GdacsFeature.class);
        return new GdacsFeature(changed.properties(), changed.geometry(), raw.toString());
    }

    private GdacsGeometryWorker workerAt(OffsetDateTime now) {
        return new GdacsGeometryWorker(client, repository, persistence, Clock.fixed(now.toInstant(), ZoneOffset.UTC));
    }

    @Test
    void matchesTheVerifiedLegFromIssueToFirstForecast() throws IOException {
        saveObservationRule(14.7, 123.3);
        persistence.persist(episode(NEXT_EPISODE));
        var request = repository.findPendingGeometry(1).getFirst();
        var fixture = new ClassPathResource("gdacs/uwan-episode-20-forecast-geometry.json");
        var geometry = GdacsEpisodeGeometry.parse(MAPPER.readTree(fixture.getContentAsByteArray()), request);
        var html = new ClassPathResource("gdacs/uwan-episode-20-bulletin-timeline.html")
                .getContentAsString(StandardCharsets.UTF_8);
        var url = URI.create(timedForecast().sourceUrl().replace("episodeid=19", "episodeid=20"));
        var forecast = GdacsBulletinForecast.parse(html, url, request, geometry).orElseThrow();

        persistence.storeGeometry(request, geometry, forecast, REPLAY_TIME.plusHours(6));

        assertThat(jdbc.queryForObject("SELECT distance_meters FROM gdacs_forecast_observation", Double.class))
                .isLessThan(1000);
    }

    @Test
    void retriesBulletinWithoutRefetchingSavedGeometry() throws IOException {
        saveObservationRule();
        var storm = episode(FIRST_EPISODE);
        persistence.persist(storm);
        var request = repository.findPendingGeometry(1).getFirst();
        given(client.fetchGeometry(any())).willReturn(GdacsEpisodeGeometry.parse(geometryPayload(), request));
        given(client.fetchTimedForecast(any(), any())).willThrow(new ResourceAccessException("timeout"))
                .willReturn(Optional.empty()).willReturn(Optional.of(timedForecast()));

        workerAt(REPLAY_TIME).fetchPending();
        persistence.persist(storm);
        workerAt(REPLAY_TIME.plusMinutes(1)).fetchPending();
        then(client).should(times(1)).fetchTimedForecast(any(), any());
        workerAt(REPLAY_TIME.plusMinutes(5)).fetchPending();
        workerAt(REPLAY_TIME.plusMinutes(10)).fetchPending();
        workerAt(REPLAY_TIME.plusMinutes(15)).fetchPending();

        then(client).should(times(1)).fetchGeometry(any());
        then(client).should(times(3)).fetchTimedForecast(any(), any());
        assertThat(jdbc.queryForObject("SELECT evaluated_at FROM gdacs_forecast_observation", OffsetDateTime.class))
                .isEqualTo(REPLAY_TIME.plusMinutes(10));
    }

    @Test
    void ignoresBulletinRetrySupersededDuringFetch() throws IOException {
        saveObservationRule();
        persistence.persist(episode(FIRST_EPISODE));
        var request = repository.findPendingGeometry(1).getFirst();
        given(client.fetchGeometry(any())).willReturn(GdacsEpisodeGeometry.parse(geometryPayload(), request));
        given(client.fetchTimedForecast(any(), any())).willReturn(Optional.empty()).willAnswer(call -> {
            persistence.persist(episode(NEXT_EPISODE));
            return Optional.of(timedForecast());
        });

        workerAt(REPLAY_TIME).fetchPending();
        workerAt(REPLAY_TIME.plusMinutes(5)).fetchPending();

        then(client).should(times(2)).fetchTimedForecast(any(), any());
        assertThat(repository.findDueBulletins(REPLAY_TIME.plusHours(1), 10)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdacs_forecast_observation", Long.class)).isZero();
    }

    private UUID saveObservationRule() {
        return saveObservationRule(14.9, 123.5);
    }

    private UUID saveObservationRule(double latitude, double longitude) {
        var userId = UUID.randomUUID();
        var areaId = UUID.randomUUID();
        var locationId = UUID.randomUUID();
        var ruleId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash) VALUES (?, 'gdacs-observation@example.com', 'hash')",
                userId);
        jdbc.update("""
                INSERT INTO geographic_areas (id, psgc_code, name, type)
                VALUES (?, '9999999999', 'Observation test area', 'MUNICIPALITY')
                """, areaId);
        jdbc.update("""
                INSERT INTO locations (id, user_id, name, geographic_area_id, latitude, longitude, location)
                VALUES (?, ?, 'Replay point', ?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography)
                """, locationId, userId, areaId, latitude, longitude, longitude, latitude);
        jdbc.update("INSERT INTO alert_rules (id, location_id, disaster_type) VALUES (?, ?, 'TYPHOON')",
                ruleId, locationId);
        return ruleId;
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 30, 100})
    void honorsExplicitTyphoonRadius(int radiusKm) throws IOException {
        // The advisory is independent even when the proximity preference excludes this point.
        var rule = saveObservationRule(radiusKm == 100 ? 14.2 : 14.7, 123.5);
        jdbc.update("UPDATE alert_rules SET radius_km = ? WHERE id = ?", radiusKm, rule);
        persistence.persist(episode(FIRST_EPISODE));
        var request = repository.findPendingGeometry(1).getFirst();
        var geometry = GdacsEpisodeGeometry.parse(geometryPayload(), request);

        persistence.storeGeometry(request, geometry, timedForecast(), REPLAY_TIME);

        var radii = jdbc.queryForList("""
                SELECT radius_meters FROM gdacs_forecast_observation WHERE observation_kind = 'PROXIMITY'
                    AND window_end_at = evaluated_at + interval '24 hours'
                """, Double.class);
        assertThat(jdbc.queryForList("""
                SELECT radius_meters FROM gdacs_forecast_observation WHERE observation_kind = 'ADVISORY'
                    AND window_end_at = evaluated_at + interval '48 hours'
                """, Double.class)).containsExactly(300000.0);
        if (radiusKm == 5) {
            assertThat(radii).isEmpty();
        } else {
            assertThat(radii).containsExactly(radiusKm * 1000.0);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM alerts", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications", Long.class)).isZero();
    }

    @Test
    void estimatesClosestApproachInsideTheVerifiedLeg() throws IOException {
        saveObservationRule(15.6, 122.15);
        persistence.persist(episode(FIRST_EPISODE));
        var request = repository.findPendingGeometry(1).getFirst();
        persistence.storeGeometry(request, GdacsEpisodeGeometry.parse(geometryPayload(), request),
                timedForecast(), REPLAY_TIME);

        // The location is near the midpoint at +18 h. Evaluation started five minutes after issue.
        assertThat(jdbc.queryForObject("SELECT lead_seconds FROM gdacs_forecast_observation", Double.class))
                .isBetween(17.8 * 3600, 18.0 * 3600);
    }

    @Test
    void recordsZeroLeadWhenOnlyTheFinalVerifiedPointRemains() throws IOException {
        saveObservationRule(17.4, 119.0);
        persistence.persist(episode(FIRST_EPISODE));
        var request = repository.findPendingGeometry(1).getFirst();
        var end = REPLAY_TIME.minusMinutes(5).plusHours(36);
        persistence.storeGeometry(request, GdacsEpisodeGeometry.parse(geometryPayload(), request),
                timedForecast(), end);

        assertThat(jdbc.queryForObject("SELECT lead_seconds FROM gdacs_forecast_observation", Double.class))
                .isZero();
    }

    @Test
    void observesTheLaterApproachWithoutExtendingTheUsersProximityWindow() throws IOException {
        var rule = saveObservationRule(17.4, 119.0);
        jdbc.update("UPDATE alert_rules SET radius_km = 50 WHERE id = ?", rule);
        persistence.persist(episode(FIRST_EPISODE));
        var request = repository.findPendingGeometry(1).getFirst();
        persistence.storeGeometry(request, GdacsEpisodeGeometry.parse(geometryPayload(), request),
                timedForecast(), REPLAY_TIME);

        assertThat(jdbc.queryForObject("SELECT observation_kind FROM gdacs_forecast_observation", String.class))
                .isEqualTo("ADVISORY");
        assertThat(jdbc.queryForObject("SELECT closest_approach_at FROM gdacs_forecast_observation",
                OffsetDateTime.class)).isEqualTo(REPLAY_TIME.minusMinutes(5).plusHours(36));
    }

    @Test
    void skipsStormDeactivatedDuringBulletinFetch() throws IOException {
        saveObservationRule();
        var storm = episode(FIRST_EPISODE);
        persistence.persist(storm);
        var request = repository.findPendingGeometry(1).getFirst();
        var raw = MAPPER.readTree(storm.rawPayload());
        ((ObjectNode) raw.path("properties")).put("iscurrent", false);
        persistence.persistRecovered(new GdacsFeature(MAPPER.treeToValue(raw, GdacsFeature.class).properties(),
                storm.geometry(), raw.toString()));

        persistence.storeGeometry(request, GdacsEpisodeGeometry.parse(geometryPayload(), request),
                timedForecast(), REPLAY_TIME);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdacs_forecast_observation", Long.class)).isZero();
    }

    @Test
    void retainsOriginalMatchInputWhenRevisionHasNoBulletin() throws IOException {
        saveObservationRule();
        persistence.persist(episode(FIRST_EPISODE));
        var request = repository.findPendingGeometry(1).getFirst();
        persistence.storeGeometry(request, GdacsEpisodeGeometry.parse(geometryPayload(), request),
                timedForecast(), REPLAY_TIME);
        var revised = "2026-02-11T15:30:00";
        persistence.persist(episode(EVENT_ID, FIRST_EPISODE, revised));
        var next = repository.findPendingGeometry(1).getFirst();
        var data = geometryPayload();
        for (var item : data.path("features")) {
            ((ObjectNode) item.path("properties")).put("datemodified", revised);
        }

        persistence.storeGeometry(next, GdacsEpisodeGeometry.parse(data, next), null, REPLAY_TIME.plusMinutes(10));

        var original = jdbc.queryForObject("""
                SELECT timed_forecast_payload::text FROM gdacs_forecast_revision
                JOIN gdacs_forecast_observation USING (episode_id, geometry_source_modified_at)
                """, String.class);
        assertThat(MAPPER.readValue(original, GdacsTimedForecast.class)).isEqualTo(timedForecast());
    }

    private GdacsTimedForecast timedForecast() throws IOException {
        try (var stream = new ClassPathResource("gdacs/uwan-episode-19-bulletin-forecast.json").getInputStream()) {
            return MAPPER.readValue(stream, GdacsTimedForecast.class);
        }
    }

    private Boolean pending(long episodeId) {
        return jdbc.queryForObject("SELECT geometry_fetch_pending FROM typhoon_episode WHERE gdacs_episode_id = ?",
                Boolean.class, episodeId);
    }

    private String storedPayload(long episodeId) {
        return jdbc.queryForObject("SELECT geometry_payload::text FROM typhoon_episode WHERE gdacs_episode_id = ?",
                String.class, episodeId);
    }

    private JsonNode geometryPayload() throws IOException {
        try (var stream = new ClassPathResource("gdacs/uwan-episode-19-geometry.json").getInputStream()) {
            return MAPPER.readTree(stream);
        }
    }

    private GdacsFeature episode(long id) throws IOException {
        return episode(EVENT_ID, id, "2026-02-11T15:18:59.037");
    }

    private GdacsFeature episode(long eventId, long episodeId, String dateModified) throws IOException {
        try (var stream = new ClassPathResource("gdacs/uwan-event-list.json").getInputStream()) {
            var feature = MAPPER.readTree(stream).path("features").get(0);
            var properties = (ObjectNode) feature.path("properties");
            properties.put("eventid", eventId);
            properties.put("episodeid", episodeId);
            properties.put("datemodified", dateModified);
            properties.put("iscurrent", true);
            var urls = (ObjectNode) properties.path("url");
            String geometryUrl = urls.path("geometry").asString()
                    .replace("eventid=1001234", "eventid=" + eventId)
                    .replace("episodeid=38", "episodeid=" + episodeId);
            urls.put("geometry", geometryUrl);
            var parsed = MAPPER.treeToValue(feature, GdacsFeature.class);
            return new GdacsFeature(parsed.properties(), parsed.geometry(), feature.toString());
        }
    }

    @Test
    void evaluatesSavedEarlyBulletinOnceAtIssueWithoutRefetching() throws IOException {
        saveObservationRule();
        var storm = episode(FIRST_EPISODE);
        persistence.persist(storm);
        var request = repository.findPendingGeometry(1).getFirst();
        given(client.fetchGeometry(any())).willReturn(GdacsEpisodeGeometry.parse(geometryPayload(), request));
        given(client.fetchTimedForecast(any(), any())).willReturn(Optional.of(timedForecast()));
        workerAt(REPLAY_TIME.minusMinutes(6)).fetchPending();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdacs_forecast_observation", Long.class)).isZero();
        persistence.persist(storm);
        workerAt(REPLAY_TIME.minusMinutes(5)).fetchPending();
        workerAt(REPLAY_TIME.plusMinutes(10)).fetchPending();
        then(client).should(times(1)).fetchTimedForecast(any(), any());
        assertThat(jdbc.queryForObject("SELECT evaluated_at FROM gdacs_forecast_observation", OffsetDateTime.class))
                .isEqualTo(REPLAY_TIME.minusMinutes(5));
        assertThat(repository.findDueBulletins(REPLAY_TIME.plusHours(1), 1)).isEmpty();
    }

    @Test
    void ignoresOverflowingProximityRadiusWhileRecordingAdvisory() throws IOException {
        var rule = saveObservationRule();
        jdbc.update("UPDATE alert_rules SET radius_km = ? WHERE id = ?", Double.MAX_VALUE, rule);
        persistence.persist(episode(FIRST_EPISODE));
        var request = repository.findPendingGeometry(1).getFirst();
        persistence.storeGeometry(request, GdacsEpisodeGeometry.parse(geometryPayload(), request), timedForecast(), REPLAY_TIME);
        assertThat(jdbc.queryForList("SELECT observation_kind FROM gdacs_forecast_observation", String.class))
                .containsExactly("ADVISORY");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pausesEarlyBulletinReceivedOnRetryUntilReactivation(boolean reorderUrl) throws IOException {
        saveObservationRule();
        var storm = episode(FIRST_EPISODE);
        persistence.persist(storm);
        var request = repository.findPendingGeometry(1).getFirst();
        var geometry = GdacsEpisodeGeometry.parse(geometryPayload(), request);
        persistence.storeGeometry(request, geometry, null, REPLAY_TIME.minusMinutes(11));
        given(client.fetchTimedForecast(any(), any())).willReturn(Optional.of(timedForecast()));
        workerAt(REPLAY_TIME.minusMinutes(6)).fetchPending();

        var raw = MAPPER.readTree(storm.rawPayload());
        ((ObjectNode) raw.path("properties")).put("iscurrent", false);
        persistence.persistRecovered(new GdacsFeature(MAPPER.treeToValue(raw, GdacsFeature.class).properties(),
                storm.geometry(), raw.toString()));
        workerAt(REPLAY_TIME).fetchPending();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdacs_forecast_observation", Long.class)).isZero();

        if (reorderUrl) {
            var properties = (ObjectNode) raw.path("properties");
            properties.put("iscurrent", true);
            String query = URI.create(request.url()).getRawQuery();
            String reordered = String.join("&", List.of(query.split("&")).reversed());
            assertThat(reordered).isNotEqualTo(query);
            ((ObjectNode) properties.path("url")).put("geometry", request.url().replace(query, reordered));
            storm = new GdacsFeature(MAPPER.treeToValue(raw, GdacsFeature.class).properties(),
                    storm.geometry(), raw.toString());
        }
        persistence.persistRecovered(storm);
        assertThat(repository.findPendingGeometry(1)).isEmpty();
        workerAt(REPLAY_TIME.plusMinutes(1)).fetchPending();
        workerAt(REPLAY_TIME.plusMinutes(2)).fetchPending();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdacs_forecast_revision", Long.class)).isOne();
        then(client).should(times(1)).fetchTimedForecast(any(), any());
        then(client).shouldHaveNoMoreInteractions();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdacs_forecast_observation", Long.class)).isOne();
    }
}
