package org.integratedmodelling.klab.opendata;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.integratedmodelling.klab.api.data.Data;
import org.integratedmodelling.klab.api.data.Version;
import org.integratedmodelling.klab.api.knowledge.Artifact;
import org.integratedmodelling.klab.api.knowledge.Observable;
import org.integratedmodelling.klab.api.knowledge.Resource;
import org.integratedmodelling.klab.api.knowledge.Urn;
import org.integratedmodelling.klab.api.knowledge.observation.scale.Scale;
import org.integratedmodelling.klab.api.scope.Scope;
import org.integratedmodelling.klab.api.services.resources.adapters.ResourceAdapter;
import org.integratedmodelling.klab.api.services.resources.adapters.Parameter;

@ResourceAdapter(name = "opendata", universal = true, embeddable = true, version = Version.CURRENT,
    description = "OSM features, GBIF occurrences, and GDACS, NASA EONET or USGS events in the observation scale",
    parameters = {
        @Parameter(name = "query", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "GeoDesk-style OSM selector"),
        @Parameter(name = "overpass", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "Native Overpass QL statements selecting the output set"),
        @Parameter(name = "taxon", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "GBIF exact taxon expressed as a worldview-local TAXA authority locator"),
        @Parameter(name = "authority", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "Worldview-local name of the klab.authority.taxa binding"),
        @Parameter(name = "scientificName", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "Scientific name to reconcile through the worldview's TAXA binding"),
        @Parameter(name = "qualifyTaxon", type = Artifact.Type.BOOLEAN, optional = true, urnParameter = true,
            description = "Apply the reconciled taxon identity as a predicate on the occurrence"),
        @Parameter(name = "feed", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "USGS summary-feed period: hour, day, week or month"),
        @Parameter(name = "minmagnitude", type = Artifact.Type.NUMBER, optional = true, urnParameter = true,
            description = "Minimum USGS earthquake magnitude"),
        @Parameter(name = "maxmagnitude", type = Artifact.Type.NUMBER, optional = true, urnParameter = true,
            description = "Maximum USGS earthquake magnitude"),
        @Parameter(name = "mindepth", type = Artifact.Type.NUMBER, optional = true, urnParameter = true,
            description = "Minimum USGS hypocentral depth in kilometres"),
        @Parameter(name = "maxdepth", type = Artifact.Type.NUMBER, optional = true, urnParameter = true,
            description = "Maximum USGS hypocentral depth in kilometres"),
        @Parameter(name = "predicates", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "Comma-separated concrete trait or role URNs for the returned individuals"),
        @Parameter(name = "start", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "Earliest event or occurrence date or UTC timestamp"),
        @Parameter(name = "end", type = Artifact.Type.TEXT, optional = true, urnParameter = true,
            description = "Latest event or occurrence date, or exclusive end timestamp"),
        @Parameter(name = "limit", type = Artifact.Type.NUMBER, optional = true, urnParameter = true,
            description = "Maximum number of matching features to emit")
    })
@ResourceAdapter.Setting(name = "overpassUrl", type = Artifact.Type.TEXT, value = OpenDataAdapter.OVERPASS,
    description = "Full URL of the Overpass interpreter")
@ResourceAdapter.Setting(name = "gdacsUrl", type = Artifact.Type.TEXT, value = OpenDataAdapter.GDACS,
    description = "GDACS event-list base URL")
@ResourceAdapter.Setting(name = "eonetUrl", type = Artifact.Type.TEXT, value = OpenDataAdapter.EONET,
    description = "NASA EONET v3 event GeoJSON endpoint")
@ResourceAdapter.Setting(name = "usgsCatalogUrl", type = Artifact.Type.TEXT, value = OpenDataAdapter.USGS_CATALOG,
    description = "USGS FDSN earthquake catalog query endpoint")
@ResourceAdapter.Setting(name = "usgsFeedUrl", type = Artifact.Type.TEXT, value = OpenDataAdapter.USGS_FEED,
    description = "USGS earthquake summary feed directory")
@ResourceAdapter.Setting(name = "gbifUrl", type = Artifact.Type.TEXT, value = OpenDataAdapter.GBIF,
    description = "GBIF occurrence search endpoint")
