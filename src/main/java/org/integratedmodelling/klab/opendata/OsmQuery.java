package org.integratedmodelling.klab.opendata;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.locationtech.jts.geom.Envelope;

/** Compiles the documented feature/tag selector subset into one context-bounded Overpass query. */
final class OsmQuery {
  private static final Pattern TOKEN = Pattern.compile(
      "\\s*(\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|!~|!=|>=|<=|=~|[!,\\[\\]~=<>]|[^\\s!,\\[\\]~=<>'\"]+)");
  private final List<String> tokens = new ArrayList<>();
  private int position;

  private OsmQuery(String source) {
    var matcher = TOKEN.matcher(source.strip());
    int offset = 0;
    while (matcher.find()) {
      if (matcher.start() != offset) throw syntax();
      tokens.add(matcher.group(1));
      offset = matcher.end();
    }
    if (offset != source.strip().length() || tokens.isEmpty()) throw syntax();
  }

  static String build(String kind, Map<String, String> tags, String selector, String nativeQuery, Envelope bounds) {
    var bbox = String.join(",", decimal(bounds.getMinY()), decimal(bounds.getMinX()),
        decimal(bounds.getMaxY()), decimal(bounds.getMaxX()));
    var header = "[out:json][timeout:75][bbox:" + bbox + "];\n";
    if (nativeQuery != null) {
      if (selector != null || nativeQuery.isBlank())
        throw new IllegalArgumentException("Specify one of query or overpass");
      return header + nativeQuery.replace("{{bbox}}", bbox).stripTrailing() + "\nout geom;";
    }
    String element = switch (kind) {
      case "points" -> "node";
      case "lines" -> "way";
      case "polygons" -> "relation[\"type\"~\"^(multipolygon|boundary)$\"]";
      default -> throw new IllegalArgumentException("Unknown OSM shape " + kind);
    };
    String exact = tags.entrySet().stream()
        .map(e -> "[" + quote(e.getKey()) + "=" + quote(e.getValue()) + "]")
        .collect(Collectors.joining());
    var parser = new OsmQuery(selector == null ? "*" : selector);
    var selections = new ArrayList<String>();
    do {
      String types = parser.peek("[") ? "*" : parser.take();
      if (!types.matches("\\*|[nwra]+")) throw syntax();
      var criteria = new StringBuilder(element).append(exact);
      while (parser.consume("[")) criteria.append(parser.clause());
      boolean applies = types.equals("*") || switch (kind) {
        case "points" -> types.contains("n");
        case "lines" -> types.contains("w");
        default -> types.contains("a") || types.contains("r");
      };
      if (applies) selections.add(criteria + ";");
    } while (parser.consume(","));
    if (parser.position != parser.tokens.size()) throw syntax();
    if (selections.isEmpty()) throw new IllegalArgumentException("OSM selector does not select " + kind);
    return header + "(" + String.join("\n", selections) + ");\nout geom;";
  }

  private String clause() {
    boolean absent = consume("!");
    String key = quote(value());
    if (consume("]")) {
      return absent ? "(if:!is_tag(" + key + ") || t[" + key + "] == \"no\")"
          : "[" + key + "][" + key + "!=\"no\"]";
    }
    if (absent) throw syntax();
    String op = take();
    String first = value();
    if (List.of(">", ">=", "<", "<=").contains(op)) {
      if (!consume("]")) throw syntax();
      String numeric = new BigDecimal(first).toPlainString();
      String tag = "t[" + key + "]";
      return "(if:is_number(" + tag + ") && number(" + tag + ") " + op + " " + numeric + ")";
    }
    if (!List.of("=", "!=", "~", "!~", "=~").contains(op)) throw syntax();
    List<String> values = new ArrayList<>();
    values.add(first);
    while (consume(",")) values.add(value());
    if (!consume("]")) throw syntax();
    boolean regex = op.contains("~");
    if (!regex && values.size() == 1 && !first.contains("*"))
      return "[" + key + op + quote(first) + "]";
    String pattern = values.stream().map(v -> regex ? v : glob(v)).collect(Collectors.joining("|"));
    return "[" + key + (op.startsWith("!") ? "!~" : "~") + quote("^(" + pattern + ")$") + "]";
  }

  private String value() {
    String value = take();
    if (value.startsWith("\"") || value.startsWith("'")) {
      char delimiter = value.charAt(0);
      return value.substring(1, value.length() - 1).replace("\\" + delimiter, "" + delimiter)
          .replace("\\\\", "\\");
    }
    if (value.matches("[!,\\[\\]~=<>].*")) throw syntax();
    return value;
  }

  private boolean peek(String token) {
    return position < tokens.size() && tokens.get(position).equals(token);
  }

  private boolean consume(String token) {
    if (!peek(token)) return false;
    position++;
    return true;
  }

  private String take() {
    if (position == tokens.size()) throw syntax();
    return tokens.get(position++);
  }

  private static IllegalArgumentException syntax() {
    return new IllegalArgumentException("Invalid OSM selector: expected a feature type and [tag] clauses");
  }

  static String decimal(double number) {
    return BigDecimal.valueOf(number).stripTrailingZeros().toPlainString();
  }

  private static String glob(String value) {
    var result = new StringBuilder();
    for (char c : value.toCharArray()) {
      if (c == '*') result.append(".*");
      else {
        if (".^$[](){}|+?\\".indexOf(c) >= 0) result.append('\\');
        result.append(c);
      }
    }
    return result.toString();
  }

  private static String quote(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
  }
}

