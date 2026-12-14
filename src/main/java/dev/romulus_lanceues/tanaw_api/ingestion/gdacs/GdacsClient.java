package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsResponse;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
@EnableConfigurationProperties(GdacsProperties.class)
class GdacsClient {

    static final int MAX_SEARCH_PAGE_SIZE = 100;
    private static final int MAX_GEOMETRY_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_BULLETIN_RESPONSE_BYTES = 2 * 1024 * 1024;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final URI baseUrl;

    GdacsClient(ObjectMapper objectMapper, GdacsProperties properties) {
        this.objectMapper = objectMapper;
        this.baseUrl = URI.create(properties.baseUrl());

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());

        this.restClient = RestClient.builder()
                .baseUrl(properties.baseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    GdacsEpisodeGeometry fetchGeometry(GdacsGeometryRequest request) {
        return restClient.get()
                .uri(geometryUri(request))
                .exchange((httpRequest, response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new RestClientException("GDACS did not return the requested episode geometry");
                    }
                    byte[] body = response.getBody().readNBytes(MAX_GEOMETRY_RESPONSE_BYTES + 1);
                    if (body.length > MAX_GEOMETRY_RESPONSE_BYTES) {
                        throw new RestClientException("GDACS episode geometry exceeds the response size limit");
                    }
                    try {
                        return GdacsEpisodeGeometry.parse(objectMapper.readTree(body), request);
                    } catch (JacksonException ex) {
                        throw new RestClientException("GDACS returned invalid episode geometry", ex);
                    }
                });
    }

    static boolean supportsBulletin(GdacsGeometryRequest request, GdacsEpisodeGeometry geometry) {
        return "JTWC".equals(request.upstreamSource()) && !geometry.forecastTrack().isEmpty();
    }

    Optional<GdacsTimedForecast> fetchTimedForecast(GdacsGeometryRequest request, GdacsEpisodeGeometry geometry) {
        if (!supportsBulletin(request, geometry)) {
            return Optional.empty();
        }
        var uri = UriComponentsBuilder.fromUri(baseUrl.resolve("/Cyclones/report.aspx"))
                .queryParam("episodeid", request.gdacsEpisodeId())
                .queryParam("eventid", request.eventId())
                .queryParam("eventtype", "TC")
                .queryParam("sourceid", request.upstreamSource())
                .build().toUri();
        return restClient.get().uri(uri).exchange((httpRequest, response) -> {
            if (!response.getStatusCode().is2xxSuccessful()) {
                return Optional.empty();
            }
            byte[] body = response.getBody().readNBytes(MAX_BULLETIN_RESPONSE_BYTES + 1);
            if (body.length > MAX_BULLETIN_RESPONSE_BYTES) {
                return Optional.empty();
            }
            return GdacsBulletinForecast.parse(new String(body, StandardCharsets.UTF_8), uri, request, geometry);
        });
    }

    private URI geometryUri(GdacsGeometryRequest request) {
        URI uri;
        try {
            uri = URI.create(request.url());
        } catch (IllegalArgumentException ex) {
            throw new RestClientException("GDACS supplied an invalid episode geometry URL");
        }
        if (uri.getScheme() == null || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || !isGeometryEndpoint(uri)) {
            throw new RestClientException("GDACS supplied an unrecognized episode geometry endpoint");
        }

        var query = UriComponentsBuilder.fromUri(uri).build().getQueryParams();
        if (!List.of("TC").equals(query.get("eventtype"))
                || !List.of(Long.toString(request.eventId())).equals(query.get("eventid"))
                || !List.of(Long.toString(request.gdacsEpisodeId())).equals(query.get("episodeid"))) {
            throw new RestClientException("GDACS geometry URL does not identify the requested cyclone episode");
        }
        return uri;
    }

    private boolean isGeometryEndpoint(URI uri) {
        String path = uri.getRawPath();
        boolean official = "https".equalsIgnoreCase(uri.getScheme()) && effectivePort(uri) == 443
                && ("www.gdacs.org".equalsIgnoreCase(uri.getHost()) || "gdacs.org".equalsIgnoreCase(uri.getHost()))
                && "/gdacsapi/api/polygons/getgeometry".equalsIgnoreCase(path);
        String configuredPath = baseUrl.getRawPath().replaceFirst("/+$", "");
        return official || (uri.getScheme().equalsIgnoreCase(baseUrl.getScheme())
                && uri.getHost().equalsIgnoreCase(baseUrl.getHost())
                && effectivePort(uri) == effectivePort(baseUrl)
                && (configuredPath + "/api/polygons/getgeometry").equalsIgnoreCase(path));
    }

    private int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    GdacsResponse fetchRecentCyclones() {
        String body = restClient.get()
                .uri(builder -> builder.path("/api/Events/geteventlist/events4app").build())
                .retrieve()
                .body(String.class);
        return readCyclones(body);
    }