public class OpenDataAdapter {
  static final String OVERPASS = "https://overpass-api.de/api/interpreter";
  static final String GDACS = "https://www.gdacs.org/gdacsapi/api/events/geteventlist/";
  static final String EONET = "https://eonet.gsfc.nasa.gov/api/v3/events/geojson";
  static final String USGS_CATALOG = "https://earthquake.usgs.gov/fdsnws/event/1/query";
  static final String USGS_FEED = "https://earthquake.usgs.gov/earthquakes/feed/v1.0/summary/";
  static final String GBIF = "https://api.gbif.org/v1/occurrence/search";
  private static final Set<String> GDACS_TYPES = Set.of("EQ", "TC", "FL", "VO", "DR", "WF", "TS");

  @ResourceAdapter.Type
  public Artifact.Type type(Urn urn) {
    if (!urn.isUniversal() || !"opendata".equals(urn.getCatalog()) || urn.getResourceId() == null)
      throw new IllegalArgumentException("Expected klab:opendata:<provider>:<selector>");
    String id = urn.getResourceId();
    return switch (urn.getNamespace()) {
      case "usgs" -> {
        if (!id.equals("earthquakes")) throw new IllegalArgumentException("Expected the USGS earthquakes selector");
        yield Artifact.Type.EVENT;
      }
      case "gbif" -> {
        if (!id.equals("occurrences")) throw new IllegalArgumentException("Expected the GBIF occurrences selector");
        yield Artifact.Type.OBJECT;
      }
      case "osm" -> {
        if (!Set.of("points", "lines", "polygons").contains(id))
          throw new IllegalArgumentException("Unknown OSM shape " + id);
        yield Artifact.Type.OBJECT;
      }
      case "gdacs" -> {
        if (!id.equalsIgnoreCase("all") && !GDACS_TYPES.contains(id.toUpperCase(Locale.ROOT)))
          throw new IllegalArgumentException("Unknown GDACS event type " + id);
        yield Artifact.Type.EVENT;
      }
      case "eonet" -> {
        // Category identifiers belong to the provider and can grow without a component update.
        if (!id.matches("[A-Za-z][A-Za-z0-9]*"))
          throw new IllegalArgumentException("Invalid EONET category " + id);
        yield Artifact.Type.EVENT;
      }
      default -> throw new IllegalArgumentException("Unknown open data provider " + urn.getNamespace());
    };
  }

  @ResourceAdapter.Encoder
  public void encode(Resource resource, Urn urn, Scale scale, Observable observable,
      Data.Builder builder, Scope scope, @ResourceAdapter.Settings Map<String, Object> settings)
      throws IOException {
    var type = type(urn);
    var options = new TreeMap<String, String>();
    resource.getParameters().forEach((key, value) -> options.put(key, value.toString()));
    options.putAll(urn.getParameters());
    int limit = Integer.parseInt(options.getOrDefault("limit", String.valueOf(Integer.MAX_VALUE)));
    if (limit < 1) throw new IllegalArgumentException("limit must be positive");
    options.remove("limit");
    var now = Instant.now();
    var period = type == Artifact.Type.EVENT || urn.getNamespace().equals("gbif")
        ? EventWindow.from(scale, options.remove("start"), options.remove("end"), now)
        : new EventWindow(null, null);
    if (period.empty()) return;
    String predicates = options.remove("predicates");
    var output = new FeatureOutput(builder, observable, scope, scale, period, limit,
        predicates == null ? java.util.List.of() : FeatureOutput.predicates(predicates), type == Artifact.Type.EVENT);
    switch (urn.getNamespace()) {
      case "osm" -> OsmSource.read(endpoint(settings, "overpassUrl", OVERPASS),
          urn.getResourceId(), options, output);
      case "gdacs" -> EventSources.gdacs(endpoint(settings, "gdacsUrl", GDACS),
          urn.getResourceId().toUpperCase(Locale.ROOT), options, output, now);
      case "eonet" -> EventSources.eonet(endpoint(settings, "eonetUrl", EONET),
          urn.getResourceId(), options, output);
      case "usgs" -> UsgsSource.read(endpoint(settings, "usgsCatalogUrl", USGS_CATALOG),
          endpoint(settings, "usgsFeedUrl", USGS_FEED), options, output);
      case "gbif" -> GbifSource.read(endpoint(settings, "gbifUrl", GBIF), options, output, scope);
      default -> throw new AssertionError(urn);
    }
  }

  private static URI endpoint(Map<String, Object> settings, String key, String fallback) {
    URI uri = URI.create(settings.getOrDefault(key, fallback).toString());
    if (uri.getHost() == null || !Set.of("http", "https").contains(uri.getScheme())
        || uri.getRawFragment() != null)
      throw new IllegalArgumentException("Invalid HTTP endpoint in adapter setting " + key);
    return uri;
  }
}

