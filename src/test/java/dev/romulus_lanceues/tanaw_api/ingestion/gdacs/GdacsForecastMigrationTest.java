package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeatureProperties;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class GdacsForecastMigrationTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("postgis/postgis:18-3.6").asCompatibleSubstituteFor("postgres"));

    @Test
    void queuesCurrentGeometryAndResumesInactiveGeometryOnSameRevisionAfterV22Upgrade() {
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).target("22").load().migrate();
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.update("""
                INSERT INTO disaster_events (id, source, external_id, disaster_type, occurred_at, source_updated_at)
                SELECT gen_random_uuid(), 'GDACS', n::text, 'TYPHOON', now(), now() FROM generate_series(1, 3) n
                """);
        jdbc.update("""
                INSERT INTO typhoon (disaster_event_id, gdacs_current, gdacs_status_episode_id, gdacs_status_source)
                SELECT id, external_id <> '2', 19, 'JTWC' FROM disaster_events
                """);
        jdbc.update("""
                INSERT INTO typhoon_episode (id, disaster_event_id, gdacs_episode_id, upstream_source, raw_payload,
                    geometry_url, geometry_source_url, geometry_payload, geometry_fetched_at,
                    source_modified_at, geometry_source_modified_at, last_observed_modified_at)
                SELECT gen_random_uuid(), id, n, 'JTWC', '{}', 'url', 'url',
                    '{"features":[{"properties":{"forecast":true},"geometry":{"type":"LineString"}}]}',
                    now(), occurred_at, occurred_at, occurred_at +
                        CASE WHEN external_id = '3' THEN interval '1 hour' ELSE interval '0' END
                FROM disaster_events CROSS JOIN generate_series(18, 19) n
                """);

        Flyway.configure().dataSource(dataSource).target("23").load().migrate();

        var named = new NamedParameterJdbcTemplate(jdbc);
        var repository = new GdacsCycloneRepository(named);
        var now = jdbc.queryForObject("SELECT now()", OffsetDateTime.class);
        assertThat(repository.findDueBulletins(now, 10)).singleElement().satisfies(request -> {
            assertThat(request.eventId()).isEqualTo(1);
            assertThat(request.gdacsEpisodeId()).isEqualTo(19);
        });

        var stamp = jdbc.queryForObject("SELECT occurred_at FROM disaster_events WHERE external_id = '2'",
                OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        var active = new GdacsFeatureProperties("TC", 2L, 19L, "test", "JTWC", stamp, null, stamp,
                null, null, true, new GdacsFeatureProperties.Url("url"));
        var persistence = new GdacsCyclonePersistence(repository, new GdacsForecastMatchRepository(named),
                JsonMapper.builder().build());
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transaction.executeWithoutResult(status -> persistence.persistRecovered(new GdacsFeature(active, null, "{}")));

        assertThat(repository.findPendingGeometry(10)).isEmpty();
        assertThat(repository.findDueBulletins(now, 10))
                .extracting(GdacsGeometryRequest::eventId).containsExactlyInAnyOrder(1L, 2L);
    }
}
