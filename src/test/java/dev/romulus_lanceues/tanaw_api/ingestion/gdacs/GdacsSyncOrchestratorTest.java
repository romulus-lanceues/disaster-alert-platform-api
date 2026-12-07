package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import dev.romulus_lanceues.tanaw_api.ingestion.gdacs.dto.GdacsResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;

class GdacsSyncOrchestratorTest {

    @Test
    void schedulesFirstPollAfterThreeMinutesAndLaterPollsAfterFifteenMinutes() throws IOException {
        var client = mock(GdacsClient.class);
        var properties = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"));

        try (var context = new AnnotationConfigApplicationContext()) {
            properties.forEach(context.getEnvironment().getPropertySources()::addLast);
            context.registerBean(GdacsClient.class, () -> client);
            context.registerBean(GdacsCyclonePersistence.class, () -> mock(GdacsCyclonePersistence.class));
            context.registerBean(GdacsCatchUp.class, () -> mock(GdacsCatchUp.class));
            context.register(SchedulingConfig.class, GdacsSyncOrchestrator.class);
            context.refresh();

            var scheduler = context.getBean(ScheduledAnnotationBeanPostProcessor.class);
            assertThat(scheduler.getScheduledTasks()).singleElement().satisfies(task ->
                    assertThat(task.getTask()).isInstanceOfSatisfying(FixedDelayTask.class, fixedDelay -> {
                        assertThat(fixedDelay.getIntervalDuration()).isEqualTo(Duration.ofMinutes(15));
                        assertThat(fixedDelay.getInitialDelayDuration()).isEqualTo(Duration.ofMinutes(3));
                    }));
            then(client).shouldHaveNoInteractions();
        }
    }

    @Test
    void fetchesRecentCyclonesAgainOnTheNextPollAfterFailure() {
        var client = mock(GdacsClient.class);
        given(client.fetchRecentCyclones())
                .willThrow(new ResourceAccessException("Read timed out"))
                .willReturn(new GdacsResponse(List.of(), 0, 0));
        var orchestrator = new GdacsSyncOrchestrator(client, mock(GdacsCyclonePersistence.class),
                mock(GdacsCatchUp.class));

        orchestrator.sync();
        then(client).should().fetchRecentCyclones();

        orchestrator.sync();
        then(client).should(times(2)).fetchRecentCyclones();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class SchedulingConfig {}
}
