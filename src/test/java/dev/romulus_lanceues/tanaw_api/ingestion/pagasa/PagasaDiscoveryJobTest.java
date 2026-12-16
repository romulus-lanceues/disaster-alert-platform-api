package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Product.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class PagasaDiscoveryJobTest {

    private static final String ADVISORY_PAGE = "https://www.pagasa.dost.gov.ph/tropical-cyclone-advisory-iframe";
    private static final String BULLETIN_PAGE = "https://www.pagasa.dost.gov.ph/tropical-cyclone/severe-weather-bulletin";
    private static final String FILES = "https://pubfiles.pagasa.dost.gov.ph/tamss/weather/";

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final List<Object> events = new ArrayList<>();
    private final PagasaDiscoveryJob job = new PagasaDiscoveryJob(builder.build(), events::add);

    @Test
    void discoversEmbeddedAdvisoryAndCurrentBulletinWithoutViewerOptionsOrArchiveLinks() {
        page(ADVISORY_PAGE, "advisory-active");
        page(BULLETIN_PAGE, "bulletin-active");

        job.discover();

        server.verify();
        assertThat(events).containsExactly(
                new PagasaDiscoveryJob.Publication(ADVISORY, URI.create(FILES + "tcadvisory.pdf")),
                new PagasaDiscoveryJob.Publication(BULLETIN, URI.create(FILES + "bulletin_uwan.pdf")));
    }

    @Test
    void inactivePagesProduceNoPublications() {
        page(ADVISORY_PAGE, "advisory-inactive");
        page(BULLETIN_PAGE, "bulletin-inactive");

        job.discover();

        server.verify();
        assertThat(events).isEmpty();
    }

    @Test
    void stillChecksBulletinsWhenTheAdvisoryRequestFails() {
        server.expect(requestTo(ADVISORY_PAGE)).andRespond(withServerError());
        page(BULLETIN_PAGE, "bulletin-active");

        job.discover();

        server.verify();
        assertThat(events).containsExactly(
                new PagasaDiscoveryJob.Publication(BULLETIN, URI.create(FILES + "bulletin_uwan.pdf")));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void distinguishesUnexpectedMarkupFromInactivityWithAnArchive(CapturedOutput output) {
        server.expect(requestTo(ADVISORY_PAGE)).andRespond(withSuccess("<html>Maintenance</html>", MediaType.TEXT_HTML));
        server.expect(requestTo(BULLETIN_PAGE)).andRespond(withSuccess("""
                <div class="tropical-cyclone-weather-bulletin-page"><div class="article-content">
                  <h3>No Active Tropical Cyclone within the Philippine Area of Responsibility</h3>
                  <div>Archive <a href="https://pubfiles.pagasa.dost.gov.ph/old.pdf">Old</a></div>
                </div></div>
                """, MediaType.TEXT_HTML));

        job.discover();

        server.verify();
        assertThat(events).isEmpty();
        assertThat(output.getAll()).contains("ADVISORY unrecognized page", "BULLETIN discovery found 0");
    }

    @Test
    void oneMalformedLinkDoesNotHideAnotherStorm() {
        page(ADVISORY_PAGE, "advisory-inactive");
        server.expect(requestTo(BULLETIN_PAGE)).andRespond(withSuccess("""
                <div class="tropical-cyclone-weather-bulletin-page"><div class="article-content">
                  <div class="tab-pane" id="tcwb-1"><a href="https://pubfiles.pagasa.dost.gov.ph/bad%zz.pdf"></a></div>
                  <div class="tab-pane" id="tcwb-2"><a href="https://pubfiles.pagasa.dost.gov.ph/current.pdf"></a></div>
                </div></div>
                """, MediaType.TEXT_HTML));

        job.discover();

        server.verify();
        assertThat(events).containsExactly(new PagasaDiscoveryJob.Publication(BULLETIN,
                URI.create("https://pubfiles.pagasa.dost.gov.ph/current.pdf")));
    }

    private void page(String url, String fixture) {
        server.expect(requestTo(url)).andRespond(withSuccess(
                new ClassPathResource("pagasa/" + fixture + ".html"), MediaType.TEXT_HTML));
    }
}
