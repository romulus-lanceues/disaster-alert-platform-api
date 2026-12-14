package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.MonthDay;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

final class GdacsBulletinForecast {

    private static final DateTimeFormatter BULLETIN_TIME = DateTimeFormatter
            .ofPattern("dd MMM uuuu HH:mm", Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);

    private static final DateTimeFormatter MARKER_TIME = DateTimeFormatter
            .ofPattern("dd/MM HH:mm 'UTC'", Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT).withZone(ZoneOffset.UTC);

    private GdacsBulletinForecast() {}

    static Optional<GdacsTimedForecast> parse(String html, URI sourceUrl, GdacsGeometryRequest request,
                                               GdacsEpisodeGeometry geometry) {
        var bulletin = Jsoup.parse(html);
        var form = bulletin.selectFirst("form#aspnetForm");
        var sources = bulletin.select(".sources_minitabs_multi_sel").eachText();
        if (form == null || form.attr("action").isBlank() || sources.isEmpty()
                || !sources.stream().allMatch(("GDACS " + request.upstreamSource())::equals)) {
            return Optional.empty();
        }
        try {
            var identity = UriComponentsBuilder.fromUri(sourceUrl.resolve(form.attr("action")))
                    .build().getQueryParams();
            String episodeId = Long.toString(request.gdacsEpisodeId());
            if (!List.of("TC").equals(identity.get("eventtype"))
                    || !List.of(Long.toString(request.eventId())).equals(identity.get("eventid"))
                    || !List.of(episodeId).equals(identity.get("episodeid"))
                    || !List.of(request.upstreamSource()).equals(identity.get("sourceid"))) {
                return Optional.empty();
            }

            var tables = bulletin.select("#bulletinTimeline > table");
            if (tables.size() != 1) {
                return Optional.empty();
            }
            var table = tables.first();
            var headers = table.select("tr.main_tit > th").eachText();
            if (headers.size() != 9 || !"Date (UTC)".equals(headers.get(2))
                    || !"Location (lat, lon)".equals(headers.get(7))) {
                return Optional.empty();
            }
            var rows = table.select("tr");
            var issueRows = rows.stream().filter(row -> row.hasClass("currenttrack")).toList();
            if (issueRows.size() != 1) {
                return Optional.empty();
            }

            int issueIndex = rows.indexOf(issueRows.getFirst());
            var issue = readPosition(rows.get(issueIndex), episodeId);
            List<GdacsTimedForecast.Position> track = new ArrayList<>();
            track.add(issue);
            for (Element row : rows.subList(issueIndex + 1, rows.size())) {
                track.add(readPosition(row, episodeId));
            }

            Set<Integer> legs = new TreeSet<>();
            for (var line : geometry.forecastTrack()) {
                var date = line.path("properties").path("polygondate").asString("");
                if (!issue.validAt().equals(LocalDateTime.parse(date).toInstant(ZoneOffset.UTC))
                        || !verifyLine(line.path("geometry").path("coordinates"), track, legs)) {
                    return Optional.empty();
                }
            }
            if (legs.isEmpty()) {
                return Optional.empty();
            }
            verifyMarkers(geometry, track, legs);
            return Optional.of(new GdacsTimedForecast(sourceUrl.toString(), request.eventId(), request.gdacsEpisodeId(),
                    request.upstreamSource(), issue.validAt(), track.subList(1, track.size()), issue, List.copyOf(legs)));
        } catch (IllegalArgumentException | DateTimeException ex) {
            return Optional.empty();
        }
    }

    private static GdacsTimedForecast.Position readPosition(Element row, String episodeId) {
        var cells = row.children();
        if (cells.size() != 9 || !episodeId.equals(cells.get(1).text())) {
            throw new IllegalArgumentException("GDACS bulletin row does not identify the requested episode");
        }
        var coordinates = cells.get(7).text().split(",", -1);
        if (coordinates.length != 2) {
            throw new IllegalArgumentException("GDACS bulletin row is missing its location");
        }
        return new GdacsTimedForecast.Position(Double.parseDouble(coordinates[1]), Double.parseDouble(coordinates[0]),
                LocalDateTime.parse(cells.get(2).text(), BULLETIN_TIME).toInstant(ZoneOffset.UTC));
    }

