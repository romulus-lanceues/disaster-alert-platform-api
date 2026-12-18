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

@Component
@Slf4j
class PagasaDocumentProcessor {

    private final PagasaIssuanceService service;

    PagasaDocumentProcessor(PagasaIssuanceService service) {
        this.service = service;
    }

    // Keep only one PDFBox parse in flight per application instance.
    @EventListener
    synchronized Parsed process(Downloaded document) {
        Product product = document.publication().product();
        String fingerprint = sha256(document.bytes());
        try {
            if (service.confirmExisting(document.publication(), fingerprint,
                    document.validators(), document.observation())) {
                return null;
            }
        } catch (DataAccessException | TransactionException ex) {
            log.warn("PAGASA {} fingerprint lookup failed ({}). Will retry next poll.",
                    product, ex.getClass().getSimpleName());
            return null;
        }

        PagasaPdfParser.Issuance issuance;
        try {
            issuance = PagasaPdfParser.parse(document.bytes(), product);
        } catch (IOException | RuntimeException ex) {
            log.warn("PAGASA {} parsing failed ({}). Will retry next poll.", product, ex.getClass().getSimpleName());
            return null;
        }

        var parsed = new Parsed(document.publication(), document.validators(), fingerprint, issuance, document.observation());
        try {
            return service.store(parsed) ? parsed : null;
        } catch (DataAccessException | TransactionException ex) {
            log.warn("PAGASA {} storage failed ({}). Will retry next poll.", product, ex.getClass().getSimpleName());
            return null;
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    record Parsed(Publication publication, Validators validators, String sha256,
                  PagasaPdfParser.Issuance issuance, long observation) {}
}
