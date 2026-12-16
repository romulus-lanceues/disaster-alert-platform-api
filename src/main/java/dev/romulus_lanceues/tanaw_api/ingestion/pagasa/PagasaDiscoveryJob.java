package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;

@Component
@Slf4j
class PagasaDiscoveryJob {

    private final RestClient client;
    private final ApplicationEventPublisher events;

    PagasaDiscoveryJob(@Qualifier("pagasaRestClient") RestClient client, ApplicationEventPublisher events) {
        this.client = client;
        this.events = events;
    }

    @Scheduled(fixedDelayString = "${pagasa.poll-interval:PT5M}", initialDelayString = "${pagasa.initial-delay:PT3M}")
    void discover() {
        for (Product product : Product.values()) {
            try {
                discover(product);
            } catch (RestClientException | IllegalArgumentException ex) {
                log.warn("PAGASA {} discovery failed ({}). Will retry next poll.", product, ex.getClass().getSimpleName());
            }
        }
    }

    private String fetchPage(URI page) {
        return client.get().uri(page).exchange((request, response) -> {
            try (var body = response.getBody()) {
                if (!response.getStatusCode().is2xxSuccessful()) {
                    throw new RestClientException("PAGASA page request failed");
                }
                int limit = 2 * 1024 * 1024;
                byte[] bytes = body.readNBytes(limit + 1);
                if (bytes.length > limit) {
                    throw new RestClientException("PAGASA page exceeds size limit");
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
        });
    }

    private void discover(Product product) {
        var content = Jsoup.parse(fetchPage(product.page), product.page.toString())
                .select(".tropical-cyclone-weather-bulletin-page .article-content");
        var links = switch (product) {
            case ADVISORY -> content.select("iframe[src]").eachAttr("abs:src");
            // The same tab also contains a nested archive of older PDFs.
            case BULLETIN -> content.select(".tab-pane[id^=tcwb-] > a[href]").eachAttr("abs:href");
        };
        var documents = new LinkedHashSet<URI>();
        for (String link : links) {
            try {
                URI url = URI.create(link.split("#", 2)[0]);
                if (PagasaDocumentClient.approved(url)) {
                    documents.add(url);
                }
            } catch (IllegalArgumentException ex) {
                log.warn("Skipping malformed PAGASA {} link", product);
            }
        }
        if (documents.isEmpty() && content.select("h3").stream()
                .noneMatch(heading -> heading.text().equalsIgnoreCase(product.inactiveMessage))) {
            log.warn("PAGASA {} unrecognized page. Will retry next poll.", product);
            return;
        }
        log.info("PAGASA {} discovery found {} current document(s)", product, documents.size());
        for (URI url : documents) {
            events.publishEvent(new Publication(product, url));
        }
    }

    enum Product {
        ADVISORY("/tropical-cyclone-advisory-iframe", "outside"),
        BULLETIN("/tropical-cyclone/severe-weather-bulletin", "within");

        private final URI page;

        private final String inactiveMessage;

        Product(String path, String location) {
            this.page = URI.create("https://www.pagasa.dost.gov.ph" + path);
            this.inactiveMessage = "No Active Tropical Cyclone " + location + " the Philippine Area of Responsibility";
        }
    }

    record Publication(Product product, URI url) {}
}
