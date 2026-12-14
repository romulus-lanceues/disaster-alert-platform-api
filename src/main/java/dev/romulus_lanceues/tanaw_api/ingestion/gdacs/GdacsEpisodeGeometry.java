package dev.romulus_lanceues.tanaw_api.ingestion.gdacs;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Polygon;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalQueries;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

record GdacsEpisodeGeometry(JsonNode payload, List<JsonNode> forecastTrack, List<JsonNode> observedTrack) {

    private static final GeometryFactory GEOMETRY_FACTORY = new GeometryFactory();

    static GdacsEpisodeGeometry parse(JsonNode payload, GdacsGeometryRequest request) {
        if (payload == null || !"FeatureCollection".equals(payload.path("type").asString(""))
                || !payload.path("features").isArray() || payload.path("features").isEmpty()) {
            throw new RestClientException("GDACS geometry is missing a nonempty GeoJSON FeatureCollection");
        }

        List<JsonNode> forecastTrack = new ArrayList<>();
        List<JsonNode> observedTrack = new ArrayList<>();
        boolean containsGeometry = false;
        for (JsonNode feature : payload.path("features")) {
            var properties = feature.path("properties");
            if (!"Feature".equals(feature.path("type").asString(""))
                    || !"TC".equals(properties.path("eventtype").asString(""))
                    || !matchesId(properties.path("eventid"), request.eventId())
                    || !matchesId(properties.path("episodeid"), request.gdacsEpisodeId())
                    || !request.upstreamSource().equals(properties.path("source").asString(""))) {
                throw new RestClientException("GDACS geometry does not belong to the requested cyclone episode");
            }
            if (!matchesRevision(properties.path("datemodified"), request.sourceModifiedAt())) {
                throw new RestClientException("GDACS geometry does not match the requested episode revision");
            }
            var geometry = feature.path("geometry");
            String geometryType = geometry.path("type").asString("");
            if (!isValidGeometry(geometryType, geometry.path("coordinates"))) {
                continue;
            }
            containsGeometry = true;
            var forecast = properties.path("forecast");
            if ("LineString".equals(geometryType) && forecast.isBoolean()) {
                // In Uwan episode 19, both tracks share polygondate, so it cannot date individual segments.
                (forecast.asBoolean() ? forecastTrack : observedTrack).add(feature);
            }
        }
        if (!containsGeometry) {
            throw new RestClientException("GDACS response contains no usable episode geometry");
        }
        return new GdacsEpisodeGeometry(payload, List.copyOf(forecastTrack), List.copyOf(observedTrack));
    }

