package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.offset;

class GdacsTimedForecastReplayTest {

    private static final GdacsGeometryRequest REQUEST = new GdacsGeometryRequest(
            UUID.randomUUID(), 1001234, 19, "JTWC", null, OffsetDateTime.parse("2026-02-11T15:18:59.037Z"));
    private static final URI REPORT = URI.create("https://www.gdacs.org/Cyclones/report.aspx");

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void replaysTimedBulletinPositionsAlongsideTheSavedForecastLine() throws Exception {
        try (var bulletinFile = getClass().getResourceAsStream("/gdacs/uwan-episode-19-bulletin-forecast.json");
             var geometryFile = getClass().getResourceAsStream("/gdacs/uwan-episode-19-geometry.json")) {
            var forecast = mapper.readValue(bulletinFile, GdacsTimedForecast.class);
            var request = REQUEST;
            var episode = GdacsEpisodeGeometry.parse(mapper.readTree(geometryFile), request);

            assertThat(forecast.eventId()).isEqualTo(request.eventId());
            assertThat(forecast.episodeId()).isEqualTo(request.gdacsEpisodeId());
            assertThat(forecast.upstreamSource()).isEqualTo(request.upstreamSource());
            assertThat(forecast.issuedAt()).isEqualTo(Instant.parse("2025-11-08T18:00:00Z"));

            var positions = forecast.positions();
            assertThat(positions).hasSize(7).startsWith(
                    new GdacsTimedForecast.Position(123.5, 14.9, Instant.parse("2025-11-09T06:00:00Z")),
                    new GdacsTimedForecast.Position(120.8, 16.3, Instant.parse("2025-11-09T18:00:00Z")),
                    new GdacsTimedForecast.Position(119.0, 17.4, Instant.parse("2025-11-10T06:00:00Z")));

            assertThat(episode.forecastTrack()).singleElement().satisfies(line -> {
                assertThat(line.path("properties").path("polygondate").asString() + "Z")
                        .isEqualTo(forecast.issuedAt().toString());
                var coordinates = line.path("geometry").path("coordinates");
                assertThat(coordinates.size()).isEqualTo(2);
                for (int index = 0; index < coordinates.size(); index++) {
                    assertThat(coordinates.get(index).get(0).asDouble()).isEqualTo(positions.get(index + 1).longitude());
                    assertThat(coordinates.get(index).get(1).asDouble()).isEqualTo(positions.get(index + 1).latitude());
                }
            });

            var features = episode.payload().path("features");
            assertThat(features).filteredOn(feature ->
                            "09/11 06:00 UTC".equals(feature.path("properties").path("polygonlabel").asString("")))
                    .singleElement().satisfies(marker -> {
                        var bounds = marker.path("bbox");
                        assertThat((bounds.get(0).asDouble() + bounds.get(2).asDouble()) / 2)
                                .isCloseTo(positions.getFirst().longitude(), offset(0.000001));
                        assertThat((bounds.get(1).asDouble() + bounds.get(3).asDouble()) / 2)
                                .isCloseTo(positions.getFirst().latitude(), offset(0.000001));
                    });
        }
    }

    @Test
    void rejectsBulletinTimeContradictedByMarker() throws Exception {
        try (var file = getClass().getResourceAsStream("/gdacs/replay/1001234-19.json")) {
            var fixture = mapper.readTree(file);
            var geometry = GdacsEpisodeGeometry.parse(fixture.path("geometry"), REQUEST);
            var html = fixture.path("html").asString();
            assertThat(GdacsBulletinForecast.parse(html, REPORT, REQUEST, geometry)).isPresent();
            var changed = html.replace("09 Nov 2025 18:00", "09 Nov 2025 20:00");
            assertThat(GdacsBulletinForecast.parse(changed, REPORT, REQUEST, geometry)).isEmpty();
        }
    }

