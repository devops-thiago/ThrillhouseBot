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
package dev.thiagogonzaga.thrillhousebot.review;

import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import jakarta.enterprise.context.ApplicationScoped;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/** Formats suggestions as GitHub ```suggestion blocks for click-to-apply. */
@ApplicationScoped
public class SuggestionFormatter {

  static final String DOC_PILL_LABEL = "📝 Documentation";
  static final String IMPROVEMENT_PILL_LABEL = "✨ Improvement";
  static final String FEEDBACK_CUE = "<sub>React 👍/👎 to rate this finding</sub>";

  private static final Pattern FINDING_MARKER_PATTERN =
      Pattern.compile(
          "<!--\\s*thrillhousebot:finding=(\\d+)(?:\\s+key=([0-9a-f]{8}))?(?:\\s+line=(\\d{1,9}))?"
              + "\\s*-->");

  /** The types of files whose line comments open with {@code //}, which divides in others. */
  private static final Set<String> SLASH_COMMENTS =
      Set.of(
          "java", "kt", "kts", "scala", "groovy", "gradle", "js", "jsx", "mjs", "cjs", "ts", "tsx",
          "go", "rs", "c", "h", "cc", "cpp", "hpp", "cs", "swift", "dart", "php");

  /** The types of files whose line comments open with {@code #}. */
  private static final Set<String> HASH_COMMENTS =
      Set.of("py", "rb", "sh", "yml", "yaml", "toml", "tf");

  /** What a code-fence info string may look like — a language tag, nothing else. */
  private static final Pattern LANGUAGE_TAG_PATTERN = Pattern.compile("[a-z0-9+#._-]{1,20}");

  /**
   * Wraps suggestion_old and suggestion_new in a GitHub suggestion block. The model-supplied code
   * is routed through {@link MarkdownSafe#suggestionBlock}, so a fence inside it widens the block
   * rather than closing it early.
   *
   * <p>Example output: ```suggestion PreparedStatement stmt = conn.prepareStatement("SELECT * FROM
   * users WHERE id = ?"); stmt.setInt(1, userId); ```
   */
  public String formatSuggestionBlock(String suggestionOld, String suggestionNew) {
    if (suggestionOld == null || suggestionNew == null) return "";
    return MarkdownSafe.suggestionBlock(suggestionNew);
  }

  /**
   * Whether {@code newCode} is {@code oldCode} with nothing but line comments added to it: lines
   * that hold only one, or one after a line's code. It reads {@code //} or {@code #} followed by a
   * space, as the file's type opens a comment, and nothing in a file of another type. Any other
   * difference is a change, a comment taken out or reworded included. A line that ends in a
   * backslash is a change too, since a comment beside it can cut the command it goes on with.
   */
  public static boolean addsOnlyComments(String file, String oldCode, String newCode) {
    var marker = lineCommentMarker(file);
    var old = Objects.requireNonNullElse(oldCode, "").lines().map(String::stripTrailing).toList();
    var matched = 0;
    for (var line : newCode.lines().map(String::stripTrailing).toList()) {
      if (matched < old.size() && isLineWithComment(line, old.get(matched), marker)) {
        matched++;
      } else if (!line.stripLeading().startsWith(marker)) {
        return false;
      }
      if (line.endsWith("\\")) {
        return false;
      }
    }
    return matched == old.size();
  }

  /** Whether {@code line} is {@code code} as it stands, or with a comment after it. */
  private static boolean isLineWithComment(String line, String code, String marker) {
    if (code.isBlank() || !line.startsWith(code)) {
      return line.equals(code);
    }
    var rest = line.substring(code.length());
    return rest.isEmpty()
        || (Character.isWhitespace(rest.charAt(0)) && rest.stripLeading().startsWith(marker));
  }

  /** What opens a line comment in {@code file}, or a line break, which no line holds. */
  private static String lineCommentMarker(String file) {
    var path = Objects.requireNonNullElse(file, "");
    var extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    if (SLASH_COMMENTS.contains(extension)) {
      return "// ";
    }
    return HASH_COMMENTS.contains(extension) ? "# " : "\n";
  }

  /**
   * Hidden marker tying an inline comment to its finding's 1-based position in the persisted AI
   * response, so follow-up reviews can match threads deterministically even when two findings share
   * a title. Invisible in GitHub's rendering.
   */
  public static String findingMarker(int findingId) {
    return "<!-- thrillhousebot:finding=" + findingId + " -->";
  }

