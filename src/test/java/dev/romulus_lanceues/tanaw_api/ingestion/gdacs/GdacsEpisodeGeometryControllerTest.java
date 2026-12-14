package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.auth.TestJwtFactory;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.usgs.UsgsSyncOrchestrator;
import dev.romulus_lanceues.tanaw_api.notification.destination.NotificationTestCryptoConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "security.jwt.secret=" + TestJwtFactory.DEFAULT_SECRET,
        "gdacs.initial-delay=PT24H",
        "gdacs.geometry-initial-delay=PT24H",
        "notification.dispatcher.enabled=false"
})
@AutoConfigureMockMvc
@Import(NotificationTestCryptoConfig.class)
@Testcontainers
class GdacsEpisodeGeometryControllerTest {

    private static final String ROUTE = "/api/v1/typhoons/gdacs/{eventId}/episodes/{episodeId}/geometry";
    private static final long EVENT_ID = 1001234;
    private static final long EPISODE_ID = 19;
    private static final String SOURCE = "JTWC";
    private static final OffsetDateTime REVISION = OffsetDateTime.parse("2026-02-11T15:18:59.037Z");
    private static final OffsetDateTime FETCHED_AT = OffsetDateTime.parse("2026-02-11T16:00:00Z");
    private static final JsonMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("postgis/postgis:18-3.6").asCompatibleSubstituteFor("postgres"));

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private GdacsCyclonePersistence persistence;

    @Autowired
    private GdacsCycloneRepository repository;

    @MockitoBean
    private UsgsSyncOrchestrator usgsSyncOrchestrator;

    private UUID userId;
    private String token;

    @BeforeEach
    void createAuthenticatedUser() {
        userId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash) VALUES (?, ?, ?)",
                userId, userId + "@example.com", "unused");
        token = new TestJwtFactory().createValidToken(userId);
    }

    @AfterEach
    void clearFixtures() {
        jdbc.update("DELETE FROM disaster_events WHERE source = 'GDACS' AND external_id = ?", Long.toString(EVENT_ID));
        jdbc.update("DELETE FROM users WHERE id = ?", userId);
    }

    @Test
    void separatesObservedAndForecastLinesWithoutAssigningValidTimes() throws Exception {
        saveEpisodeGeometry();

        mockMvc.perform(geometryRequest(EPISODE_ID, SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.gdacsEventId").value(EVENT_ID))
                .andExpect(jsonPath("$.gdacsEpisodeId").value(EPISODE_ID))
                .andExpect(jsonPath("$.upstreamSource").value(SOURCE))
                .andExpect(jsonPath("$.geometryFetchPending").value(false))
                .andExpect(jsonPath("$.geometryFetchedAt").value(FETCHED_AT.toInstant().toString()))
                .andExpect(jsonPath("$.geometrySourceModifiedAt").value(REVISION.toInstant().toString()))
                .andExpect(jsonPath("$.lastObservedModifiedAt").value(REVISION.toInstant().toString()))
                .andExpect(jsonPath("$.geometryMatchesLatestObservation").value(true))
                .andExpect(jsonPath("$.forecastValidTimesVerified").value(false))
                .andExpect(jsonPath("$.observedTrack", hasSize(1)))
                .andExpect(jsonPath("$.observedTrack[0].properties.forecast").value(false))
                .andExpect(jsonPath("$.observedTrack[0].properties.polygondate").value("2025-11-08T18:00:00"))
                .andExpect(jsonPath("$.observedTrack[0].geometry.coordinates[0]", contains(128.1, 13.3)))
                .andExpect(jsonPath("$.observedTrack[0].geometry.coordinates[1]", contains(126.6, 13.7)))
                .andExpect(jsonPath("$.forecastTrack", hasSize(1)))
                .andExpect(jsonPath("$.forecastTrack[0].properties.forecast").value(true))
                .andExpect(jsonPath("$.forecastTrack[0].properties.polygondate").value("2025-11-08T18:00:00"))
                .andExpect(jsonPath("$.forecastTrack[0].geometry.coordinates[0]", contains(120.8, 16.3)))
                .andExpect(jsonPath("$.forecastTrack[0].geometry.coordinates[1][0]").value(119))
                .andExpect(jsonPath("$.forecastTrack[0].geometry.coordinates[1][1]").value(17.4));
    }

    @Test
    void reportsVerifiedTimesWhenTheTimedBulletinWasSavedWithTheGeometry() throws Exception {
        var forecast = MAPPER.treeToValue(fixture("gdacs/uwan-episode-19-bulletin-forecast.json"),
                GdacsTimedForecast.class);
        saveEpisodeGeometry(forecast);

        mockMvc.perform(geometryRequest(EPISODE_ID, SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.forecastValidTimesVerified").value(true))
                .andExpect(jsonPath("$.forecastTrack[0].geometry.coordinates", hasSize(2)));
    }

    @Test
    void reportsPendingGeometryWithoutReturningAnOlderEpisodeAsTheRequestedOne() throws Exception {
        saveEpisodeGeometry();
        persistence.persist(episode(38, REVISION.plusHours(1), true));

        mockMvc.perform(geometryRequest(38, SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.gdacsEpisodeId").value(38))
                .andExpect(jsonPath("$.geometryFetchPending").value(true))
                .andExpect(jsonPath("$.geometryFetchedAt", nullValue()))
                .andExpect(jsonPath("$.geometrySourceModifiedAt", nullValue()))
                .andExpect(jsonPath("$.geometryMatchesLatestObservation").value(false))
                .andExpect(jsonPath("$.forecastValidTimesVerified").value(false))
                .andExpect(jsonPath("$.observedTrack").isEmpty())
                .andExpect(jsonPath("$.forecastTrack").isEmpty());

        mockMvc.perform(geometryRequest(EPISODE_ID, SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.gdacsEpisodeId").value(EPISODE_ID))
                .andExpect(jsonPath("$.geometryFetchPending").value(false))
                .andExpect(jsonPath("$.forecastValidTimesVerified").value(false))
                .andExpect(jsonPath("$.observedTrack", hasSize(1)))
                .andExpect(jsonPath("$.forecastTrack", hasSize(1)));
    }

    @Test
    void identifiesStoredGeometryAsOlderWhenLatestObservationHasNoUrl() throws Exception {
        saveEpisodeGeometry();
        var latestObservation = REVISION.plusMinutes(15);
        persistence.persist(episode(EPISODE_ID, latestObservation, false));

        mockMvc.perform(geometryRequest(EPISODE_ID, SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geometrySourceModifiedAt").value(REVISION.toInstant().toString()))
                .andExpect(jsonPath("$.lastObservedModifiedAt").value(latestObservation.toInstant().toString()))
                .andExpect(jsonPath("$.geometryMatchesLatestObservation").value(false))
                .andExpect(jsonPath("$.forecastValidTimesVerified").value(false))
                .andExpect(jsonPath("$.forecastTrack", hasSize(1)));
    }

    @Test
    void newerRecoveredInactiveObservationMakesSavedGeometryStale() throws Exception {
        saveEpisodeGeometry();
        var latestObservation = REVISION.plusMinutes(15);
        persistence.persistRecovered(episode(EPISODE_ID, latestObservation, false, false));
        persistence.persistRecovered(episode(EPISODE_ID, REVISION.plusMinutes(5), false, false));

        mockMvc.perform(geometryRequest(EPISODE_ID, SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geometryFetchPending").value(false))
                .andExpect(jsonPath("$.geometrySourceModifiedAt").value(REVISION.toInstant().toString()))
                .andExpect(jsonPath("$.lastObservedModifiedAt").value(latestObservation.toInstant().toString()))
                .andExpect(jsonPath("$.geometryMatchesLatestObservation").value(false))
                .andExpect(jsonPath("$.observedTrack", hasSize(1)))
                .andExpect(jsonPath("$.forecastTrack", hasSize(1)));
    }

    @Test
    void doesNotExposeTracksFromStoredGeometryWithTheWrongEpisodeIdentity() throws Exception {
        saveEpisodeGeometry();
        var mismatchedPayload = fixture("gdacs/uwan-episode-19-geometry.json");
        var firstFeatureProperties = (ObjectNode) mismatchedPayload.path("features").get(0).path("properties");
        firstFeatureProperties.put("episodeid", 20);
        jdbc.update("UPDATE typhoon_episode SET geometry_payload = CAST(? AS jsonb) WHERE gdacs_episode_id = ?",
                mismatchedPayload.toString(), EPISODE_ID);

        mockMvc.perform(geometryRequest(EPISODE_ID, SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geometryMatchesLatestObservation").value(false))
                .andExpect(jsonPath("$.forecastValidTimesVerified").value(false))
                .andExpect(jsonPath("$.observedTrack").isEmpty())
                .andExpect(jsonPath("$.forecastTrack").isEmpty());
    }

    @Test
    void requiresAuthenticationAndReturnsNotFoundForAnUnknownEpisodeOrSource() throws Exception {
        saveEpisodeGeometry();

        mockMvc.perform(get(ROUTE, EVENT_ID, EPISODE_ID).param("source", SOURCE))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(geometryRequest(EPISODE_ID, "DIFFERENT_SOURCE"))
                .andExpect(status().isNotFound());
        mockMvc.perform(geometryRequest(20, SOURCE))
                .andExpect(status().isNotFound());
    }

    private MockHttpServletRequestBuilder geometryRequest(long episodeId, String source) {
        return get(ROUTE, EVENT_ID, episodeId).param("source", source)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private void saveEpisodeGeometry() throws IOException {
        saveEpisodeGeometry(null);
    }

    private void saveEpisodeGeometry(GdacsTimedForecast forecast) throws IOException {
        persistence.persist(episode(EPISODE_ID, REVISION, true));
        var request = repository.findPendingGeometry(1).getFirst();
        var payload = fixture("gdacs/uwan-episode-19-geometry.json");
        persistence.storeGeometry(request, GdacsEpisodeGeometry.parse(payload, request), forecast, FETCHED_AT);
    }

    private GdacsFeature episode(long episodeId, OffsetDateTime revision, boolean hasGeometry) throws IOException {
        return episode(episodeId, revision, hasGeometry, true);
    }

    private GdacsFeature episode(long episodeId, OffsetDateTime revision, boolean hasGeometry, boolean current)
            throws IOException {
        var feature = fixture("gdacs/uwan-event-list.json").path("features").get(0);
        var properties = (ObjectNode) feature.path("properties");
        properties.put("episodeid", episodeId);
        properties.put("datemodified", revision.toLocalDateTime().toString());
        properties.put("iscurrent", current);
        var urls = (ObjectNode) properties.path("url");
        if (hasGeometry) {
            urls.put("geometry", urls.path("geometry").asString().replace("episodeid=38", "episodeid=" + episodeId));
        } else {
            urls.remove("geometry");
        }
        var parsed = MAPPER.treeToValue(feature, GdacsFeature.class);
        return new GdacsFeature(parsed.properties(), parsed.geometry(), feature.toString());
    }

    private JsonNode fixture(String resource) throws IOException {
        try (var stream = new ClassPathResource(resource).getInputStream()) {
            return MAPPER.readTree(stream);
        }
    }
}
