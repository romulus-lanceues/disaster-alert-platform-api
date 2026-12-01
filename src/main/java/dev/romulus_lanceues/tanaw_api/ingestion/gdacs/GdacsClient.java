package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsFeature;
import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsResponse;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Component
@EnableConfigurationProperties(GdacsProperties.class)
class GdacsClient {

    private static final int MAX_SEARCH_PAGE_SIZE = 100;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    GdacsClient(ObjectMapper objectMapper, GdacsProperties properties) {
        this.objectMapper = objectMapper;

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());

        this.restClient = RestClient.builder()
                .baseUrl(properties.baseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    GdacsResponse fetchRecentCyclones() {
        String body = restClient.get()
                .uri(builder -> builder.path("/api/Events/geteventlist/events4app").build())
                .retrieve()
                .body(String.class);
        return readCyclones(body);
    }

    GdacsResponse searchCyclones(LocalDate fromDate, LocalDate toDate, int pageNumber, int pageSize) {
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
            return new GdacsResponse(List.of(), 0, 0);
        }
        return readCyclones(response.getBody());
    }

    private GdacsResponse readCyclones(String body) {
        if (body == null || body.isBlank()) {
            throw new RestClientException("GDACS returned a blank response");
        }

        try {
            return parseCyclones(body);
        } catch (JacksonException ex) {
            throw new RestClientException("GDACS returned invalid cyclone discovery data", ex);
        }
    }

    private GdacsResponse parseCyclones(String body) {
        JsonNode root = objectMapper.readTree(body);
        JsonNode features = root.path("features");
        if (!"FeatureCollection".equals(root.path("type").asString()) || !features.isArray()) {
            throw new RestClientException("GDACS response is missing a GeoJSON FeatureCollection");
        }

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
                GdacsFeature feature = objectMapper.treeToValue(node, GdacsFeature.class);
                cyclones.add(new GdacsFeature(feature.properties(), feature.geometry(), node.toString()));
            } catch (JacksonException ex) {
                rejectedFeatureCount++;
            }
        }
        return new GdacsResponse(List.copyOf(cyclones), features.size(), rejectedFeatureCount);
    }
}