    private static boolean matchesId(JsonNode value, long expected) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.asLong() == expected;
    }

    private static boolean matchesRevision(JsonNode value, OffsetDateTime expected) {
        if (expected == null) {
            return true;
        }
        if (!value.isString()) {
            return false;
        }
        try {
            var timestamp = DateTimeFormatter.ISO_DATE_TIME.parse(value.asString());
            var offset = Objects.requireNonNullElse(timestamp.query(TemporalQueries.offset()), ZoneOffset.UTC);
            var actual = LocalDateTime.from(timestamp).atOffset(offset);
            // Match the known episode revision as an instant at PostgreSQL's microsecond precision.
            return actual.plusNanos(500).truncatedTo(ChronoUnit.MICROS).isEqual(expected);
        } catch (DateTimeException ex) {
            return false;
        }
    }

    static boolean hasValidMarkerBounds(JsonNode feature) {
        var geometry = feature.path("geometry");
        var area = switch (geometry.path("type").asString("")) {
            case "Polygon" -> readPolygon(geometry.path("coordinates"));
            case "MultiPolygon" -> readMultiPolygon(geometry.path("coordinates"));
            default -> null;
        };
        if (!isUsableArea(area)) {
            return false;
        }
        var bounds = area.getEnvelopeInternal();
        var box = feature.path("bbox");
        return box.isArray() && box.size() == 4
                && box.get(0).asDouble(Double.NaN) == bounds.getMinX()
                && box.get(1).asDouble(Double.NaN) == bounds.getMinY()
                && box.get(2).asDouble(Double.NaN) == bounds.getMaxX()
                && box.get(3).asDouble(Double.NaN) == bounds.getMaxY();
    }

    private static boolean isValidGeometry(String type, JsonNode coordinates) {
        return switch (type) {
            case "Point" -> isValidPosition(coordinates);
            case "MultiPoint" -> isCoordinateArray(coordinates, 1, GdacsEpisodeGeometry::isValidPosition);
            case "LineString" -> isValidLine(coordinates);
            case "MultiLineString" -> isCoordinateArray(coordinates, 1, GdacsEpisodeGeometry::isValidLine);
            case "Polygon" -> isUsableArea(readPolygon(coordinates));
            case "MultiPolygon" -> isUsableArea(readMultiPolygon(coordinates));
            default -> false;
        };
    }

    private static boolean isValidLine(JsonNode positions) {
        if (!isCoordinateArray(positions, 2, GdacsEpisodeGeometry::isValidPosition)) {
            return false;
        }
        var first = positions.get(0);
        for (int index = 1; index < positions.size(); index++) {
            if (!samePosition(first, positions.get(index))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUsableArea(Geometry geometry) {
        return geometry != null && geometry.getArea() > 0 && geometry.isValid();
    }

    private static MultiPolygon readMultiPolygon(JsonNode coordinates) {
        if (!coordinates.isArray() || coordinates.isEmpty()) {
            return null;
        }
        var polygons = new Polygon[coordinates.size()];
        for (int index = 0; index < polygons.length; index++) {
            var polygon = readPolygon(coordinates.get(index));
            if (polygon == null) {
                return null;
            }
            polygons[index] = polygon;
        }
        return GEOMETRY_FACTORY.createMultiPolygon(polygons);
    }

    private static Polygon readPolygon(JsonNode rings) {
        if (!isCoordinateArray(rings, 1, GdacsEpisodeGeometry::isValidRing)) {
            return null;
        }
        var holes = new LinearRing[rings.size() - 1];
        for (int index = 0; index < holes.length; index++) {
            holes[index] = toLinearRing(rings.get(index + 1));
        }
        return GEOMETRY_FACTORY.createPolygon(toLinearRing(rings.get(0)), holes);
    }

    private static LinearRing toLinearRing(JsonNode positions) {
        var coordinates = new Coordinate[positions.size()];
        for (int index = 0; index < coordinates.length; index++) {
            var position = positions.get(index);
            coordinates[index] = new Coordinate(position.get(0).asDouble(), position.get(1).asDouble());
        }
        return GEOMETRY_FACTORY.createLinearRing(coordinates);
    }

    private static boolean isValidRing(JsonNode ring) {
        if (!isCoordinateArray(ring, 4, GdacsEpisodeGeometry::isValidPosition)
                || !samePosition(ring.get(0), ring.get(ring.size() - 1))) {
            return false;
        }

        // The shoelace formula gives twice the signed area. Use decimal arithmetic for collinear positions.
        var previousLongitude = ring.get(0).get(0).decimalValue();
        var previousLatitude = ring.get(0).get(1).decimalValue();
        var twiceSignedArea = BigDecimal.ZERO;
        for (int index = 1; index < ring.size(); index++) {
            var position = ring.get(index);
            var longitude = position.get(0).decimalValue();
            var latitude = position.get(1).decimalValue();
            twiceSignedArea = twiceSignedArea.add(previousLongitude.multiply(latitude)
                    .subtract(longitude.multiply(previousLatitude)));
            previousLongitude = longitude;
            previousLatitude = latitude;
        }
        return twiceSignedArea.signum() != 0;
    }

    private static boolean samePosition(JsonNode first, JsonNode last) {
        return first.get(0).asDouble() == last.get(0).asDouble()
                && first.get(1).asDouble() == last.get(1).asDouble();
    }

    private static boolean isValidPosition(JsonNode position) {
        if (!position.isArray() || position.size() < 2
                || !inRange(position.get(0), 180) || !inRange(position.get(1), 90)) {
            return false;
        }
        for (int index = 2; index < position.size(); index++) {
            var ordinate = position.get(index);
            if (!ordinate.isNumber() || !Double.isFinite(ordinate.asDouble())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isCoordinateArray(JsonNode coordinates, int minimumSize, Predicate<JsonNode> validEntry) {
        if (!coordinates.isArray() || coordinates.size() < minimumSize) {
            return false;
        }
        for (JsonNode coordinate : coordinates) {
            if (!validEntry.test(coordinate)) {
                return false;
            }
        }
        return true;
    }

    private static boolean inRange(JsonNode coordinate, double limit) {
        return coordinate.isNumber() && Math.abs(coordinate.asDouble()) <= limit;
    }
}
