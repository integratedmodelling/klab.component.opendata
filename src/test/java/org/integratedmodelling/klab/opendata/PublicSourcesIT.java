package org.integratedmodelling.klab.opendata;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import org.integratedmodelling.common.data.SerializingDataBuilder;
import org.integratedmodelling.klab.api.data.Data;
import org.integratedmodelling.klab.api.geometry.Geometry;
import org.integratedmodelling.klab.api.knowledge.Concept;
import org.integratedmodelling.klab.api.knowledge.Observable;
import org.integratedmodelling.klab.api.knowledge.Resource;
import org.integratedmodelling.klab.api.knowledge.Urn;
import org.integratedmodelling.klab.api.knowledge.observation.scale.Scale;
import org.integratedmodelling.klab.api.scope.Scope;
import org.integratedmodelling.klab.api.services.Authority;
import org.integratedmodelling.klab.api.services.Reasoner;
import org.integratedmodelling.klab.api.services.reasoner.objects.AuthorityMatchRequest;
import org.integratedmodelling.klab.services.reasoner.internal.AuthorityBindings;
import org.integratedmodelling.klab.configuration.ServiceConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Opt-in public service checks, run with mvn -Dtest=PublicSourcesIT test. */
class PublicSourcesIT {
  @BeforeAll static void configure() { ServiceConfiguration.injectInstantiators(); }

  private static List<Data> read(String urn, String space) throws Exception {
    return read(urn, space, null);
  }

  private static List<Data> read(String urn, String space, Scope scope) throws Exception {
    var adapter = new OpenDataAdapter();
    var id = Urn.of(urn);
    var individual = mock(Observable.class);
    when(individual.getSemantics()).thenReturn(mock(Concept.class));
    when(individual.getUrn()).thenReturn("earth:Feature");
    var scale = Scale.create(Geometry.create(space));
    var builder = new SerializingDataBuilder("features", individual, null, scale, null);
    var resource = Resource.builder(urn).withAdapterType("opendata").withType(adapter.type(id)).build();
    adapter.encode(resource, id, scale, individual, builder, scope, Map.of(
        "overpassUrl", System.getProperty("overpassUrl", OpenDataAdapter.OVERPASS)));
    return builder.build().children();
  }

  @Test void greenwichRoad() throws Exception {
    var rows = read("klab:opendata:osm:lines#highway=residential&limit=1",
        "s2(1){bbox=[-0.017 0.002 51.475 51.485],proj=EPSG:4326}");
    assertEquals("residential", rows.getFirst().metadata().get("highway"));
  }

  @Test void historicalDisasterOfAnyType() throws Exception {
    var rows = read("klab:opendata:gdacs:all#start=2024-01-01&end=2024-01-02&pagesize=2&limit=1",
        "s2(1){bbox=[-180 180 -90 90],proj=EPSG:4326}");
    assertEquals(1, rows.size());
    assertNotNull(rows.getFirst().metadata().get("eventtype"));
  }

  @Test void archivedAtlanticStorm() throws Exception {
    var rows = read("klab:opendata:eonet:severeStorms#start=2024-10-01&end=2024-10-15&limit=1",
        "s2(1){bbox=[-100 -65 15 45],proj=EPSG:4326}");
    assertEquals(1, rows.size());
    assertTrue(rows.getFirst().identity().toString().startsWith("opendata:eonet:event:"));
  }

  @Test void recentGdacsUpdates() throws Exception {
    var rows = read("klab:opendata:gdacs:all#pagesize=2&limit=1",
        "s2(1){bbox=[-180 180 -90 90],proj=EPSG:4326}");
    for (var event : rows) {
      assertNotNull(event.metadata().get("eventtype"));
      assertNotNull(Scale.create(event.geometry()).getTime());
    }
  }

  @Test void ridgecrestCatalogEarthquake() throws Exception {
    var rows = read("klab:opendata:usgs:earthquakes#start=2019-07-06&end=2019-07-06&minmagnitude=7",
        "s2(1){bbox=[-119 -116 34 37],proj=EPSG:4326}");
    assertEquals(1, rows.size());
    assertTrue(((Number) rows.getFirst().metadata().get("mag")).doubleValue() >= 7);
    assertTrue(rows.getFirst().identity().toString().startsWith("opendata:usgs:earthquake:"));
  }

  @Test void recentEarthquakeFeed() throws Exception {
    var rows = read("klab:opendata:usgs:earthquakes#feed=day&limit=1",
        "s2(1){bbox=[-180 180 -90 90],proj=EPSG:4326}");
    assertEquals("earthquake", rows.getFirst().metadata().get("type"));
  }

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "taxaArchive", matches = ".+")
  void gbifWhiteSharkThroughPinnedTaxaArchive() throws Exception {
    int pin = Integer.getInteger("taxaDataset", 312578);
    var archive = java.nio.file.Path.of(System.getProperty("taxaArchive")).toUri().toURL();
    try (var loader = new java.net.URLClassLoader(new java.net.URL[]{archive}, Authority.class.getClassLoader())) {
      var provider = (Authority) loader.loadClass("org.integratedmodelling.klab.authority.taxa.TaxaAuthority")
          .getConstructor().newInstance();
      var bindings = new AuthorityBindings();
      String session = bindings.configure(new Authority.ConfigurationRequest("opendata-fixture", "FAUNA", "life:Taxon",
          Map.of("urn", provider.getUrn(), "datasetKey", pin, "semanticBoundaries", Map.of("SPECIES", "life:Species"))), provider);
      try {
        var scope = mock(Scope.class);
        var reasoner = mock(Reasoner.class);
        when(scope.getService(Reasoner.class)).thenReturn(reasoner);
        when(reasoner.matchAuthorityIdentities(any(), same(scope))).thenAnswer(call ->
            bindings.match(call.getArgument(0, AuthorityMatchRequest.class)));
        var rows = read("klab:opendata:gbif:occurrences#taxon=FAUNA:5WZLF&qualifyTaxon=true&start=2026-01-01&end=2026-01-08&limit=1",
            "s2(1){bbox=[26 30 -35 -30],proj=EPSG:4326}", scope);
        var row = rows.getFirst();
        assertTrue(row.identity().toString().startsWith("opendata:gbif:occurrence:"));
        assertEquals("5WZLF", row.metadata().get("gbif:acceptedTaxonId"));
        assertEquals("https://www.checklistbank.org/dataset/" + pin + "/taxon/5WZLF", row.metadata().get("gbif:taxonReference"));
        assertEquals(List.of("FAUNA:[5WZLF]"), row.objectPredicates());
        System.out.println("GBIF " + row.identity() + " reconciled by " + row.metadata().get("gbif:taxonReference"));
      } finally { provider.releaseConfiguration(session); }
    }
  }
}

