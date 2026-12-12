package org.integratedmodelling.klab.opendata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.integratedmodelling.klab.api.data.Data;
import org.integratedmodelling.klab.api.scope.Scope;
import org.integratedmodelling.klab.api.services.reasoner.objects.AuthorityMatchRequest;
import org.integratedmodelling.klab.api.services.reasoner.objects.AuthorityMatchRequest.Input;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;

final class GbifSource {
  private static final GeometryFactory GEOMETRY = new GeometryFactory();
  private static final Set<String> RESERVED_PARAMETERS = Set.of("checklistkey", "taxonkey", "acceptedtaxonkey",
      "specieskey", "genuskey", "familykey", "orderkey", "classkey", "phylumkey", "kingdomkey", "datasetrelease", "offset");
  private static final List<String> FIELDS = List.of("key", "occurrenceID", "datasetKey", "datasetTitle", "publishingOrgKey",
      "institutionCode", "collectionCode", "catalogNumber", "basisOfRecord", "occurrenceStatus", "individualCount",
      "decimalLatitude", "decimalLongitude", "coordinateUncertaintyInMeters", "countryCode", "continent",
      "stateProvince", "county", "municipality", "waterBody", "locality",
      "eventDate", "year", "month", "day", "eventTime", "license", "rightsHolder", "references", "recordedBy", "issues");
  private record Row(String id, Point point, EventWindow date, ObjectNode properties, Input taxon) {}

  static void read(URI endpoint, Map<String, String> filters, FeatureOutput output, Scope scope) throws IOException {
    for (String key : filters.keySet())
      if (RESERVED_PARAMETERS.contains(key.toLowerCase(java.util.Locale.ROOT)))
        throw new IllegalArgumentException("Use the configured taxon authority for GBIF taxonomy and the adapter for paging: " + key);
    int pageSize = Integer.parseInt(filters.getOrDefault("pagesize", "100"));
    filters.remove("pagesize");
    if (pageSize < 1 || pageSize > 300) throw new IllegalArgumentException("GBIF pagesize must be 1 to 300");
    var taxonomy = new GbifTaxonomy(scope, filters);
    var params = new LinkedHashMap<String, String>();
    params.put("checklistKey", GbifTaxonomy.CHECKLIST);
    params.put("hasCoordinate", "true");
    params.put("hasGeospatialIssue", "false");
    params.put("occurrenceStatus", "PRESENT");
    if (taxonomy.selected != null) params.put("scientificName", taxonomy.selected.label());
    for (String key : List.of("datasetKey", "country", "basisOfRecord", "occurrenceStatus", "hasGeospatialIssue", "institutionCode", "license")) {
      String value = filters.remove(key);
      if (value != null) params.put(key, value);
    }
    // GBIF's other top-level fields include its legacy backbone classification.
    // Only the occurrence metadata we expose can be used as an extra exact filter.
    for (String key : filters.keySet())
      if (!FIELDS.contains(key))
        throw new IllegalArgumentException("Unknown GBIF occurrence filter " + key + ". For taxonomy use taxon or scientificName with hints.");
    var bounds = output.bounds;
    params.put("decimalLatitude", range(bounds.getMinY(), bounds.getMaxY()));
    params.put("decimalLongitude", range(bounds.getMinX(), bounds.getMaxX()));
    var window = output.window;
    if (window.start() != null || window.end() != null)
      params.put("eventDate", (window.start() == null ? "*" : EventWindow.day(window.start())) + ","
          + (window.end() == null ? "*" : EventWindow.day(window.end().minusNanos(1))));

    for (int offset = 0; ; ) {
      if (offset >= 100000) throw new IOException("GBIF occurrence search reached its 100000-record window; narrow the query");
      int requested = Math.min(offset == 0 ? Math.min(pageSize, output.remaining()) : pageSize, 100000 - offset);
      params.put("offset", Integer.toString(offset));
      params.put("limit", Integer.toString(requested));
      var rows = new ArrayList<Row>(requested);
      var page = ProviderHttp.getPage(endpoint, params, "results", false, data -> {
        var row = readRow(data, filters, output);
        if (row != null) rows.add(row);
      });
      if (page.offset() == null || page.offset() != offset || page.endOfRecords() == null
          || page.count() > requested || page.count() == 0 && !page.endOfRecords())
        throw new IOException("Invalid or non-advancing GBIF occurrence page");
      for (int first = 0; first < rows.size() && !output.full(); first += AuthorityMatchRequest.MAX_INPUTS) {
        var batch = rows.subList(first, Math.min(first + AuthorityMatchRequest.MAX_INPUTS, rows.size()));
        taxonomy.resolvePage(batch.stream().map(Row::taxon).toList());
        for (var row : batch) {
          if (output.full()) break;
          emit(row, taxonomy, output);
        }
      }
      if (output.full() || page.endOfRecords()) return;
      offset += page.count();
    }
  }

