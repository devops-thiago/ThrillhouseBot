/*
 * Copyright 2026 Thiago Gonzaga
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.thiagogonzaga.thrillhousebot.github;

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.JsonMappers;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.DuplicateKeyException;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Parses the YAML in a repository's {@code .github/thrillhousebot.yml} into {@link RepoSettings}.
 *
 * <p>Shape (every key optional):
 *
 * <pre>{@code
 * review:
 *   ignored-files:
 *     - "docs/generated/**"
 *     - "**''/''*.snap"
 *   withheld-files:
 *     - "config/secrets.yml"
 *   path-instructions:
 *     - path: "payments/**"
 *       instructions: |
 *         Money is handled in integer cents; flag any floating-point arithmetic.
 * }</pre>
 *
 * <p>The file is untrusted input from an arbitrary repository, so parsing is deliberately
 * defensive: it reads a generic tree rather than binding to a POJO (no reflection, no type
 * coercion), bounds the document with snakeyaml loader limits, caps how many patterns and scoped
 * instruction blocks a repository may contribute, and returns {@link RepoSettings#EMPTY} for
 * anything it cannot make sense of. It never throws — a malformed config must degrade to "no
 * per-repo settings", never fail a review.
 *
 * <p>The document is loaded through snakeyaml's own {@link Yaml} rather than {@code
 * jackson-dataformat-yaml}, and only then handed to Jackson as a tree (#481). Jackson's YAML module
 * drives snakeyaml's event parser and never runs its {@code Composer} or {@code Constructor}, which
 * had two consequences: an alias reached the parser as the literal text of its name ({@code
 * *common} became a glob for a file called {@code common}, and an aliased scope path became a
 * string that passed every check and was rendered into the review prompt), and the {@link
 * LoaderOptions} nesting and alias ceilings below — enforced in those stages — did nothing at all
 * while their javadoc claimed protection. Loading through {@code Yaml} resolves aliases and merge
 * keys correctly and makes both guards real, which is why they are fixed together.
 */
final class RepoSettingsParser {

  private static final Logger log = LoggerFactory.getLogger(RepoSettingsParser.class);

  /** Ceiling on the YAML document size, guarding against an oversized or hostile config. */
  private static final int MAX_CODE_POINTS = 256 * 1024;

  /**
   * Ceiling on YAML nesting, guarding against deeply nested documents. Enforced by snakeyaml's
   * composer, which this parser now runs — the documented shape is four levels deep, so a document
   * anywhere near this is not a config anyone wrote by hand.
   */
  static final int MAX_NESTING_DEPTH = 20;

  /**
   * Ceiling on anchor/alias expansion, guarding against "billion laughs"-style blowups. Load-
   * bearing from #481 on: aliases are resolved now, so this is what bounds the expansion.
   */
  private static final int MAX_ALIASES = 50;

  /**
   * Ceiling on the node count a document reaches once every alias is written out. The alias ceiling
   * counts uses, not what they multiply to: a ladder of lists that each name the rung below twice
   * stays under fifty uses and expands to millions of nodes, which is the blowup the alias ceiling
   * was meant to refuse (#481 review). A document that spelled its aliases out could not hold more
   * nodes than code points, so this refuses only what aliases multiply past the size the resolver
   * already capped.
   */
  static final int MAX_EXPANDED_NODES = MAX_CODE_POINTS;

  /** Ceiling on how many extra ignore globs one repository may contribute. */
  static final int MAX_PATTERNS = 200;

  /** Ceiling on a single glob's length — a pathological pattern is dropped, not compiled. */
  static final int MAX_PATTERN_LENGTH = 512;

  /** Ceiling on how many path-scoped instruction blocks one repository may declare. */
  static final int MAX_PATH_SCOPES = 25;

  /** Ceiling on one scope's prose — an over-long block is dropped rather than sent to the model. */
  static final int MAX_SCOPE_INSTRUCTIONS_LENGTH = 4_000;

