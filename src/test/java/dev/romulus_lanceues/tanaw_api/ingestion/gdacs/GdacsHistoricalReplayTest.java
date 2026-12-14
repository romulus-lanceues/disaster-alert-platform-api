package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.alert.rule.AlertRule;
import dev.romulus_lanceues.tanaw_api.config.JpaAuditingTestConfig;
import dev.romulus_lanceues.tanaw_api.disaster.DisasterType;
import dev.romulus_lanceues.tanaw_api.geo.area.GeographicArea;
import dev.romulus_lanceues.tanaw_api.geo.area.GeographicAreaType;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.ForecastBacktest.Decision;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.ForecastBacktest.Policy;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.ForecastBacktest.Score;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingTestConfig.class, GdacsForecastMatchRepository.class})
@Testcontainers
class GdacsHistoricalReplayTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("postgis/postgis:18-3.6").asCompatibleSubstituteFor("postgres"));

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private GdacsForecastMatchRepository repository;

    private final GeoPointFactory pointFactory = new GeoPointFactory();

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String COLUMNS = "split,horizon_hours,radius_km,delay_hours,";
    private static final Path OUTPUT = Path.of("target", "gdacs-replay");

    record Storm(String storm, long eventId, String split, List<Integer> episodes, List<Integer> missing,
                 Instant firstSignal, List<String> warned, List<String> clear, String source, String clearSource) {
        List<String> sites() {
            return Stream.concat(warned.stream(), clear.stream()).toList();
        }
    }

    @Test
    void replayArchivedForecastsAgainstFirstLocalWindSignals() throws IOException {
        var storms = JSON.treeToValue(resource("storms.json"), Storm[].class);
        var tracks = resource("best-tracks.json");
        var sites = resource("sites.json");
        var rules = seedLocations(sites);
        var summary = new ArrayList<String>();
        var decisions = new ArrayList<String>();
        var coverage = new ArrayList<String>();
        var errors = new ArrayList<String>();
        summary.add(COLUMNS + "early,late,missed,false_positives,true_negatives,repeated_matches,early_recall,"
                + "early_precision,median_lead_hours");
        decisions.add(COLUMNS + "storm,site,first_signal_utc,first_match_utc,episode,outcome,repeated_matches");
        coverage.add("storm,event,episode,status,issued_utc,verified_legs");
        errors.add("storm,episode,forecast_hours,valid_utc,position_error_km");

        var samples = new LinkedHashMap<Storm, List<GdacsTimedForecast>>();
        for (var storm : storms) {
            assertThat(storm.split()).isIn("development", "holdout");
            assertThat(storm.sites()).doesNotHaveDuplicates().isSubsetOf(rules.keySet());
            assertThat(storm.source()).startsWith("https://");
            if (!storm.warned().isEmpty()) {
                assertThat(storm.firstSignal()).isNotNull();
            }
            if (!storm.clear().isEmpty()) {
                assertThat(storm.clearSource()).startsWith("https://");
            }
            assertThat(storm.episodes()).isNotEmpty().doesNotHaveDuplicates();
            assertThat(storm.missing()).doesNotHaveDuplicates().noneMatch(storm.episodes()::contains);
            var forecasts = new ArrayList<GdacsTimedForecast>();
            for (int episode : storm.episodes()) {
                var forecast = readForecast(storm.eventId(), episode);
                forecasts.add(forecast);
                coverage.add(storm.storm() + "," + storm.eventId() + "," + episode + ",verified,"
                        + forecast.issuedAt() + "," + forecast.verifiedLegEnds().size());
            }
            for (int episode : storm.missing()) {
                coverage.add(storm.storm() + "," + storm.eventId() + "," + episode + ",unavailable,,");
            }
            assertThat(forecasts).extracting(GdacsTimedForecast::issuedAt).isSorted().doesNotHaveDuplicates();
            assertThat(samples.put(storm, forecasts)).isNull();
        }

        // This Cagayan control sits just outside the advisory radius on the archived track.
        var gorio = readForecast(1001194, 20);
        var babuyan = rules.get("Babuyan Claro");
        assertThat(repository.findMatchingRuleIds(gorio, gorio.issuedAt(), Duration.ofHours(48), 300))
                .doesNotContain(babuyan);
        assertThat(repository.findMatchingRuleIds(gorio, gorio.issuedAt(), Duration.ofHours(48), 310))
                .contains(babuyan);

        for (var policy : Policy.grid()) {
            for (var split : List.of("development", "holdout")) {
                var results = new ArrayList<Decision>();
                for (var entry : samples.entrySet()) {
                    if (entry.getKey().split().equals(split)) {
                        results.addAll(replay(entry.getKey(), entry.getValue(), rules, policy));
                    }
                }
                String prefix = split + "," + policy.csv() + ",";
                summary.add(prefix + Score.calculate(results).csv());
                results.forEach(result -> decisions.add(prefix + result.csv()));
            }
        }

        // Retrospective best tracks are never passed to the matcher.
        samples.forEach((storm, forecasts) -> forecasts.forEach(forecast ->
                compareBestTrack(storm, forecast, tracks.path(Long.toString(storm.eventId())), errors)));
        // Published snapshots exercise an early approach, a late match and a no-signal control.
        assertThat(decisions).contains(
                "development,24,50,0,Odette,Surigao,2021-12-14T15:00:00Z,2021-12-15T06:00:00Z,10,LATE,0",
                "holdout,48,300,0,Uwan,Virac,2025-11-07T09:00:00Z,2025-11-07T00:00:00Z,12,EARLY,4",
                "holdout,48,300,0,Gorio,Calayan,,,,TRUE_NEGATIVE,0");
        assertThat(summary).hasSize(97);
        assertThat(decisions).hasSize(1 + Policy.grid().size() * samples.keySet().stream()
                .mapToInt(storm -> storm.sites().size()).sum());
        assertThat(errors.size()).isGreaterThan(1);
        for (String table : List.of("alerts", "notifications", "gdacs_forecast_observation")) {
            assertThat(entityManager.getEntityManager().createNativeQuery("SELECT count(*) FROM " + table)
                    .getSingleResult()).isEqualTo(0L);
        }
        Files.createDirectories(OUTPUT);
        Files.write(OUTPUT.resolve("summary.csv"), summary);
        Files.write(OUTPUT.resolve("decisions.csv"), decisions);
        Files.write(OUTPUT.resolve("coverage.csv"), coverage);
        Files.write(OUTPUT.resolve("track-errors.csv"), errors);
    }

    private List<Decision> replay(Storm storm, List<GdacsTimedForecast> forecasts, Map<String, UUID> rules,
                                  Policy policy) {
        var matches = new HashMap<UUID, List<GdacsTimedForecast>>();
        var delay = Duration.ofHours(policy.delayHours());
        for (var forecast : forecasts) {
            var evaluatedAt = forecast.issuedAt().plus(delay);
            var ids = repository.findMatchingRuleIds(forecast, evaluatedAt,
                    Duration.ofHours(policy.horizonHours()), policy.radiusKm());
            assertThat(ids).doesNotHaveDuplicates();
            for (var id : ids) {
                matches.computeIfAbsent(id, ignored -> new ArrayList<>()).add(forecast);
            }
        }

        // Join outcomes after all simulated decisions for this storm have been made.
        var results = new ArrayList<Decision>();
        for (var site : storm.sites()) {
            var hits = matches.getOrDefault(rules.get(site), List.of());
            var first = hits.isEmpty() ? null : hits.getFirst();
            results.add(new Decision(storm.storm(), site, storm.warned().contains(site) ? storm.firstSignal() : null,
                    first == null ? null : first.issuedAt().plus(delay), first == null ? 0 : first.episodeId(),
                    Math.max(0, hits.size() - 1)));
        }
        return results;
    }

    private GdacsTimedForecast readForecast(long event, int episode) throws IOException {
        var fixture = resource(event + "-" + episode + ".json");
        var url = URI.create("https://www.gdacs.org/Cyclones/report.aspx?episodeid=" + episode
                + "&eventid=" + event + "&eventtype=TC&sourceid=JTWC");
        var request = new GdacsGeometryRequest(UUID.randomUUID(), event, episode, "JTWC",
                "https://www.gdacs.org/gdacsapi/api/polygons/getgeometry?eventtype=TC&eventid=" + event
                        + "&episodeid=" + episode, OffsetDateTime.parse(fixture.path("sourceModifiedAt").asString()));
        var geometry = GdacsEpisodeGeometry.parse(fixture.path("geometry"), request);
        var forecast = GdacsBulletinForecast.parse(fixture.path("html").asString(), url, request, geometry)
                .orElseThrow(() -> new AssertionError("Unverified forecast at " + url));
        assertThat(forecast.issuedAt()).isEqualTo(Instant.parse(fixture.path("issuedAt").asString()));
        return forecast;
    }

    private void compareBestTrack(Storm storm, GdacsTimedForecast forecast, JsonNode track, List<String> errors) {
        for (int index : forecast.verifiedLegEnds()) {
            var position = forecast.positions().get(index);
            var actual = track.path(position.validAt().toString());
            if (actual.isMissingNode()) {
                continue;
            }
            var distance = (Number) entityManager.getEntityManager().createNativeQuery("""
                    SELECT ST_Distance(ST_SetSRID(ST_MakePoint(?1, ?2), 4326)::geography,
                                       ST_SetSRID(ST_MakePoint(?3, ?4), 4326)::geography)
                    """).setParameter(1, position.longitude()).setParameter(2, position.latitude())
                    .setParameter(3, actual.get(1).asDouble()).setParameter(4, actual.get(0).asDouble())
                    .getSingleResult();
            errors.add(storm.storm() + "," + forecast.episodeId() + ","
                    + Duration.between(forecast.issuedAt(), position.validAt()).toHours() + ","
                    + position.validAt() + "," + ForecastBacktest.decimal(distance.doubleValue() / 1000));
        }
    }

    private Map<String, UUID> seedLocations(JsonNode sites) {
        var user = entityManager.persist(User.builder().email("replay@example.com").passwordHash("hash")
                .status(UserStatus.ACTIVE).build());
        var area = entityManager.persist(GeographicArea.builder().psgcCode("9999999999").name("Replay")
                .type(GeographicAreaType.MUNICIPALITY).active(true).build());
        var rules = new HashMap<String, UUID>();
        for (var site : sites.properties()) {
            var coordinates = site.getValue();
            var location = entityManager.persist(Location.create(user, site.getKey(), null, area,
                    coordinates.get(0).asDouble(), coordinates.get(1).asDouble(), pointFactory));
            var rule = entityManager.persist(AlertRule.builder().location(location).enabled(true)
                    .disasterType(DisasterType.TYPHOON).build());
            rules.put(site.getKey(), rule.getId());
        }
        entityManager.flush();
        return rules;
    }

    private JsonNode resource(String name) throws IOException {
        try (var stream = getClass().getResourceAsStream("/gdacs/replay/" + name)) {
            assertThat(stream).as(name).isNotNull();
            return JSON.readTree(stream);
        }
    }
}