    // Episode 19 has a timed marker at +12 h but its first forecast line starts at +24 h.
    // Only interpolate between consecutive corroborated positions, never across missing rows.
    private static void verifyMarkers(GdacsEpisodeGeometry geometry, List<GdacsTimedForecast.Position> track,
                                      Set<Integer> legs) {
        var supported = new boolean[track.size()];
        var marker = new boolean[track.size()];
        for (int end : legs) {
            supported[end] = true;
            supported[end + 1] = true;
        }
        for (var feature : geometry.payload().path("features")) {
            var properties = feature.path("properties");
            if (!"PointRadii".equals(properties.path("featuretype").asString(""))) {
                continue;
            }
            var label = properties.path("polygonlabel").asString("");
            boolean matched = false;
            // Check the issue marker too. Only a line can establish the leg from issuance.
            for (int i = 0; i < track.size(); i++) {
                var position = track.get(i);
                if (!MARKER_TIME.format(position.validAt()).equals(label)) {
                    continue;
                }
                var box = feature.path("bbox");
                var date = LocalDateTime.parse(properties.path("polygondate").asString(""));
                if (!date.toInstant(ZoneOffset.UTC).equals(track.getFirst().validAt())
                        || !GdacsEpisodeGeometry.hasValidMarkerBounds(feature)
                        || !centerMatches(box.get(0), box.get(2), position.longitude())
                        || !centerMatches(box.get(1), box.get(3), position.latitude())) {
                    throw new IllegalArgumentException("Inconsistent GDACS position marker");
                }
                matched = true;
                marker[i] = true;
                supported[i] = true;
            }
            if (!matched && isForecastLabel(label, track.getFirst().validAt())) {
                throw new IllegalArgumentException("GDACS forecast marker missing from bulletin timeline");
            }
        }
        for (int i = 1; i < track.size() - 1; i++) {
            if (supported[i] && supported[i + 1] && (marker[i] || marker[i + 1])) {
                legs.add(i);
            }
        }
    }

    private static boolean isForecastLabel(String label, Instant issuedAt) {
        // Labels omit the year. Resolve only within the forecast window, including across New Year.
        var issue = issuedAt.atOffset(ZoneOffset.UTC);
        var last = issue.plus(GdacsTimedForecast.MAX_SPAN);
        var time = MARKER_TIME.parse(label);
        var day = MonthDay.from(time);
        var clock = LocalTime.from(time);
        int year = day.compareTo(MonthDay.from(issue)) < 0 ? issue.getYear() + 1 : issue.getYear();
        if (!day.isValidYear(year)) {
            return false;
        }
        var candidate = day.atYear(year).atTime(clock).atOffset(ZoneOffset.UTC);
        return candidate.isAfter(issue) && !candidate.isAfter(last);
    }

    private static boolean centerMatches(JsonNode min, JsonNode max, double expected) {
        return min.isNumber() && max.isNumber() && min.asDouble() <= max.asDouble()
                && Math.abs((min.asDouble() + max.asDouble()) / 2 - expected) < 0.000001;
    }

    private static boolean verifyLine(JsonNode coordinates, List<GdacsTimedForecast.Position> track,
                                      Set<Integer> legs) {
        int matchedStart = -1;
        // GDACS can split the line and return the pieces out of order. Each piece must follow consecutive rows.
        for (int start = 0; start <= track.size() - coordinates.size(); start++) {
            int index = 0;
            while (index < coordinates.size()) {
                var coordinate = coordinates.get(index);
                var position = track.get(start + index);
                if (coordinate.get(0).asDouble() != position.longitude()
                        || coordinate.get(1).asDouble() != position.latitude()) {
                    break;
                }
                index++;
            }
            if (index == coordinates.size()) {
                if (matchedStart >= 0) {
                    return false;
                }
                matchedStart = start;
            }
        }
        if (matchedStart < 0) {
            return false;
        }
        for (int offset = 0; offset < coordinates.size() - 1; offset++) {
            legs.add(matchedStart + offset);
        }
        return true;
    }
}