  /**
   * The marker a comment is posted with since #927: the position, plus a key over the finding's own
   * file, line and title ({@link #findingKey}). Positions restart at 1 every round, so the position
   * alone named a finding of every round at once; with the key the marker is unique across a pull
   * request's rounds, and a thread binds to the finding that posted it. Comments posted before
   * carry {@link #findingMarker(int)} and still parse.
   */
  public static String findingMarker(int findingId, String file, int line, String title) {
    return "<!-- thrillhousebot:finding="
        + findingId
        + " key="
        + findingKey(file, line, title)
        + " -->";
  }

  /**
   * Eight hex digits of a SHA-256 over a finding's file, line and title: the identity the marker
   * carries, computed the same way when the comment is posted and when a later round looks for its
   * thread.
   */
  public static String findingKey(String file, int line, String title) {
    return findingKey("SHA-256", file, line, title);
  }

  /** As {@link #findingKey(String, int, String)}; the algorithm is a parameter for tests. */
  static String findingKey(String algorithm, String file, int line, String title) {
    try {
      var digest =
          MessageDigest.getInstance(algorithm)
              .digest(
                  (Objects.toString(file, "") + '\0' + line + '\0' + Objects.toString(title, ""))
                      .getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest, 0, 4);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(algorithm + " is not available", e);
    }
  }

  /** The key a comment's marker carries, or empty for a marker posted before #927 or none. */
  public static Optional<String> parseFindingKey(String body) {
    if (body == null || body.isBlank()) {
      return Optional.empty();
    }
    return lastMarker(body).map(marker -> marker.group(2));
  }

  /**
   * The last finding marker in {@code body}. The bot appends its marker after everything the model
   * wrote, so a marker-shaped string inside a model-authored title or description comes before it
   * and must not stand in for it.
   */
  private static Optional<MatchResult> lastMarker(String body) {
    return FINDING_MARKER_PATTERN.matcher(body).results().reduce((first, second) -> second);
  }

  /**
   * {@code body} with {@code block} as a paragraph ahead of its last finding marker (and ahead of
   * {@link #FEEDBACK_CUE} when that footer sits directly above the marker), or at its end when it
   * has none. The marker stays the last one in the comment, which is the one every reader takes,
   * whatever {@code block} repeats from the pull request.
   *
   * <p>A body with no marker has nothing to keep last, so a block that holds marker-shaped text
   * would supply the only one: that block is left off and {@code body} is returned as it is.
   */
  static String withBlockBeforeMarker(String body, String block) {
    var marker = lastMarker(body);
    if (marker.isEmpty()) {
      return lastMarker(block).isPresent() ? body : body + "\n\n" + block;
    }
    var insertAt = insertionOffsetBeforeFooter(body, marker.get().start());
    return body.substring(0, insertAt) + block + "\n\n" + body.substring(insertAt);
  }

  private static int insertionOffsetBeforeFooter(String body, int markerStart) {
    int cueEnd = markerStart;
    while (cueEnd > 0 && Character.isWhitespace(body.charAt(cueEnd - 1))) {
      cueEnd--;
    }
    int cueStart = cueEnd - FEEDBACK_CUE.length();
    if (cueStart >= 0
        && body.startsWith(FEEDBACK_CUE, cueStart)
        && (cueStart == 0 || body.charAt(cueStart - 1) == '\n')) {
      return cueStart;
    }
    return markerStart;
  }

  /**
   * {@code body} with {@code line} added to its last finding marker ({@code line=N}), or {@code
   * body} unchanged when it has none. Only a thread on removed lines carries it (#1360): GitHub
   * shows that thread at base-side line numbers, while the finding, its key and the summary use its
   * head-side line, and a reply on the thread sees only the comment.
   */
  public static String withMarkedLine(String body, int line) {
    var marker = lastMarker(body);
    if (marker.isEmpty() || marker.get().group(3) != null) {
      return body;
    }
    var end = marker.get().end();
    var close = body.lastIndexOf("-->", end);
    return body.substring(0, close).stripTrailing() + " line=" + line + " " + body.substring(close);
  }

  /** The finding's own line a comment's marker carries ({@link #withMarkedLine}), or empty. */
  public static OptionalInt parseMarkedLine(String body) {
    if (body == null || body.isBlank()) {
      return OptionalInt.empty();
    }
    return lastMarker(body)
        .map(marker -> marker.group(3))
        .map(line -> OptionalInt.of(Integer.parseInt(line)))
        .orElse(OptionalInt.empty());
  }

  /**
   * Parses the 1-based finding index from a comment body that carries {@link #findingMarker(int)},
   * or empty when the marker is absent.
   */
  public static OptionalInt parseFindingMarker(String body) {
    if (body == null || body.isBlank()) {
      return OptionalInt.empty();
    }
    var marker = lastMarker(body);
    if (marker.isEmpty()) {
      return OptionalInt.empty();
    }
    try {
      return OptionalInt.of(Integer.parseInt(marker.get().group(1)));
    } catch (NumberFormatException _) {
      return OptionalInt.empty();
    }
  }

