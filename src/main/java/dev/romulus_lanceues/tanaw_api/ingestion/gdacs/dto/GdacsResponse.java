package dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto;

import java.util.List;

public record GdacsResponse(List<GdacsFeature> features, int upstreamFeatureCount, int rejectedFeatureCount) {}
