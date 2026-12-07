package dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.LocalDateTime;

@JsonIgnoreProperties(ignoreUnknown = true)
public record GdacsFeatureProperties(
        @JsonProperty("eventtype") String eventType,
        @JsonProperty("eventid") Long eventId,
        @JsonProperty("episodeid") Long episodeId,
        @JsonProperty("eventname") String eventName,
        String source,
        @JsonProperty("fromdate") LocalDateTime fromDate,
        @JsonProperty("todate") LocalDateTime toDate,
        @JsonProperty("datemodified") LocalDateTime dateModified,
        @JsonProperty("alertlevel") String alertLevel,
        @JsonProperty("episodealertlevel") String episodeAlertLevel,
        @JsonProperty("iscurrent") Boolean current,
        Url url
) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Url(String geometry) {}
}
