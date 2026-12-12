# k.LAB open data component

The universal `opendata` adapter instantiates OpenStreetMap features and GBIF occurrence records as Subjects, and GDACS, NASA EONET and USGS reports as Events. The model supplies the observable. Each child receives its singular meaning, source identity, geographic footprint and source attributes. Dated records carry their own time extent.

| Resource URN | Individuals |
| --- | --- |
| `klab:opendata:osm:points` | OSM nodes |
| `klab:opendata:osm:lines` | OSM ways as lines, including closed ways |
| `klab:opendata:osm:polygons` | OSM multipolygon and boundary relations |
| `klab:opendata:gdacs:all` | All GDACS disaster types |
| `klab:opendata:gdacs:eq` | One GDACS event type, using its code |
| `klab:opendata:eonet:severeStorms` | One EONET category, using its case-sensitive category ID |
| `klab:opendata:usgs:earthquakes` | Earthquake Events from the USGS catalog or summary feeds |
| `klab:opendata:gbif:occurrences` | Georeferenced biodiversity occurrence records classified through the worldview’s TAXA authority |

The adapter translates the observation's spatial extent to WGS84 and tests features against its actual shape. A resource lookup, type lookup or host restart makes zero requests to the public provider. Each encoder invocation reads fresh data. Runtime's temporal scheduler supplies the observation window for subsequent invocations.

## OpenStreetMap

Use a URN fragment for exact tag filters. For example, `klab:opendata:osm:points#amenity=drinking_water` selects drinking-water nodes. Join additional tag filters with `&`. Closed ways remain available through `lines`. The `polygons` selector assembles relation member ways into shells and holes, including fragmented or reversed ways and disconnected shells. Missing ring geometry or nested polygon members produce an error.

Use a k.IM parameter map for longer expressions. Substitute an observable from your worldview for `example:Road`.

```kim
model klab:opendata:osm:lines {
  query: 'w[highway=primary,secondary][name][maxspeed>=50]'
} as each example:Road;
```

