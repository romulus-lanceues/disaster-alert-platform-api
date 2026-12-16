package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

@Component
@Slf4j
class PagasaDiscoveryJob {

    private final RestClient client;
    private final ApplicationEventPublisher events;

    @Autowired
    PagasaDiscoveryJob(ApplicationEventPublisher events) {
        this(createClient(), events);
    }

    private static RestClient createClient() {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(20));
        return RestClient.builder().requestFactory(factory).build();
    }

    PagasaDiscoveryJob(RestClient client, ApplicationEventPublisher events) {
        this.client = client;
        this.events = events;
    }

    @Scheduled(fixedDelayString = "${pagasa.poll-interval:PT5M}", initialDelayString = "${pagasa.initial-delay:PT3M}")
    void discover() {
        for (Product product : Product.values()) {
            try {
                var documents = currentDocuments(product);
                log.info("PAGASA {} discovery found {} current document(s)", product, documents.size());
                for (URI url : documents) {
                    events.publishEvent(new Publication(product, url));
                }
            } catch (RestClientException | IllegalArgumentException ex) {
                log.warn("PAGASA {} discovery failed ({}). Will retry next poll.", product, ex.getClass().getSimpleName());
            }
        }
    }

    private List<URI> currentDocuments(Product product) {
        String html = client.get().uri(product.page).exchange((request, response) -> {
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new RestClientException("PAGASA page request failed");
            }
            int limit = 2 * 1024 * 1024;
            byte[] bytes = response.getBody().readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new RestClientException("PAGASA page exceeds size limit");
            }
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        });
        var content = Jsoup.parse(html, product.page.toString())
                .select(".tropical-cyclone-weather-bulletin-page .article-content");
        var links = switch (product) {
            case ADVISORY -> content.select("iframe[src]").eachAttr("abs:src");
            // The same tab also contains a nested archive of older PDFs.
            case BULLETIN -> content.select(".tab-pane[id^=tcwb-] > a[href]").eachAttr("abs:href");
        };
        var documents = links.stream()
                .map(link -> URI.create(link.split("#", 2)[0]))
                .filter(uri -> "https".equalsIgnoreCase(uri.getScheme()))
                .filter(uri -> "pubfiles.pagasa.dost.gov.ph".equalsIgnoreCase(uri.getRawAuthority()))
                .filter(uri -> uri.getPath().endsWith(".pdf"))
                .distinct()
                .toList();
        if (documents.isEmpty() && content.select("h3").stream()
                .noneMatch(heading -> heading.text().equalsIgnoreCase(product.inactiveMessage))) {
            throw new RestClientException("Unrecognized PAGASA page");
        }
        return documents;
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
