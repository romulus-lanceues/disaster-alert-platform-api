package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayInputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.*;
import static dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentClient.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class PagasaDocumentClientTest {

    private static final URI URL = URI.create("https://pubfiles.pagasa.dost.gov.ph/tamss/weather/tcadvisory.pdf");
    private static final Publication ADVISORY = new Publication(Product.ADVISORY, URL);
    private static final byte[] PDF = "%PDF-1.7\nexample".getBytes(StandardCharsets.US_ASCII);
    private static final String MODIFIED = "Mon, 09 Nov 2026 02:46:15 GMT";

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final RestClient http = builder.build();
    private final PagasaDocumentClient client = new PagasaDocumentClient(http, Optional.empty());

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void versionLookupFailureSkipsTheRequestAndAllowsRetry(CapturedOutput output) {
        var firstLookup = new AtomicBoolean(true);
        var conditional = new PagasaDocumentClient(http, Optional.of(url -> {
            if (firstLookup.getAndSet(false)) {
                throw new CannotCreateTransactionException("private database details");
            }
            return Optional.empty();
        }));
        server.expect(requestTo(URL)).andRespond(withSuccess(PDF, MediaType.APPLICATION_PDF));

        assertThat(conditional.download(ADVISORY)).isNull();
        assertThat(conditional.download(ADVISORY).bytes()).isEqualTo(PDF);
        server.verify();
        assertThat(output.getAll()).contains("ADVISORY version lookup failed")
                .doesNotContain("private database details");
    }

    @Test
    void publicationTriggersDownloadAndOnlySuccessfulResponsesReachTheNextStage() {
        server.expect(requestTo(URL)).andRespond(withException(new SocketTimeoutException()));
        server.expect(requestTo(URL)).andExpect(headerDoesNotExist(HttpHeaders.IF_NONE_MATCH))
                .andExpect(headerDoesNotExist(HttpHeaders.IF_MODIFIED_SINCE))
                .andRespond(withSuccess(PDF, MediaType.APPLICATION_PDF).header(HttpHeaders.ETAG, "\"v1\""));
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean("pagasaRestClient", RestClient.class, () -> http);
            context.register(PagasaDocumentClient.class);
            context.registerBean(Receiver.class);
            context.refresh();
            Receiver receiver = context.getBean(Receiver.class);

            context.publishEvent(ADVISORY);
            assertThat(receiver.received).isNull();
            context.publishEvent(ADVISORY);

            server.verify();
            assertThat(receiver.received.publication()).isEqualTo(ADVISORY);
            assertThat(receiver.received.bytes()).isEqualTo(PDF);
            assertThat(receiver.received.validators().etag()).isEqualTo("\"v1\"");
        }
    }

    static class Receiver {
        Downloaded received;

        @EventListener
        void receive(Downloaded document) {
            received = document;
        }
    }

    @Test
    void usesStoredEtagAndSkipsUnchangedBodyThenAcceptsNewVersionAtSameUrl() {
        var conditional = new PagasaDocumentClient(http, Optional.of(url -> {
            assertThat(url).isEqualTo(URL);
            return Optional.of(new Validators("\"old\"", MODIFIED));
        }));
        server.expect(requestTo(URL)).andExpect(header(HttpHeaders.IF_NONE_MATCH, "\"old\""))
                .andRespond(withStatus(HttpStatus.NOT_MODIFIED));
        server.expect(requestTo(URL)).andExpect(header(HttpHeaders.IF_NONE_MATCH, "\"old\""))
                .andRespond(withSuccess(PDF, MediaType.APPLICATION_PDF).header(HttpHeaders.ETAG, "\"new\""));

        assertThat(conditional.download(ADVISORY)).isNull();
        assertThat(conditional.download(ADVISORY).validators().etag()).isEqualTo("\"new\"");
        server.verify();
    }

    @Test
    void usesLastModifiedWhenThereIsNoEtag() {
        var conditional = new PagasaDocumentClient(http, Optional.of(url -> Optional.of(new Validators(null, MODIFIED))));
        server.expect(requestTo(URL)).andExpect(header(HttpHeaders.IF_MODIFIED_SINCE, MODIFIED))
                .andRespond(withStatus(HttpStatus.NOT_MODIFIED));

        assertThat(conditional.download(ADVISORY)).isNull();
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://pubfiles.pagasa.dost.gov.ph/a.pdf", "https://pubfiles.pagasa.dost.gov.ph.example/a.pdf",
            "https://user@pubfiles.pagasa.dost.gov.ph/a.pdf", "https://pubfiles.pagasa.dost.gov.ph:8443/a.pdf",
            "https://pubfiles.pagasa.dost.gov.ph/a.html", "/relative.pdf"})
    void rejectsUnapprovedUrlsBeforeAnyRequest(String url) {
        assertThat(client.download(new Publication(Product.BULLETIN, URI.create(url)))).isNull();
        server.verify();
    }

    @Test
    void rejectsRedirectsFailuresPartialResponsesAndHtmlDisguisedAsPdf() {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.FOUND).location(URI.create("https://example.org/")));
        server.expect(requestTo(URL)).andRespond(withServerError());
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.PARTIAL_CONTENT).body(PDF));
        server.expect(requestTo(URL)).andRespond(withSuccess("<html>Unavailable</html>", MediaType.APPLICATION_PDF));

        for (int i = 0; i < 4; i++) {
            assertThat(client.download(ADVISORY)).isNull();
        }
        server.verify();
    }

    @Test
    void enforcesLimitWhileStreamingWithoutContentLength() {
        byte[] bytes = new byte[MAX_DOCUMENT_BYTES + 2];
        System.arraycopy(PDF, 0, bytes, 0, PDF.length);
        var body = new ByteArrayInputStream(bytes) {
            boolean closed;

            @Override
            public void close() {
                closed = true;
            }
        };
        server.expect(requestTo(URL)).andRespond(request -> new MockClientHttpResponse(body, HttpStatus.OK) {
            @Override
            public void close() {
                // JdkClientHttpResponse drains any open stream before releasing it.
                if (!body.closed) {
                    body.readAllBytes();
                }
                super.close();
            }
        });

        assertThat(client.download(ADVISORY)).isNull();
        assertThat(body.available()).isOne();
        server.verify();
    }

    @Test
    void rejectsOversizedDeclaredLengthBeforeReading() {
        var body = new ByteArrayInputStream(PDF);
        server.expect(requestTo(URL)).andRespond(request -> {
            var response = new MockClientHttpResponse(body, HttpStatus.OK);
            response.getHeaders().setContentLength(MAX_DOCUMENT_BYTES + 1);
            return response;
        });

        assertThat(client.download(ADVISORY)).isNull();
        assertThat(body.available()).isEqualTo(PDF.length);
        server.verify();
    }
}
