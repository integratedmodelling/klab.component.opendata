package org.integratedmodelling.klab.opendata;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.operation.linemerge.LineMerger;

final class OsmSource {
  private static final GeometryFactory GEOMETRY = new GeometryFactory();
  private static final String CREDIT = "© OpenStreetMap contributors (ODbL)";

  static void read(URI endpoint, String kind, Map<String, String> tags, FeatureOutput output) throws IOException {
    String selector = tags.remove("query");
    String program = tags.remove("overpass");
    String query = OsmQuery.build(kind, tags, selector, program, output.bounds);
    ProviderHttp.overpass(endpoint, query, feature -> {
      if (output.full()) return;
      var attributes = feature.path("tags");
      if (!FeatureOutput.matches(attributes, tags)) return;
      String type = feature.path("type").asText();
      Geometry shape = switch (kind) {
        case "points" -> type.equals("node") ? GEOMETRY.createPoint(coordinate(feature)) : null;
        case "lines" -> type.equals("way") ? line(feature.path("geometry")) : null;
        case "polygons" -> type.equals("relation")
            && List.of("multipolygon", "boundary").contains(attributes.path("type").asText())
            ? polygon(feature) : null;
        default -> throw new AssertionError(kind);
      };
      if (shape == null) return;
      if (!feature.path("id").isIntegralNumber()) throw new IOException("Missing OSM element id");
      String id = feature.get("id").asText();
      output.write("opendata:osm:" + type + ":" + id, attributes.path("name").asText(type + "/" + id),
          shape, attributes, CREDIT, null, null);
    });
  }

  private static Coordinate coordinate(JsonNode point) throws IOException {
    if (!point.path("lon").isNumber() || !point.path("lat").isNumber())
      throw new IOException("Missing OSM longitude or latitude");
    return new Coordinate(point.get("lon").doubleValue(), point.get("lat").doubleValue());
  }

  private static LineString line(JsonNode points) throws IOException {
    if (!points.isArray() || points.size() < 2) throw new IOException("Incomplete OSM way geometry");
    Coordinate[] coordinates = new Coordinate[points.size()];
    for (int i = 0; i < coordinates.length; i++) coordinates[i] = coordinate(points.get(i));
    return GEOMETRY.createLineString(coordinates);
  }

  private static List<LinearRing> rings(LineMerger merger, String id) throws IOException {
    var rings = new ArrayList<LinearRing>();
    for (Object joined : merger.getMergedLineStrings()) {
      var line = (LineString) joined;
      if (!line.isClosed() || line.getNumPoints() < 4)
        throw new IOException("Incomplete ring in OSM relation " + id);
      rings.add(GEOMETRY.createLinearRing(line.getCoordinates()));
    }
    return rings;
  }

  private static Geometry polygon(JsonNode relation) throws IOException {
    String id = relation.path("id").asText();
    var outer = new LineMerger();
    var inner = new LineMerger();
    for (var member : relation.path("members")) {
      String role = member.path("role").asText();
      if (!role.isEmpty() && !role.equals("outer") && !role.equals("inner")) continue;
      if ("relation".equals(member.path("type").asText()))
        throw new IOException("Nested polygon member in OSM relation " + id);
      if ("way".equals(member.path("type").asText()))
        (role.equals("inner") ? inner : outer).add(line(member.path("geometry")));
    }
    var shells = rings(outer, id).stream().map(GEOMETRY::createPolygon).toList();
    if (shells.isEmpty()) throw new IOException("Missing outer ring in OSM relation " + id);
    var holes = new ArrayList<List<LinearRing>>(shells.size());
    for (int i = 0; i < shells.size(); i++) holes.add(new ArrayList<>());
    for (var hole : rings(inner, id)) {
      var holePolygon = GEOMETRY.createPolygon(hole);
      int owner = -1;
      for (int i = 0; i < shells.size(); i++) {
        if ((owner < 0 || shells.get(i).getArea() < shells.get(owner).getArea())
            && shells.get(i).covers(holePolygon)) owner = i;
      }
      if (owner < 0) throw new IOException("Uncontained inner ring in OSM relation " + id);
      holes.get(owner).add(hole);
    }
    var polygons = new Polygon[shells.size()];
    for (int i = 0; i < polygons.length; i++)
      polygons[i] = GEOMETRY.createPolygon(shells.get(i).getExteriorRing(), holes.get(i).toArray(LinearRing[]::new));
    return polygons.length == 1 ? polygons[0] : GEOMETRY.createMultiPolygon(polygons);
  }
}

