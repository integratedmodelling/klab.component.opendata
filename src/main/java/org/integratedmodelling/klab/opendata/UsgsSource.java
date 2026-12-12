package org.integratedmodelling.klab.opendata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;

final class UsgsSource {
  private static final GeometryFactory GEOMETRY = new GeometryFactory();
  private static final String CREDIT = "U.S. Geological Survey Earthquake Hazards Program";

  private record Range(Double min, Double max) {
    static Range take(Map<String, String> filters, Map<String, String> params, String field) {
      Double min = number(filters, params, "min" + field);
      Double max = number(filters, params, "max" + field);
      if (min != null && max != null && min > max) throw new IllegalArgumentException("Invalid USGS " + field + " range");
      return new Range(min, max);
    }

    private static Double number(Map<String, String> filters, Map<String, String> params, String key) {
      String value = filters.remove(key);
      if (value == null) return null;
      double number = Double.parseDouble(value);
      if (!Double.isFinite(number)) throw new IllegalArgumentException("Expected a finite " + key);
      params.put(key, value);
      return number;
    }

    boolean includes(JsonNode value) {
      return min == null && max == null || value.isNumber()
          && (min == null || value.asDouble() >= min) && (max == null || value.asDouble() <= max);
    }
  }

  static void read(URI catalog, URI feeds, Map<String, String> filters, FeatureOutput output) throws IOException {
    var params = new LinkedHashMap<String, String>();
    var magnitudes = Range.take(filters, params, "magnitude");
    var depths = Range.take(filters, params, "depth");
    String feed = filters.remove("feed");
    String pageSize = filters.remove("pagesize");
    ProviderHttp.FeatureReader reader = feature -> {
      if (output.full()) return;
      var properties = feature.path("properties");
      if (!"Feature".equals(feature.path("type").asText()) || !(properties instanceof ObjectNode data))
        throw new IOException("Invalid USGS GeoJSON feature");
      if (!"earthquake".equals(data.path("type").asText()) || !FeatureOutput.matches(data, filters)
          || !magnitudes.includes(data.path("mag"))) return;
      var geometry = feature.path("geometry");
      var coords = geometry.path("coordinates");
      if (!"Point".equals(geometry.path("type").asText()) || !coords.isArray() || coords.size() < 3
          || !coords.get(0).isNumber() || !coords.get(1).isNumber() || !coords.get(2).isNumber())
        throw new IOException("Missing USGS epicenter or depth");
      if (!depths.includes(coords.get(2))) return;
      double longitude = coords.get(0).asDouble(), latitude = coords.get(1).asDouble();
      if (!Double.isFinite(longitude) || Math.abs(longitude) > 180 || !Double.isFinite(latitude)
          || Math.abs(latitude) > 90 || !Double.isFinite(coords.get(2).asDouble()))
        throw new IOException("Invalid USGS epicenter or depth");
      String id = feature.path("id").asText("");
      if (id.isBlank() || !data.path("time").isIntegralNumber() || !data.path("time").canConvertToLong())
        throw new IOException("Missing USGS event ID or origin time");
      var time = Instant.ofEpochMilli(data.get("time").longValue());
      var point = GEOMETRY.createPoint(new Coordinate(longitude, latitude));
      data.set("depthKm", coords.get(2));
      output.write("opendata:usgs:earthquake:" + id, data.path("title").asText(id), point, data, CREDIT, time, time.plusMillis(1));
    };
    if (output.window.start() == null && output.window.end() == null) {
      if (pageSize != null) throw new IllegalArgumentException("USGS pagesize applies to the dated catalog");
      String period = feed == null ? "day" : feed;
      if (!Set.of("hour", "day", "week", "month").contains(period)) throw new IllegalArgumentException("Unknown USGS feed period");
      ProviderHttp.get(URI.create(feeds.toString().replaceAll("/+$", "") + "/all_" + period + ".geojson"), Map.of(), reader);
      return;
    }
    if (feed != null) throw new IllegalArgumentException("Use feed with a live USGS snapshot");
    int page = pageSize == null ? 500 : Integer.parseInt(pageSize);
    if (page < 1 || page > 20000) throw new IllegalArgumentException("USGS pagesize must be 1 to 20000");
    params.put("format", "geojson");
    params.put("eventtype", "earthquake");
    params.put("orderby", "time-asc");
    params.put("nodata", "204");
    params.put("starttime", output.window.start() == null ? "0001-01-01" : output.window.start().toString());
    if (output.window.end() != null) params.put("endtime", output.window.end().toString());
    var box = output.bounds;
    extent(params, "longitude", box.getMinX(), box.getMaxX(), 180);
    extent(params, "latitude", box.getMinY(), box.getMaxY(), 90);
    var firstIds = new HashSet<String>();
    for (long offset = 1; ; ) {
      int requested = offset == 1 ? Math.min(page, output.remaining()) : page;
      params.put("limit", Integer.toString(requested));
      params.put("offset", Long.toString(offset));
      boolean[] first = {true};
      int count = ProviderHttp.getPage(catalog, params, "features", true, feature -> {
        if (first[0] && !firstIds.add(feature.path("id").asText())) throw new IOException("USGS repeated a page");
        first[0] = false;
        reader.read(feature);
      }).count();
      if (output.full() || count < requested) return;
      offset += count;
    }
  }

  private static void extent(Map<String, String> params, String axis, double min, double max, int bound) {
    // FDSN requires a nonzero rectangle. The exact point or line remains the local spatial filter.
    double margin = min == max ? 0.000001 : 0;
    params.put("min" + axis, OsmQuery.decimal(Math.max(-bound, min - margin)));
    params.put("max" + axis, OsmQuery.decimal(Math.min(bound, max + margin)));
  }
}