  private static void emit(Row row, GbifTaxonomy taxonomy, FeatureOutput output) {
    var match = taxonomy.match(row.taxon());
    boolean accepted = match != null && match.id() != null;
    if (taxonomy.selected != null && (!accepted || !taxonomy.selected.id().equals(match.id()))) return;
    var p = row.properties();
    var declarations = output.predicates;
    p.put("gbif:taxonMatch", accepted ? "reconciled" : "unmatched");
    if (accepted) {
      String locator = taxonomy.locator(match);
      p.put("gbif:taxonLocator", locator);
      p.put("gbif:acceptedTaxonId", match.id());
      p.put("gbif:taxonReference", match.reference());
      if (taxonomy.qualify) {
        var qualified = new ArrayList<>(declarations);
        qualified.add(locator);
        declarations = Data.canonicalObjectPredicates(qualified);
      }
    }
    String credit = "GBIF occurrence " + p.get("key").asText() + ", dataset " + p.path("datasetKey").asText()
        + ", " + p.path("license").asText("license unspecified");
    output.emit(row.id(), p.path("gbif:scientificName").asText(row.id()), row.point(), p, credit,
        row.date().start(), row.date().end(), declarations);
  }

  private static String range(double min, double max) {
    return min == max ? OsmQuery.decimal(min) : OsmQuery.decimal(min) + "," + OsmQuery.decimal(max);
  }

  private static Row readRow(JsonNode data, Map<String, String> filters, FeatureOutput output) throws IOException {
    if (!data.path("key").isIntegralNumber() || !data.path("key").canConvertToLong() || data.path("key").asLong() <= 0)
      throw new IOException("Missing GBIF occurrence key");
    if (!FeatureOutput.matches(data, filters) || !data.path("decimalLatitude").isNumber()
        || !data.path("decimalLongitude").isNumber()) return null;
    double x = data.get("decimalLongitude").asDouble(), y = data.get("decimalLatitude").asDouble();
    if (!Double.isFinite(x) || !Double.isFinite(y) || Math.abs(x) > 180 || Math.abs(y) > 90) return null;
    var point = GEOMETRY.createPoint(new Coordinate(x, y));
    var date = date(data);
    if (date.start() == null && (output.window.start() != null || output.window.end() != null)) return null;
    String id = "opendata:gbif:occurrence:" + data.get("key").asText();
    if (!output.accepts(id, point, date.start(), date.end())) return null;
    var p = ProviderHttp.JSON.createObjectNode();
    for (String key : FIELDS) if (data.hasNonNull(key)) p.set(key, data.get(key));
    p.put("gbif:recordUrl", "https://www.gbif.org/occurrence/" + data.get("key").asText());
    p.put("gbif:checklistKey", GbifTaxonomy.CHECKLIST);
    var col = data.path("classifications").path(GbifTaxonomy.CHECKLIST);
    var accepted = col.path("acceptedUsage");
    var usage = col.path("usage");
    if (usage.hasNonNull("key")) p.set("gbif:indexedUsageKey", usage.get("key"));
    if (usage.hasNonNull("name")) p.set("gbif:scientificName", usage.get("name"));
    else if (accepted.hasNonNull("name")) p.set("gbif:scientificName", accepted.get("name"));
    if (accepted.hasNonNull("name")) p.set("gbif:indexedAcceptedName", accepted.get("name"));
    if (accepted.hasNonNull("key")) p.set("gbif:indexedTaxonKey", accepted.get("key"));
    if (col.hasNonNull("taxonomicStatus")) p.set("gbif:taxonomicStatus", col.get("taxonomicStatus"));
    if (col.hasNonNull("issues")) p.set("gbif:taxonomicIssues", col.get("issues"));
    return new Row(id, point, date, p, GbifTaxonomy.hints(col));
  }

  private static EventWindow date(JsonNode data) throws IOException {
    String raw = data.path("eventDate").asText("");
    try {
      if (raw.contains("/")) {
        String[] parts = raw.split("/", -1);
        if (parts.length != 2) throw new DateTimeException("Invalid range");
        var result = new EventWindow(precision(parts[0]).start(), precision(parts[1]).end());
        if (result.empty()) throw new DateTimeException("Reversed range");
        return result;
      }
      if (data.path("year").isIntegralNumber() && (raw.isBlank() || raw.endsWith("T00:00:00"))) {
        int year = data.get("year").asInt();
        if (!data.path("month").isIntegralNumber()) return precision("%04d".formatted(year));
        if (!data.path("day").isIntegralNumber()) return precision("%04d-%02d".formatted(year, data.get("month").asInt()));
        if (raw.isBlank() || !data.hasNonNull("eventTime"))
          return precision(LocalDate.of(year, data.get("month").asInt(), data.get("day").asInt()).toString());
      }
      return raw.isBlank() ? new EventWindow(null, null) : precision(raw);
    } catch (DateTimeException | NumberFormatException invalid) {
      throw new IOException("Invalid GBIF eventDate for occurrence " + data.path("key").asText(), invalid);
    }
  }

  private static EventWindow precision(String value) {
    if (value.length() > 10) {
      var instant = EventWindow.timestamp(value);
      return new EventWindow(instant, instant.plusMillis(1));
    }
    LocalDate first = switch (value.length()) {
      case 4 -> LocalDate.of(Integer.parseInt(value), 1, 1);
      case 7 -> java.time.YearMonth.parse(value).atDay(1);
      default -> LocalDate.parse(value);
    };
    var end = value.length() == 4 ? first.plusYears(1) : value.length() == 7 ? first.plusMonths(1) : first.plusDays(1);
    return new EventWindow(first.atStartOfDay().toInstant(ZoneOffset.UTC), end.atStartOfDay().toInstant(ZoneOffset.UTC));
  }
}
