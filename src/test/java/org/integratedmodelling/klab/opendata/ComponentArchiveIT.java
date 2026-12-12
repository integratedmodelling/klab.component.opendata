package org.integratedmodelling.klab.opendata;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.integratedmodelling.common.data.SerializingDataBuilder;
import org.integratedmodelling.klab.api.collections.Parameters;
import org.integratedmodelling.klab.api.data.Version;
import org.integratedmodelling.klab.api.geometry.Geometry;
import org.integratedmodelling.klab.api.knowledge.Artifact;
import org.integratedmodelling.klab.api.knowledge.Concept;
import org.integratedmodelling.klab.api.knowledge.Observable;
import org.integratedmodelling.klab.api.knowledge.Resource;
import org.integratedmodelling.klab.api.knowledge.Urn;
import org.integratedmodelling.klab.api.scope.Scope;
import org.integratedmodelling.klab.api.services.KlabService;
import org.integratedmodelling.klab.components.ComponentRegistry;
import org.integratedmodelling.klab.configuration.ServiceConfiguration;
import org.integratedmodelling.klab.services.base.BaseService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Run after package. Loads the PF4J archive into an isolated real component registry. */
class ComponentArchiveIT {
  @Test void installsAndBindsTheHostEndpoint(@TempDir Path temp) throws Exception {
    ServiceConfiguration.injectInstantiators();
    var host = mock(BaseService.class);
    when(host.serviceType()).thenReturn(KlabService.Type.RUNTIME);
    when(host.serviceId()).thenReturn("opendata-test");
    var capabilities = mock(KlabService.ServiceCapabilities.class);
    when(capabilities.getType()).thenReturn(KlabService.Type.RUNTIME);
    when(capabilities.getServiceId()).thenReturn("opendata-test");
    when(host.capabilities(null)).thenReturn(capabilities);
    var requests = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/interpreter", exchange -> {
      try (exchange) {
        requests.incrementAndGet();
        byte[] body = "{\"elements\":[{\"type\":\"node\",\"id\":12,\"lon\":2,\"lat\":3}]}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      }
    });
    server.start();
    var registry = ComponentRegistry.ownedBootstrap(host, null, temp.resolve("host"));
    try (var archives = Files.newDirectoryStream(Path.of("target"), "*-component-*.jar")) {
      var archive = archives.iterator().next();
      assertNotNull(registry.registerComponent(archive.toFile(), null));
      var adapter = registry.getAdapter("opendata", Version.ANY_VERSION, null);
      assertNotNull(adapter);
      assertTrue(adapter.getAdapterInfo().isUniversal());
      assertTrue(adapter.isEmbeddable());
      assertEquals(Artifact.Type.EVENT, adapter.resourceType(Urn.of("klab:opendata:gdacs:all")));
      assertEquals(Artifact.Type.EVENT, adapter.resourceType(Urn.of("klab:opendata:usgs:earthquakes")));
      assertEquals(Artifact.Type.OBJECT, adapter.resourceType(Urn.of("klab:opendata:gbif:occurrences")));
      var urn = Urn.of("klab:opendata:osm:points");
      assertEquals(Artifact.Type.OBJECT, adapter.resourceType(urn));
      registry.saveAdapterSettings(registry.getAdapterSettings().getFirst().id(),
          Map.of("overpassUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/interpreter"));
      assertEquals(0, requests.get());
      var resource = Resource.builder(urn.toString()).withAdapterType("opendata").withType(Artifact.Type.OBJECT).build();
      var geometry = Geometry.create("s2(1){bbox=[0 10 0 10],proj=EPSG:4326}");
      var target = mock(Observable.class);
      when(target.getSemantics()).thenReturn(mock(Concept.class));
      when(target.getUrn()).thenReturn("earth:Feature");
      var builder = new SerializingDataBuilder("features", target, null, geometry, null);
      assertTrue(adapter.encode(resource, geometry, null, builder, null, null, target, urn, Parameters.create(), mock(Scope.class)));
      assertEquals("opendata:osm:node:12", builder.build().children().getFirst().identity().toString());
      assertEquals(1, requests.get());
    } finally {
      registry.closeOwnedBootstrap();
      server.stop(0);
    }
  }
}

