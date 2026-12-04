package dev.romulus_lanceues.tanaw_api.disaster;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "typhoon_episode")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TyphoonEpisode {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "disaster_event_id", nullable = false)
    private Typhoon typhoon;

    @Column(name = "gdacs_episode_id", nullable = false)
    private Long gdacsEpisodeId;

    @Column(name = "upstream_source", nullable = false, columnDefinition = "TEXT")
    private String upstreamSource;

    @Column(name = "source_event_name", columnDefinition = "TEXT")
    private String sourceEventName;

    @Column(name = "source_from_at")
    private Instant sourceFromAt;

    @Column(name = "source_to_at")
    private Instant sourceToAt;

    @Column(name = "source_modified_at")
    private Instant sourceModifiedAt;

    @Column(name = "geometry_url", columnDefinition = "TEXT")
    private String geometryUrl;

    @Column(name = "geometry_fetch_pending", nullable = false)
    private boolean geometryFetchPending;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "raw_payload", nullable = false, columnDefinition = "JSONB")
    private JsonNode rawPayload;
}