  /** Ceiling on the coverage-artifact name; GitHub's own artifact names are far shorter. */
  static final int MAX_ARTIFACT_NAME_LENGTH = 256;

  /** Converts the loaded object graph to a tree; no YAML of its own is parsed through it. */
  private static final ObjectMapper MAPPER = JsonMappers.create();

  private RepoSettingsParser() {}

  /**
   * The loader bounds every read runs under. {@code allowDuplicateKeys} is the one dimension that
   * varies: see {@link #readDocument}.
   */
  private static LoaderOptions loaderOptions(boolean allowDuplicateKeys) {
    var options = new LoaderOptions();
    options.setCodePointLimit(MAX_CODE_POINTS);
    options.setNestingDepthLimit(MAX_NESTING_DEPTH);
    options.setMaxAliasesForCollections(MAX_ALIASES);
    options.setAllowDuplicateKeys(allowDuplicateKeys);
    return options;
  }

  /**
   * Parses {@code yaml}, attributing the result to {@code source} (the repo-relative path it came
   * from). Returns {@link RepoSettings#EMPTY} for blank, malformed, or setting-less content.
   */
  static RepoSettings parse(String yaml, String source) {
    return read(yaml, source).settings();
  }

  /**
   * What a config file gave.
   *
   * @param settings the settings read, {@link RepoSettings#EMPTY} when there are none
   * @param withheldFilesUnread whether the file does not say what its withheld-files list is: it
   *     does not parse, is no mapping, or gives the list in a shape that is none. An absent or
   *     empty list is an answer and is not this
   */
  record Read(RepoSettings settings, boolean withheldFilesUnread) {}

  /** {@link #parse} that also says whether the withheld-files list could be read (#1959). */
  static Read read(String yaml, String source) {
    if (yaml == null || yaml.isBlank()) {
      return new Read(RepoSettings.EMPTY, false);
    }
    try {
      // Pattern match rather than isObject(): one test rejects a scalar or sequence document
      // (which carries no settings) and a null/missing root alike.
      var document = readDocument(yaml, source);
      if (!(document instanceof ObjectNode root)) {
        log.warn("Repository config {} is not a YAML mapping; ignoring it", source);
        // A file of comments alone has no node and so lists nothing; any other shape says nothing.
        return new Read(RepoSettings.EMPTY, document != null);
      }
      var review = root.path("review");
      // A review key that is there and is no mapping says nothing of the list, as a root does.
      boolean readable = review.isMissingNode() || review.isNull() || review.isObject();
      return new Read(
          settingsOf(review, source), !readable || !isPatternList(review.path("withheld-files")));
    } catch (RuntimeException e) {
      log.warn(
          "Could not parse repository config {}; continuing with the global settings only",
          source,
          e);
      return new Read(RepoSettings.EMPTY, true);
    }
  }

  /** Whether {@code node} is a shape {@link #readPatterns} reads, an absent key included. */
  private static boolean isPatternList(JsonNode node) {
    return switch (node.getNodeType()) {
      case MISSING, NULL, ARRAY, STRING -> true;
      default -> false;
    };
  }

  private static RepoSettings settingsOf(JsonNode review, String source) {
    var ignoredFiles = readPatterns(review, "ignored-files", source);
    var withheldFiles = readPatterns(review, "withheld-files", source);
    var pathInstructions = readPathInstructions(review.path("path-instructions"), source);
    var coverageArtifact = readCoverageArtifact(review.path("coverage-artifact"), source);
    var language = readLanguage(review.path("language"), source);
    var checkFailOn = readCheckFailOn(review.path("check-fail-on"), source);
    return ignoredFiles.isEmpty()
            && withheldFiles.isEmpty()
            && pathInstructions.isEmpty()
            && coverageArtifact.isEmpty()
            && language.isEmpty()
            && checkFailOn == null
        ? RepoSettings.EMPTY
        : new RepoSettings(
            ignoredFiles,
            pathInstructions,
            coverageArtifact,
            checkFailOn,
            source,
            language,
            withheldFiles);
  }

