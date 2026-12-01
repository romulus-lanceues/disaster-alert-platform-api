package dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record GdacsFeature(GdacsFeatureProperties properties, Geometry geometry, @JsonIgnore String rawPayload) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Geometry(String type, List<Double> coordinates) {}
}
