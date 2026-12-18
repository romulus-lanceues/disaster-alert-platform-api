package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaBulletinParser.Bulletin;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Product;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Publication;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentClient.Validators;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentProcessor.Parsed;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.sql.Timestamp;
import java.util.Optional;

@Service
@RequiredArgsConstructor
class PagasaIssuanceService {

    private final JdbcTemplate jdbc;

    record Poll(long observation, Long issuanceId, Validators validators) {}

    // Reserve the order across replicas before HTTP, without holding a transaction during download.
    @Transactional
    public Poll beginPoll(URI url) {
        return jdbc.queryForObject("""
                SELECT request.observation, issuance_id, etag, last_modified
                FROM (SELECT nextval('pagasa_source_observation') AS observation) request
                LEFT JOIN (
                    SELECT issuance_id, etag, last_modified FROM pagasa_document_source
                    WHERE source_url = ? ORDER BY observation DESC LIMIT 1
                ) latest ON true
                """, (rs, row) -> new Poll(rs.getLong(1), rs.getObject(2, Long.class),
                new Validators(rs.getString(3), rs.getString(4))), url.toString());
    }

    // A 304 confirms the version used for this request, even if another download is still parsing.
    @Transactional
    public void confirmUnchanged(Publication publication, Poll poll) {
        recordSource(poll.issuanceId(), publication, poll.validators(), poll.observation());
    }

    record ReviewSource(Publication publication, String sha256) {}

    @Transactional(readOnly = true)
    public Optional<ReviewSource> findReviewSource(long issuanceId, URI url) {
        return jdbc.query("""
                SELECT i.product_type, i.sha256 FROM pagasa_issuance i
                JOIN pagasa_document_source s ON s.issuance_id = i.id
                WHERE i.id = ? AND s.source_url = ?
                """, (rs, row) -> new ReviewSource(new Publication(Product.valueOf(rs.getString(1)), url),
                rs.getString(2)), issuanceId, url.toString()).stream().findFirst();
    }

    @Transactional
    public boolean confirmExisting(Publication publication, String sha256, Validators validators, long observation) {
        var id = findId(publication, sha256);
        id.ifPresent(value -> recordSource(value, publication, validators, observation));
        return id.isPresent();
    }

    @Transactional
    public boolean store(Parsed parsed) {
        var issuance = parsed.issuance();
        var publication = parsed.publication();
        var inserted = jdbc.query("""
                INSERT INTO pagasa_issuance (product_type, local_name, international_name,
                    issue_number, issued_at, valid_until, statement, sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (product_type, sha256) DO NOTHING
                RETURNING id
                """, (rs, row) -> rs.getLong(1), publication.product().name(),
                issuance instanceof Bulletin bulletin ? bulletin.stormName() : null,
                issuance.internationalName(), issuance.number(), Timestamp.from(issuance.issuedAt()),
                issuance.validUntil() == null ? null : Timestamp.from(issuance.validUntil()),
                issuance instanceof PagasaPdfParser.Advisory advisory ? advisory.statement() : null,
                parsed.sha256());

        // Another poll may have committed during parsing. Read its ID in a fresh statement.
        if (inserted.isEmpty()) {
            confirmExisting(publication, parsed.sha256(), parsed.validators(), parsed.observation());
            return false;
        }
        long id = inserted.getFirst();
        if (issuance instanceof Bulletin bulletin) {
            for (var signal : bulletin.windSignals()) {
                jdbc.update("""
                        INSERT INTO pagasa_wind_signal (issuance_id, signal_level, affected_areas)
                        VALUES (?, ?, ?)
                        """, id, signal.level(), signal.affectedAreas());
            }
        }
        recordSource(id, publication, parsed.validators(), parsed.observation());
        return true;
    }

    private Optional<Long> findId(Publication publication, String sha256) {
        return jdbc.query("""
                SELECT id FROM pagasa_issuance WHERE product_type = ? AND sha256 = ?
                """, (rs, row) -> rs.getLong(1), publication.product().name(), sha256).stream().findFirst();
    }

    private void recordSource(long id, Publication publication, Validators validators, long observation) {
        jdbc.update("""
                INSERT INTO pagasa_document_source (issuance_id, source_url, etag, last_modified, observation)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (issuance_id, source_url) DO UPDATE
                SET etag = EXCLUDED.etag, last_modified = EXCLUDED.last_modified,
                    observation = EXCLUDED.observation
                WHERE pagasa_document_source.observation < EXCLUDED.observation
                """, id, publication.url().toString(), validators.etag(), validators.lastModified(), observation);
    }
}
