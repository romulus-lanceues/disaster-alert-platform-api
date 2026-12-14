package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.alert.rule.AlertRule;
import dev.romulus_lanceues.tanaw_api.config.JpaAuditingTestConfig;
import dev.romulus_lanceues.tanaw_api.disaster.DisasterType;
import dev.romulus_lanceues.tanaw_api.geo.area.GeographicArea;
import dev.romulus_lanceues.tanaw_api.geo.area.GeographicAreaType;
import dev.romulus_lanceues.tanaw_api.location.GeoPointFactory;
import dev.romulus_lanceues.tanaw_api.location.Location;
import dev.romulus_lanceues.tanaw_api.user.User;
import dev.romulus_lanceues.tanaw_api.user.UserStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingTestConfig.class, GdacsForecastMatchRepository.class})
@Testcontainers
class GdacsForecastMatchRepositoryTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("postgis/postgis:18-3.6").asCompatibleSubstituteFor("postgres"));

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private GdacsForecastMatchRepository repository;

    private final GeoPointFactory pointFactory = new GeoPointFactory();

    @Test
    void matchesOnlyEligibleLocationsNearTheForecastWithinTheReplayWindow() throws IOException {
        GdacsTimedForecast forecast;
        try (var fixture = getClass().getResourceAsStream("/gdacs/uwan-episode-19-bulletin-forecast.json")) {
            forecast = JsonMapper.builder().build().readValue(fixture, GdacsTimedForecast.class);
        }
        var user = entityManager.persist(User.builder()
                .email("uwan-replay@example.com").passwordHash("hash").status(UserStatus.ACTIVE).build());
        var area = entityManager.persist(GeographicArea.builder()
                .psgcCode("1376000000").name("Replay area").type(GeographicAreaType.MUNICIPALITY).active(true).build());
        var early = rule(user, area, "Near +12 h", 14.9, 123.5, DisasterType.TYPHOON, true);
        var between = rule(user, area, "Between +12 h and +24 h", 15.60412, 122.15461, DisasterType.TYPHOON, true);
        var offTrack = rule(user, area, "Linear midpoint", 15.6, 122.15, DisasterType.TYPHOON, true);
        var late = rule(user, area, "Near +36 h", 17.4, 119.0, DisasterType.TYPHOON, true);
        rule(user, area, "Unverified +48 h", 18.5, 118.2, DisasterType.TYPHOON, true);
        var wider = rule(user, area, "Near the wider radius", 14.2, 123.5, DisasterType.TYPHOON, true);
        var observed = rule(user, area, "Observed track", 13.3, 128.1, DisasterType.TYPHOON, true);
        rule(user, area, "Disabled", 14.9, 123.5, DisasterType.TYPHOON, false);
        rule(user, area, "Earthquake", 14.9, 123.5, DisasterType.EARTHQUAKE, true);
        entityManager.flush();

        assertThat(repository.findMatchingRuleIds(forecast, forecast.issuedAt(), Duration.ofHours(48), 300))
                .contains(early.getId(), late.getId()).doesNotContain(observed.getId());
        assertThat(repository.findMatchingRuleIds(forecast, forecast.issuedAt(), Duration.ofHours(24), 50))
                .containsExactlyInAnyOrder(early.getId(), between.getId(), offTrack.getId());
        assertThat(repository.findMatchingRuleIds(forecast, forecast.issuedAt(), Duration.ofHours(48), 50))
                .containsExactlyInAnyOrder(early.getId(), between.getId(), offTrack.getId(), late.getId());
        assertThat(repository.findMatchingRuleIds(forecast, forecast.issuedAt(), Duration.ofHours(24), 100))
                .containsExactlyInAnyOrder(early.getId(), between.getId(), offTrack.getId(), wider.getId());
        // At 100 m the linear midpoint must remain excluded when clipping at the geodesic midpoint.
        assertThat(repository.findMatchingRuleIds(forecast, forecast.issuedAt(), Duration.ofHours(24), 0.1))
                .contains(between.getId()).doesNotContain(offTrack.getId());
        assertThat(repository.findMatchingRuleIds(forecast, forecast.issuedAt().plus(Duration.ofHours(18)),
                Duration.ofHours(6), 0.1)).containsExactly(between.getId());
    }

    private AlertRule rule(User user, GeographicArea area, String name, double latitude, double longitude,
                           DisasterType type, boolean enabled) {
        var location = entityManager.persist(Location.create(user, name, null, area, latitude, longitude, pointFactory));
        return entityManager.persist(AlertRule.builder().location(location).disasterType(type).enabled(enabled).build());
    }
}
