package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GdacsClientTest {

    private static final String SEARCH_PATH = "/gdacsapi/api/Events/geteventlist/SEARCH";
    private static final String GEOMETRY_PATH = "/gdacsapi/api/polygons/getgeometry";
    private static final String BULLETIN_PATH = "/Cyclones/report.aspx";
    private static final LocalDate UWAN_FROM = LocalDate.of(2025, 11, 4);
    private static final LocalDate UWAN_TO = LocalDate.of(2025, 11, 13);

    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void fetchesRecentCyclonesAndSkipsOtherHazards() throws IOException {
        respond(200, uwanFixture());

        var response = client(Duration.ofSeconds(5)).fetchRecentCyclones();

        assertThat(response.features()).singleElement().satisfies(feature -> {
            var properties = feature.properties();
            assertThat(properties.eventId()).isEqualTo(1001234L);
            assertThat(properties.episodeId()).isEqualTo(38L);
            assertThat(properties.eventName()).isEqualTo("FUNG-WONG-25");
            assertThat(properties.source()).isEqualTo("JTWC");
            assertThat(properties.fromDate()).isEqualTo(LocalDateTime.parse("2025-11-04T06:00:00"));
            assertThat(properties.toDate()).isEqualTo(LocalDateTime.parse("2025-11-13T12:00:00"));
            assertThat(properties.dateModified()).isEqualTo(LocalDateTime.parse("2026-02-11T15:18:59.037"));
            assertThat(properties.alertLevel()).isEqualTo("Red");
            assertThat(properties.episodeAlertLevel()).isEqualTo("Green");
            assertThat(properties.url().geometry()).contains("eventid=1001234&episodeid=38");
            assertThat(feature.geometry().type()).isEqualTo("Point");
            assertThat(feature.geometry().coordinates()).containsExactly(128.3, 26.3);
            assertThat(feature.rawPayload()).contains("\"severitydata\"");
        });
    }

    @Test
    void fetchesTheSingleLatestEpisodeWithoutFilteringBySource() throws IOException {
        var feature = JsonMapper.builder().build().readTree(uwanFixture()).path("features").get(0);
        String path = "/gdacsapi/api/Events/geteventdata";
        server.createContext(path, exchange -> {
            try (exchange) {
                if (!"GET".equals(exchange.getRequestMethod()) || !path.equals(exchange.getRequestURI().getPath())
                        || !Set.of(exchange.getRequestURI().getRawQuery().split("&"))
                                .equals(Set.of("eventtype=TC", "eventid=1001234"))) {
                    exchange.sendResponseHeaders(400, -1);
                } else {
                    writeResponse(exchange, 200, feature.toString());
                }
            }
        });

        assertThat(client(Duration.ofSeconds(5)).fetchLatestCyclone(1001234L)).hasValueSatisfying(result ->
                assertThat(result.properties().episodeId()).isEqualTo(38L));
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 404})
    void treatsAbsentCycloneDetailsAsAnEmptyResult(int status) {
        server.createContext("/gdacsapi/api/Events/geteventdata", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(status, -1);
            }
        });

        assertThat(client(Duration.ofSeconds(5)).fetchLatestCyclone(1001234L)).isEmpty();
    }

    @Test
    void fetchesHistoricalPagesAndCountsFeaturesBeforeFiltering() throws IOException {
        String firstPage = uwanFixture();
        server.createContext(SEARCH_PATH, exchange -> {
            try (exchange) {
                Set<String> query = Set.of(exchange.getRequestURI().getRawQuery().split("&"));
                if (!"GET".equals(exchange.getRequestMethod())
                        || !SEARCH_PATH.equals(exchange.getRequestURI().getPath())
                        || query.size() != 5
                        || !query.containsAll(Set.of("eventlist=TC", "fromdate=2025-11-04",
                                "todate=2025-11-13", "pagesize=2"))) {
                    exchange.sendResponseHeaders(400, -1);
                } else if (query.contains("pagenumber=1")) {
                    writeResponse(exchange, 200, firstPage);
                } else if (query.contains("pagenumber=2")) {
                    writeResponse(exchange, 200, """
                            {"type":"FeatureCollection","features":[
                              {"type":"Feature","properties":{"eventtype":"TC","eventid":1001233,"episodeid":29}},
                              {"type":"Feature","properties":{"eventtype":"TC","eventid":1001232,"iscurrent":false,"datemodified":"invalid"}}
                            ]}
                            """);
                } else {
                    exchange.sendResponseHeaders(400, -1);
                }
            }
        });
        var client = client(Duration.ofSeconds(5));

        var first = client.searchCyclones(UWAN_FROM, UWAN_TO, 1, 2);
        var second = client.searchCyclones(UWAN_FROM, UWAN_TO, 2, 2);

        assertThat(first.upstreamFeatureCount()).isEqualTo(2);
        assertThat(first.eventIds()).containsExactly(1001234L);
        assertThat(second.upstreamFeatureCount()).isEqualTo(2);
        assertThat(second.eventIds()).containsExactly(1001233L, 1001232L);
    }

    @Test
    void acceptsNoContentAsAnEmptyHistoricalPage() {
        server.createContext(SEARCH_PATH, exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(204, -1);
            }
        });

        var result = client(Duration.ofSeconds(5)).searchCyclones(UWAN_FROM, UWAN_TO, 3, 2);

        assertThat(result.eventIds()).isEmpty();
        assertThat(result.upstreamFeatureCount()).isZero();
    }

    @Test
    void rejectsHistoricalPagesWithAnUnusableCycloneId() {
        server.createContext(SEARCH_PATH, exchange -> {
            try (exchange) {
                writeResponse(exchange, 200, """
                        {"type":"FeatureCollection","features":[
                          {"type":"Feature","properties":{"eventtype":"TC","eventid":"invalid"}}
                        ]}
                        """);
            }
        });

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).searchCyclones(UWAN_FROM, UWAN_TO, 1, 2))
                .isInstanceOf(RestClientException.class)
                .hasMessageContaining("cyclone event ID");
    }

    @Test
    void rejectsABlankSuccessfulHistoricalResponse() {
        server.createContext(SEARCH_PATH, exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, -1);
            }
        });

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).searchCyclones(UWAN_FROM, UWAN_TO, 1, 2))
                .isInstanceOf(RestClientException.class)
                .hasMessageContaining("blank response");
    }

    @Test
    void validatesHistoricalSearchArgumentsBeforeSendingARequest() {
        var client = client(Duration.ofSeconds(5));

        assertThatThrownBy(() -> client.searchCyclones(UWAN_TO, UWAN_FROM, 1, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.searchCyclones(UWAN_FROM, UWAN_TO, 0, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.searchCyclones(UWAN_FROM, UWAN_TO, 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.searchCyclones(UWAN_FROM, UWAN_TO, 1, 101))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsAnEmptyFeatureCollection() {
        respond(200, """
                {"type":"FeatureCollection","features":[]}
                """);

        assertThat(client(Duration.ofSeconds(5)).fetchRecentCyclones().features()).isEmpty();
    }

    @Test
    void rejectsAnInvalidFeatureCollection() {
        respond(200, """
                {"type":"FeatureCollection","features":null}
                """);

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).fetchRecentCyclones())
                .isInstanceOf(RestClientException.class);
    }

    @Test
    void skipsMalformedFeaturesAndPicksUpCorrectionsOnTheNextFetch() {
        var feed = new AtomicReference<>("""
                {"type":"FeatureCollection","features":[
                  {"type":"Feature","properties":{"eventtype":"TC","eventid":1001231,"episodeid":1}},
                  {"type":"Feature","properties":{}},
                  {"type":"Feature","properties":{"eventtype":"TC","eventid":1001232}},
                  {"type":"Feature","properties":{"eventtype":"TC","eventid":1001233,"episodeid":1,"todate":"invalid-date"}},
                  {"type":"Feature","properties":{"eventtype":"TC","eventid":1001234,"episodeid":38}}
                ]}
                """);
        respond(200, feed::get);
        var client = client(Duration.ofSeconds(5));

        var first = client.fetchRecentCyclones();

        assertThat(first.features()).extracting(feature -> feature.properties().eventId())
                .containsExactly(1001231L, 1001234L);
        assertThat(first.upstreamFeatureCount()).isEqualTo(5);
        assertThat(first.rejectedFeatureCount()).isEqualTo(3);

        feed.set("""
                {"type":"FeatureCollection","features":[
                  {"type":"Feature","properties":{"eventtype":"TC","eventid":1001233,"episodeid":1,"todate":"2025-11-13T12:00:00"}}
                ]}
                """);

        var second = client.fetchRecentCyclones();

        assertThat(second.rejectedFeatureCount()).isZero();
        assertThat(second.features()).extracting(feature -> feature.properties().eventId())
                .containsExactly(1001233L);
    }

    @Test
    void propagatesHttpErrors() {
        respond(503, "Service unavailable");

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).fetchRecentCyclones())
                .isInstanceOfSatisfying(RestClientResponseException.class,
                        ex -> assertThat(ex.getStatusCode().value()).isEqualTo(503));
    }

    @Test
    void retainsUwanGeometryAndSeparatesSourceLabeledForecastAndObservedTracks() throws IOException {
        String fixture = uwanGeometryFixture();
        respondWithGeometry(fixture);

        var geometry = client(Duration.ofSeconds(5)).fetchGeometry(geometryRequest(geometryUrl()));

        assertThat(geometry.payload()).isEqualTo(JsonMapper.builder().build().readTree(fixture));
        assertThat(geometry.forecastTrack()).singleElement().satisfies(feature -> {
            assertThat(feature.path("properties").path("Class").asString()).isEqualTo("Line_Line_0");
            assertThat(feature.path("geometry").path("type").asString()).isEqualTo("LineString");
        });
        assertThat(geometry.observedTrack()).singleElement().satisfies(feature ->
                assertThat(feature.path("properties").path("Class").asString()).isEqualTo("Line_Line_3"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not-json", "{\"type\":\"FeatureCollection\",\"features\":[]}",
            "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{}}]}"
    })
    void rejectsUnusableGeometryPayloads(String body) {
        respondWithGeometry(body);

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).fetchGeometry(geometryRequest(geometryUrl())))
                .isInstanceOf(RestClientException.class);
    }

    @Test
    void rejectsGeometryWhenEvenOneFeatureBelongsToAnotherEpisode() throws IOException {
        var mapper = JsonMapper.builder().build();
        var payload = mapper.readTree(uwanGeometryFixture());
        var lastFeatureProperties = (ObjectNode) payload.path("features").get(5).path("properties");
        lastFeatureProperties.put("episodeid", 20);
        respondWithGeometry(payload.toString());

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).fetchGeometry(geometryRequest(geometryUrl())))
                .isInstanceOf(RestClientException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null", "{}",
            "{\"type\":\"LineString\",\"coordinates\":[[120.8,16.3]]}",
            "{\"type\":\"LineString\",\"coordinates\":[[120.8,16.3],[120.8,16.3]]}",
            "{\"type\":\"LineString\",\"coordinates\":[[120.8,16.3,\"invalid\"],[121.8,16.4,7]]}",
            """
            {"type":"Polygon","coordinates":[[[118.2,18.5],[118.2,18.5],[118.2,18.5],[118.2,18.5]]]}
            """,
            """
            {"type":"Polygon","coordinates":[[[120.1,16.1],[121.2,17.2],[122.3,18.3],[120.1,16.1]]]}
            """,
            """
            {"type":"MultiPolygon","coordinates":[[[[118.2,18.5],[118.2,18.5],[118.2,18.5],[118.2,18.5]]]]}
            """,
            """
            {"type":"Polygon","coordinates":[[[120,16],[121,16],[121,17],[120,16]],
                                              [[120,16],[121,16],[121,17],[120,16]]]}
            """,
            """
            {"type":"Polygon","coordinates":[[[120,16],[124,20],[120,20],[123,16],[120,16]]]}
            """,
            """
            {"type":"MultiPolygon","coordinates":[[[[120,16],[122,16],[122,18],[120,16]]],
                                                    [[[121,16],[123,16],[123,18],[121,16]]]]}
            """
    })
    void rejectsAnEpisodeCollectionWithoutAnyUsableGeometry(String geometry) throws IOException {
        var mapper = JsonMapper.builder().build();
        var payload = (ObjectNode) mapper.readTree(uwanGeometryFixture());
        var feature = (ObjectNode) payload.path("features").get(1);
        if ("null".equals(geometry)) {
            feature.remove("geometry");
        } else {
            feature.set("geometry", mapper.readTree(geometry));
        }
        payload.putArray("features").add(feature);
        respondWithGeometry(payload.toString());

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).fetchGeometry(geometryRequest(geometryUrl())))
                .isInstanceOf(RestClientException.class)
                .hasMessageContaining("no usable episode geometry");
    }

    @Test
    void preservesInvalidPolygonsAsRawEvidenceAlongsideAUsablePolygon() throws IOException {
        var mapper = JsonMapper.builder().build();
        var payload = (ObjectNode) mapper.readTree(uwanGeometryFixture());
        var usablePolygon = (ObjectNode) payload.path("features").get(5);
        var collapsedPolygon = usablePolygon.deepCopy();
        ((ObjectNode) collapsedPolygon.path("geometry")).set("coordinates",
                mapper.readTree("[[[118.2,18.5],[118.2,18.5],[118.2,18.5],[118.2,18.5]]]"));
        var coincidentHole = usablePolygon.deepCopy();
        ((ObjectNode) coincidentHole.path("geometry")).set("coordinates", mapper.readTree("""
                [[[120,16],[121,16],[121,17],[120,16]],[[120,16],[121,16],[121,17],[120,16]]]
                """));
        payload.putArray("features").add(usablePolygon).add(collapsedPolygon).add(coincidentHole);
        respondWithGeometry(payload.toString());

        var geometry = client(Duration.ofSeconds(5)).fetchGeometry(geometryRequest(geometryUrl()));

        assertThat(geometry.payload()).isEqualTo(payload);
    }

    @Test
    void rejectsAnOlderGeometryResponseForTheSameEpisode() throws IOException {
        respondWithGeometry(uwanGeometryFixture());
        var request = new GdacsGeometryRequest(UUID.randomUUID(), 1001234, 19, "JTWC", geometryUrl(),
                OffsetDateTime.parse("2026-02-11T15:30:00Z"));

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).fetchGeometry(request))
                .isInstanceOf(RestClientException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-a-date", "2026-02-11T15:30:00"})
    void rejectsGeometryWhenOneFeatureCannotBeTiedToTheRequestedRevision(String dateModified) throws IOException {
        var payload = JsonMapper.builder().build().readTree(uwanGeometryFixture());
        var properties = (ObjectNode) payload.path("features").get(1).path("properties");
        if (dateModified.isEmpty()) {
            properties.remove("datemodified");
        } else {
            properties.put("datemodified", dateModified);
        }
        respondWithGeometry(payload.toString());

        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).fetchGeometry(geometryRequest(geometryUrl())))
                .isInstanceOf(RestClientException.class);
    }

    @Test
    void retainsAmbiguousOrMalformedTracksWithoutClassifyingThem() throws IOException {
        var payload = JsonMapper.builder().build().readTree(uwanGeometryFixture());
        var features = payload.path("features");
        var forecastProperties = (ObjectNode) features.get(1).path("properties");
        forecastProperties.put("forecast", "true");
        var observedCoordinates = (ArrayNode) features.get(2).path("geometry").path("coordinates");
        observedCoordinates.remove(1);
        respondWithGeometry(payload.toString());

        var geometry = client(Duration.ofSeconds(5)).fetchGeometry(geometryRequest(geometryUrl()));

        assertThat(geometry.payload()).isEqualTo(payload);
        assertThat(geometry.forecastTrack()).isEmpty();
        assertThat(geometry.observedTrack()).isEmpty();
    }

    @Test
    void preservesBadTracksAsRawEvidenceAndClassifiesAValidThreeDimensionalLine() throws IOException {
        var mapper = JsonMapper.builder().build();
        var payload = mapper.readTree(uwanGeometryFixture());
        var features = payload.path("features");
        var forecastGeometry = (ObjectNode) features.get(1).path("geometry");
        forecastGeometry.set("coordinates", mapper.readTree("[[120.8,16.3,10],[120.8,16.3,10],[121.8,16.4,20]]"));
        var observedGeometry = (ObjectNode) features.get(2).path("geometry");
        observedGeometry.set("coordinates", mapper.readTree("[[120.8,16.3],[120.8,16.3]]"));
        respondWithGeometry(payload.toString());

        var geometry = client(Duration.ofSeconds(5)).fetchGeometry(geometryRequest(geometryUrl()));

        assertThat(geometry.payload()).isEqualTo(payload);
        assertThat(geometry.forecastTrack()).containsExactly(features.get(1));
        assertThat(geometry.observedTrack()).isEmpty();
    }

    @Test
    void rejectsAStoredUrlWithTwoEpisodeParametersBeforeFetching() {
        var received = new CountDownLatch(1);
        server.createContext(GEOMETRY_PATH, exchange -> {
            try (exchange) {
                received.countDown();
                exchange.sendResponseHeaders(500, -1);
            }
        });

        assertThatThrownBy(() -> client(Duration.ofSeconds(5))
                .fetchGeometry(geometryRequest(geometryUrl() + "&episodeid=20")))
                .isInstanceOf(RestClientException.class);
        assertThat(received.getCount()).isEqualTo(1);
    }

    @Test
    void timesOutWhenTheGeometryResponseBodyStalls() throws IOException {
        var releaseResponse = new CountDownLatch(1);
        byte[] body = uwanGeometryFixture().getBytes(StandardCharsets.UTF_8);
        server.createContext(GEOMETRY_PATH, exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body, 0, 1);
                exchange.getResponseBody().flush();
                releaseResponse.await(5, TimeUnit.SECONDS);
                exchange.getResponseBody().write(body, 1, body.length - 1);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });

        try {
            assertThatThrownBy(() -> client(Duration.ofSeconds(1)).fetchGeometry(geometryRequest(geometryUrl())))
                    .isInstanceOf(ResourceAccessException.class);
        } finally {
            releaseResponse.countDown();
        }
    }

    @Test
    void timesOutWhileWaitingForTheResponse() {
        var releaseResponse = new CountDownLatch(1);
        server.createContext("/gdacsapi/api/Events/geteventlist/events4app", exchange -> {
            try (exchange) {
                releaseResponse.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });

        try {
            assertThatThrownBy(() -> client(Duration.ofMillis(250)).fetchRecentCyclones())
                    .isInstanceOf(ResourceAccessException.class);
        } finally {
            releaseResponse.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {19, 20})
    void verifiesTimedForecastsForConsecutiveUwanEpisodes(long episodeId) throws IOException {
        String bulletin = bulletinFixture(episodeId);
        server.createContext(BULLETIN_PATH, exchange -> {
            try (exchange) {
                if (!Set.of(exchange.getRequestURI().getRawQuery().split("&")).equals(
                        Set.of("episodeid=" + episodeId, "eventid=1001234", "eventtype=TC", "sourceid=JTWC"))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                writeResponse(exchange, 200, bulletin);
            }
        });
        var request = new GdacsGeometryRequest(UUID.randomUUID(), 1001234, episodeId, "JTWC", geometryUrl(),
                OffsetDateTime.parse("2026-02-11T15:18:59.037Z"));
        var geometry = forecastGeometry(episodeId, request);

        assertThat(client(Duration.ofSeconds(5)).fetchTimedForecast(request, geometry)).hasValueSatisfying(forecast -> {
            assertThat(forecast.episodeId()).isEqualTo(episodeId);
            assertThat(forecast.issuedAt()).isEqualTo(Instant.parse(
                    episodeId == 19 ? "2025-11-08T18:00:00Z" : "2025-11-09T00:00:00Z"));
            assertThat(forecast.verifiedLegEnds()).containsExactlyElementsOf(episodeId == 19
                    ? List.of(1, 2) : List.of(0, 1, 2, 3, 4, 5, 6));
            assertThat(forecast.positions()).hasSize(7);
            assertThat(forecast.positions().getFirst()).isEqualTo(episodeId == 19
                    ? new GdacsTimedForecast.Position(123.5, 14.9, Instant.parse("2025-11-09T06:00:00Z"))
                    : new GdacsTimedForecast.Position(121.8, 15.4, Instant.parse("2025-11-09T12:00:00Z")));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"event", "episode", "source", "issue time", "coordinates", "marker conflict", "missing"})
    void skipsUnavailableOrMismatchedBulletins(String mismatch) throws IOException {
        String bulletin = bulletinFixture(19);
        String body = switch (mismatch) {
            case "event" -> bulletin.replace("eventid=1001234", "eventid=1001235");
            case "episode" -> bulletin.replace("episodeid=19", "episodeid=20");
            case "source" -> bulletin.replace("GDACS JTWC", "GDACS JMA");
            case "issue time" -> bulletin.replace("08 Nov 2025 18:00", "08 Nov 2025 17:00");
            case "marker conflict" -> bulletin.replace("14.9,", "13.3,").replaceFirst("123[.]5", "128.1");
            case "coordinates" -> bulletin.replace("120.8", "121.8");
            default -> "";
        };
        server.createContext(BULLETIN_PATH, exchange -> {
            try (exchange) {
                writeResponse(exchange, mismatch.equals("missing") ? 404 : 200, body);
            }
        });
        var request = geometryRequest(geometryUrl());

        assertThat(client(Duration.ofSeconds(5)).fetchTimedForecast(request, forecastGeometry(19, request))).isEmpty();
    }

    private GdacsEpisodeGeometry forecastGeometry(long episodeId, GdacsGeometryRequest request) throws IOException {
        String name = episodeId == 19 ? "uwan-episode-19-geometry.json" : "uwan-episode-20-forecast-geometry.json";
        try (var stream = getClass().getResourceAsStream("/gdacs/" + name)) {
            return GdacsEpisodeGeometry.parse(JsonMapper.builder().build().readTree(stream), request);
        }
    }

    private String bulletinFixture(long episodeId) throws IOException {
        try (var stream = getClass().getResourceAsStream("/gdacs/uwan-episode-" + episodeId + "-bulletin-timeline.html")) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private GdacsClient client(Duration readTimeout) {
        var properties = new GdacsProperties(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/gdacsapi",
                Duration.ofSeconds(5), readTimeout);
        return new GdacsClient(JsonMapper.builder().findAndAddModules().build(), properties);
    }

    private String uwanFixture() throws IOException {
        try (var stream = getClass().getResourceAsStream("/gdacs/uwan-event-list.json")) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String uwanGeometryFixture() throws IOException {
        try (var stream = getClass().getResourceAsStream("/gdacs/uwan-episode-19-geometry.json")) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String geometryUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + GEOMETRY_PATH
                + "?eventtype=TC&eventid=1001234&episodeid=19";
    }

    private GdacsGeometryRequest geometryRequest(String url) {
        return new GdacsGeometryRequest(UUID.randomUUID(), 1001234, 19, "JTWC", url,
                OffsetDateTime.parse("2026-02-11T15:18:59.037Z"));
    }

    private void respondWithGeometry(String body) {
        server.createContext(GEOMETRY_PATH, exchange -> {
            try (exchange) {
                if (!"GET".equals(exchange.getRequestMethod())
                        || !Set.of(exchange.getRequestURI().getRawQuery().split("&"))
                        .equals(Set.of("eventtype=TC", "eventid=1001234", "episodeid=19"))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                writeResponse(exchange, 200, body);
            }
        });
    }

    private void respond(int status, String body) {
        respond(status, () -> body);
    }

    private void respond(int status, Supplier<String> body) {
        server.createContext("/gdacsapi/api/Events/geteventlist/events4app", exchange -> {
            try (exchange) {
                if (!"GET".equals(exchange.getRequestMethod())
                        || !"/gdacsapi/api/Events/geteventlist/events4app".equals(exchange.getRequestURI().getPath())
                        || exchange.getRequestURI().getRawQuery() != null) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                writeResponse(exchange, status, body.get());
            }
        });
    }

    private void writeResponse(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
