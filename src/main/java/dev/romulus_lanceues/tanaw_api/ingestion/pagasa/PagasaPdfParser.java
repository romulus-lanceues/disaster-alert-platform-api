package dev.romulus_lanceues.tanaw_api.ingestion.pagasa;

import dev.romulus_lanceues.tanaw_api.ingestion.pagasa.PagasaDiscoveryJob.Product;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.io.Writer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.regex.Pattern;

final class PagasaPdfParser {

    private static final ZoneId MANILA = ZoneId.of("Asia/Manila");
    private static final DateTimeFormatter ISSUE_TIME = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("h:mm a, d MMMM uuuu")
            .toFormatter(Locale.ENGLISH)
            .withResolverStyle(ResolverStyle.STRICT);

    private static final DateTimeFormatter CLOCK_TIME = new DateTimeFormatterBuilder()
            .parseCaseInsensitive().appendPattern("h:mm a").toFormatter(Locale.ENGLISH)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern VALIDITY = Pattern.compile(
            "(?im)^\\h*\\(?Valid for broadcast\\b([^\\r\\n]*)");
    private static final Pattern DEADLINE = Pattern.compile(
            "(?i)until the next (?:advisory|bulletin)(?: to be issued)? at (\\d{1,2}:\\d{2} [AP]M) (today|tomorrow)\\.?\\)?");

    private static final Pattern HEADING = Pattern.compile(
            "(?im)^\\h*TROPICAL CYCLONE (ADVISORY|BULLETIN) (?:NR|NO)\\.?\\h+(\\d+)\\h*\\R"
                    + "\\h*(?:Tropical Depression|(?:Severe )?Tropical Storm|(?:Super )?Typhoon)\\h+"
                    + "([^()\\r\\n]+?)(?:\\h*\\(([^()\\r\\n]+)\\))?\\h*\\R"
                    + "\\h*Issued at\\h+([^\\r\\n]+)");
    private static final Pattern STATEMENT = Pattern.compile(
            "(?ims)^\\h*Page 1 of \\d+\\h*\\R(.*?)^\\h*Location of Center\\b");
    private static final Pattern FORECAST = Pattern.compile(
            "(?im)^\\h*TRACK AND INTENSITY FORECAST\\h*$");

    static Issuance parse(byte[] bytes, Product expected) throws IOException {
        String text = extractText(bytes).strip();
        var heading = HEADING.matcher(text);
        if (!heading.lookingAt()) {
            throw new IOException("Unrecognized PAGASA heading");
        }
        Product product = Product.valueOf(heading.group(1).toUpperCase(Locale.ROOT));
        if (product != expected) {
            throw new IOException("PAGASA heading disagrees with the source page");
        }
        int number;
        Instant issuedAt;
        try {
            number = Integer.parseInt(heading.group(2));
            issuedAt = LocalDateTime.parse(normalize(heading.group(5)), ISSUE_TIME).atZone(MANILA).toInstant();
        } catch (NumberFormatException | DateTimeParseException ex) {
            throw new IOException("Invalid PAGASA issuance number or time", ex);
        }
        String name = normalize(heading.group(3));
        String alias = heading.group(4) == null ? null : normalize(heading.group(4));
        if (number < 1 || name.isEmpty()) {
            throw new IOException("Missing storm name or invalid issuance number");
        }

        // PAGASA repeats the same heading on subsequent pages.
        String firstHeading = normalize(heading.group());
        String body = text.substring(heading.end());
        while (heading.find()) {
            if (!firstHeading.equals(normalize(heading.group()))) {
                throw new IOException("Conflicting PAGASA issuance headings");
            }
        }
        Instant validUntil = validUntil(body, issuedAt);
        return switch (product) {
            case BULLETIN -> new PagasaBulletinParser.Bulletin(number, name, alias, issuedAt, validUntil,
                    PagasaBulletinParser.signalsFrom(body));
            case ADVISORY -> new Advisory(number, alias == null ? name : alias, issuedAt, validUntil, statement(body));
        };
    }

    private static Instant validUntil(String body, Instant issuedAt) throws IOException {
        var lines = VALIDITY.matcher(body);
        Instant result = null;
        while (lines.find()) {
            var deadline = DEADLINE.matcher(normalize(lines.group(1)));
            if (!deadline.matches()) {
                throw new IOException("Unrecognized PAGASA validity");
            }
            var date = issuedAt.atZone(MANILA).toLocalDate();
            if (deadline.group(2).equalsIgnoreCase("tomorrow")) {
                date = date.plusDays(1);
            }
            try {
                var time = LocalTime.parse(deadline.group(1), CLOCK_TIME);
                Instant expiry = date.atTime(time).atZone(MANILA).toInstant();
                if (!expiry.isAfter(issuedAt) || (result != null && !result.equals(expiry))) {
                    throw new IOException("Inconsistent PAGASA validity");
                }
                result = expiry;
            } catch (DateTimeParseException ex) {
                throw new IOException("Invalid PAGASA validity time", ex);
            }
        }
        return result;
    }

    private static String statement(String body) throws IOException {
        var statement = STATEMENT.matcher(body);
        if (!statement.find() || statement.group(1).isBlank() || !FORECAST.matcher(body).find(statement.end())) {
            throw new IOException("Incomplete PAGASA advisory");
        }
        return normalize(statement.group(1));
    }

    private static String normalize(String text) {
        return text.replaceAll("[\\s\\p{Z}]+", " ").strip();
    }

    private static String extractText(byte[] bytes) throws IOException {
        if (bytes.length > PagasaDocumentClient.MAX_DOCUMENT_BYTES) {
            throw new IOException("PAGASA PDF exceeds the download limit");
        }
        try (var pdf = Loader.loadPDF(bytes)) {
            if (pdf.isEncrypted() || pdf.getNumberOfPages() > 16) {
                throw new IOException("Unsupported PAGASA PDF");
            }
            var output = new LimitedText();
            new PDFTextStripper().writeText(pdf, output);
            return output.text.toString();
        }
    }

    // Compressed PDFs can expand well beyond their wire size. Bound retained text during extraction.
    private static final class LimitedText extends Writer {
        private final StringBuilder text = new StringBuilder();

        @Override
        public void write(char[] buffer, int offset, int length) throws IOException {
            if (length > 256 * 1024 - text.length()) {
                throw new IOException("PAGASA PDF text exceeds the extraction limit");
            }
            text.append(buffer, offset, length);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }

    sealed interface Issuance permits Advisory, PagasaBulletinParser.Bulletin {
        int number();
        String internationalName();
        Instant issuedAt();
        Instant validUntil();
    }

    record Advisory(int number, String internationalName, Instant issuedAt, Instant validUntil, String statement) implements Issuance {}
}