  /**
   * The document as a Jackson tree, or {@code null} when it carries no node at all (a comment-only
   * file).
   *
   * <p>Duplicate keys are read twice on purpose (#481). A repeated key is a mistake worth naming,
   * so the strict pass runs first and its rejection is what produces the warning; but refusing the
   * document over it discarded <em>every</em> setting in the file, which is a far wider blast
   * radius than the per-entry "one bad entry costs only itself" rule the rest of this parser
   * follows. The lenient re-read then keeps the file, with YAML's usual last-one-wins reading of
   * the repeated key. The second parse only ever happens on a file that is already broken.
   */
  private static JsonNode readDocument(String yaml, String source) {
    Object graph;
    try {
      graph = firstDocument(yaml, loaderOptions(false));
    } catch (DuplicateKeyException e) {
      log.warn(
          "Repository config {}: duplicate key ({}); reading the file with the last value of each"
              + " repeated key",
          source,
          e.getProblem());
      graph = firstDocument(yaml, loaderOptions(true));
    }
    if (graph == null) {
      return null;
    }
    // #481 review: an alias may name its own container — `a: &a {self: *a}` or `&a [*a]` — and
    // SafeConstructor builds exactly that, a Map or List containing itself, one alias use and far
    // under the alias ceiling. convertValue then walks the cycle until the stack is gone, and a
    // StackOverflowError is not something the webhook path catches. The same walk sizes what the
    // aliases expand to, since convertValue copies every shared node once per reference.
    var expanded =
        expandedSize(
            graph, Collections.newSetFromMap(new IdentityHashMap<>()), new IdentityHashMap<>());
    if (expanded < 0) {
      log.warn("Repository config {}: an alias refers to its own container; ignoring it", source);
      return null;
    }
    if (expanded > MAX_EXPANDED_NODES) {
      log.warn(
          "Repository config {}: aliases expand to more than {} nodes; ignoring it",
          source,
          MAX_EXPANDED_NODES);
      return null;
    }
    return MAPPER.convertValue(graph, JsonNode.class);
  }

  /**
   * How many nodes {@code node} becomes once every alias is written out, saturating one past {@link
   * #MAX_EXPANDED_NODES}, or {@code -1} when it contains itself, directly or through any chain of
   * maps and lists.
   *
   * <p>A node reached through several parents is sized once and the answer reused ({@code sizes}).
   * Walking it again from each parent would be the expansion itself: on a ladder of lists that each
   * name the rung below twice, the walk that only tracked the current path took as long as the
   * blowup it was there to prevent (#481 review). With the memo the walk is linear in the nodes the
   * document actually holds, whatever they multiply to.
   */
  private static long expandedSize(Object node, Set<Object> onPath, Map<Object, Long> sizes) {
    if (!(node instanceof Map<?, ?>) && !(node instanceof Iterable<?>)) {
      return 1;
    }
    var known = sizes.get(node);
    if (known != null) {
      return known;
    }
    if (!onPath.add(node)) {
      return -1;
    }
    var children = node instanceof Map<?, ?> m ? m.values() : (Iterable<?>) node;
    var size = 1L;
    for (var child : children) {
      var childSize = expandedSize(child, onPath, sizes);
      if (childSize < 0) {
        return -1;
      }
      size = Math.min(size + childSize, MAX_EXPANDED_NODES + 1L);
    }
    onPath.remove(node);
    sizes.put(node, size);
    return size;
  }

  /**
   * The first document in the stream, matching what the previous Jackson-backed read returned for a
   * multi-document file: the extra documents are ignored rather than making the whole file
   * unreadable.
   */
  private static Object firstDocument(String yaml, LoaderOptions options) {
    var documents = new Yaml(new ScalarKeyConstructor(options)).loadAll(yaml).iterator();
    return documents.hasNext() ? documents.next() : null;
  }

