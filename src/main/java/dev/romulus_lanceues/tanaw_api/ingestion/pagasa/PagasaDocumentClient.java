package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Publication;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

@Component
@Slf4j
class PagasaDocumentClient {

    static final int MAX_DOCUMENT_BYTES = 8 * 1024 * 1024;

    private final RestClient client;
    private final StoredVersions versions;

    PagasaDocumentClient(@Qualifier("pagasaRestClient") RestClient client, Optional<StoredVersions> versions) {
        this.client = client;
        this.versions = versions.orElse(url -> Optional.empty());
    }

    static boolean approved(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme())
                && "pubfiles.pagasa.dost.gov.ph".equalsIgnoreCase(uri.getHost())
                && uri.getRawUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443)
                && uri.getRawFragment() == null
                && uri.getPath().endsWith(".pdf");
    }

    // Spring publishes a non-null return value as the next synchronous event.
    @EventListener
    Downloaded download(Publication publication) {
        URI url = publication.url();
        if (!approved(url)) {
            log.warn("Rejected unapproved PAGASA {} document URL", publication.product());
            return null;
        }
        Optional<Validators> stored;
        try {
            stored = versions.findByUrl(url);
        } catch (DataAccessException | TransactionException ex) {
            log.warn("PAGASA {} version lookup failed ({}). Will retry next poll.",
                    publication.product(), ex.getClass().getSimpleName());
            return null;
        }

        try {
            var request = client.get().uri(url);
            stored.ifPresent(version -> request.headers(version::apply));
            return request.exchange((httpRequest, response) -> {
                var status = response.getStatusCode();
                if (status.equals(HttpStatus.NOT_MODIFIED) && stored.filter(Validators::available).isPresent()) {
                    log.debug("PAGASA {} document unchanged", publication.product());
                    return null;
                }
                return readDocument(publication, response);
            });
        } catch (RestClientException | IllegalArgumentException ex) {
            log.warn("PAGASA {} download failed ({}). Will retry next poll.",
                    publication.product(), ex.getClass().getSimpleName());
            return null;
        }
    }

    private Downloaded readDocument(Publication publication, ClientHttpResponse response) throws IOException {
        // Close early on rejection so JdkClientHttpResponse cannot drain an oversized stream.
        try (var body = response.getBody()) {
            if (!response.getStatusCode().equals(HttpStatus.OK)) {
                log.warn("PAGASA {} download returned HTTP {}", publication.product(), response.getStatusCode().value());
                return null;
            }
            HttpHeaders headers = response.getHeaders();
            long length = headers.getContentLength();
            if (length > MAX_DOCUMENT_BYTES) {
                log.warn("PAGASA {} document exceeds size limit", publication.product());
                return null;
            }
            byte[] bytes = body.readNBytes(MAX_DOCUMENT_BYTES + 1);
            if (bytes.length > MAX_DOCUMENT_BYTES || (length >= 0 && bytes.length != length)) {
                log.warn("PAGASA {} document exceeds size limit or is incomplete", publication.product());
                return null;
            }
            if (bytes.length < 5 || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) {
                log.warn("PAGASA {} response lacks a PDF header", publication.product());
                return null;
            }
            return new Downloaded(publication, bytes,
                    new Validators(headers.getETag(), headers.getFirst(HttpHeaders.LAST_MODIFIED)));
        }
    }

    // Only committed issuances can supply validators. A download alone must never suppress a retry.
    interface StoredVersions {
        Optional<Validators> findByUrl(URI url);
    }

    record Validators(String etag, String lastModified) {
        boolean available() {
            return etag != null || lastModified != null;
        }

        void apply(HttpHeaders headers) {
            if (etag != null) {
                headers.setIfNoneMatch(etag);
            } else if (lastModified != null) {
                headers.set(HttpHeaders.IF_MODIFIED_SINCE, lastModified);
            }
        }
    }

    record Downloaded(Publication publication, byte[] bytes, Validators validators) {}
}
