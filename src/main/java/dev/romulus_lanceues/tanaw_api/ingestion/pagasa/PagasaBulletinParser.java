package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public class PagasaBulletinParser {

    private static final Pattern SIGNAL_HEADING = Pattern.compile(
            "(?im)^\\h*TROPICAL CYCLONE WIND SIGNALS\\h+\\(TCWS\\)\\h+IN EFFECT\\h*$");
    private static final Pattern NEXT_HEADING = Pattern.compile(
            "(?im)^\\h*OTHER HAZARDS AFFECTING LAND AREAS\\h*$");
    private static final Pattern COLUMN_LABELS = Pattern.compile("(?i)TCWS No\\.? Luzon Visayas Mindanao");
    private static final Pattern NO_SIGNALS = Pattern.compile(
            "(?i)\\bNo\\s+Wind\\s+Signal\\s+is\\s+currently\\s+hoisted\\b\\.?");
    private static final Pattern ROW_START = Pattern.compile("(?im)^\\h*(\\d+)\\h*(?=$|Wind\\b)");
    private static final Pattern THREAT = Pattern.compile("(?i)\\bWind\\s+threat\\b");
    private static final Pattern LEAD_TIME = Pattern.compile("(?i)\\bWarning\\s+lead\\s+time\\b");
    private static final Pattern ROW_AREAS = Pattern.compile(
            "(?is)^Wind\\h+threat\\h*:\\s*(?:Strong|(?:Gale|Storm|(?:Super\\h+)?Typhoon)[-\\h]+force)\\s+winds\\s+"
                    + "(.+?)\\s+Warning\\h+lead\\h+time\\h*:\\s*\\d+\\s+hours?\\b");
    private static final Pattern EMPTY_AREA_CELL = Pattern.compile("(?<!\\S)[-\\u2013\\u2014](?!\\S)");

    public Bulletin parse(byte[] document) throws IOException {
        return (Bulletin) PagasaPdfParser.parse(document, PagasaDiscoveryJob.Product.BULLETIN);
    }

    static List<WindSignal> signalsFrom(String text) throws IOException {
        var heading = SIGNAL_HEADING.matcher(text);
        if (!heading.find()) {
            throw new IOException("Could not read the PAGASA wind signal section");
        }
        int start = heading.end();
        var next = NEXT_HEADING.matcher(text);
        if (heading.find() || !next.find(start)) {
            throw new IOException("Duplicate or incomplete PAGASA wind signal section");
        }
        return readWindSignals(text.substring(start, next.start()).strip());
    }

    private static List<WindSignal> readWindSignals(String section) throws IOException {
        var rows = ROW_START.matcher(section);
        boolean hasRow = rows.find();
        var notice = NO_SIGNALS.matcher(section);
        if (notice.find()) {
            // SAMUEL No. 1 repeats the bulletin header between the notice and the next section.
            int end = notice.end();
            if (notice.start() != 0 || notice.find() || hasRow || THREAT.matcher(section).find()
                    || LEAD_TIME.matcher(section).find()) {
                throw new IOException("Conflicting PAGASA wind signal notice");
            }
            String remainder = section.substring(end).strip();
            if (!remainder.isEmpty() && !remainder.startsWith("TROPICAL CYCLONE BULLETIN ")) {
                throw new IOException("Unexpected content after PAGASA wind signal notice");
            }
            return List.of();
        }
        if (!hasRow) {
            throw new IOException("PAGASA wind signal section has no recognized rows");
        }
        String prefix = normalizeSpaces(section.substring(0, rows.start()));
        if (!prefix.isEmpty() && !COLUMN_LABELS.matcher(prefix).matches()) {
            throw new IOException("Unrecognized content before the first PAGASA wind signal");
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
            String row = section.substring(contentStart, contentEnd).strip();
            // A second threat or lead time indicates a row whose level was not recognized.
            if (THREAT.matcher(row).results().limit(2).count() != 1
                    || LEAD_TIME.matcher(row).results().limit(2).count() != 1) {
                throw new IOException("Incomplete or merged PAGASA wind signal rows");
            }
            var areas = ROW_AREAS.matcher(row);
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
            int number, String stormName, String internationalName, Instant issuedAt,
            Instant validUntil, List<WindSignal> windSignals)
            implements PagasaPdfParser.Issuance {

        public Bulletin {
            windSignals = List.copyOf(windSignals);
        }
    }

    public record WindSignal(int level, String affectedAreas) {
    }
}
