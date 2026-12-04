package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.auth.TestJwtFactory;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsResponse;
import dev.romulus_lanceues.tanaw_api.ingestion.usgs.UsgsSyncOrchestrator;
import dev.romulus_lanceues.tanaw_api.notification.destination.NotificationTestCryptoConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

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

    @MockitoBean
    private GdacsClient client;

    @MockitoBean
    private UsgsSyncOrchestrator usgsSyncOrchestrator;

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
        assertThat(pendingGeometryEpisodes("1001236")).isEmpty();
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