  /**
   * A {@link SafeConstructor} that refuses a document holding a key that is not a scalar. The
   * loader hashes a key as it builds the map, and a key that is a collection holding an alias to
   * its own container ({@code ? {k: &a {self: *a}}}) hashes without end: a {@code
   * StackOverflowError} inside the load, before {@link #expandedSize} can see the cycle. No setting
   * is keyed by a collection, so such a document is refused like any other that cannot be read.
   *
   * <p>The keys are read from the parsed nodes before anything is built from them, so it does not
   * matter which part of the loader would have hashed one: a mapping, a set, an ordered map, or a
   * merge key folding another mapping in.
   */
  private static final class ScalarKeyConstructor extends SafeConstructor {

    /** The nodes whose keys were read, each once however many aliases name it. */
    private final Set<Node> read = Collections.newSetFromMap(new IdentityHashMap<>());

    ScalarKeyConstructor(LoaderOptions options) {
      super(options);
    }

    @Override
    protected Object constructObject(Node node) {
      requireScalarKeys(node);
      return super.constructObject(node);
    }

    /** Reads {@code root} and every node under it, without recursion: the nesting may be deep. */
    private void requireScalarKeys(Node root) {
      var pending = new ArrayDeque<Node>();
      pending.push(root);
      while (!pending.isEmpty()) {
        var node = pending.pop();
        if (!read.add(node)) {
          continue;
        }
        if (node instanceof SequenceNode sequence) {
          sequence.getValue().forEach(pending::push);
        } else if (node instanceof MappingNode mapping) {
          for (var tuple : mapping.getValue()) {
            if (!(tuple.getKeyNode() instanceof ScalarNode)) {
              throw new YAMLException(
                  "a key that is not a scalar" + tuple.getKeyNode().getStartMark());
            }
            pending.push(tuple.getValueNode());
          }
        }
      }
    }
  }

  /**
   * Reads {@code review.ignored-files} or {@code review.withheld-files}, the list under {@code
   * key}, as a list of globs. A sequence of scalars is the documented form; a single scalar is also
   * accepted and split on commas, matching how the global key is written as an environment
   * variable. Anything else is ignored.
   */
  private static List<String> readPatterns(JsonNode review, String key, String source) {
    var node = review.path(key);
    return switch (node.getNodeType()) {
      // path() yields a MissingNode when the key is absent, and `ignored-files:` with no value
      // yields a NullNode. Both mean the repository declared nothing — not a malformed config.
      case MISSING, NULL -> List.of();
      case ARRAY -> sanitize(scalarEntries(node), source);
      // A lone scalar is split on commas, matching how the global key is written as an env var.
      case STRING -> sanitize(splitPatternList(node.asString()), source);
      default -> {
        log.warn("Repository config {}: review.{} is not a list; ignoring it", source, key);
        yield List.of();
      }
    };
  }

  /**
   * Reads {@code review.coverage-artifact} — the name of the workflow artifact holding this
   * repository's JaCoCo XML coverage report. A scalar is the only accepted shape; anything else
   * (including an explicit YAML null, whose {@code asText()} is the literal {@code "null"}) is a
   * name nobody wrote and yields {@code ""}, which switches patch-coverage context off for the
   * repository rather than sending the bot looking for a nonexistent artifact.
   */
  private static String readCoverageArtifact(JsonNode node, String source) {
    if (node.isMissingNode() || node.isNull()) {
      return "";
    }
    if (!node.isValueNode()) {
      log.warn("Repository config {}: review.coverage-artifact is not a name; ignoring it", source);
      return "";
    }
    var name = node.asString().trim();
    if (name.length() > MAX_ARTIFACT_NAME_LENGTH) {
      log.warn("Repository config {}: dropping an over-long coverage-artifact name", source);
      return "";
    }
    return name;
  }

