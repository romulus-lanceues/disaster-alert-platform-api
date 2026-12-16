package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Product;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Publication;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentClient.Downloaded;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentClient.Validators;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;

@Component
@Slf4j
class PagasaDocumentProcessor {

    private final StoredFingerprints fingerprints;

    PagasaDocumentProcessor(Optional<StoredFingerprints> fingerprints) {
        this.fingerprints = fingerprints.orElse((product, sha256) -> false);
    }

    // Keep only one PDFBox parse in flight per application instance.
    @EventListener
    synchronized Parsed process(Downloaded document) {
        Product product = document.publication().product();
        String fingerprint = sha256(document.bytes());
        try {
            if (fingerprints.exists(product, fingerprint)) {
                return null;
            }
        } catch (DataAccessException | TransactionException ex) {
            log.warn("PAGASA {} fingerprint lookup failed ({}). Will retry next poll.",
                    product, ex.getClass().getSimpleName());
            return null;
        }

        try {
            var issuance = PagasaPdfParser.parse(document.bytes(), product);
            return new Parsed(document.publication(), document.validators(), fingerprint, issuance);
        } catch (IOException | RuntimeException ex) {
            log.warn("PAGASA {} parsing failed ({}). Will retry next poll.", product, ex.getClass().getSimpleName());
            return null;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    // The persistence layer must only report fingerprints from committed issuances.
    interface StoredFingerprints {
        boolean exists(Product product, String sha256);
    }

    record Parsed(Publication publication, Validators validators, String sha256, PagasaPdfParser.Issuance issuance) {}
}
