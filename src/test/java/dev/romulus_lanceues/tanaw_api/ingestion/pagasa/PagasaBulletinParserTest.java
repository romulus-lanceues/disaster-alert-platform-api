package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PagasaBulletinParserTest {

    private static final String HEADING = """
            TROPICAL CYCLONE BULLETIN NR. 9
            Super Typhoon SAMPLE (EXAMPLE)
            Issued at 11:00 AM, 22 October 2026
            """;

    private final PagasaBulletinParser parser = new PagasaBulletinParser();

    @Test
    void readsDifferentSignalLevelsAndPreservesTheScopeOfNamedAreas() throws IOException {
        var bulletin = parser.parse(pdf(HEADING, """
                TROPICAL CYCLONE WIND SIGNALS (TCWS) IN EFFECT
                TCWS No. Luzon Visayas Mindanao
                2
                Wind threat:
                Gale-force winds
                Batanes - -
                Warning lead time: 24 hours
                Range of wind speeds: 62 to 88 km/h
                Potential impacts of winds: Moderate
                1
                Wind threat:
                Strong winds
                The eastern portion of Isabela (Maconacon,
                Divilacan, Palanan) - -
                Warning lead time: 36 hours
                Range of wind speeds: 39 to 61 km/h
                Potential impacts of winds: Minor
                OTHER HAZARDS AFFECTING LAND AREAS
                Wind Signal No. 3 could be raised later.
                """));

        assertThat(bulletin.number()).isEqualTo(9);
        assertThat(bulletin.stormName()).isEqualTo("SAMPLE");
        assertThat(bulletin.internationalName()).isEqualTo("EXAMPLE");
        assertThat(bulletin.issuedAt()).isEqualTo(Instant.parse("2026-10-22T03:00:00Z"));
        assertThat(bulletin.windSignals()).containsExactly(
                new PagasaBulletinParser.WindSignal(2, "Batanes"),
                new PagasaBulletinParser.WindSignal(1, "The eastern portion of Isabela (Maconacon, Divilacan, Palanan)"));
    }

    @Test
    void returnsNoSignalsWhenTheBulletinExplicitlySaysSo() throws IOException {
        var bulletin = parser.parse(pdf(HEADING, """
                TROPICAL CYCLONE WIND SIGNALS (TCWS) IN EFFECT
                No Wind Signal is currently hoisted
                OTHER HAZARDS AFFECTING LAND AREAS
                """));

        assertThat(bulletin.windSignals()).isEmpty();
    }

    @Test
    void rejectsUnrecognizedOrIncompleteSignalSections() throws IOException {
        byte[] missingSection = pdf(HEADING, "TRACK AND INTENSITY FORECAST");
        byte[] incompleteRow = pdf(HEADING, """
                TROPICAL CYCLONE WIND SIGNALS (TCWS) IN EFFECT
                TCWS No. Luzon Visayas Mindanao
                2
                Wind threat:
                Gale-force winds
                Batanes - -
                OTHER HAZARDS AFFECTING LAND AREAS
                """);

        assertThatThrownBy(() -> parser.parse(missingSection)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> parser.parse(incompleteRow)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> parser.parse(new byte[]{1, 2, 3})).isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Wind threat:", "Wind threat :"})
    void doesNotSilentlyDropASignalWhenItsDescriptionStartsOnTheSameLine(String label) throws IOException {
        var bulletin = parser.parse(pdf(HEADING, """
                TROPICAL CYCLONE WIND SIGNALS (TCWS) IN EFFECT
                2 %s Gale-force winds
                Batanes - -
                Warning lead time: 24 hours
                1
                Wind threat: Strong winds
                Isabela - -
                Warning lead time: 36 hours
                OTHER HAZARDS AFFECTING LAND AREAS
                """.formatted(label)));

        assertThat(bulletin.windSignals()).containsExactly(
                new PagasaBulletinParser.WindSignal(2, "Batanes"),
                new PagasaBulletinParser.WindSignal(1, "Isabela"));
    }

    @Test
    void acceptsRepeatedPageHeadingAfterAnExplicitNoSignalNotice() throws IOException {
        var bulletin = parser.parse(pdf(HEADING + """
                TROPICAL CYCLONE WIND SIGNALS (TCWS) IN EFFECT
                No Wind Signal is currently hoisted
                """, HEADING + """
                Page 2 of 3
                OTHER HAZARDS AFFECTING LAND AREAS
                """));

        assertThat(bulletin.windSignals()).isEmpty();
    }

    @Test
    void rejectsAConflictingProductHeadingBeforeTheBulletin() throws IOException {
        byte[] mixed = pdf(HEADING.replace("BULLETIN", "ADVISORY"), HEADING, """
                TROPICAL CYCLONE WIND SIGNALS (TCWS) IN EFFECT
                No Wind Signal is currently hoisted
                OTHER HAZARDS AFFECTING LAND AREAS
                """);
        assertThatThrownBy(() -> parser.parse(mixed)).isInstanceOf(IOException.class);
    }

    static byte[] pdf(String... pages) throws IOException {
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (String text : pages) {
                var page = new PDPage();
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(font, 10);
                    content.setLeading(14);
                    content.newLineAtOffset(40, 730);
                    for (String line : text.lines().toList()) {
                        content.showText(line);
                        content.newLine();
                    }
                    content.endText();
                }
            }
            document.save(bytes);
            return bytes.toByteArray();
        }
    }
}
