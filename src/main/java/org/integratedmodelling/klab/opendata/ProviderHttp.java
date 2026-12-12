package org.integratedmodelling.klab.opendata;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

/** Read one feature at a time, including Overpass error remarks on otherwise successful responses. */
final class ProviderHttp {
  static final ObjectMapper JSON = new ObjectMapper();

  interface FeatureReader {
    void read(JsonNode feature) throws IOException;
  }

  record Page(int count, Integer offset, Boolean endOfRecords) {}

  static int get(URI endpoint, Map<String, String> parameters, FeatureReader reader) throws IOException {
    return getPage(endpoint, parameters, "features", false, reader).count();
  }

  static Page getPage(URI endpoint, Map<String, String> parameters, String array, boolean emptyOn204, FeatureReader reader) throws IOException {
    String query = parameters.entrySet().stream()
        .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
        .collect(Collectors.joining("&"));
    return readPage(query.isEmpty() ? endpoint : withQuery(endpoint, query), null, array, emptyOn204, reader);
  }

  static void overpass(URI endpoint, String query, FeatureReader reader) throws IOException {
    String form = "data=" + encode(query);
    if (endpoint.toASCIIString().length() + form.length() < 2000)
      readPage(withQuery(endpoint, form), null, "elements", false, reader);
    else
      readPage(endpoint, form, "elements", false, reader);
  }

  private static URI withQuery(URI endpoint, String query) {
    return URI.create(endpoint + (endpoint.getRawQuery() == null ? "?" : "&") + query);
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static Page readPage(URI uri, String post, String array, boolean emptyOn204, FeatureReader reader) throws IOException {
    var connection = (HttpURLConnection) uri.toURL().openConnection();
    connection.setConnectTimeout(15_000);
    connection.setReadTimeout(95_000);
    connection.setUseCaches(false);
    connection.setRequestProperty("Accept", "application/json, application/geo+json, */*;q=0.1");
    connection.setRequestProperty("Accept-Encoding", "gzip");
    connection.setRequestProperty("User-Agent", "k.LAB-opendata/1.0 (+https://www.integratedmodelling.org)");
    try {
      if (post != null) {
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        connection.setDoOutput(true);
        try (var request = connection.getOutputStream()) {
          request.write(post.getBytes(StandardCharsets.UTF_8));
        }
      }
      int status = connection.getResponseCode();
      if (emptyOn204 && status == HttpURLConnection.HTTP_NO_CONTENT) return new Page(0, null, null);
      if (status < 200 || status >= 300)
        throw new IOException(uri.getHost() + " returned HTTP " + status + " for " + uri.getPath());
      try (var input = connection.getInputStream();
          var body = "gzip".equalsIgnoreCase(connection.getContentEncoding()) ? new GZIPInputStream(input) : input;
          var json = JSON.createParser(body)) {
        if (json.nextToken() != JsonToken.START_OBJECT) throw new IOException("Expected a JSON object from " + uri.getHost());
        int count = 0;
        boolean found = false;
        Integer offset = null;
        Boolean end = null;
        while (json.nextToken() == JsonToken.FIELD_NAME) {
          String field = json.currentName();
          var token = json.nextToken();
          if (field.equals("remark") || field.equals("error"))
            throw new IOException(uri.getHost() + ": " + json.readValueAsTree());
          if (field.equals(array)) {
            if (token != JsonToken.START_ARRAY) throw new IOException("Invalid " + array + " array from " + uri.getHost());
            found = true;
            while (json.nextToken() == JsonToken.START_OBJECT) {
              reader.read(JSON.readTree(json));
              count++;
            }
            if (!json.hasToken(JsonToken.END_ARRAY)) throw new IOException("Invalid entry in " + array);
          } else if (array.equals("results") && field.equals("endOfRecords")) {
            end = json.getBooleanValue();
          } else if (array.equals("results") && field.equals("offset")) {
            offset = json.getIntValue();
          } else {
            json.skipChildren();
          }
        }
        if (!found || !json.hasToken(JsonToken.END_OBJECT)) throw new IOException("Incomplete " + array + " response from " + uri.getHost());
        return new Page(count, offset, end);
      }
    } finally {
      connection.disconnect();
    }
  }
}

