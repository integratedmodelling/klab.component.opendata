package org.integratedmodelling.klab.opendata;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.integratedmodelling.klab.api.data.Data;
import org.integratedmodelling.klab.api.knowledge.Observable;
import org.integratedmodelling.klab.api.knowledge.Urn;
import org.integratedmodelling.klab.api.knowledge.observation.scale.Scale;
import org.integratedmodelling.klab.api.knowledge.observation.scale.space.Projection;
import org.integratedmodelling.klab.api.scope.Scope;
import org.integratedmodelling.klab.runtime.scale.space.ShapeImpl;
import org.integratedmodelling.klab.runtime.scale.time.TimeImpl;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;

/** One instance per encoder call. Keep preparation and semantic singularization outside the feature loop. */
final class FeatureOutput {
  private final Data.Builder output;
  private final Observable individual;
  private final Scale support;
  private final PreparedGeometry region;
  private final Set<String> seen = new HashSet<>();
  private final int limit;
  private final boolean events;
  final Envelope bounds;
  final EventWindow window;
  final List<String> predicates;

  FeatureOutput(Data.Builder output, Observable target, Scope scope, Scale scale, EventWindow window, int limit,
      List<String> predicates, boolean events) {
    this.output = output;
    this.support = Objects.requireNonNull(scale, "Missing observation scale");
    var geometry = org.integratedmodelling.klab.utilities.Utils.Space.getStandardizedJTSShape(scale);
    if (geometry == null || geometry.isEmpty())
      throw new IllegalArgumentException("Open data queries require a nonempty spatial extent");
    region = PreparedGeometryFactory.prepare(geometry);
    bounds = geometry.getEnvelopeInternal();
    this.individual = target.getSemantics().isCollective()
        ? target.builder(scope).collective(false).buildObservable() : target;
    this.window = window;
    this.limit = limit;
    this.events = events;
    this.predicates = predicates;
  }

  static List<String> predicates(String declarations) {
    return Data.canonicalObjectPredicates(List.of(declarations.split(",", -1)));
  }

  boolean full() { return seen.size() >= limit; }
  int remaining() { return limit - seen.size(); }

  boolean accepts(String id, Geometry shape, Instant first, Instant afterLast) {
    return !full() && !seen.contains(id) && shape != null && !shape.isEmpty()
        && (first == null || window.overlaps(first, afterLast)) && region.intersects(shape);
  }

  static boolean matches(JsonNode properties, Map<String, String> filters) {
    for (var entry : filters.entrySet()) {
      JsonNode value = properties.get(entry.getKey());
      if (value == null || value.isNull() || !entry.getValue().equals(value.asText())) return false;
    }
    return true;
  }

  void write(String identity, String name, Geometry geometry, JsonNode properties,
      String attribution, Instant first, Instant afterLast) {
    write(identity, name, geometry, properties, attribution, first, afterLast, predicates);
  }

  void write(String identity, String name, Geometry geometry, JsonNode properties,
      String attribution, Instant first, Instant afterLast, List<String> declarations) {
    if (!accepts(identity, geometry, first, afterLast)) return;
    emit(identity, name, geometry, properties, attribution, first, afterLast, declarations);
  }

  /** Emit a spatially and temporally admitted row. Other rows in the same page can share its ID. */
  void emit(String identity, String name, Geometry geometry, JsonNode properties,
      String attribution, Instant first, Instant afterLast, List<String> declarations) {
    if (full() || seen.contains(identity)) return;
    var childScale = support.with(ShapeImpl.create(geometry, Projection.getLatLon()));
    if (first != null) childScale = childScale.with(TimeImpl.create(first.toEpochMilli(), afterLast.toEpochMilli()));
    var id = Urn.of(identity);
    var child = events ? output.reportedEvent(name, individual, childScale, id, declarations)
        : output.object(name, individual, childScale, id, declarations);
    properties.fields().forEachRemaining(field -> {
      if (!field.getValue().isNull()) child.metadata(field.getKey(),
          ProviderHttp.JSON.convertValue(field.getValue(), Object.class));
    });
    child.metadata("im:source-feature-id", identity.substring(identity.lastIndexOf(':') + 1));
    child.metadata("im:attribution", attribution);
    seen.add(identity);
  }
}