  private static String docHeader(String symbol) {
    var sb = new StringBuilder(BrandChrome.pill(DOC_PILL_LABEL));
    if (symbol != null && !symbol.isBlank()) {
      sb.append(" for ").append(BrandChrome.pill(symbol));
    }
    return sb.toString();
  }

  private static String improvementHeader(String title, String category) {
    var sb = new StringBuilder(BrandChrome.pill(IMPROVEMENT_PILL_LABEL));
    var safeTitle = MarkdownSafe.inline(title);
    if (!safeTitle.isEmpty()) {
      sb.append(" · **").append(safeTitle).append("**");
    }
    if (category != null && !category.isBlank()) {
      sb.append(' ').append(BrandChrome.pill(category));
    }
    return sb.toString();
  }

  /**
   * Builds the body of an {@code /add-docs} inline comment: a short header naming the symbol,
   * followed by the documentation as a committable suggestion block. The suggestion block
   * reproduces the original declaration line so applying it only inserts documentation.
   */
  public String formatDocComment(String symbol, String suggestionOld, String suggestionNew) {
    return docHeader(symbol) + "\n" + formatSuggestionBlock(suggestionOld, suggestionNew);
  }

  /**
   * Builds an {@code /add-docs} comment that flags an undocumented symbol without a committable
   * suggestion — used when the documentation cannot be anchored as one (e.g. a multi-line
   * declaration that does not map cleanly onto the diff). It states the missing-docs problem and
   * shows the drafted documentation as a plain block to add manually, so the gap is still surfaced.
   */
  public String formatDocNote(String symbol, String suggestionNew) {
    return docHeader(symbol)
        + "\nThis symbol is missing documentation. Suggested:\n"
        + MarkdownSafe.fencedBlock(suggestionNew);
  }

  /**
   * Builds the body of an {@code /improve} inline comment: the improvement's title (and category,
   * when the model supplied one), its rationale, and the rewritten code as a committable suggestion
   * block.
   */
  public String formatImprovementComment(
      String title, String category, String rationale, String suggestionOld, String suggestionNew) {
    var sb = new StringBuilder(improvementHeader(title, category)).append("\n\n");
    if (rationale != null && !rationale.isBlank()) {
      sb.append(MarkdownSafe.inline(rationale)).append("\n");
    }
    sb.append(formatSuggestionBlock(suggestionOld, suggestionNew));
    return sb.toString();
  }

  /**
   * Builds the copy-paste rendering of an {@code /improve} item that could not be anchored onto the
   * diff, so no committable suggestion is possible: the same header and rationale, followed by the
   * proposed code as a plain block to apply by hand.
   */
  public String formatImprovementBlock(
      String title,
      String category,
      String rationale,
      String file,
      int line,
      String suggestionNew) {
    var sb = new StringBuilder(improvementHeader(title, category));
    if (file != null && !file.isBlank()) {
      sb.append(" — ").append(BrandChrome.pill(file.strip() + ":" + line));
    }
    sb.append("\n");
    if (rationale != null && !rationale.isBlank()) {
      sb.append("\n").append(MarkdownSafe.inline(rationale)).append("\n");
    }
    sb.append(MarkdownSafe.fencedBlock(suggestionNew));
    return sb.toString();
  }

  /**
   * Builds one proposed-test section of the {@code /generate-tests} comment: the target path as a
   * heading, the one-line "covers" note when the model supplied one, and the test source as a code
   * block tagged with its language.
   *
   * <p>A generated test is normally a whole new file, which has no line in the diff for GitHub to
   * anchor a committable {@code suggestion} block to — those only render inside an inline review
   * comment on a diff line. So the source is presented as a copy-paste block headed by the exact
   * path it belongs at, rather than being forced into the inline-suggestion shape.
   *
   * <p>Every field here is model output, so each is routed through {@link MarkdownSafe}: the source
   * through {@link MarkdownSafe#fencedBlock(String, String)} (the fence widens past any backtick
   * run so a fenced block inside the test cannot break out), the path as a name ({@link
   * MarkdownSafe#codeSpan}) and the "covers" note through {@link MarkdownSafe#inline}, so a diff
   * that prompt-injects the model cannot restructure the bot's comment.
   */
  public String formatGeneratedTestFile(String path, String language, String covers, String code) {
    var sb = new StringBuilder("### ").append(MarkdownSafe.codeSpan(path)).append('\n');
    if (covers != null && !covers.isBlank()) {
      sb.append(MarkdownSafe.inline(covers)).append('\n');
    }
    return sb.append(MarkdownSafe.fencedBlock(code, languageTag(language))).toString();
  }

