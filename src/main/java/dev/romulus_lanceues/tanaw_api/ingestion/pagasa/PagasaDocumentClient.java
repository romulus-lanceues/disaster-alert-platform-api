package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Publication;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaIssuanceService.Poll;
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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
@Slf4j
class PagasaDocumentClient {

    static final int MAX_DOCUMENT_BYTES = 8 * 1024 * 1024;

    private final RestClient client;
    private final PagasaIssuanceService versions;

    PagasaDocumentClient(@Qualifier("pagasaRestClient") RestClient client, PagasaIssuanceService versions) {
        this.client = client;
        this.versions = versions;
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
        try {
            return fetch(publication, versions.beginPoll(url));
        } catch (DataAccessException | TransactionException ex) {
            log.warn("PAGASA {} version tracking failed ({}). Will retry next poll.",
                    publication.product(), ex.getClass().getSimpleName());
            return null;
        }
    }

    // Review requires the original bytes, even when the server would return 304.
    Optional<byte[]> retrieveForReview(PagasaIssuanceService.ReviewSource source) {
        if (!approved(source.publication().url())) {
            return Optional.empty();
        }
        var document = fetch(source.publication(), new Poll(0, null, new Validators(null, null)));
        if (document == null || !PagasaDocumentProcessor.sha256(document.bytes()).equals(source.sha256())) {
            return Optional.empty();
        }
        return Optional.of(document.bytes());
    }

    private Downloaded fetch(Publication publication, Poll poll) {
        try {
            var request = client.get().uri(publication.url());
            request.headers(poll.validators()::apply);
            return request.exchange((httpRequest, response) -> {
                var status = response.getStatusCode();
                if (status.equals(HttpStatus.NOT_MODIFIED) && poll.validators().available()) {
                    versions.confirmUnchanged(publication, poll);
                    log.debug("PAGASA {} document unchanged", publication.product());
                    return null;
                }
                return readDocument(publication, response, poll.observation());
            });
        } catch (RestClientException | IllegalArgumentException ex) {
            log.warn("PAGASA {} download failed ({}). Will retry next poll.",
                    publication.product(), ex.getClass().getSimpleName());
            return null;
        }
    }

    private Downloaded readDocument(Publication publication, ClientHttpResponse response, long observation)
            throws IOException {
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
            var validators = new Validators(singleHeader(headers, HttpHeaders.ETAG),
                    singleHeader(headers, HttpHeaders.LAST_MODIFIED));
            return new Downloaded(publication, bytes, validators, observation);
        }
    }

    private static String singleHeader(HttpHeaders headers, String name) {
        var values = headers.get(name);
        return values != null && values.size() == 1 ? values.getFirst() : null;
    }

    record Validators(String etag, String lastModified) {
        // Only forward a single quoted entity tag. A bare wildcard would match every revision.
        private static final Pattern ENTITY_TAG = Pattern.compile("(?:W/)?\"[!#-~]*\"");
        private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter
                .ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
                .withResolverStyle(ResolverStyle.STRICT);

        // Validate both incoming headers and values loaded from earlier polls.
        Validators {
            if (etag != null && !ENTITY_TAG.matcher(etag).matches()) {
                etag = null;
            }
            if (lastModified != null) {
                try {
                    LocalDateTime.parse(lastModified, HTTP_DATE);
                } catch (DateTimeParseException ex) {
                    lastModified = null;
                }
            }
        }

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

    record Downloaded(Publication publication, byte[] bytes, Validators validators, long observation) {}
}