  /**
   * Reads {@code review.language} — a BCP 47 tag selecting the review prose language. Missing,
   * blank, or English values yield {@code ""} silently; any non-scalar, unknown, or malformed tag
   * falls back to {@code ""} and logs once.
   */
  private static String readLanguage(JsonNode node, String source) {
    if (node.isMissingNode() || node.isNull()) {
      return "";
    }
    if (!node.isValueNode()) {
      log.warn(
          "Repository config {}: review.language is not a language tag; using English", source);
      return "";
    }
    var raw = node.asString();
    var normalized = ReviewLanguage.normalize(raw);
    if (normalized.isEmpty()) {
      var safeRaw = LogSafe.oneLine(raw);
      log.warn(
          "Repository config {}: unsupported review.language '{}'; using English", source, safeRaw);
      return "";
    }
    return normalized.get();
  }

  /**
   * Reads {@code review.check-fail-on}, the repository's check-run failure threshold ({@code
   * blocking}, {@code medium}, or {@code any}). Missing or explicit YAML null returns {@code null}
   * without warning; a non-scalar logs a warning and returns {@code null}. Scalar values are
   * stripped and lowercased here; the review boundary validates them and warns before falling back
   * to the deployment setting for an unrecognized value.
   */
  private static String readCheckFailOn(JsonNode node, String source) {
    if (node.isMissingNode() || node.isNull()) {
      return null;
    }
    if (!node.isValueNode()) {
      log.warn("Repository config {}: review.check-fail-on is not a scalar; ignoring it", source);
      return null;
    }
    return node.asString().strip().toLowerCase(Locale.ROOT);
  }

  /**
   * Reads {@code review.path-instructions} as a sequence of {@code {path, instructions}} mappings.
   * Every other shape — a scalar, a mapping, an entry missing either key, a non-scalar value — is
   * skipped with a warning rather than failing the parse, so one bad entry costs only itself and a
   * wholly malformed block costs only the path-scoped rules.
   */
  private static List<RepoSettings.PathInstructions> readPathInstructions(
      JsonNode node, String source) {
    return switch (node.getNodeType()) {
      // A MissingNode (key absent) or NullNode (`path-instructions:` with no value) means the
      // repository declared nothing — not a malformed config.
      case MISSING, NULL -> List.of();
      case ARRAY -> scopeEntries(node, source);
      default -> {
        log.warn(
            "Repository config {}: review.path-instructions is not a list; ignoring it", source);
        yield List.of();
      }
    };
  }

  /** The well-formed {@code {path, instructions}} entries of a sequence, capped and trimmed. */
  private static List<RepoSettings.PathInstructions> scopeEntries(JsonNode array, String source) {
    var scopes =
        new ArrayList<RepoSettings.PathInstructions>(Math.min(array.size(), MAX_PATH_SCOPES));
    for (var element : array) {
      if (scopes.size() >= MAX_PATH_SCOPES) {
        log.warn(
            "Repository config {}: more than {} path-instruction scopes; using the first {}",
            source,
            MAX_PATH_SCOPES,
            MAX_PATH_SCOPES);
        break;
      }
      var scope = readScope(element, source);
      if (scope != null) {
        scopes.add(scope);
      }
    }
    return List.copyOf(scopes);
  }

  /** One scope entry, or {@code null} when it is not a usable {@code {path, instructions}} pair. */
  private static RepoSettings.PathInstructions readScope(JsonNode element, String source) {
    var pathNode = element.path("path");
    var instructionsNode = element.path("instructions");
    // Two shapes of "no value" have to be told apart. A key written out with nothing after it
    // (`path:`) reaches us as an empty string and is caught by the blank check below; an explicit
    // `path: null` (or `path: ~`) is a NullNode, which is no glob anybody wrote, so isScalar()
    // rejects it before it can be read as a pattern.
    if (!isScalar(pathNode) || !isScalar(instructionsNode)) {
      log.warn(
          "Repository config {}: skipping a path-instructions entry without a scalar"
              + " 'path' and 'instructions'",
          source);
      return null;
    }
    var path = pathNode.asString().trim();
    var instructions = instructionsNode.asString().strip();
    if (path.isEmpty() || instructions.isEmpty()) {
      log.warn(
          "Repository config {}: skipping a path-instructions entry with a blank field", source);
      return null;
    }
    if (path.length() > MAX_PATTERN_LENGTH) {
      log.warn("Repository config {}: dropping an over-long path-instructions glob", source);
      return null;
    }
    if (instructions.length() > MAX_SCOPE_INSTRUCTIONS_LENGTH) {
      log.warn(
          "Repository config {}: dropping the rules for scope {} — over {} characters",
          source,
          path,
          MAX_SCOPE_INSTRUCTIONS_LENGTH);
      return null;
    }
    return new RepoSettings.PathInstructions(path, instructions);
  }

