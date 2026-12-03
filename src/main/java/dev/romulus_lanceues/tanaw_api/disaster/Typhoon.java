package dev.romulus_lanceues.tanaw_api.disaster;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Entity
@Table(name = "typhoon")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Typhoon {

    @Id
    @Column(name = "disaster_event_id")
    private UUID id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @MapsId
    @JoinColumn(name = "disaster_event_id")
    private DisasterEvent event;

    @Enumerated(EnumType.STRING)
    @Column(name = "disaster_type", nullable = false, length = 30, insertable = false, updatable = false)
    private DisasterType disasterType;
}