The `query` parameter accepts a GeoDesk-style subset. Feature types are restricted by the URN. Use `n` for nodes, `w` for ways, `a` or `r` for polygon relations, and `*` for any type allowed by the URN. Types can be combined or omitted before a tag clause. Successive clauses are ANDed. Commas between selectors or between values in an equality clause express alternatives. The subset includes presence and absence (treating `no` as false), equality and inequality, `*` wildcards, regular expressions with `~` and `!~`, and numeric comparisons. Quote values containing punctuation or spaces. [GeoDesk query language](https://docs.geodesk.com/goql)

For native queries, supply Overpass QL statements that leave the requested elements in the default result set. The adapter supplies the JSON header, bounding box, timeout and final `out geom;`. The optional `{{bbox}}` placeholder expands to south, west, north, east. Tag filters in the URN also apply to native query results. [Overpass bounding boxes](https://dev.overpass-api.de/overpass-doc/en/full_data/bbox.html)

```kim
model klab:opendata:osm:lines {
  overpass: 'way[highway=cycleway]({{bbox}});'
} as each example:Cycleway;
```

Configure **overpassUrl** in the host's settings for the `opendata` adapter. Supply the institution's full interpreter URL, including its path. Embeddable execution uses the Runtime host's settings. Remote execution uses the Resources host's settings. The default is the public Overpass interpreter. Features include OpenStreetMap contributor attribution. [OpenStreetMap attribution and licence](https://www.openstreetmap.org/copyright)

## GDACS and NASA EONET

`klab:opendata:gdacs:all` makes one unfiltered-by-type search per page. Every emitted event has its original `eventtype`, `eventid`, alert attributes and source dates available as metadata for later characterization. The source identity includes both the hazard code and ID. An earthquake reached through `all` and through `eq` has the same identity. Different hazards can reuse the same numeric ID.

By default the component requests green, orange and red alert levels explicitly. GDACS's own default search omits green alerts. Use `alertlevel` to narrow the selection.

The model supplies the Event observable for the whole selection. Use `predicate.eq`, `predicate.fl` or another `predicate.<code>` entry in its k.IM map to assign concrete worldview traits or roles to an individual hazard type. A comma-separated `predicates` entry applies to every individual and also works with OSM and EONET. Runtime qualifies the member and resolves its characterization under the model's resolution policy. Unmapped hazards retain the base Event meaning and their original `eventtype` metadata.

A dated scale selects the GDACS SEARCH endpoint and includes events overlapping the requested time window. A live snapshot reads LATEST for updates since midnight UTC four days ago. Typed selectors are case-insensitive, including `eq`, `tc`, `fl`, `vo`, `dr` and `wf`. The service accepts `alertlevel`, `country` and `severity`. The optional `pagesize` is 1–100 and defaults to 100. The list API provides event geometries, commonly centroids. Spatial filtering uses those geometries. [GDACS API guide](https://data.gdacs.org/Documents/2025/GDACS_API_quickstart_v1.pdf) · [GDACS API reference](https://www.gdacs.org/gdacsapi/swagger/index.html)

NASA's v3 GeoJSON service receives the category, bounding box and dates. Historical queries include open and closed events. A live snapshot defaults to open events at their latest reported locations. Supported NASA parameters include `source`, `status`, `days`, `magID`, `magMin` and `magMax`. Dated fixes sharing an EONET event ID produce one individual. For an open event the native time interval runs from the first reported fix through the latest fix, so repeated reads of the same report retain the same extent. For a closed event the interval also covers its closure date. The reported footprints are selected for the requested period. Dated line geometries are localized along their track. [NASA API guide](https://eonet.gsfc.nasa.gov/docs/v3) · [Category IDs](https://eonet.gsfc.nasa.gov/api/v3/categories)

Both event sources accept `start` and `end` to narrow the observation time or supply an interval for a space-only model. A calendar end date includes that UTC day. An end timestamp is exclusive. Instantaneous events occupy one millisecond. A source event's original dates and properties are retained. The optional `limit` caps the number of matching individuals. Other attribute filters compare scalar source properties for exact equality. Put dates, query text and values containing punctuation in a k.IM map.

```kim
model klab:opendata:gdacs:all {
  start: '2024-01-01', end: '2024-01-31', alertlevel: 'Orange;Red',
  predicate.eq: 'example:Seismic', predicate.fl: 'example:Riverine'
} as each example:Disaster;

model klab:opendata:eonet:wildfires { source: 'InciWeb' } as each example:Wildfire;
```

**gdacsUrl** and **eonetUrl** are host settings for compatible mirrors. Supply the GDACS event-list base path ending in `geteventlist/` and the full EONET `events/geojson` endpoint.

## USGS earthquakes

A dated observation queries the USGS FDSN event catalog with its bounding box and UTC interval. A spatial snapshot reads the past-day summary feed. Set `feed` to `hour`, `day`, `week` or `month` to choose another period. Both paths apply the observation's exact shape, preserve the USGS event ID, and expose magnitude (`mag`), epicenter, depth in kilometres (`depthKm`), network, update time and source link when reported. The event occupies one millisecond at its reported origin time. A USGS ID produces the same k.LAB source identity on either path. Catalog aliases are available in the reported `ids` property.

```kim
model klab:opendata:usgs:earthquakes {
  start: '2019-07-06', end: '2019-07-06', minmagnitude: 7
} as each example:Earthquake;
```

Use `minmagnitude`, `maxmagnitude`, `mindepth` and `maxdepth` for inclusive numeric ranges. An exact property filter such as `#net=ci` also works. The dated catalog supports `pagesize` from 1 to 20,000 (default 500). Both paths accept `limit` on matching events. Configure **usgsCatalogUrl** with a full FDSN query endpoint and **usgsFeedUrl** with the summary-feed directory when using a mirror. [USGS catalog parameters](https://earthquake.usgs.gov/fdsnws/event/1/) · [USGS GeoJSON feeds](https://earthquake.usgs.gov/earthquakes/feed/v1.0/geojson.php)

## GBIF occurrences and TAXA

Each Subject represents one published occurrence, identified by its GBIF occurrence key. The record carries its coordinates, observation date at the available precision, and source metadata including its dataset, record URL, licence and coordinate uncertainty when available. `datasetKey` filters the publishing dataset. A spatial snapshot can include undated occurrences. A dated observation requires an overlapping record date.

```kim
model klab:opendata:gbif:occurrences {
  taxon: 'FAUNA:5WZLF', qualifyTaxon: true, limit: 25
} as each example:Occurrence;
```

`FAUNA` is the example worldview's local name for `klab.authority.taxa`. The default name is `TAXA`. Set `authority: 'FAUNA'` for a query across taxa. Supply a `taxon` locator as above, or supply `scientificName` with optional `kingdom`, `phylum`, `class`, `order`, `family`, `genus`, `rank` and `authorship` hints. The configured authority resolves the selection and owns the ChecklistBank release pin, accepted codes, synonyms and matching policy. Additional exact attribute filters use occurrence metadata such as `locality`, `stateProvince` and `catalogNumber`.

Every occurrence request explicitly selects GBIF's Catalogue of Life eXtended Release (COL XR) checklist. The adapter reconciles each distinct indexed name and its available classification through the same authority binding. GBIF's numeric backbone keys, its current COL XR usage keys and the accepted codes in a pinned release have separate meanings. Metadata preserves the current COL XR keys alongside the authoritative `gbif:taxonLocator`, `gbif:acceptedTaxonId` and release-specific `gbif:taxonReference`. Set `qualifyTaxon: true` to apply the reconciled identity to the Subject as a source-supplied predicate. An unfiltered selection retains unmatched records with `gbif:taxonMatch=unmatched`. An unavailable authority fails the query. [GBIF taxonomy interpretation](https://techdocs.gbif.org/en/data-processing/taxonomy-interpretation)

Taxon-specific searches use the accepted scientific name to find candidates in GBIF and return exact accepted-taxon matches in the pinned release. Descendant expansion is outside this selector's scope. A name missing from the current GBIF index can limit recall across releases. To examine all occurrences in an area, use the spatial query with `authority` and inspect its reconciliation metadata.

Queries request georeferenced, present occurrences without flagged geospatial issues by default. Supported provider filters include `country`, `datasetKey`, `basisOfRecord`, `occurrenceStatus`, `hasGeospatialIssue`, `institutionCode` and `license`. Use `start`, `end` and `limit` as for the event sources. `pagesize` is 1–300 (default 100). GBIF's search window is 100,000 candidates. Narrow the area, period or publishing dataset when a query exceeds it. Configure **gbifUrl** with a compatible full occurrence-search endpoint. [GBIF occurrence API](https://techdocs.gbif.org/en/openapi/v1/occurrence)

## Build and verification

Build with JDK 21 and matching k.LAB snapshots, including the URN grammar, Runtime parameter handling and the `reportedEvent` builder API. Deploy the matching Resources, Runtime, Resolver and Reasoner for source-supplied characterization. GBIF also requires the scoped authority-matching API on the Reasoner and a configured `klab.authority.taxa` component with reconciliation support. The component has a single provided production dependency on `klab.core.services`. HTTP uses the JDK. Jackson, GeoTools and JTS come from the host.

```shell
mvn clean package
```

The k.LAB packaging plugin writes the PF4J component archive under `target/` with `-component-` in the filename. After packaging, the archive test loads it into an isolated host, discovers the selectors, changes its Overpass setting and instantiates a feature through the registered adapter. The live checks cover Greenwich roads, GDACS, an Atlantic storm, the 2019 Ridgecrest earthquake and the USGS live feed. Supplying the packaged TAXA authority enables the live white-shark occurrence check. That check uses its real provider with an explicitly pinned ChecklistBank release.

```shell
mvn -Dtest=ComponentArchiveIT test
mvn -Dtest=PublicSourcesIT test
mvn -Dtest=PublicSourcesIT -DoverpassUrl=https://your-host.example/api/interpreter test
mvn -Dtest=PublicSourcesIT -DtaxaArchive=/path/to/klab.authority.taxa-component-1.0.0-SNAPSHOT.jar -DtaxaDataset=312578 test
```

Discovery makes zero provider requests. Before this change the USGS and GBIF selectors returned no records because discovery rejected them. The 13-subject OSM reference used one 863-byte response and had a warm median of 6.68 ms (6.31–6.93 ms).

| Delivered component, 13 matching records | Public API reads | Response bytes | Authority calls | Warm median (range) |
| --- | ---: | ---: | --- | --- |
| USGS catalog | 1 | 2,567 | 0 | 4.06 ms (3.40–4.24) |
| GBIF occurrences of one taxon | 1 | 4,507 | 1 binding check and 1 name reconciliation | 9.42 ms (8.70–12.21) |
| OSM control | 1 | 863 | 0 | 2.95 ms (2.52–3.17) |

`OpenDataAdapterTest` uses loopback provider fixtures, a local test implementation of the scoped authority call, one warm-up and three measured encodings with fresh builders. `PublicSourcesIT` exercises the public endpoints and the packaged TAXA provider separately.

