package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Product;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Publication;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentClient.Downloaded;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentClient.Validators;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentProcessor.Parsed;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessResourceFailureException;

import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaBulletinParserTest.pdf;
import static dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Product.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class PagasaDocumentProcessorTest {

    // Shortened first-page layout of PAGASA's Cempaka advisory (TCA%234.pdf).
    static final String CEMPAKA = """
            TROPICAL CYCLONE ADVISORY NR. 4
            Typhoon CEMPAKA
            Issued at 11:00 PM, 08 November 2026
            Valid for broadcast until the next advisory at 11:00 AM tomorrow.
            Page 1 of 2

            TYPHOON CEMPAKA MAINTAINS ITS STRENGTH AS IT
            CONTINUES TO MOVE WEST NORTHWESTWARD.
            Location of Center (10:00 PM)
            TRACK AND INTENSITY FORECAST
            12-Hour Forecast
            """;
    static final String SAMUEL = """
            TROPICAL CYCLONE BULLETIN NR. 1
            Typhoon SAMUEL (CEMPAKA)
            Issued at 11:00 AM, 09 November 2026
            TROPICAL CYCLONE WIND SIGNALS (TCWS) IN EFFECT
            No Wind Signal is currently hoisted
            OTHER HAZARDS AFFECTING LAND AREAS
            """;

    private final PagasaIssuanceService service = mock(PagasaIssuanceService.class);
    private final PagasaDocumentProcessor processor = new PagasaDocumentProcessor(service);

    PagasaDocumentProcessorTest() {
        given(service.store(any())).willReturn(true);
    }

    private AnnotationConfigApplicationContext context() {
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(PagasaIssuanceService.class, () -> service);
        context.register(PagasaDocumentProcessor.class, Receiver.class);
        context.refresh();
        return context;
    }

    @Test
    void publishesStructuredAdvisoryWithSourceMetadataAndOriginalByteFingerprint() throws Exception {
        var document = download(ADVISORY, pdf(CEMPAKA));
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(document.bytes()));
        try (var context = context()) {
            var results = context.getBean(Receiver.class).results;
            context.publishEvent(download(ADVISORY, new byte[]{1, 2, 3}));
            context.publishEvent(document);

            var advisory = new PagasaPdfParser.Advisory(4, "CEMPAKA", Instant.parse("2026-11-08T15:00:00Z"),
                    Instant.parse("2026-11-09T03:00:00Z"),
                    "TYPHOON CEMPAKA MAINTAINS ITS STRENGTH AS IT CONTINUES TO MOVE WEST NORTHWESTWARD.");
            assertThat(results).containsExactly(new Parsed(document.publication(), document.validators(),
                    expected, advisory, document.observation()));
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void fingerprintFailureSkipsOnlyThatPublicationAndAllowsRetry(CapturedOutput output) throws IOException {
        var advisory = download(ADVISORY, pdf(CEMPAKA));
        var bulletin = download(BULLETIN, pdf(SAMUEL));
        given(service.confirmExisting(any(), any(), any(), anyLong()))
                .willThrow(new DataAccessResourceFailureException("private database details")).willReturn(false);
        try (var context = context()) {
            var results = context.getBean(Receiver.class).results;

            context.publishEvent(advisory);
            assertThat(results).isEmpty();
            context.publishEvent(bulletin);
            context.publishEvent(advisory);

            assertThat(results).extracting(Parsed::publication)
                    .containsExactly(bulletin.publication(), advisory.publication());
            assertThat(output.getAll()).contains("ADVISORY fingerprint lookup failed")
                    .doesNotContain("private database details");
        }
    }

    @Test
    void checksCommittedProductAndFingerprintBeforeParsingAndRetriesUntilCommitted() throws IOException {
        var document = download(BULLETIN, pdf(SAMUEL));
        var parsed = processor.process(document);
        assertThat(parsed.issuance()).isEqualTo(new PagasaBulletinParser.Bulletin(
                1, "SAMUEL", "CEMPAKA", Instant.parse("2026-11-09T03:00:00Z"), null, List.of()));
        assertThat(processor.process(document)).isEqualTo(parsed);

        given(service.confirmExisting(document.publication(), parsed.sha256(),
                document.validators(), document.observation())).willReturn(true);
        assertThat(processor.process(document)).isNull();
        var changed = download(BULLETIN, pdf(SAMUEL.replace("NR. 1", "NR. 2")));
        assertThat(processor.process(changed).issuance().number()).isEqualTo(2);
    }

    @Test
    void rejectsUnknownIncompleteMismatchedAndConflictingProducts() throws IOException {
        assertThat(processor.process(download(ADVISORY, pdf("WEATHER REPORT")))).isNull();
        assertThat(processor.process(download(ADVISORY, pdf(CEMPAKA.replace("TRACK AND INTENSITY FORECAST", ""))))).isNull();
        assertThat(processor.process(download(ADVISORY, pdf(SAMUEL)))).isNull();
        assertThat(processor.process(download(BULLETIN, pdf(CEMPAKA)))).isNull();
        assertThat(processor.process(download(ADVISORY, pdf(CEMPAKA, SAMUEL)))).isNull();
    }

    @Test
    void rejectsExpiredValidityAtIssueTime() throws IOException {
        assertThat(processor.process(download(ADVISORY, pdf(CEMPAKA.replace("tomorrow", "today"))))).isNull();
    }

    @Test
    void rejectsExcessivePageCounts() throws IOException {
        assertThat(processor.process(download(ADVISORY, pdf(java.util.Collections.nCopies(17, CEMPAKA)
                .toArray(String[]::new))))).isNull();
    }

    static final String NO_SIGNAL = "No Wind Signal is currently hoisted";
    static final String LEVEL_ONE = """
            1
            Wind threat: Strong winds
            Isabela - -
            Warning lead time: 36 hours
            """;

    static List<String> ambiguousTables() {
        String brokenRow = "2 Wind threat - Gale-force winds\nBatanes - -\nWarning lead time: 24 hours\n";
        return List.of(
                NO_SIGNAL + "\n" + LEVEL_ONE,
                LEVEL_ONE + NO_SIGNAL,
                NO_SIGNAL + "\n" + brokenRow,
                NO_SIGNAL + "\n" + brokenRow.replace("threat -", "threat :"),
                brokenRow + LEVEL_ONE,
                LEVEL_ONE + brokenRow,
                LEVEL_ONE + "Wind threat: Strong winds",
                "Unreadable row\n" + LEVEL_ONE,
                LEVEL_ONE + "Warning lead time: 24 hours",
                LEVEL_ONE + "OTHER HAZARDS AFFECTING LAND AREAS\n"
                        + "TROPICAL CYCLONE WIND SIGNALS (TCWS) IN EFFECT\n" + NO_SIGNAL);
    }

    @ParameterizedTest
    @MethodSource("ambiguousTables")
    void publishesNothingForContradictoryOrPartiallyParsedSignals(String table) throws IOException {
        try (var context = context()) {
            context.publishEvent(download(BULLETIN, pdf(SAMUEL.replace(NO_SIGNAL, table))));
            assertThat(context.getBean(Receiver.class).results).isEmpty();
        }
    }

    private static Downloaded download(Product product, byte[] bytes) {
        var publication = new Publication(product, URI.create("https://pubfiles.pagasa.dost.gov.ph/current.pdf"));
        return new Downloaded(publication, bytes, new Validators("\"v1\"", null), 1);
    }

    static class Receiver {
        final List<Parsed> results = new ArrayList<>();

        @EventListener
        void receive(Parsed parsed) {
            results.add(parsed);
        }
    }
}