    Optional<GdacsFeature> fetchLatestCyclone(long eventId) {
        var response = restClient.get()
                .uri(builder -> builder.path("/api/Events/geteventdata")
                        .queryParam("eventtype", "TC")
                        .queryParam("eventid", eventId)
                        .build())
                .retrieve()
                .onStatus(status -> status.value() == 404, (request, result) -> {})
                .toEntity(String.class);
        if (response.getStatusCode().equals(HttpStatus.NOT_FOUND)
                || response.getStatusCode().equals(HttpStatus.NO_CONTENT)) {
            return Optional.empty();
        }

        String body = response.getBody();
        if (body == null || body.isBlank()) {
            throw new RestClientException("GDACS did not return the requested cyclone detail");
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            var properties = node.path("properties");
            if ("Feature".equals(node.path("type").asString())
                    && "TC".equals(properties.path("eventtype").asString())
                    && properties.path("eventid").isIntegralNumber()
                    && properties.path("eventid").asLong() == eventId
                    && properties.path("episodeid").isIntegralNumber()) {
                return Optional.of(readFeature(node));
            }
        } catch (JacksonException ex) {
            throw new RestClientException("GDACS returned invalid cyclone detail data", ex);
        }
        throw new RestClientException("GDACS did not return the requested cyclone detail");
    }

    SearchPage searchCyclones(LocalDate fromDate, LocalDate toDate, int pageNumber, int pageSize) {
        Objects.requireNonNull(fromDate, "fromDate");
        Objects.requireNonNull(toDate, "toDate");
        if (fromDate.isAfter(toDate)) {
            throw new IllegalArgumentException("fromDate must be on or before toDate");
        }
        if (pageNumber < 1) {
            throw new IllegalArgumentException("pageNumber must be at least 1");
        }
        if (pageSize < 1 || pageSize > MAX_SEARCH_PAGE_SIZE) {
            throw new IllegalArgumentException("pageSize must be between 1 and " + MAX_SEARCH_PAGE_SIZE);
        }

        var response = restClient.get()
                .uri(builder -> builder.path("/api/Events/geteventlist/SEARCH")
                        .queryParam("eventlist", "TC")
                        .queryParam("fromdate", fromDate)
                        .queryParam("todate", toDate)
                        .queryParam("pagenumber", pageNumber)
                        .queryParam("pagesize", pageSize)
                        .build())
                .retrieve()
                .toEntity(String.class);

        if (response.getStatusCode().equals(HttpStatus.NO_CONTENT)) {
            return new SearchPage(List.of(), 0);
        }
        var features = readCollectionFeatures(response.getBody());
        List<Long> eventIds = new ArrayList<>();
        for (JsonNode feature : features) {
            var properties = feature.path("properties");
            var eventType = properties.path("eventtype");
            if (!eventType.isString() || eventType.asString().isBlank()) {
                throw new RestClientException("GDACS search result is missing its event type");
            }
            if ("TC".equals(eventType.asString())) {
                var eventId = properties.path("eventid");
                if (!eventId.isIntegralNumber() || !eventId.canConvertToLong()) {
                    throw new RestClientException("GDACS search result is missing a valid cyclone event ID");
                }
                eventIds.add(eventId.asLong());
            }
        }
        return new SearchPage(List.copyOf(eventIds), features.size());
    }

    private JsonNode readCollectionFeatures(String body) {
        if (body == null || body.isBlank()) {
            throw new RestClientException("GDACS returned a blank response");
        }

        try {
            var root = objectMapper.readTree(body);
            var features = root.path("features");
            if (!"FeatureCollection".equals(root.path("type").asString()) || !features.isArray()) {
                throw new RestClientException("GDACS response is missing a GeoJSON FeatureCollection");
            }
            return features;
        } catch (JacksonException ex) {
            throw new RestClientException("GDACS returned invalid cyclone discovery data", ex);
        }
    }

    private GdacsResponse readCyclones(String body) {
        var features = readCollectionFeatures(body);
        List<GdacsFeature> cyclones = new ArrayList<>();
        int rejectedFeatureCount = 0;
        for (JsonNode node : features) {
            JsonNode properties = node.path("properties");
            JsonNode eventType = properties.path("eventtype");
            if (!eventType.isString() || eventType.asString().isBlank()) {
                rejectedFeatureCount++;
                continue;
            }
            if (!"TC".equals(eventType.asString())) {
                continue;
            }

            JsonNode eventId = properties.path("eventid");
            JsonNode episodeId = properties.path("episodeid");
            if (!eventId.isIntegralNumber() || !episodeId.isIntegralNumber()) {
                rejectedFeatureCount++;
                continue;
            }

            try {
                cyclones.add(readFeature(node));
            } catch (JacksonException ex) {
                rejectedFeatureCount++;
            }
        }
        return new GdacsResponse(List.copyOf(cyclones), features.size(), rejectedFeatureCount);
    }

    private GdacsFeature readFeature(JsonNode node) {
        GdacsFeature feature = objectMapper.treeToValue(node, GdacsFeature.class);
        return new GdacsFeature(feature.properties(), feature.geometry(), node.toString());
    }

    record SearchPage(List<Long> eventIds, int upstreamFeatureCount) {}
}
