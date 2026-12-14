package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/typhoons/gdacs")
@RequiredArgsConstructor
public class GdacsEpisodeGeometryController {

    private final GdacsEpisodeGeometryService geometryService;

    @Operation(summary = "Get the recorded tracks for a GDACS cyclone episode",
            description = "Observed and forecast tracks follow GDACS feature labels. The verification flag indicates "
                    + "whether a timed bulletin forecast was verified and saved with the geometry. "
                    + "Geometry freshness is relative to the latest observation of the requested episode and source.")
    @GetMapping("/{eventId}/episodes/{episodeId}/geometry")
    public GdacsEpisodeGeometryResponse getGeometry(@PathVariable @Positive long eventId,
                                                    @PathVariable @Positive long episodeId,
                                                    @RequestParam("source") @NotBlank String upstreamSource) {
        return geometryService.getGeometry(eventId, episodeId, upstreamSource);
    }
}
