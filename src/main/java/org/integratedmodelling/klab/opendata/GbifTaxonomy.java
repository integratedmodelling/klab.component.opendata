package org.integratedmodelling.klab.opendata;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.integratedmodelling.klab.api.scope.Scope;
import org.integratedmodelling.klab.api.services.Reasoner;
import org.integratedmodelling.klab.api.services.reasoner.objects.AuthorityIdentitySyntax;
import org.integratedmodelling.klab.api.services.reasoner.objects.AuthorityMatchRequest;
import org.integratedmodelling.klab.api.services.reasoner.objects.AuthorityMatchRequest.Input;
import org.integratedmodelling.klab.api.services.reasoner.objects.AuthorityMatchRequest.Match;

/** Reconciliation belongs to the configured Reasoner bridge. Cache only inside this invocation. */
final class GbifTaxonomy {
  static final String CHECKLIST = "7ddf754f-d193-4cc9-b351-99906754a03b";
  private static final String PROVIDER = "klab.authority.taxa";
  private static final Set<String> RANK_HINTS = Set.of("kingdom", "phylum", "class", "order", "family", "genus");
  private static final Set<String> WEAK_MATCHES = Set.of("TAXON_MATCH_NONE", "TAXON_MATCH_HIGHERRANK",
      "TAXON_MATCH_FUZZY", "TAXON_MATCH_AGGREGATE");
  private final Scope scope;
  private final Reasoner reasoner;
  private final Map<Input, Match> resolved = new HashMap<>();
  private final String authority;
  private String canonicalAuthority;
  private String revision;
  final Match selected;
  final boolean qualify;

  GbifTaxonomy(Scope scope, Map<String, String> options) {
    String local = options.remove("authority");
    String taxon = options.remove("taxon");
    String name = options.remove("scientificName");
    if (taxon != null && name != null) throw new IllegalArgumentException("Specify one GBIF taxon or scientificName");
    Input selection = null;
    if (taxon != null) {
      int split = taxon.indexOf(':');
      if (split <= 0 || local != null && !local.equals(taxon.substring(0, split)))
        throw new IllegalArgumentException("Expected a taxon locator in the selected worldview authority");
      local = taxon.substring(0, split);
      selection = new Input(AuthorityIdentitySyntax.decode(taxon.substring(split + 1)), Map.of());
    } else if (name != null) {
      var fields = new LinkedHashMap<String, String>();
      fields.put("scientificName", name);
      for (String key : List.of("kingdom", "phylum", "class", "order", "family", "genus", "rank", "authorship")) {
        String hint = options.remove(key);
        if (hint != null) fields.put(key, hint);
      }
      selection = new Input(null, fields);
    }
    authority = local == null ? "TAXA" : local;
    AuthorityIdentitySyntax.validateAuthority(authority);
    String flag = options.remove("qualifyTaxon");
    if (flag != null && !Set.of("true", "false").contains(flag))
      throw new IllegalArgumentException("qualifyTaxon must be true or false");
    qualify = Boolean.parseBoolean(flag);
    this.scope = Objects.requireNonNull(scope, "A configured TAXA authority is required for GBIF");
    reasoner = Objects.requireNonNull(scope.getService(Reasoner.class), "Missing Reasoner for GBIF taxonomy");
    // Validate the chosen binding before reading any public occurrence data, even for an empty selection.
    resolve(selection == null ? List.of() : List.of(selection));
    selected = selection == null ? null : resolved.get(selection);
    if (selected != null && (selected.id() == null || selected.label() == null || selected.label().isBlank()))
      throw new IllegalArgumentException("The selected GBIF taxon has no unambiguous identity in " + authority);
  }

  void resolvePage(Collection<Input> inputs) {
    var pending = inputs.stream().filter(Objects::nonNull).distinct().filter(i -> !resolved.containsKey(i)).toList();
    if (!pending.isEmpty()) resolve(pending);
  }

  private void resolve(List<Input> inputs) {
    var result = reasoner.matchAuthorityIdentities(new AuthorityMatchRequest(authority, PROVIDER, revision, inputs), scope);
    if (result == null || result.revision() == null || result.revision().isBlank() || result.matches().size() != inputs.size()
        || revision != null && (!revision.equals(result.revision()) || !canonicalAuthority.equals(result.authority())))
      throw new IllegalStateException("Incomplete or changed TAXA binding during occurrence query");
    AuthorityIdentitySyntax.validateAuthority(result.authority());
    canonicalAuthority = result.authority();
    revision = result.revision();
    for (int i = 0; i < inputs.size(); i++) resolved.put(inputs.get(i), result.matches().get(i));
  }

  Match match(Input input) { return resolved.get(input); }
  String locator(Match match) { return AuthorityIdentitySyntax.encode(canonicalAuthority, match.id()); }

  static Input hints(JsonNode classification) {
    for (var issue : classification.path("issues"))
      if (WEAK_MATCHES.contains(issue.asText())) return null;
    String status = classification.path("taxonomicStatus").asText("");
    if (Set.of("MISAPPLIED", "DOUBTFUL", "AMBIGUOUS").contains(status)) return null;
    // The pinned release may accept a name which the current index treats as a synonym.
    var usage = classification.path("usage");
    if (!usage.hasNonNull("name") && !status.contains("SYNONYM")) usage = classification.path("acceptedUsage");
    if (!usage.path("name").isTextual() || usage.get("name").asText().isBlank()) return null;
    var fields = new LinkedHashMap<String, String>();
    fields.put("scientificName", usage.get("name").asText());
    for (String key : List.of("rank", "authorship")) {
      String value = usage.path(key).asText("");
      if (!value.isBlank()) fields.put(key, value);
    }
    for (var level : classification.path("classification")) {
      String rank = level.path("rank").asText("").toLowerCase(Locale.ROOT);
      String name = level.path("name").asText("");
      if (RANK_HINTS.contains(rank) && !name.isBlank()) fields.put(rank, name);
    }
    String originalGenus = usage.path("genericName").asText("");
    if (!originalGenus.isBlank()) fields.put("genus", originalGenus);
    return new Input(null, fields);
  }
}
