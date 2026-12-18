package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import dev.romulus_lanceues.tanaw_api.config.JpaAuditingTestConfig;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Publication;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentClient.Downloaded;
import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentClient.Validators;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaBulletinParserTest.pdf;
import static dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Product.*;
import static dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDocumentProcessorTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingTestConfig.class, PagasaDocumentProcessor.class, PagasaIssuanceService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class PagasaPersistenceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("postgis/postgis:18-3.6").asCompatibleSubstituteFor("postgres"));

    private static final URI CURRENT = URI.create("https://pubfiles.pagasa.dost.gov.ph/current.pdf");
    private static final URI ARCHIVE = CURRENT.resolve("archive.pdf");
    private static final Publication BULLETIN_URL = new Publication(BULLETIN, CURRENT);
    private static final Validators FIRST = new Validators("\"one\"", "Mon, 09 Nov 2026 02:46:15 GMT");
    private static final Validators SECOND = new Validators("\"two\"", null);

    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEventPublisher events;
    @Autowired PagasaIssuanceService service;

    private Downloaded downloaded(Publication publication, byte[] bytes, Validators validators) {
        return new Downloaded(publication, bytes, validators, service.beginPoll(publication.url()).observation());
    }

    @BeforeEach
    void clearIssuances() {
        jdbc.execute("TRUNCATE pagasa_document_source, pagasa_wind_signal, pagasa_issuance");
    }

    @Test
    void storesAdvisoryOnceAcrossPollsAndUrls() throws Exception {
        byte[] bytes = pdf(CEMPAKA);
        var current = downloaded(new Publication(ADVISORY, CURRENT), bytes, FIRST);
        events.publishEvent(current);
        events.publishEvent(current);
        events.publishEvent(downloaded(new Publication(ADVISORY, ARCHIVE), bytes, SECOND));

        var row = jdbc.queryForMap("SELECT * FROM pagasa_issuance");
        assertThat(row).containsEntry("publisher", "PAGASA").containsEntry("product_type", "ADVISORY")
                .containsEntry("international_name", "CEMPAKA").containsEntry("issue_number", 4)
                .containsEntry("issued_at", Timestamp.from(Instant.parse("2026-11-08T15:00:00Z")))
                .containsEntry("valid_until", Timestamp.from(Instant.parse("2026-11-09T03:00:00Z")));
        assertThat(row.get("statement").toString()).startsWith("TYPHOON CEMPAKA");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_document_source", Integer.class)).isEqualTo(2);
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(FIRST);
        assertThat(service.beginPoll(ARCHIVE).validators()).isEqualTo(SECOND);
    }

    @Test
    void preservesCorrectionsAndRestoresValidatorsWhenAUrlReverts() throws Exception {
        var original = downloaded(BULLETIN_URL, pdf(SAMUEL), FIRST);
        String correction = SAMUEL.replace("TROPICAL CYCLONE WIND", """
                Valid for broadcast until the next bulletin at 5:00 PM today.
                TROPICAL CYCLONE WIND""").replace(NO_SIGNAL, """
                2 Wind threat: Gale-force winds
                Batanes - -
                Warning lead time: 24 hours
                """ + LEVEL_ONE);
        events.publishEvent(original);
        events.publishEvent(downloaded(BULLETIN_URL, pdf(correction), SECOND));
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(SECOND);
        assertThat(jdbc.queryForList("""
                SELECT review_status FROM pagasa_issuance WHERE local_name = 'SAMUEL'
                AND international_name = 'CEMPAKA' AND issue_number = 1
                """, String.class)).containsExactly("PENDING", "PENDING");
        assertThat(jdbc.queryForList("""
                SELECT affected_areas FROM pagasa_wind_signal JOIN pagasa_issuance i ON issuance_id = i.id
                WHERE valid_until = '2026-11-09T09:00Z' ORDER BY signal_level
                """, String.class)).containsExactly("Isabela", "Batanes");

        events.publishEvent(downloaded(BULLETIN_URL, original.bytes(), FIRST));
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(FIRST);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_document_source", Integer.class)).isEqualTo(2);
    }

    @Test
    void sourceFailureRollsBackAllRowsAndLeavesPreviousValidatorsForRetry() throws Exception {
        events.publishEvent(downloaded(BULLETIN_URL, pdf(SAMUEL), FIRST));
        byte[] changed = pdf(SAMUEL.replace(NO_SIGNAL, LEVEL_ONE));
        // Force a failure at the final write, after inserting the issuance and signals.
        jdbc.execute("ALTER TABLE pagasa_document_source ADD CONSTRAINT test_fail_write CHECK (false) NOT VALID");
        try {
            events.publishEvent(downloaded(BULLETIN_URL, changed, SECOND));
        } finally {
            jdbc.execute("ALTER TABLE pagasa_document_source DROP CONSTRAINT test_fail_write");
        }
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(FIRST);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_issuance", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_wind_signal", Integer.class)).isZero();

        events.publishEvent(downloaded(BULLETIN_URL, changed, SECOND));
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(SECOND);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_wind_signal", Integer.class)).isOne();
    }

    @Test
    void reviewRequiresExactBytesAndNeverChangesTheStoredSource() throws Exception {
        var bytes = pdf(SAMUEL);
        events.publishEvent(downloaded(BULLETIN_URL, bytes, FIRST));
        long id = jdbc.queryForObject("SELECT id FROM pagasa_issuance", Long.class);
        var source = service.findReviewSource(id, CURRENT).orElseThrow();
        assertThat(service.findReviewSource(id, ARCHIVE)).isEmpty();

        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var client = new PagasaDocumentClient(builder.build(), service);
        server.expect(requestTo(CURRENT)).andRespond(withResourceNotFound());
        server.expect(requestTo(CURRENT)).andRespond(withSuccess(pdf(SAMUEL.replace("NR. 1", "NR. 2")),
                MediaType.APPLICATION_PDF));
        server.expect(requestTo(CURRENT)).andExpect(headerDoesNotExist(HttpHeaders.IF_NONE_MATCH))
                .andRespond(withSuccess(bytes, MediaType.APPLICATION_PDF));

        assertThat(client.retrieveForReview(source)).isEmpty();
        assertThat(client.retrieveForReview(source)).isEmpty();
        assertThat(client.retrieveForReview(source).orElseThrow()).isEqualTo(bytes);
        server.verify();
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(FIRST);
        assertThat(jdbc.queryForObject("SELECT review_status FROM pagasa_issuance", String.class)).isEqualTo("PENDING");
    }

    @Test
    void competingInsertsHaveOneWinnerAndBothSources() throws Exception {
        var bytes = pdf(SAMUEL.replace(NO_SIGNAL, LEVEL_ONE));
        var issuance = PagasaPdfParser.parse(bytes, BULLETIN);
        var hash = PagasaDocumentProcessor.sha256(bytes);
        var first = new PagasaDocumentProcessor.Parsed(BULLETIN_URL, FIRST, hash, issuance, 1);
        var second = new PagasaDocumentProcessor.Parsed(new Publication(BULLETIN, ARCHIVE), SECOND, hash, issuance, 2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> service.store(first));
            var b = workers.submit(() -> service.store(second));
            assertThat(a.get(10, TimeUnit.SECONDS)).isNotEqualTo(b.get(10, TimeUnit.SECONDS));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_issuance", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_wind_signal", Integer.class)).isOne();
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(FIRST);
        assertThat(service.beginPoll(ARCHIVE).validators()).isEqualTo(SECOND);
    }

    @Test
    void invalidHeadersCannotHideTheNextRevision() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var client = new PagasaDocumentClient(builder.build(), service);
        server.expect(requestTo(CURRENT)).andRespond(withSuccess(pdf(SAMUEL), MediaType.APPLICATION_PDF)
                .header(HttpHeaders.ETAG, "*").header(HttpHeaders.LAST_MODIFIED, "not a date"));
        server.expect(requestTo(CURRENT)).andExpect(headerDoesNotExist(HttpHeaders.IF_NONE_MATCH))
                .andExpect(headerDoesNotExist(HttpHeaders.IF_MODIFIED_SINCE))
                .andRespond(withSuccess(pdf(SAMUEL.replace(NO_SIGNAL, LEVEL_ONE)), MediaType.APPLICATION_PDF)
                        .header(HttpHeaders.ETAG, SECOND.etag()));

        events.publishEvent(client.download(BULLETIN_URL));
        events.publishEvent(client.download(BULLETIN_URL));
        server.verify();
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(SECOND);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_issuance", Integer.class)).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateProcessingCannotReplaceNewerValidators(boolean identical) throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var client = new PagasaDocumentClient(builder.build(), service);
        var original = pdf(SAMUEL);
        var latest = identical ? original : pdf(SAMUEL.replace(NO_SIGNAL, LEVEL_ONE));
        server.expect(requestTo(CURRENT)).andRespond(withSuccess(original, MediaType.APPLICATION_PDF)
                .header(HttpHeaders.ETAG, FIRST.etag()));
        server.expect(requestTo(CURRENT)).andRespond(withSuccess(latest, MediaType.APPLICATION_PDF)
                .header(HttpHeaders.ETAG, SECOND.etag()));

        var delayed = client.download(BULLETIN_URL);
        events.publishEvent(client.download(BULLETIN_URL));
        events.publishEvent(delayed);
        server.verify();
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(SECOND);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_issuance", Integer.class))
                .isEqualTo(identical ? 1 : 2);
    }

    @Test
    void unchangedResponseConfirmsTheVersionEvenWhenAnEarlierPollFinishesLate() throws Exception {
        events.publishEvent(downloaded(BULLETIN_URL, pdf(SAMUEL), FIRST));
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var client = new PagasaDocumentClient(builder.build(), service);
        server.expect(requestTo(CURRENT)).andRespond(withSuccess(pdf(SAMUEL.replace(NO_SIGNAL, LEVEL_ONE)),
                MediaType.APPLICATION_PDF).header(HttpHeaders.ETAG, SECOND.etag()));
        server.expect(requestTo(CURRENT)).andExpect(header(HttpHeaders.IF_NONE_MATCH, FIRST.etag()))
                .andRespond(withStatus(HttpStatus.NOT_MODIFIED));

        var delayed = client.download(BULLETIN_URL);
        assertThat(client.download(BULLETIN_URL)).isNull();
        events.publishEvent(delayed);
        server.verify();
        assertThat(service.beginPoll(CURRENT).validators()).isEqualTo(FIRST);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pagasa_issuance", Integer.class)).isEqualTo(2);
    }
}