    @Test
    void rejectsInvalidMarkerGeometryAndYearLongTimeline() throws Exception {
        try (var file = getClass().getResourceAsStream("/gdacs/uwan-episode-19-geometry.json");
             var bulletin = getClass().getResourceAsStream("/gdacs/uwan-episode-19-bulletin-timeline.html")) {
            var payload = mapper.readTree(file);
            var html = new String(bulletin.readAllBytes(), StandardCharsets.UTF_8);
            var geometry = GdacsEpisodeGeometry.parse(payload, REQUEST);
            assertThat(GdacsBulletinForecast.parse(html, REPORT, REQUEST, geometry)).isPresent();
            var changed = html.replace("Nov 2025", "Nov 2026").replace("08 Nov 2026", "08 Nov 2025");
            assertThat(GdacsBulletinForecast.parse(changed, REPORT, REQUEST, geometry)).isEmpty();

            var gap = html.replace("13 Nov 2025 18:00", "13 Nov 2025 18:01");
            assertThat(GdacsBulletinForecast.parse(gap, REPORT, REQUEST, geometry)).isEmpty();

            ((ObjectNode) marker(payload, "09/11 06:00 UTC").path("geometry")).putArray("coordinates");
            var invalid = GdacsEpisodeGeometry.parse(payload, REQUEST);
            assertThat(GdacsBulletinForecast.parse(html, REPORT, REQUEST, invalid)).isEmpty();
        }
    }

    @Test
    void verifiesJanuaryMarkersForDecemberIssueAndRejectsMissingJanuaryRow() throws Exception {
        try (var file = getClass().getResourceAsStream("/gdacs/uwan-episode-19-geometry.json");
             var bulletin = getClass().getResourceAsStream("/gdacs/uwan-episode-19-bulletin-timeline.html")) {
            var payload = new String(file.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("2025-11-08T18:00", "2025-12-31T18:00")
                    .replace("08/11 12:00", "31/12 12:00").replace("09/11 06:00", "01/01 06:00");
            var html = new String(bulletin.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("08 Nov 2025", "31 Dec 2025");
            for (int day = 1; day <= 5; day++) {
                html = html.replace("%02d Nov 2025".formatted(day + 8), "0" + day + " Jan 2026");
            }
            var geometry = GdacsEpisodeGeometry.parse(mapper.readTree(payload), REQUEST);
            assertThat(GdacsBulletinForecast.parse(html, REPORT, REQUEST, geometry).orElseThrow().verifiedLegEnds())
                    .containsExactly(1, 2);
            var shifted = html.replace("01 Jan 2026 06:00", "01 Jan 2026 07:00");
            assertThat(GdacsBulletinForecast.parse(shifted, REPORT, REQUEST, geometry)).isEmpty();
        }
    }

    @Test
    void rejectsIssueMarkerAtAnEarlierObservedPosition() throws Exception {
        try (var file = getClass().getResourceAsStream("/gdacs/replay/1001234-19.json")) {
            var fixture = mapper.readTree(file);
            var payload = fixture.path("geometry");
            var html = fixture.path("html").asString();
            var original = GdacsEpisodeGeometry.parse(payload, REQUEST);
            assertThat(GdacsBulletinForecast.parse(html, REPORT, REQUEST, original).orElseThrow().verifiedLegEnds())
                    .contains(0);

            var issue = marker(payload, "08/11 18:00 UTC");
            var earlier = marker(payload, "08/11 12:00 UTC");
            issue.set("geometry", earlier.path("geometry"));
            issue.set("bbox", earlier.path("bbox"));
            var changed = GdacsEpisodeGeometry.parse(payload, REQUEST);
            assertThat(GdacsBulletinForecast.parse(html, REPORT, REQUEST, changed)).isEmpty();
        }
    }

    private ObjectNode marker(JsonNode payload, String label) {
        for (var feature : payload.path("features")) {
            var properties = feature.path("properties");
            if ("PointRadii".equals(properties.path("featuretype").asString(""))
                    && label.equals(properties.path("polygonlabel").asString(""))) {
                return (ObjectNode) feature;
            }
        }
        throw new AssertionError("Missing fixture marker " + label);
    }
}
