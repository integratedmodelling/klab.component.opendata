package org.integratedmodelling.klab.opendata;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.integratedmodelling.common.data.SerializingDataBuilder;
import org.integratedmodelling.klab.api.data.Data;
import org.integratedmodelling.klab.api.geometry.Geometry;
import org.integratedmodelling.klab.api.knowledge.Artifact;
import org.integratedmodelling.klab.api.knowledge.Concept;
import org.integratedmodelling.klab.api.knowledge.Observable;
import org.integratedmodelling.klab.api.knowledge.Resource;
import org.integratedmodelling.klab.api.knowledge.Urn;
import org.integratedmodelling.klab.api.knowledge.observation.scale.Scale;
import org.integratedmodelling.klab.api.knowledge.observation.scale.space.Projection;
import org.integratedmodelling.klab.api.scope.Scope;
import org.integratedmodelling.klab.api.services.Reasoner;
import org.integratedmodelling.klab.api.services.reasoner.objects.AuthorityMatchRequest;
import org.integratedmodelling.klab.configuration.ServiceConfiguration;
import org.integratedmodelling.klab.runtime.scale.space.ShapeImpl;
import org.integratedmodelling.klab.utilities.Utils;
import org.junit.jupiter.api.*;

class OpenDataAdapterTest {
  private static final String SPACE = "s2(1){bbox=[0 10 0 10],proj=EPSG:4326}";
  private static final String JANUARY = "T0(1){ttype=PHYSICAL,tstart=1704067200000,tend=1706745600000}" + SPACE;
  private static final String CREDIT = "Global Disaster Alert and Coordination System (GDACS)";
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final AtomicLong bytes = new AtomicLong();
  private final OpenDataAdapter adapter = new OpenDataAdapter();
  private HttpServer server;
  private Map<String, Object> settings;
  private volatile Function<Request, String> response;
  private Observable individual;

  record Request(String path, Map<String, String> parameters) {}

  @BeforeAll static void configure() { ServiceConfiguration.injectInstantiators(); }

