package org.integratedmodelling.klab.opendata;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.integratedmodelling.klab.api.data.Data;
import org.geotools.data.geojson.GeoJSONReader;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;

final class EventSources {
  private static final String GDACS = "Global Disaster Alert and Coordination System (GDACS)";
  private static final String EONET = "NASA Earth Observatory Natural Event Tracker (EONET)";

  static void gdacs(URI base, String type, Map<String, String> filters, FeatureOutput output, Instant now)
      throws IOException {
    var byType = new LinkedHashMap<String, List<String>>();
    for (var entry : new ArrayList<>(filters.entrySet())) {
      if (!entry.getKey().startsWith("predicate.")) continue;
      String code = entry.getKey().substring("predicate.".length()).toUpperCase(Locale.ROOT);
      if (code.isBlank() || byType.containsKey(code))
        throw new IllegalArgumentException("Expected one predicate mapping per GDACS hazard code");
      var declarations = new ArrayList<>(output.predicates);
      declarations.addAll(FeatureOutput.predicates(entry.getValue()));
      byType.put(code, Data.canonicalObjectPredicates(declarations));
      filters.remove(entry.getKey());
    }
    var params = new LinkedHashMap<String, String>();
    if (!"ALL".equals(type)) params.put("eventlist", type);
    params.put("alertlevel", "Green;Orange;Red");
    move(filters, params, "alertlevel", "country", "severity");
    int pageSize = Integer.parseInt(filters.getOrDefault("pagesize", "100"));
    filters.remove("pagesize");
    if (pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("GDACS pagesize must be 1 to 100");
    params.put("pagesize", Integer.toString(pageSize));
    boolean live = output.window.start() == null && output.window.end() == null;
    if (live) params.put("datemodified", EventWindow.day(now.minus(Duration.ofDays(4))));
    else dates(params, output.window, "fromdate", "todate");
    URI endpoint = URI.create(base.toString().replaceAll("/+$", "") + (live ? "/LATEST" : "/SEARCH"));
    var seenPages = new HashSet<UUID>();
    for (int page = 1; ; page++) {
      params.put("pagenumber", Integer.toString(page));
      var ids = new ArrayList<String>(pageSize);
      int count = ProviderHttp.get(endpoint, params, feature -> {
        var p = properties(feature);
        String eventType = required(p, "eventtype").toUpperCase(Locale.ROOT);
        String identity = "opendata:gdacs:" + eventType + ":" + required(p, "eventid");
        ids.add(identity);
        if (output.full() || (!"ALL".equals(type) && !eventType.equalsIgnoreCase(type))
            || !FeatureOutput.matches(p, filters)) return;
        Instant first = EventWindow.timestamp(required(p, "fromdate"));
        Instant last = time(p, "todate");
        output.write(identity, p.path("name").asText(identity), geometry(feature), p, GDACS,
            first, eventEnd(first, last), byType.getOrDefault(eventType, output.predicates));
      });
      if (count < pageSize || output.full()) return;
      var pageId = UUID.nameUUIDFromBytes(String.join("\n", ids).getBytes(StandardCharsets.UTF_8));
      if (!seenPages.add(pageId)) throw new IOException("GDACS repeated a full page of events");
    }
  }

  static void eonet(URI endpoint, String category, Map<String, String> filters, FeatureOutput output)
      throws IOException {
    var params = new LinkedHashMap<String, String>();
    params.put("category", category);
    boolean historical = output.window.start() != null || output.window.end() != null;
    params.put("status", historical ? "all" : "open");
    move(filters, params, "status", "source", "magID", "magMin", "magMax", "days");
    if (!List.of("all", "open", "closed").contains(params.get("status")))
      throw new IllegalArgumentException("EONET status must be open, closed or all");
    if (historical && params.containsKey("days"))
      throw new IllegalArgumentException("Use start and end for a dated EONET observation");
    dates(params, output.window, "start", "end");
    var box = output.bounds;
    params.put("bbox", String.join(",", OsmQuery.decimal(box.getMinX()), OsmQuery.decimal(box.getMaxY()),
        OsmQuery.decimal(box.getMaxX()), OsmQuery.decimal(box.getMinY())));
    // The v3 feed emits multiple dated Features for the same event, even with limit=1.
    var events = new LinkedHashMap<String, EonetEvent>();
    ProviderHttp.get(endpoint, params, feature -> {
      var p = properties(feature);
      if (!FeatureOutput.matches(p, filters)) return;
      var shape = geometry(feature);
      if (shape != null) events.computeIfAbsent(required(p, "id"), EonetEvent::new).add(shape, p, output.window);
    });
    for (var event : events.values()) {
      if (output.full()) break;
      event.write(output);
    }
  }

  private record Fix(Instant time, Instant lastReport, Geometry shape, JsonNode properties) {}

  private static final class EonetEvent {
    final String id;
    final List<Fix> fixes = new ArrayList<>();

    EonetEvent(String id) { this.id = id; }

    void add(Geometry shape, JsonNode properties, EventWindow window) throws IOException {
      JsonNode dates = properties.path("geometryDates");
      if (shape instanceof LineString line && dates.isArray()) {
        if (dates.isEmpty() || dates.size() != line.getNumPoints())
          throw new IOException("EONET track dates do not match coordinates");
        var samples = new ArrayList<Sample>();
        for (int i = 0; i < dates.size(); i++) {
          var date = dates.get(i);
          samples.add(new Sample(EventWindow.timestamp(date.isObject() ? required(date, "date") : date.asText()),
              line.getCoordinateN(i)));
        }
        samples.sort(Comparator.comparing(Sample::time));
        Geometry trace = window.start() == null && window.end() == null
            ? line.getFactory().createPoint(samples.getLast().point()) : track(samples, window, line.getFactory());
        fixes.add(new Fix(samples.getFirst().time(), samples.getLast().time(), trace, properties));
      } else {
        var date = EventWindow.timestamp(required(properties, "date"));
        fixes.add(new Fix(date, date, shape, properties));
      }
    }

    void write(FeatureOutput output) {
      fixes.sort(Comparator.comparing(Fix::time));
      var first = fixes.getFirst();
      var latest = fixes.stream().max(Comparator.comparing(Fix::lastReport)).orElseThrow();
      Instant closed = time(latest.properties(), "closed");
      // The observed interval includes the last fix even for an open event or an
      // approximate closure at midnight. Repeated reads of one report have identical bounds.
      Instant end = closed != null && closed.isAfter(latest.lastReport())
          ? closed : latest.lastReport().plusMillis(1);
      if (!output.window.overlaps(first.time(), end)) return;
      var shape = latest.shape();
      var properties = latest.properties();
      if (fixes.size() > 1 && (output.window.start() != null || output.window.end() != null)) {
        var footprints = new ArrayList<Geometry>();
        for (int i = 0; i < fixes.size(); i++) {
          var fix = fixes.get(i);
          Instant until = i + 1 == fixes.size() ? end : fixes.get(i + 1).time();
          if (!until.isAfter(fix.lastReport())) until = fix.lastReport().plusMillis(1);
          if (output.window.overlaps(fix.time(), until)) {
            footprints.add(fix.shape());
            properties = fix.properties();
          }
        }
        shape = shape.getFactory().buildGeometry(footprints);
      }
      output.write("opendata:eonet:event:" + id, properties.path("title").asText(id),
          shape, properties, EONET, first.time(), end);
    }
  }

  private static void dates(Map<String, String> params, EventWindow window, String startKey, String endKey) {
    if (window.start() != null) params.put(startKey, EventWindow.day(window.start()));
    if (window.end() != null) params.put(endKey, EventWindow.day(window.end().minusNanos(1)));
  }

  private static void move(Map<String, String> from, Map<String, String> to, String... names) {
    for (String name : names) {
      String value = from.remove(name);
      if (value != null) to.put(name, value);
    }
  }

  private static JsonNode properties(JsonNode feature) throws IOException {
    if (!"Feature".equals(feature.path("type").asText()) || !feature.path("properties").isObject())
      throw new IOException("Expected a GeoJSON Feature with properties");
    return feature.get("properties");
  }

  private static Geometry geometry(JsonNode feature) throws IOException {
    var node = feature.get("geometry");
    return node == null || node.isNull() ? null : GeoJSONReader.parseGeometry(node.toString());
  }

  private static String required(JsonNode object, String field) throws IOException {
    String value = object.path(field).asText("");
    if (value.isBlank()) throw new IOException("Missing event field " + field);
    return value;
  }

  private static Instant time(JsonNode object, String key) {
    String text = object.path(key).asText("");
    return text.isBlank() ? null : EventWindow.timestamp(text);
  }

  private static Instant eventEnd(Instant first, Instant last) throws IOException {
    if (last != null && last.isBefore(first)) throw new IOException("Event end precedes start");
    // The host encodes millisecond intervals; instantaneous source records occupy one millisecond.
    return last != null && last.toEpochMilli() > first.toEpochMilli() ? last : first.plusMillis(1);
  }

  private record Sample(Instant time, Coordinate point) {}

  /** Clip a moving event to the invocation time before testing its intersection with the region. */
  private static Geometry track(List<Sample> samples, EventWindow window, GeometryFactory factory) {
    var points = new ArrayList<Coordinate>();
    if (window.start() != null) points.add(position(samples, window.start()));
    for (var sample : samples)
      if ((window.start() == null || !sample.time().isBefore(window.start()))
          && (window.end() == null || sample.time().isBefore(window.end()))) points.add(sample.point());
    if (window.end() != null) points.add(position(samples, window.end().minusMillis(1)));
    if (points.size() == 1 || points.stream().allMatch(points.getFirst()::equals2D))
      return factory.createPoint(points.getFirst());
    return factory.createLineString(points.toArray(Coordinate[]::new));
  }

  private static Coordinate position(List<Sample> samples, Instant time) {
    var previous = samples.getFirst();
    if (!time.isAfter(previous.time())) return previous.point();
    for (int i = 1; i < samples.size(); i++) {
      var next = samples.get(i);
      if (time.isBefore(next.time())) {
        double f = (double) (time.toEpochMilli() - previous.time().toEpochMilli())
            / (next.time().toEpochMilli() - previous.time().toEpochMilli());
        var a = previous.point();
        var b = next.point();
        return new Coordinate(a.x + f * (b.x - a.x), a.y + f * (b.y - a.y));
      }
      previous = next;
    }
    return previous.point();
  }
}

