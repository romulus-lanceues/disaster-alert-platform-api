package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import org.junit.jupiter.api.Test;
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

    private void page(String url, String fixture) {
        server.expect(requestTo(url)).andRespond(withSuccess(
                new ClassPathResource("pagasa/" + fixture + ".html"), MediaType.TEXT_HTML));
    }
}