  @BeforeEach void open() throws IOException {
    individual = mock(Observable.class);
    when(individual.getSemantics()).thenReturn(mock(Concept.class));
    when(individual.getUrn()).thenReturn("earth:Feature");
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        String query = exchange.getRequestMethod().equals("POST")
            ? new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
            : exchange.getRequestURI().getRawQuery();
        Map<String, String> fields = new LinkedHashMap<>();
        for (String part : query == null ? new String[0] : query.split("&")) {
          var kv = part.split("=", 2);
          fields.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        var request = new Request(exchange.getRequestURI().getPath(), fields);
        requests.add(request);
        String content = response.apply(request);
        if (content == null) {
          exchange.sendResponseHeaders(204, -1);
          return;
        }
        byte[] payload = content.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, payload.length);
        exchange.getResponseBody().write(payload);
        bytes.addAndGet(payload.length);
      }
    });
    server.start();
    String base = "http://127.0.0.1:" + server.getAddress().getPort();
    settings = Map.of("overpassUrl", base + "/osm", "gdacsUrl", base + "/gdacs/", "eonetUrl", base + "/eonet",
        "gbifUrl", base + "/gbif", "usgsCatalogUrl", base + "/catalog", "usgsFeedUrl", base + "/feeds/");
  }

  @AfterEach void close() { server.stop(0); }

  List<Data> encode(String urn, Geometry geometry) throws IOException {
    return encode(urn, geometry, null);
  }

  List<Data> encode(String urn, Geometry geometry, Scope scope) throws IOException {
    var id = Urn.of(urn);
    var resource = Resource.builder(urn).withAdapterType("opendata").withType(adapter.type(id)).build();
    var output = new SerializingDataBuilder("features", individual, null, geometry, null);
    adapter.encode(resource, id, Scale.create(geometry), individual, output, scope, settings);
    return output.build().children();
  }

  private static String collection(String... features) {
    return "{\"type\":\"FeatureCollection\",\"features\":[" + String.join(",", features) + "]}";
  }

  static String gdacs(String type, long id, int x, String first, String last) {
    return """
        {"type":"Feature","properties":{"eventtype":"%s","eventid":%d,"name":"Hazard","episodeid":99,
        "fromdate":"%s","todate":"%s","alertlevel":"Green"},
        "geometry":{"type":"Point","coordinates":[%d,5]}}
        """.formatted(type, id, first, last, x);
  }

  static String eonet(String time, int x) {
    return """
        {"type":"Feature","properties":{"id":"EONET_42","title":"Storm","closed":"2024-01-21T00:00:00Z",
        "date":"%s","sources":[{"id":"JTWC"}],"categories":[{"id":"severeStorms"}]},
        "geometry":{"type":"Point","coordinates":[%d,5]}}
        """.formatted(time, x);
  }

  @Test void discoveryIsLocalAndSpatialSupportIsRequired() {
    assertEquals(Artifact.Type.EVENT, adapter.type(Urn.of("klab:opendata:usgs:earthquakes")));
    assertEquals(Artifact.Type.OBJECT, adapter.type(Urn.of("klab:opendata:gbif:occurrences")));
    assertEquals(Artifact.Type.EVENT, adapter.type(Urn.of("klab:opendata:gdacs:all")));
    assertEquals(Artifact.Type.EVENT, adapter.type(Urn.of("klab:opendata:eonet:severeStorms")));
    assertEquals(Artifact.Type.OBJECT, adapter.type(Urn.of("klab:opendata:osm:polygons")));
    assertThrows(IllegalArgumentException.class, () -> adapter.type(Urn.of("klab:opendata:osm:buildings")));
    assertThrows(IllegalArgumentException.class, () -> encode("klab:opendata:osm:points", Geometry.create("1")));
    assertTrue(requests.isEmpty());
  }

  @Test void oneOverpassReadEmitsThirteenSubjects() throws IOException {
    String nodes = IntStream.rangeClosed(1, 13).mapToObj(i ->
        "{\"type\":\"node\",\"id\":" + i + ",\"lat\":2,\"lon\":3,\"tags\":{\"amenity\":\"cafe\"}}")
        .collect(Collectors.joining(","));
    String payload = "{\"elements\":[" + nodes + "]}";
    response = request -> payload;
    long[] warm = new long[3];
    for (int i = 0; i <= warm.length; i++) {
      long before = System.nanoTime();
      var children = encode("klab:opendata:osm:points#amenity=cafe", Geometry.create(SPACE));
      if (i > 0) warm[i - 1] = System.nanoTime() - before;
      assertEquals(13, children.size());
      assertEquals("opendata:osm:node:13", children.getLast().identity().toString());
      assertEquals("cafe", children.getFirst().metadata().get("amenity"));
      assertEquals(i + 1, requests.size());
      assertEquals((long) (i + 1) * payload.getBytes(StandardCharsets.UTF_8).length, bytes.get());
    }
    var query = requests.getFirst().parameters.get("data");
    assertTrue(query.contains("[bbox:0,0,10,10]"), query);
    assertTrue(query.contains("node[\"amenity\"=\"cafe\"]"), query);
    Arrays.sort(warm);
    System.out.printf("13 OSM subjects, 1 request, %d response bytes; warm median %.2f ms (%.2f to %.2f)%n",
        bytes.get() / 4, warm[1] / 1e6, warm[0] / 1e6, warm[2] / 1e6);
  }

  @Test void filterUsesTheActualShapeAndOverpassLinesKeepAllVertices() throws IOException {
    var triangle = Scale.create(ShapeImpl.create("POLYGON ((0 0,10 0,0 10,0 0))", Projection.getLatLon()));
    response = request -> """
        {"elements":[{"type":"way","id":9,"geometry":[{"lat":1,"lon":1},{"lat":2,"lon":2},{"lat":9,"lon":9}]},
        {"type":"way","id":10,"geometry":[{"lat":8,"lon":8},{"lat":9,"lon":9}]}]}
        """;
    var result = encode("klab:opendata:osm:lines", triangle);
    assertEquals(1, result.size());
    assertEquals(3, Utils.Space.getStandardizedJTSShape(result.getFirst().geometry()).getNumPoints());
  }

  @Test void multipolygonJoinsReversedMembersAndKeepsHoles() throws IOException {
    response = request -> """
        {"elements":[{"type":"relation","id":12,"tags":{"type":"multipolygon","name":"Reserve"},"members":[
        {"type":"way","role":"outer","geometry":[{"lon":1,"lat":1},{"lon":9,"lat":1},{"lon":9,"lat":9}]},
        {"type":"way","role":"outer","geometry":[{"lon":1,"lat":1},{"lon":1,"lat":9},{"lon":9,"lat":9}]},
        {"type":"way","role":"inner","geometry":[{"lon":3,"lat":3},{"lon":5,"lat":3},{"lon":5,"lat":5},{"lon":3,"lat":5},{"lon":3,"lat":3}]}]}]}
        """;
    var child = encode("klab:opendata:osm:polygons", Geometry.create(SPACE)).getFirst();
    assertEquals(60.0, Utils.Space.getStandardizedJTSShape(child.geometry()).getArea(), 1e-8);
  }

  @Test void selectorsAndNativeQueriesUseTheContext() {
    var box = new org.locationtech.jts.geom.Envelope(-6, 9, 20, 32);
    var q = OsmQuery.build("points", Map.of("addr:city", "A&B"), "na[amenity=cafe,pub][name=\"A*\"], n[height>=12]", null, box);
    assertTrue(q.contains("[bbox:20,-6,32,9]"));
    assertTrue(q.contains("[\"addr:city\"=\"A&B\"]"));
    assertTrue(q.contains("^(cafe|pub)$"));
    assertTrue(q.contains("^(A.*)$"));
    assertTrue(q.contains("number(t[\"height\"]) >= 12"));
    assertTrue(OsmQuery.build("lines", Map.of(), null, "way[highway]({{bbox}});", box)
        .contains("way[highway](20,-6,32,9);"));
    assertThrows(IllegalArgumentException.class, () -> OsmQuery.build("lines", Map.of(), "w[highway", null, box));
  }

  @Test void allGdacsPagesPreserveSourceTypeAndStableIdentity() throws IOException {
    var eq = gdacs("EQ", 17, 3, "2024-01-02T03:04:05", "2024-01-02T03:04:05");
    var fl = gdacs("FL", 17, 4, "2023-12-29T00:00:00", "2024-01-03T00:00:00");
    var other = gdacs("NEW", 9, 4, "2024-01-04T00:00:00", "2024-01-05T00:00:00");
    var outside = gdacs("TC", 3, 80, "2024-01-04T00:00:00", "2024-01-05T00:00:00");
    var late = gdacs("WF", 1, 4, "2024-02-01T00:00:00", "2024-02-02T00:00:00");
    response = request -> switch (request.parameters.get("pagenumber")) {
      case "1" -> collection(eq, fl);
      case "2" -> collection(outside, other);
      default -> collection(late);
    };
    var result = encode("klab:opendata:gdacs:all#pagesize=2&predicate.eq=hazard:Seismic&predicate.fl=hazard:Riverine",
        Geometry.create(JANUARY));
    assertEquals(List.of("EQ", "FL", "NEW"), result.stream().map(c -> c.metadata().get("eventtype")).toList());
    assertEquals(List.of(List.of("hazard:Seismic"), List.of("hazard:Riverine"), List.of()),
        result.stream().map(Data::objectPredicates).toList());
    assertEquals(true, result.getFirst().metadata().get(org.integratedmodelling.klab.api.digitaltwin.ObservedEvent.SOURCE_REPORTED));
    assertEquals(3, result.stream().map(c -> c.identity().toString()).distinct().count());
    assertEquals(CREDIT, result.getFirst().metadata().get("im:attribution"));
    var t = Scale.create(result.getFirst().geometry()).getTime();
    assertEquals(Instant.parse("2024-01-02T03:04:05Z").toEpochMilli(), t.getStart().getMilliseconds());
    assertEquals(t.getStart().getMilliseconds() + 1, t.getEnd().getMilliseconds());
    assertEquals(3, requests.size());
    for (var req : requests) {
      assertEquals("/gdacs/SEARCH", req.path);
      assertFalse(req.parameters.containsKey("eventlist"));
      assertEquals("2024-01-01", req.parameters.get("fromdate"));
      assertEquals("2024-01-31", req.parameters.get("todate"));
    }
    response = request -> collection(eq);
    var typed = encode("klab:opendata:gdacs:eq", Geometry.create(JANUARY));
    assertEquals("EQ", requests.getLast().parameters.get("eventlist"));
    assertEquals(result.getFirst().identity().toString(), typed.getFirst().identity().toString());
  }

  @Test void liveInvocationsRequeryAndRepeatedPagesFail() throws IOException {
    response = req -> collection(gdacs("VO", 22, 4, "2024-01-01T00:00:00","2024-01-02T00:00:00"));
    for (int i = 0; i < 2; i++) encode("klab:opendata:gdacs:all", Geometry.create(SPACE));
    assertEquals(2, requests.size());
    assertEquals("/gdacs/LATEST", requests.getLast().path);
    assertTrue(requests.getLast().parameters.containsKey("datemodified"));
    assertFalse(requests.getLast().parameters.containsKey("eventlist"));
    assertThrows(IOException.class, () -> encode("klab:opendata:gdacs:all#pagesize=1", Geometry.create(SPACE)));
  }

  @Test void eonetDatedFixesProduceOneLocalizedEventAndLiveUsesLatestFix() throws IOException {
    response = request -> collection(eonet("2024-01-20T00:00:00Z", 50), eonet("2024-01-01T00:00:00Z", 2));
    var child = encode("klab:opendata:eonet:severeStorms#source=JTWC", Geometry.create(JANUARY));
    assertEquals(1, child.size());
    assertEquals("opendata:eonet:event:EONET_42", child.getFirst().identity().toString());
    assertEquals("0,10,10,0", requests.getFirst().parameters.get("bbox"));
    assertEquals("all", requests.getFirst().parameters.get("status"));
    assertEquals("severeStorms", requests.getFirst().parameters.get("category"));
    assertEquals("JTWC", requests.getFirst().parameters.get("source"));
    assertTrue(encode("klab:opendata:eonet:severeStorms#status=all", Geometry.create(SPACE)).isEmpty());
    response = req -> collection();
    assertTrue(encode("klab:opendata:eonet:wildfires", Geometry.create(SPACE)).isEmpty());
    assertEquals("open", requests.getLast().parameters.get("status"));
  }

  @Test void repeatedOpenEonetReportsKeepTheirObservedIntervalAndIdentity() throws IOException {
    response = req -> collection("""
        {"type":"Feature","properties":{"id":"EONET_42","closed":null,
        "geometryDates":["2024-01-02T18:00:00Z","2024-01-03T18:00:00Z"]},
        "geometry":{"type":"LineString","coordinates":[[1,5],[9,5]]}}
        """);
    var urn = "klab:opendata:eonet:severeStorms";
    var first = encode(urn, Geometry.create(SPACE)).getFirst();
    var repeated = encode(urn, Geometry.create(SPACE)).getFirst();
    var time = Scale.create(first.geometry()).getTime();
    assertEquals(Instant.parse("2024-01-02T18:00:00Z").toEpochMilli(), time.getStart().getMilliseconds());
    assertEquals(Instant.parse("2024-01-03T18:00:00.001Z").toEpochMilli(), time.getEnd().getMilliseconds());
    assertEquals(first.identity().toString(), repeated.identity().toString());
    assertEquals(first.geometry().encode(), repeated.geometry().encode());
    assertEquals(2, requests.size());
  }

  @Test void datedTrackIncludesReportedPositionsAfterAnApproximateClosureDate() throws IOException {
    response = req -> collection("""
        {"type":"Feature","properties":{"id":"EONET_42","closed":"2024-01-03T00:00:00Z",
        "geometryDates":["2024-01-02T18:00:00Z","2024-01-03T18:00:00Z"]},
        "geometry":{"type":"LineString","coordinates":[[1,5],[9,5]]}}
        """);
    var child = encode("klab:opendata:eonet:severeStorms#start=2024-01-03T12:00:00Z&end=2024-01-03T18:00:00Z",
        Geometry.create(SPACE)).getFirst();
    var support = Scale.create(child.geometry());
    assertEquals(Instant.parse("2024-01-03T18:00:00.001Z").toEpochMilli(), support.getTime().getEnd().getMilliseconds());
    var box = Utils.Space.getStandardizedJTSShape(support).getEnvelopeInternal();
    assertEquals(7, box.getMinX(), 1e-5);
    assertEquals(9, box.getMaxX(), 1e-5);
  }

  @Test void upstreamFailureIsDistinctFromAnEmptyObservation() {
    response = request -> "{\"elements\":[],\"remark\":\"runtime error: Query timed out\"}";
    assertThrows(IOException.class, () -> encode("klab:opendata:osm:lines", Geometry.create(SPACE)));
    response = request -> "{\"type\":\"FeatureCollection\"}";
    assertThrows(IOException.class, () -> encode("klab:opendata:gdacs:all", Geometry.create(SPACE)));
  }

  private static String quake(String id, String type, int x, long time, double mag) {
    return """
        {"type":"Feature","id":"%s","properties":{"type":"%s","title":"A quake","mag":%s,"time":%d,"updated":1705000000000},
         "geometry":{"type":"Point","coordinates":[%d,5,12.5]}}
        """.formatted(id, type, mag, time, x);
  }

  @Test void usgsFeedAndCatalogUseOneIdentityAndRetainHypocentralDepth() throws IOException {
    long time = Instant.parse("2024-01-02T03:04:05.678Z").toEpochMilli();
    String eq = quake("us123", "earthquake", 2, time, 4.5);
    response = r -> collection(quake("other", "quarry blast", 2, time, 5), quake("small", "earthquake", 4, time, 2), eq);
    var feed = encode("klab:opendata:usgs:earthquakes#feed=week&minmagnitude=4", Geometry.create(SPACE));
    assertEquals(1, feed.size());
    assertEquals("/feeds/all_week.geojson", requests.getFirst().path());
    assertEquals(12.5, ((Number) feed.getFirst().metadata().get("depthKm")).doubleValue());
    assertEquals(true, feed.getFirst().metadata().get(org.integratedmodelling.klab.api.digitaltwin.ObservedEvent.SOURCE_REPORTED));
    var recorded = Scale.create(feed.getFirst().geometry()).getTime();
    assertEquals(time, recorded.getStart().getMilliseconds());
    assertEquals(time + 1, recorded.getEnd().getMilliseconds());
    response = r -> switch (r.parameters().get("offset")) {
      case "1" -> collection(quake("outside", "earthquake", 42, time, 7), eq);
      case "3" -> collection(quake("later", "earthquake", 2, Instant.parse("2024-02-01T00:00:00Z").toEpochMilli(), 6));
      default -> throw new AssertionError(r);
    };
    var historical = encode("klab:opendata:usgs:earthquakes#pagesize=2&minmagnitude=4", Geometry.create(JANUARY));
    assertEquals(List.of(feed.getFirst().identity().toString()), historical.stream().map(row -> row.identity().toString()).toList());
    assertEquals("opendata:usgs:earthquake:us123", historical.getFirst().identity().toString());
    var p = requests.getLast().parameters();
    assertEquals("earthquake", p.get("eventtype"));
    assertEquals("0", p.get("minlongitude"));
    assertEquals("2024-01-01T00:00:00Z", p.get("starttime"));
    assertEquals("4", p.get("minmagnitude"));
    response = r -> null;
    assertTrue(encode("klab:opendata:usgs:earthquakes", Geometry.create(JANUARY)).isEmpty());
    assertEquals("204", requests.getLast().parameters().get("nodata"));
  }

  private static String occurrence(long key, double x, String date, String name) {
    var row = ProviderHttp.JSON.createObjectNode();
    row.put("key", key).put("decimalLatitude", 2).put("decimalLongitude", x).put("eventDate", date);
    row.put("taxonKey", 123456).put("datasetKey", "publisher").put("license", "CC BY 4.0");
    if (name != null) {
      var col = row.putObject("classifications").putObject(GbifTaxonomy.CHECKLIST);
      col.putObject("acceptedUsage").put("key", "CURRENT").put("name", name).put("rank", "SPECIES");
      col.putArray("classification").addObject().put("rank", "KINGDOM").put("name", "Animalia");
    }
    return row.toString();
  }

  @Test void thirteenEarthquakesUseOneCatalogPage() throws IOException {
    long origin = Instant.parse("2024-01-02T03:04:05.678Z").toEpochMilli();
    String body = collection(IntStream.rangeClosed(1, 13).mapToObj(i ->
        quake("us" + i, "earthquake", 2, origin + i, 4.5)).toArray(String[]::new));
    response = request -> body;
    var times = new long[3];
    for (int i = 0; i <= times.length; i++) {
      long start = System.nanoTime();
      var observations = encode("klab:opendata:usgs:earthquakes", Geometry.create(JANUARY));
      if (i > 0) times[i - 1] = System.nanoTime() - start;
      assertEquals(13, observations.size());
      assertEquals(i + 1, requests.size());
    }
    Arrays.sort(times);
    System.out.printf("13 USGS events, 1 catalog page, %d bytes, warm median %.2f ms (%.2f to %.2f)%n",
        bytes.get() / 4, times[1] / 1e6, times[0] / 1e6, times[2] / 1e6);
  }

  private static String page(int offset, boolean last, String... rows) {
    return "{\"offset\":" + offset + ",\"endOfRecords\":" + last + ",\"results\":[" + String.join(",", rows) + "]}";
  }

  private Scope taxonScope(List<AuthorityMatchRequest> calls) {
    var scope = mock(Scope.class);
    var reasoner = mock(Reasoner.class);
    when(scope.getService(Reasoner.class)).thenReturn(reasoner);
    when(reasoner.matchAuthorityIdentities(any(), same(scope))).thenAnswer(call -> {
      AuthorityMatchRequest request = call.getArgument(0);
      calls.add(request);
      assertEquals("klab.authority.taxa", request.providerUrn());
      assertEquals("FAUNA", request.authority());
      var matches = request.inputs().stream().map(input -> {
        if ("Other animal".equals(input.fields().get("scientificName"))) return new AuthorityMatchRequest.Match(null, null, null);
        return new AuthorityMatchRequest.Match("5WZLF", "Carcharodon carcharias",
            "https://www.checklistbank.org/dataset/123/taxon/5WZLF");
      }).toList();
      return new AuthorityMatchRequest.Result("FAUNA", "release-fixture", matches);
    });
    return scope;
  }

  @Test void gbifReconcilesEachDistinctNameOnceAcrossPagesInTheSelectedRelease() throws IOException {
    var calls = new ArrayList<AuthorityMatchRequest>();
    var scope = taxonScope(calls);
    String shark = "Carcharodon carcharias";
    response = r -> switch (r.parameters().get("offset")) {
      case "0" -> page(0, false, occurrence(5000000001L, 3, "2024-01", shark), occurrence(2, 6, "2024-01", shark));
      case "2" -> page(2, false, occurrence(3, 5, "2024-01", shark), occurrence(4, 55, "2024-01", "Out of bounds"));
      default -> page(4, true, occurrence(5, 6, "2024-01", "Other animal"), occurrence(6, 6, "2024-02", "Too late"));
    };
    var rows = encode("klab:opendata:gbif:occurrences#taxon=FAUNA:SYN&qualifyTaxon=true&pagesize=2", Geometry.create(JANUARY), scope);
    assertEquals(3, rows.size());
    assertEquals("opendata:gbif:occurrence:5000000001", rows.getFirst().identity().toString());
    assertEquals(List.of("FAUNA:[5WZLF]"), rows.getFirst().objectPredicates());
    var metadata = rows.getFirst().metadata();
    assertEquals("CURRENT", metadata.get("gbif:indexedTaxonKey"));
    assertEquals("5WZLF", metadata.get("gbif:acceptedTaxonId"));
    assertEquals("publisher", metadata.get("datasetKey"));
    assertFalse(metadata.containsKey(org.integratedmodelling.klab.api.digitaltwin.ObservedEvent.SOURCE_REPORTED));
    assertEquals(Instant.parse("2024-02-01T00:00:00Z").toEpochMilli(), Scale.create(rows.getFirst().geometry()).getTime().getEnd().getMilliseconds());
    assertEquals(3, calls.size());
    assertEquals("SYN", calls.getFirst().inputs().getFirst().code());
    assertEquals("Animalia", calls.get(1).inputs().getFirst().fields().get("kingdom"));
    assertEquals("release-fixture", calls.getLast().revision());
    assertEquals(3, requests.size());
    for (var r : requests) {
      assertEquals(GbifTaxonomy.CHECKLIST, r.parameters().get("checklistKey"));
      assertFalse(r.parameters().containsKey("taxonKey"));
      assertEquals(shark, r.parameters().get("scientificName"));
      assertEquals("2024-01-01,2024-01-31", r.parameters().get("eventDate"));
    }
  }

  @Test void gbifUnmatchedAndUndatedRecordsNeverAcquireAnAuthorityIdentity() throws IOException {
    var calls = new ArrayList<AuthorityMatchRequest>();
    var scope = taxonScope(calls);
    response = r -> page(0, true, occurrence(1, 3, "", null), occurrence(2, 4, "2024-01-01/2024-01-03", "Other animal"));
    var rows = encode("klab:opendata:gbif:occurrences#authority=FAUNA&qualifyTaxon=true", Geometry.create(SPACE), scope);
    assertEquals(2, rows.size());
    assertTrue(rows.stream().allMatch(row -> row.objectPredicates().isEmpty() && "unmatched".equals(row.metadata().get("gbif:taxonMatch"))));
    assertEquals(Instant.parse("2024-01-04T00:00:00Z").toEpochMilli(), Scale.create(rows.getLast().geometry()).getTime().getEnd().getMilliseconds());
    assertThrows(IllegalArgumentException.class, () -> encode("klab:opendata:gbif:occurrences#taxonKey=123", Geometry.create(SPACE), scope));
    int pagesRead = requests.size();
    assertThrows(IllegalArgumentException.class, () ->
        encode("klab:opendata:gbif:occurrences#authority=FAUNA&family=Lamnidae", Geometry.create(SPACE), scope));
    assertEquals(pagesRead, requests.size());
    assertTrue(encode("klab:opendata:gbif:occurrences#authority=FAUNA&scientificName=Carcharodon&phylum=Chordata&key=99",
        Geometry.create(SPACE), scope).isEmpty());
    assertEquals("Chordata", calls.getLast().inputs().getFirst().fields().get("phylum"));
    response = r -> page(5, false);
    assertThrows(IOException.class, () -> encode("klab:opendata:gbif:occurrences#authority=FAUNA", Geometry.create(SPACE), scope));
  }

  @Test void currentSynonymIsReconciledUsingItsOwnNameAndLowConfidenceMatchesRemainUnqualified() throws IOException {
    var col = ProviderHttp.JSON.readTree("""
        {"taxonomicStatus":"SYNONYM","usage":{"key":"NEW","name":"Earlier name","rank":"SPECIES"},
         "acceptedUsage":{"key":"OTHER","name":"Merged species","rank":"SPECIES"}}
        """);
    assertEquals("Earlier name", GbifTaxonomy.hints(col).fields().get("scientificName"));
    ((com.fasterxml.jackson.databind.node.ObjectNode) col).putArray("issues").add("TAXON_MATCH_HIGHERRANK");
    assertNull(GbifTaxonomy.hints(col));
  }

  @Test void aSmallLimitDoesNotTriggerOnePagePerRejectedOccurrence() throws IOException {
    var calls = new ArrayList<AuthorityMatchRequest>();
    var scope = taxonScope(calls);
    response = r -> r.parameters().get("offset").equals("0")
        ? page(0, false, occurrence(1, 50, "2024-01", "Out of bounds"))
        : page(1, true, occurrence(2, 60, "2024-01", "Out of bounds"), occurrence(3, 5, "2024-01", "Corvus corax"));
    assertEquals(1, encode("klab:opendata:gbif:occurrences#authority=FAUNA&pagesize=20&limit=1",
        Geometry.create(SPACE), scope).size());
    assertEquals(List.of("1", "20"), requests.stream().map(r -> r.parameters().get("limit")).toList());
    assertEquals(2, calls.size());
  }

  @Test void thirteenGbifRecordsShareOneReconciliation() throws IOException {
    var calls = new ArrayList<AuthorityMatchRequest>();
    var scope = taxonScope(calls);
    String payload = page(0, true, IntStream.rangeClosed(1, 13).mapToObj(i ->
        occurrence(i, 3, "2024-01-01", "Carcharodon carcharias")).toArray(String[]::new));
    response = request -> payload;
    var times = new long[3];
    for (int i = 0; i <= times.length; i++) {
      long start = System.nanoTime();
      var rows = encode("klab:opendata:gbif:occurrences#authority=FAUNA", Geometry.create(SPACE), scope);
      if (i > 0) times[i - 1] = System.nanoTime() - start;
      assertEquals(13, rows.size());
      assertEquals(2 * (i + 1), calls.size());
      assertEquals(1, calls.getLast().inputs().size());
      assertEquals(i + 1, requests.size());
    }
    Arrays.sort(times);
    System.out.printf("13 GBIF records, 1 occurrence page, 1 authority check, 1 reconciliation, %d bytes, warm median %.2f ms (%.2f to %.2f)%n",
        bytes.get() / 4, times[1] / 1e6, times[0] / 1e6, times[2] / 1e6);
  }
}