  /**
   * A usable scalar — not an absent key ({@code MissingNode} is not a value node), not an explicit
   * YAML null, not a nested sequence or mapping.
   */
  private static boolean isScalar(JsonNode node) {
    return node.isValueNode() && !node.isNull();
  }

  /**
   * Splits the scalar form of {@code ignored-files} on its separators. A glob's own {@code
   * &#123;a,b&#125;} alternation is not a separator (#481): splitting inside it produced two
   * fragments, {@code **}{@code /*.&#123;js} and {@code ts&#125;}, of which the first fails to
   * compile and is dropped and the second silently becomes a matcher for a file named {@code
   * ts&#125;} — so a brace glob excluded nothing it was written to exclude.
   */
  static List<String> splitPatternList(String value) {
    var parts = new ArrayList<String>();
    var current = new StringBuilder();
    var literalBraces = unmatchedOpeningBraces(value);
    var braceDepth = 0;
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      if (c == ',' && braceDepth == 0) {
        parts.add(current.toString());
        current.setLength(0);
        continue;
      }
      if (c == '{' && !literalBraces.get(i)) {
        braceDepth++;
      } else if (c == '}' && braceDepth > 0) {
        braceDepth--;
      }
      current.append(c);
    }
    parts.add(current.toString());
    return parts;
  }

  /**
   * The positions of every {@code '{'} that no {@code '}'} closes. Such a brace opens no
   * alternation, so the commas after it still separate entries: a truncated {@code *.{js,ts}} costs
   * its own entry and not every entry written after it, the same per-entry rule a stray closing
   * brace already follows (#481 review).
   */
  private static BitSet unmatchedOpeningBraces(String value) {
    var openers = new ArrayDeque<Integer>();
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      if (c == '{') {
        openers.push(i);
      } else if (c == '}' && !openers.isEmpty()) {
        openers.pop();
      }
    }
    var literal = new BitSet();
    openers.forEach(literal::set);
    return literal;
  }

  /** The scalar entries of a sequence; a nested mapping or sequence entry is not a glob. */
  private static List<String> scalarEntries(JsonNode array) {
    return array.valueStream().filter(JsonNode::isValueNode).map(JsonNode::asText).toList();
  }

  /** Trims, drops blank/oversized entries, and caps the total a repository may contribute. */
  private static List<String> sanitize(List<String> raw, String source) {
    var patterns = new ArrayList<String>(Math.min(raw.size(), MAX_PATTERNS));
    for (String value : raw) {
      // Never null: entries come from asText() (empty string at worst) or String.split.
      var pattern = value.trim();
      if (isKeepablePattern(pattern, source)) {
        if (patterns.size() >= MAX_PATTERNS) {
          log.warn(
              "Repository config {}: more than {} ignore patterns; using the first {}",
              source,
              MAX_PATTERNS,
              MAX_PATTERNS);
          break;
        }
        patterns.add(pattern);
      }
    }
    return List.copyOf(patterns);
  }

  /** Whether a trimmed entry survives sanitization: blanks drop silently, over-long ones warn. */
  private static boolean isKeepablePattern(String pattern, String source) {
    if (pattern.isEmpty()) {
      return false;
    }
    if (pattern.length() > MAX_PATTERN_LENGTH) {
      log.warn("Repository config {}: dropping over-long ignore pattern", source);
      return false;
    }
    return true;
  }
}