  /**
   * The model-supplied language as a code-fence info string, or empty when it is missing or carries
   * anything but the characters a language tag is made of — the info string shares the fence line,
   * so arbitrary text there would corrupt the block.
   */
  private static String languageTag(String language) {
    if (language == null) {
      return "";
    }
    var tag = language.strip().toLowerCase(Locale.ROOT);
    return LANGUAGE_TAG_PATTERN.matcher(tag).matches() ? tag : "";
  }

  /**
   * Model-supplied prose flattened to a single line. Retained as a thin delegate to {@link
   * MarkdownSafe#oneLine} for the on-request generators that splice their own model prose into a
   * comment body; new render sites should call {@link MarkdownSafe} directly.
   */
  static String oneLine(String value) {
    return MarkdownSafe.oneLine(value);
  }

  /**
   * Italic disclaimer appended when confidence is below high, so readers know to verify before
   * acting. Empty for {@link Confidence#HIGH}.
   */
  public static String confidenceDisclaimer(Confidence confidence) {
    if (confidence == null || confidence == Confidence.HIGH) {
      return "";
    }
    return "_("
        + confidence.name().toLowerCase(Locale.ROOT)
        + " confidence — verify before acting)_";
  }

  /**
   * Builds a full review comment body for a single finding. Includes the risk emoji, title,
   * description, and suggestion block (if applicable).
   */
  public String formatReviewComment(Finding finding) {
    return formatReviewComment(finding, true);
  }

  /** Builds a review comment body, optionally omitting suggestion blocks (e.g. after a 422). */
  public String formatReviewComment(Finding finding, boolean includeSuggestion) {
    return formatReviewComment(finding, includeSuggestion, 0);
  }

  /**
   * Variant that appends the feedback cue (when within GitHub's body limit) and the hidden finding
   * marker when {@code findingId} is positive.
   */
  public String formatReviewComment(Finding finding, boolean includeSuggestion, int findingId) {
    var sb = new StringBuilder();
    sb.append(BrandChrome.severityPill(finding.risk()));
    var safeTitle = MarkdownSafe.inline(finding.title());
    if (!safeTitle.isEmpty()) {
      sb.append(" · **").append(safeTitle).append("**");
    }
    String disclaimer = confidenceDisclaimer(finding.confidence());
    if (!disclaimer.isEmpty()) {
      sb.append(' ').append(disclaimer);
    }
    sb.append("\n\n");
    // The description is the model's own markdown: posted as prose, never as raw text (a mention
    // would notify its target, and a suggestion fence would stand beside the bot's own).
    sb.append(SecurityScan.postedDescription(finding.title(), finding.description())).append("\n");

    if (includeSuggestion && finding.hasSuggestion()) {
      sb.append(formatSuggestionBlock(finding.suggestionOld(), finding.suggestionNew()));
    }

    if (findingId > 0) {
      var marker = findingMarker(findingId, finding.file(), finding.line(), finding.title());
      var cueBlock = "\n" + FEEDBACK_CUE + "\n";
      if (sb.length() + cueBlock.length() + 1 + marker.length() + 1
          <= CommentBodyLimit.MAX_LENGTH - AgentPromptBlock.MARKER_RESERVE) {
        sb.append(cueBlock);
      }
      sb.append("\n").append(marker).append("\n");
    }

    return sb.toString();
  }

  /**
   * Variant that also appends a concise deterministic provenance cue in {@code <sub>} above the
   * hidden finding marker (#1586), omitting it when blank or when it would push the comment past
   * GitHub's body limit.
   */
  public String formatReviewComment(
      Finding finding, boolean includeSuggestion, int findingId, String provenance) {
    return withProvenance(formatReviewComment(finding, includeSuggestion, findingId), provenance);
  }

  /**
   * {@code body} with {@code provenance} rendered in {@code <sub>...</sub>} ahead of its last
   * finding marker (#1586), or {@code body} unchanged when {@code provenance} is blank or adding it
   * would exceed {@link CommentBodyLimit#MAX_LENGTH} minus {@link AgentPromptBlock#MARKER_RESERVE}.
   */
  static String withProvenance(String body, String provenance) {
    if (body == null || provenance == null || provenance.isBlank()) {
      return body;
    }
    var safe = MarkdownSafe.inline(provenance);
    if (safe.isEmpty()) {
      return body;
    }
    var withBlock = withBlockBeforeMarker(body, "<sub>" + safe + "</sub>");
    return withBlock.length() > CommentBodyLimit.MAX_LENGTH - AgentPromptBlock.MARKER_RESERVE
        ? body
        : withBlock;
  }
}
