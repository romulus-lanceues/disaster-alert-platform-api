package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public class PagasaBulletinParser {

    private static final ZoneId MANILA = ZoneId.of("Asia/Manila");
    private static final DateTimeFormatter ISSUE_TIME = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("h:mm a, d MMMM uuuu")
            .toFormatter(Locale.ENGLISH)
            .withResolverStyle(ResolverStyle.STRICT);

    private static final Pattern HEADING = Pattern.compile(
            "(?im)^\\h*TROPICAL CYCLONE BULLETIN (?:NR|NO)\\.?\\h+(\\d+)\\h*\\R"
                    + "\\h*(?:Tropical Depression|(?:Severe )?Tropical Storm|(?:Super )?Typhoon)\\h+"
                    + "([^()\\r\\n]+?)(?:\\h*\\(([^()\\r\\n]+)\\))?\\h*\\R"
                    + "\\h*Issued at\\h+([^\\r\\n]+)");
    private static final Pattern SIGNAL_SECTION = Pattern.compile(
            "(?ims)^\\h*TROPICAL CYCLONE WIND SIGNALS\\h+\\(TCWS\\)\\h+IN EFFECT\\h*\\R"
                    + "(.*?)^\\h*OTHER HAZARDS AFFECTING LAND AREAS\\h*$");
    private static final Pattern NO_SIGNALS = Pattern.compile(
            "(?i)^No Wind Signal is currently hoisted\\.?$");
    private static final Pattern ROW_START = Pattern.compile("(?m)^\\h*(\\d+)\\h*$");
    private static final Pattern ROW_AREAS = Pattern.compile(
            "(?is)^Wind threat:\\s*(?:Strong|(?:Gale|Storm|(?:Super\\h+)?Typhoon)[-\\h]+force)\\s+winds\\s+"
                    + "(.+?)\\s+Warning lead time:\\s*\\d+\\s+hours?\\b");
    private static final Pattern EMPTY_AREA_CELL = Pattern.compile("(?<!\\S)[-\\u2013\\u2014](?!\\S)");

    public Bulletin parse(byte[] document) throws IOException {
        String text;
        try (var pdf = Loader.loadPDF(document)) {
            text = new PDFTextStripper().getText(pdf);
        }

        var heading = HEADING.matcher(text);
        if (!heading.find()) {
            throw new IOException("Could not read the PAGASA bulletin heading");
        }

        int number;
        Instant issuedAt;
        try {
            number = Integer.parseInt(heading.group(1));
            issuedAt = LocalDateTime.parse(normalizeSpaces(heading.group(4)), ISSUE_TIME)
                    .atZone(MANILA)
                    .toInstant();
        } catch (NumberFormatException | DateTimeParseException ex) {
            throw new IOException("Invalid PAGASA bulletin number or issue time", ex);
        }

        var section = SIGNAL_SECTION.matcher(text);
        if (!section.find(heading.end())) {
            throw new IOException("Could not read the PAGASA wind signal section");
        }

        String internationalName = heading.group(3);
        return new Bulletin(number, normalizeSpaces(heading.group(2)),
                internationalName == null ? null : normalizeSpaces(internationalName),
                issuedAt, readWindSignals(section.group(1).strip()));
    }

    private static List<WindSignal> readWindSignals(String section) throws IOException {
        var rows = ROW_START.matcher(section);
        boolean hasRow = rows.find();
        // A no-signal table can end on the previous page, before the repeated bulletin header.
        if (!hasRow && NO_SIGNALS.matcher(section.lines().findFirst().orElse("").strip()).matches()) {
            return List.of();
        }
        if (!hasRow) {
            throw new IOException("PAGASA wind signal section has no recognized rows");
        }

        List<WindSignal> signals = new ArrayList<>();
        while (hasRow) {
            String levelText = rows.group(1);
            if (levelText.length() != 1 || levelText.charAt(0) < '1' || levelText.charAt(0) > '5') {
                throw new IOException("Invalid PAGASA wind signal level");
            }
            int level = levelText.charAt(0) - '0';
            if (signals.stream().anyMatch(signal -> signal.level() == level)) {
                throw new IOException("Duplicate PAGASA wind signal level");
            }

            int contentStart = rows.end();
            hasRow = rows.find();
            int contentEnd = hasRow ? rows.start() : section.length();
            var areas = ROW_AREAS.matcher(section.substring(contentStart, contentEnd).strip());
            if (!areas.find()) {
                throw new IOException("Could not read affected areas for PAGASA wind signal " + level);
            }

            String affectedAreas = normalizeSpaces(EMPTY_AREA_CELL.matcher(areas.group(1)).replaceAll(""));
            if (affectedAreas.isEmpty()) {
                throw new IOException("Missing affected areas for PAGASA wind signal " + level);
            }
            signals.add(new WindSignal(level, affectedAreas));
        }
        return signals;
    }

    private static String normalizeSpaces(String text) {
        return text.replaceAll("[\\s\\p{Z}]+", " ").strip();
    }

    public record Bulletin(
            int number, String stormName, String internationalName, Instant issuedAt, List<WindSignal> windSignals) {

        public Bulletin {
            windSignals = List.copyOf(windSignals);
        }
    }

    public record WindSignal(int level, String affectedAreas) {
    }
}
