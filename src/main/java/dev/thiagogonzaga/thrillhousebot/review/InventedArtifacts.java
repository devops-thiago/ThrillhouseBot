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

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.SentenceBreaks;
import io.quarkus.logging.Log;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Cuts the overview sentences that introduce an artifact the change does not contain (#1090): on
 * ThrillhouseBot-test#250 the summary said the pull request adds "two docs files (CONFIG-ZIG.md and
 * a settings page)", and there is no settings page. "A settings page" is not path-shaped, so {@link
 * PathMentions} cannot reach it.
 *
 * <p>Only an artifact a sentence introduces is judged: an indefinite article or "new" before at
 * most two qualifier words and a kind ("a settings page", "a new /scan endpoint", "an orders
 * migration"). A changed file described by its role ("the config doc") is never judged. What backs
 * each kind:
 *
 * <ul>
 *   <li>a page or a screen: a changed file whose path holds a qualifier word ("SettingsPage.tsx",
 *       "docs/settings.md"), or an added line naming the qualifier and the kind together ("settings
 *       page", "SettingsScreen");
 *   <li>a migration: a changed path or an added line naming a migration;
 *   <li>an endpoint: an added line holding a qualifier word.
 * </ul>
 *
 * <p>A word of the qualifier matches a word of at least {@value #MIN_FAMILY_CHARS} letters it
 * starts, or that starts it ("config" and "configuration"). An artifact with no qualifier word ("a
 * page") is not judged. Only summary prose is cut; findings are never touched. This is a
 * deterministic check against the diff, not the opt-in summary verification call of #1078.
 */
final class InventedArtifacts {

  private InventedArtifacts() {}

  /** The words of {@code first} and {@code second} together. */
  private static Set<String> union(Set<String> first, Set<String> second) {
    var all = new HashSet<String>(first);
    all.addAll(second);
    return Set.copyOf(all);
  }

  /** Letters a word needs before another word it starts is read as its family. */
  static final int MIN_FAMILY_CHARS = 4;

  /**
   * An introduced artifact: an article or "new", then one or two qualifier words (group 1) and the
   * kind (group 2). A word ends at a blank, a hyphen or an underscore, so "a settings-page", "a
   * settings_page" and "a self-service page" are read too. The qualifier words are matched
   * possessively one at a time, so a long run of words is not retried.
   */
  private static final Pattern INTRODUCED =
      Pattern.compile(
          "(?i)\\b(?:an?|new)\\s++((?:[\\p{L}\\p{N}/.]++[\\s_-]++){1,2}?)"
              + "(page|screen|migration|endpoint)s?\\b");

  /** Qualifier words that say nothing about what the artifact is. */
  private static final Set<String> VAGUE =
      Set.of(
          "new",
          "small",
          "single",
          "separate",
          "dedicated",
          "simple",
          "basic",
          "extra",
          "own",
          "second",
          "another",
          "other",
          "docs",
          "doc",
          "documentation",
          "api",
          "http",
          "https",
          "grpc",
          "graphql",
          "rest",
          "web");

  private static final Pattern WORD_SPLIT = Pattern.compile("[^\\p{L}\\p{N}]+");

  /**
   * A camel hump: a capital after a lower-case letter ("Settings|Page"), or the last capital of an
   * acronym before a lower-case letter ("SAML|Page", "HTML|Settings").
   */
  private static final Pattern CAMEL_HUMP =
      Pattern.compile("(?<=\\p{Ll})(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");

  /**
   * A fence opening a line, after at most three blanks: a run of three or more backticks or tildes
   * (group 1), then the rest of the line (group 2). A block runs from such a line to the next line
   * holding only a run of the same character at least as long, or to the end of the text; a marker
   * inside a line opens nothing.
   */
  private static final Pattern FENCE_LINE = Pattern.compile("[ \t]{0,3}+(`{3,}+|~{3,}+)(.*+)");

  /** A blank line between paragraphs, with the blanks around it; LF or CRLF line ends. */
  private static final Pattern PARAGRAPH_BREAK = Pattern.compile("\r?+\n[ \t]*+\r?+\n\\s*+");

  /** A file GitHub sends without a patch because it is binary: images, fonts, archives. */
  private static final Pattern BINARY =
      Pattern.compile("(?i)\\.(?:png|jpe?g|gif|ico|webp|pdf|woff2?|ttf|jar|zip|gz)$");

  /**
   * A negation in an artifact's clause: "does not add", "never ships", "without", "nor does it
   * add", "neither a … nor a …".
   */
  private static final Pattern NEGATION =
      Pattern.compile("(?i)\\b(?:not|cannot|never|without|nor|neither|no\\s++longer)\\b|n['’]t\\b");

  /**
   * The forms of {@link #REMOVAL} that lead to something new ("replaces the old page with a …",
   * "renames it to a …", "moves the docs into a …"): an artifact after {@link #NEW_TARGET} is the
   * new one, and is judged, whether the form is the verb or a participle after it.
   */
  private static final Set<String> REPLACING =
      Set.of(
          "replace",
          "replaces",
          "replaced",
          "replacing",
          "rename",
          "renames",
          "renamed",
          "renaming",
          "move",
          "moves",
          "moved",
          "moving");

  /**
   * The forms of a verb of taking something out, the {@link #REPLACING} ones among them. A word is
   * one only in one of these forms and where a verb stands ({@link #inVerbPlace}), so a noun or
   * adjective sharing a stem ("removal", "deletion", "dropout", "the move", "a replacement",
   * "dropdown") governs nothing.
   */
  private static final Set<String> REMOVAL =
      union(
          Set.of(
              "remove",
              "removes",
              "removed",
              "removing",
              "delete",
              "deletes",
              "deleted",
              "deleting",
              "drop",
              "drops",
              "dropped",
              "dropping",
              "retire",
              "retires",
              "retired",
              "retiring",
              "deprecate",
              "deprecates",
              "deprecated",
              "deprecating",
              "strip",
              "strips",
              "stripped",
              "stripping",
              "eliminate",
              "eliminates",
              "eliminated",
              "eliminating",
              "purge",
              "purges",
              "purged",
              "purging",
              "discard",
              "discards",
              "discarded",
              "discarding",
              "prune",
              "prunes",
              "pruned",
              "pruning"),
          REPLACING);

  /** The bare forms of {@link #REMOVAL}, which read as a noun as often as a verb after "and". */
  private static final Set<String> REMOVAL_BARE =
      Set.of(
          "remove",
          "delete",
          "drop",
          "retire",
          "deprecate",
          "strip",
          "eliminate",
          "replace",
          "rename",
          "move",
          "purge",
          "discard",
          "prune");

  /** What leads a replacing verb to the new artifact: "with", "to", "into", "by". */
  private static final Set<String> NEW_TARGET = Set.of("with", "to", "into", "by");

  /**
   * A conjunction that starts a new statement after a negated one: "ships without config and adds".
   * "Or" is not one: "does not bump v2 or add a …" negates both verbs.
   */
  private static final Pattern CONJUNCTION = Pattern.compile("(?i)\\b(?:and|then|plus)\\b");

  /**
   * An underscore that opens or closes emphasis ("a _settings page_"): one with no letter or digit
   * on one side. An underscore inside a word ("a settings_page") stays.
   */
  private static final Pattern UNDERSCORE_EMPHASIS =
      Pattern.compile("(?<![\\p{L}\\p{N}])_++|_++(?![\\p{L}\\p{N}])");

  /**
   * The forms of a verb of addition, which takes the artifact after it away from an earlier removal
   * verb. A word is one only in one of these forms and where a verb stands ({@link #inVerbPlace}),
   * so a noun or adjective sharing a stem ("the build script", "a shipment", "the creator",
   * "additional") never is.
   */
  private static final Set<String> ADDITION =
      Set.of(
          "add",
          "adds",
          "added",
          "adding",
          "introduce",
          "introduces",
          "introduced",
          "introducing",
          "create",
          "creates",
          "created",
          "creating",
          "implement",
          "implements",
          "implemented",
          "implementing",
          "ship",
          "ships",
          "shipped",
          "shipping",
          "build",
          "builds",
          "built",
          "building",
          "wire",
          "wires",
          "wired",
          "wiring");

  /** The bare forms of {@link #ADDITION}, which read as a noun as often as a verb after "and". */
  private static final Set<String> ADDITION_BARE =
      Set.of("add", "introduce", "create", "implement", "ship", "build", "wire");

  /** A word that opens a verb's object: an article, a determiner or a pronoun. */
  private static final Set<String> OBJECT_LEAD =
      Set.of(
          "a", "an", "the", "new", "its", "their", "his", "her", "our", "your", "this", "these",
          "that", "those", "some", "any", "one", "two", "three", "several", "more", "it", "them");

  /** A word a verb follows: a subject, an auxiliary, a modal, a negation or "to". */
  private static final Set<String> VERB_LEAD =
      Set.of(
          "it", "this", "that", "which", "who", "they", "we", "he", "she", "change", "to", "will",
          "would", "can", "could", "should", "may", "might", "must", "shall", "does", "do", "did",
          "doesn", "don", "didn", "t", "is", "are", "was", "were", "be", "been", "being", "has",
          "have", "had", "not", "never", "cannot", "nor", "also", "now", "yet", "still", "just",
          "only", "finally", "then");

  /**
   * A word that is neither a noun of a subject nor an object: a coordinator, a preposition, an
   * article or determiner, or an auxiliary or subject word.
   */
  private static final Set<String> NOT_A_VERB =
      union(
          union(
              Set.of(
                  "and", "or", "then", "plus", "but", "of", "for", "with", "in", "on", "at", "from",
                  "into", "by", "about", "as", "via", "than", "to"),
              OBJECT_LEAD),
          VERB_LEAD);

  /** Words at most of a noun subject between its determiner and its verb: "the new migration". */
  private static final int SUBJECT_WORDS = 2;

  /** A modal or "to", after which a bare verb form joined by a coordinator is still a verb. */
  private static final Set<String> INFINITIVE_LEAD =
      Set.of("to", "will", "would", "can", "could", "should", "may", "might", "must", "shall");

  /** A word joining a second verb, which an inflected {@link #ADDITION} form follows as one. */
  private static final Set<String> COORDINATOR = Set.of("and", "or", "then", "plus", "but");

  /** A word, for reading where a verb stands. */
  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]++");

  /**
   * A parenthetical of at most three words set off by a pair of commas or dashes ("does not,
   * however, add", "does not — in fact — add", "does not, in v2.0, add"), which does not end the
   * clause around it.
   */
  private static final Pattern PARENTHETICAL =
      Pattern.compile("([,—–])\\s*+(?:[\\p{L}\\p{N}'.]++\\s++){0,2}[\\p{L}\\p{N}'.]++\\s*+\\1");

  /** What a {@link #PARENTHETICAL} opens and closes with. */
  private static final String PARENTHETICAL_MARKS = ",—–";

  /** Blanks and at most one of the runs a {@link #PARENTHETICAL} holds, and nothing else. */
  private static final Pattern ONE_RUN = Pattern.compile("\\s*+[\\p{L}\\p{N}'.]*+");

  /** A contrast that ends a negation's reach: "does not touch billing but adds …". */
  private static final Pattern CONTRAST =
      Pattern.compile("(?i)\\b(?:but|however|instead|while|whereas|although|though)\\b");

  /** An "or" right before an addition verb, which carries the negation to it. */
  private static final Pattern OR_BEFORE = Pattern.compile("(?i)\\bor\\s*+$");

  /** Words at most between a negation and the addition verb it negates: "does not yet add". */
  static final int NEGATED_REACH = 2;

  /** What leads into examples after a clause break: "e.g.", "i.e.", "including", "such as". */
  private static final Pattern EXAMPLE_LEAD =
      Pattern.compile("(?i)\\s*+(?:e\\.g\\.|i\\.e\\.|including\\b|such\\s++as\\b)");

  /**
   * Where an artifact's clause starts, for {@link #REMOVAL}: punctuation or a dash. A comma or
   * colon between digits ("1,000", "10:30") ends nothing, nor does a period not followed by a blank
   * or the end ("v1.2") or one closing a common abbreviation ({@link SentenceBreaks#ABBREVIATION}).
   */
  private static final Pattern CLAUSE_END =
      Pattern.compile("[;!?—–]|(?<!\\d)[,:]|[,:](?!\\d)|\\.(?=\\s|\\z)");

  /** A break that may separate the items of a list rather than two clauses. */
  private static final String LIST_BREAKS = ",:—–";

  /** A form of "be" or "get" that opens a passive: "a … is added", "a … gets built". */
  private static final Set<String> PASSIVE_LEAD =
      Set.of(
          "is", "are", "was", "were", "be", "been", "being", "gets", "get", "got", "isn", "aren",
          "wasn", "weren");

  /** The past participles of {@link #ADDITION}, read after a {@link #PASSIVE_LEAD}. */
  private static final Set<String> ADDITION_PARTICIPLE =
      Set.of("added", "introduced", "created", "implemented", "shipped", "built", "wired");

  /** A word that negates a passive between its lead and its participle: "is not", "isn't". */
  private static final Set<String> PASSIVE_NEGATION = Set.of("not", "never", "t", "no");

  /** Words at most between a {@link #PASSIVE_LEAD} and its participle: "is now added". */
  private static final int PASSIVE_REACH = 2;

  /** What an artifact's own clause says after it: an addition, a denial of one, or neither. */
  private enum Passive {
    NONE,
    ADDED,
    DENIED
  }

  /**
   * {@code summary} with every sentence of its purpose and assessment that introduces an artifact
   * {@code files} do not back cut; the same instance when nothing is cut, {@code null} stays {@code
   * null}. Each purpose sentence it cuts is recorded on {@code cuts}, and logged by its place when
   * {@code cuts} logs (#1626).
   */
  static ReviewResponse.Summary screen(
      ReviewResponse.Summary summary,
      List<GitHubPullRequestClient.FileDiff> files,
      PurposeCuts cuts) {
    if (summary == null || files.isEmpty()) {
      return summary;
    }
    var change = Change.of(files);
    var purpose =
        withoutInvented(
            summary.prPurpose(),
            change,
            (at, of) -> {
              if (cuts.cut(at)) {
                Log.infof(
                    "Artifact screen cut purpose sentence %d of %d: InventedArtifacts", at + 1, of);
              }
            });
    var assessment = withoutInvented(summary.overallAssessment(), change);
    if (Objects.equals(purpose, summary.prPurpose())
        && Objects.equals(assessment, summary.overallAssessment())) {
      return summary;
    }
    return new ReviewResponse.Summary(
        summary.totalFindings(),
        summary.critical(),
        summary.high(),
        summary.medium(),
        summary.low(),
        assessment,
        purpose,
        summary.descriptionGaps(),
        summary.suggestedLabels(),
        summary.fileSummaries(),
        summary.walkthroughDiagram(),
        summary.addressedGaps());
  }

  /** {@code text} without its sentences introducing an artifact {@code change} does not back. */
  static String withoutInvented(String text, Change change) {
    return withoutInvented(text, change, PurposeCuts.Sink.NONE);
  }

  /**
   * {@link #withoutInvented(String, Change)}, telling {@code onCut} the place of each sentence it
   * cuts, counted over the prose of every paragraph in turn.
   */
  static String withoutInvented(String text, Change change, PurposeCuts.Sink onCut) {
    if (text == null || text.isBlank()) {
      return text;
    }
    var places = new Places();
    // A fenced block is kept as it is; only the prose around it is screened.
    var out = new StringBuilder();
    var fence = FENCE_LINE.matcher(text);
    var from = 0;
    var open = -1;
    String marker = null;
    var lineStart = 0;
    while (lineStart <= text.length()) {
      var lineEnd = text.indexOf('\n', lineStart);
      lineEnd = lineEnd < 0 ? text.length() : lineEnd;
      if (fence.region(lineStart, lineEnd).lookingAt()) {
        if (marker == null) {
          out.append(withoutInventedProse(text.substring(from, lineStart), change, places));
          open = lineStart;
          marker = fence.group(1);
        } else if (closes(fence.group(1), fence.group(2), marker)) {
          out.append(text, open, lineEnd);
          from = lineEnd;
          marker = null;
        }
      }
      lineStart = lineEnd + 1;
    }
    if (marker == null) {
      out.append(withoutInventedProse(text.substring(from), change, places));
    } else {
      out.append(text, open, text.length());
    }
    places.cut.forEach(at -> onCut.cut(at, places.read));
    var result = out.toString();
    return result.equals(text) ? text : result;
  }

  /** Whether a fence line of {@code run} and {@code rest} closes a block {@code marker} opened. */
  private static boolean closes(String run, String rest, String marker) {
    return run.charAt(0) == marker.charAt(0) && run.length() >= marker.length() && rest.isBlank();
  }

  /** The sentences one text's screen has read, and the places of those it cut. */
  private static final class Places {
    private int read;
    private final List<Integer> cut = new ArrayList<>();
  }

  /** {@code prose}, holding no fence, without its sentences that invent an artifact. */
  private static String withoutInventedProse(String prose, Change change, Places places) {
    // Each paragraph is screened on its own, so a cut never joins two of them. The purpose is
    // posted on one line, where a span runs across a paragraph break: a break inside one is no
    // break, or a cut would take half the span (#1667).
    var out = new StringBuilder();
    var spans = CodeSpans.spans(prose);
    var breaks = PARAGRAPH_BREAK.matcher(prose);
    var from = 0;
    while (breaks.find()) {
      if (CodeSpans.inside(breaks.start(), spans)) {
        continue;
      }
      out.append(withoutInventedParagraph(prose.substring(from, breaks.start()), change, places))
          .append(breaks.group());
      from = breaks.end();
    }
    out.append(withoutInventedParagraph(prose.substring(from), change, places));
    return out.toString();
  }

  /** {@code paragraph} without its sentences that invent an artifact. */
  private static String withoutInventedParagraph(String paragraph, Change change, Places places) {
    var prose = paragraph;
    if (prose.isBlank()) {
      return prose;
    }
    var sentences = OverviewScreen.sentences(prose);
    var kept = new ArrayList<String>(sentences.size());
    for (var sentence : sentences) {
      if (invents(sentence, change)) {
        places.cut.add(places.read);
      } else {
        kept.add(sentence);
      }
      places.read++;
    }
    if (kept.size() == sentences.size()) {
      return prose;
    }
    // Keep the blanks that separated the prose from a fence around it.
    var lead = prose.substring(0, prose.length() - prose.stripLeading().length());
    var tail = prose.substring(prose.stripTrailing().length());
    return lead + String.join(" ", kept) + tail;
  }

  /**
   * {@code sentence} without its code-span and emphasis marks, as {@link #invents} reads it. Taking
   * the marks out can join two runs of combining marks that each came in cut, so the result is cut
   * again ({@link CombiningMarks}) before a pattern with a word boundary reads it.
   */
  static String plain(String sentence) {
    return CombiningMarks.bounded(
        UNDERSCORE_EMPHASIS.matcher(sentence.replace("`", "").replace("*", "")).replaceAll(""));
  }

  /**
   * Whether {@code sentence} introduces an artifact {@code change} does not back. An artifact a
   * removal verb governs, earlier in its clause ("removes a settings page"), is not judged: what
   * backs it is a deleted file, which never backs an addition; "adds a settings page and removes
   * the old one" is still judged. Nor is one a negation governs ("does not add a …"). A passive in
   * the artifact's own clause decides first: "… and a settings page is added" is judged whatever
   * came before, "a settings page is not added" never is. Camel humps are split first, so "a
   * SettingsScreen" reads as "a Settings Screen".
   *
   * <p>Scope: this reads one sentence at a time, in English, by word shapes rather than a parse. A
   * clause runs back from the artifact to the last break ({@link #CLAUSE_END}) that starts a new
   * clause; a comma, colon or dash before list items or bare coordinated verbs ("does not add: a …,
   * a …", "does not add, ship or modify a …") does not, and a parenthetical of at most three words
   * between a pair of them is skipped. A semicolon, a sentence end, "!" and "?" always end the
   * clause. It does not follow a relative clause ("a page that is added later"), a pronoun back to
   * an earlier sentence, a verb outside {@link #ADDITION} ("updates the docs, a …" continues the
   * clause), or a passive more than {@value #PASSIVE_REACH} words past its "is" or "gets".
   */
  static boolean invents(String sentence, Change change) {
    // A qualifier in a code span ("a `settings` page") or in asterisk or underscore emphasis ("a
    // **settings page**", "a _settings page_") is read as its words.
    var text = CAMEL_HUMP.matcher(plain(sentence)).replaceAll(" ");
    var introduced = INTRODUCED.matcher(text);
    var clauses = new Clauses(text);
    while (introduced.find()) {
      var passive = passiveAfter(text, introduced.end());
      // "does not add a settings page" says there is none, which is no invention.
      if (passive == Passive.DENIED
          || (passive == Passive.NONE && deniedBy(clauses.endingAt(introduced.start())))) {
        continue;
      }
      var qualifier =
          words(introduced.group(1)).stream().filter(word -> !VAGUE.contains(word)).toList();
      var kind = introduced.group(2).toLowerCase(Locale.ROOT);
      if (!qualifier.isEmpty() && !change.backs(qualifier, kind)) {
        return true;
      }
    }
    return false;
  }

  /** Whether the artifact's {@code clause} takes it away or says there is none. */
  private static boolean deniedBy(String clause) {
    return removedInClause(clause) || negatedInClause(clause);
  }

  /**
   * Whether a {@link #REMOVAL} verb governs the artifact {@code clause} leads to: the verb is in
   * that clause, which punctuation or a dash ends, and no {@link #ADDITION} verb follows it there.
   * "removes a …" and "deletes the old flow and a …" are removals; "drops the old flow then adds a
   * …" and "removes cruft, a … is added" are not, nor is "replaces the old page with a …", whose
   * artifact is the new one.
   */
  private static boolean removedInClause(String clause) {
    var removals = verbs(clause, REMOVAL, REMOVAL_BARE);
    if (removals.isEmpty()) {
      return false;
    }
    var last = removals.getLast();
    return !leadsToNew(clause) && additionAt(clause, last.end()) < 0;
  }

  /**
   * Whether the artifact {@code clause} leads to is the new thing of a replace, rename or move: the
   * clause ends in a {@link #NEW_TARGET} word, and the nearest removal word before it is a {@link
   * #REPLACING} one, as verb or participle ("replaces the old page with a …", "the old page,
   * replaced by a …", "renames the old screen to a …"). A target word that leads elsewhere
   * ("deletes the flow renamed to legacy and a …") or follows a plain removal ("removes the link to
   * a …") leaves the artifact removed.
   */
  private static boolean leadsToNew(String clause) {
    var words = new ArrayList<String>();
    var word = WORD.matcher(clause);
    while (word.find()) {
      words.add(word.group().toLowerCase(Locale.ROOT));
    }
    // removedInClause read a removal verb in the clause, so it has words and a removal word stands
    // before its last one.
    var target = words.size() - 1;
    if (!NEW_TARGET.contains(words.get(target))) {
      return false;
    }
    var nearest =
        words.subList(0, target).reversed().stream()
            .filter(REMOVAL::contains)
            .findFirst()
            .orElse("");
    return REPLACING.contains(nearest);
  }

  /**
   * Whether a {@link #NEGATION} governs the artifact {@code clause} leads to: the negation is in
   * that clause and either no {@link #ADDITION} verb follows it ("ships without a …"), or the first
   * one follows within {@value #NEGATED_REACH} words, or right after "or", with no contrast or
   * conjunction between ("does not add a …", "doesn't yet ship a … or a …", "nor does it add a …",
   * "does not bump the v2.0 schema or add a …"). "does not touch billing but adds a …", "does not
   * touch billing and adds a …" and "ships without config and adds a …" are judged: the conjunction
   * starts a statement the negation does not reach.
   */
  private static boolean negatedInClause(String clause) {
    var negation = NEGATION.matcher(clause);
    var last = -1;
    while (negation.find()) {
      last = negation.end();
    }
    if (last < 0) {
      return false;
    }
    var addition = additionAt(clause, last);
    if (addition < 0) {
      return true;
    }
    var rest = clause.substring(last);
    var between = clause.substring(last, addition);
    return !CONTRAST.matcher(rest).find()
        && !CONJUNCTION.matcher(between).find()
        && (words(between).size() <= NEGATED_REACH || OR_BEFORE.matcher(between).find());
  }

  /**
   * Where the first {@link #ADDITION} verb in {@code text} at or after {@code from} starts; -1 with
   * none. The words before {@code from} still tell where a verb stands.
   */
  private static int additionAt(String text, int from) {
    return verbs(text, ADDITION, ADDITION_BARE).stream()
        .mapToInt(Verb::start)
        .filter(start -> start >= from)
        .findFirst()
        .orElse(-1);
  }

  /** A verb read in a text: its lower-case word and where it starts and ends. */
  private record Verb(String word, int start, int end) {}

  /**
   * The words of a stretch of text, lower-cased, with where each starts and ends counted from the
   * start of the stretch.
   */
  private record Words(List<String> words, List<Integer> starts, List<Integer> ends) {

    /**
     * The words of {@code text} from {@code from} that start within {@code reach} characters of it,
     * and the first word past that when there is one: a word is read as a verb by the words before
     * it and the one after it, and by whether it is the last, so the words further on change
     * nothing about those within reach.
     */
    static Words of(String text, int from, int reach) {
      var read = new Words(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
      var word = WORD.matcher(text).region(from, text.length());
      while (word.find()) {
        read.words.add(word.group().toLowerCase(Locale.ROOT));
        read.starts.add(word.start() - from);
        read.ends.add(word.end() - from);
        if (word.start() - from >= reach) {
          break;
        }
      }
      return read;
    }
  }

  /** Each word of {@code text} in one of {@code forms} that stands where a verb does, in order. */
  private static List<Verb> verbs(String text, Set<String> forms, Set<String> bare) {
    return verbs(Words.of(text, 0, text.length()), forms, bare);
  }

  private static List<Verb> verbs(Words read, Set<String> forms, Set<String> bare) {
    var words = read.words();
    var verbs = new ArrayList<Verb>();
    var infinitive = false;
    for (var i = 0; i < words.size(); i++) {
      var current = words.get(i);
      if (forms.contains(current) && inVerbPlace(words, i, bare, infinitive)) {
        verbs.add(new Verb(current, read.starts().get(i), read.ends().get(i)));
      }
      infinitive = infinitiveAfter(words, i, infinitive);
    }
    return verbs;
  }

  /**
   * Whether a modal or "to" still governs a bare verb after the word at {@code i}: one opens when
   * it is followed by a word that can be a verb ("will refactor", "to refactor"; not "to the
   * docs"), and closes at a finite {@link #ADDITION} or {@link #REMOVAL} form ("… and adds the
   * cache"), which starts a verb of its own.
   */
  private static boolean infinitiveAfter(List<String> words, int i, boolean open) {
    var word = words.get(i);
    if (INFINITIVE_LEAD.contains(word)) {
      return i + 1 < words.size() && !NOT_A_VERB.contains(words.get(i + 1));
    }
    var finite =
        (ADDITION.contains(word) && !ADDITION_BARE.contains(word))
            || (REMOVAL.contains(word) && !REMOVAL_BARE.contains(word));
    return open && !finite;
  }

  /**
   * Whether the verb form at {@code i} stands where a verb does: before its object ("adds a",
   * "ships the"; the artifact itself follows the last word), first in the text ("Deprecates the old
   * flow and a …", a summary line), after a subject, an auxiliary, a modal, a negation or "to" ("it
   * adds", "is building", "to build"), or after a coordinator: inflected ("and added tests"), or
   * bare when an earlier modal or "to" governs both verbs ({@code infinitive}: "will refactor the
   * router and remove old settings"), or inflected after a noun subject ({@link #afterNounSubject}:
   * "the script removes cruft"). "the old build script", "nightly builds and" and "the cache and
   * drop shadows" are nouns.
   */
  private static boolean inVerbPlace(
      List<String> words, int i, Set<String> bare, boolean infinitive) {
    if (i == 0 || i == words.size() - 1 || OBJECT_LEAD.contains(words.get(i + 1))) {
      return true;
    }
    var before = words.get(i - 1);
    return VERB_LEAD.contains(before)
        || (COORDINATOR.contains(before) && (infinitive || !bare.contains(words.get(i))))
        || (!bare.contains(words.get(i)) && afterNounSubject(words, i));
  }

  /**
   * Whether the inflected form at {@code i} follows a noun subject and leads to an object: a
   * determiner and at most {@value #SUBJECT_WORDS} words before it, or only such words back to the
   * start ("the script removes cruft", "the new migration drops settings", "Cleanup deletes stale
   * links"), and a word after it that is no {@link #NOT_A_VERB} word ("the nightly builds and a …",
   * "builds for admins" stay nouns). Read by shape alone, an adjective before a plural noun used as
   * a modifier looks the same ("the old builds script" reads as "the old … builds a script"); such
   * compounds are rare in summary prose, a noun subject is not.
   */
  private static boolean afterNounSubject(List<String> words, int i) {
    if (NOT_A_VERB.contains(words.get(i + 1))) {
      return false;
    }
    for (var j = i - 1; j >= Math.max(0, i - SUBJECT_WORDS - 1); j--) {
      var word = words.get(j);
      if (OBJECT_LEAD.contains(word)) {
        return j < i - 1;
      }
      if (NOT_A_VERB.contains(word)) {
        return false;
      }
    }
    return i <= SUBJECT_WORDS;
  }

  /**
   * Reads, for each artifact a sentence introduces, the clause its lead ends in: what follows the
   * lead's last break that starts a new clause. A break that leads into examples of what came
   * before ("removes legacy pages, e.g. a …") does not, nor does a comma, colon or dash whose
   * segment, up to the next break, holds no clause of its own ({@link #opening}): list items and
   * bare coordinated verbs continue the clause before them.
   *
   * <p>The artifacts are asked for in the order they stand, so each lead is the one before it and
   * more. A break that starts a clause whatever follows it ({@link Opening#SETTLED}) does so for
   * every later lead too, and none of them reads what stands before it: the sentence is read on
   * from the last such break, not from its start, for each artifact.
   */
  private static final class Clauses {

    private final String text;

    /** Where in the text the last settled break ends: the leads are read from here on. */
    private int settled;

    Clauses(String text) {
      this.text = text;
    }

    /** The clause the lead {@code text} up to {@code end} ends in. */
    String endingAt(int end) {
      var taken = new ArrayList<int[]>();
      // The character before a settled break's end is the break itself: no letter and no digit,
      // so nothing read after it looks back past it.
      var lead = withoutParentheticals(end, taken);
      var breaks = CLAUSE_END.matcher(lead);
      var ends = new ArrayList<Integer>();
      var listBreak = new ArrayList<Boolean>();
      while (breaks.find()) {
        ends.add(breaks.end());
        listBreak.add(LIST_BREAKS.indexOf(breaks.group().charAt(0)) >= 0);
      }
      var example = EXAMPLE_LEAD.matcher(lead);
      var abbreviation = SentenceBreaks.ABBREVIATION.matcher(lead).useTransparentBounds(true);
      var start = 0;
      var lastSettled = -1;
      for (var i = 0; i < ends.size(); i++) {
        var breakEnd = ends.get(i);
        var segmentEnd = i + 1 < ends.size() ? ends.get(i + 1) - 1 : lead.length();
        var continues =
            abbreviation
                    .region(Math.max(0, breakEnd - SentenceBreaks.ABBREVIATION_CHARS - 1), breakEnd)
                    .find()
                || example.region(breakEnd, lead.length()).lookingAt();
        var opening =
            continues ? Opening.NONE : opensAt(lead, breakEnd, segmentEnd, listBreak.get(i));
        if (opening != Opening.NONE) {
          start = breakEnd;
        }
        if (opening == Opening.SETTLED) {
          lastSettled = breakEnd;
        }
      }
      var clause = lead.substring(start);
      if (lastSettled >= 0 && !endsInOpenParenthetical(lead)) {
        settleAt(lastSettled, taken);
      }
      return clause;
    }

    /**
     * What the break that ends at {@code from} of {@code lead} opens. A break that is no list break
     * always starts a clause, settled once a word follows it; a list break starts one when its
     * segment, up to {@code to}, holds a clause of its own ({@link InventedArtifacts#opening}).
     */
    private static Opening opensAt(String lead, int from, int to, boolean listBreak) {
      if (listBreak) {
        return opening(lead, from, to);
      }
      return WORD.matcher(lead).region(from, lead.length()).find() ? Opening.SETTLED : Opening.HERE;
    }

    /**
     * Whether the last comma or dash of {@code lead} can still turn out to open a {@link
     * #PARENTHETICAL} once the lead is longer. A parenthetical holds at most three runs of letters,
     * digits, apostrophes and full stops, and an artifact is at least three words, so the two fit
     * only when the artifact follows the mark at once ("…, a settings page, …") or its first word
     * is joined to the one run after the mark by a full stop or an apostrophe ("…, nor.a settings
     * page, …"). A longer lead then loses the mark and what it encloses, which changes what the
     * breaks before it are followed by, so such a lead settles nothing.
     */
    private static boolean endsInOpenParenthetical(String lead) {
      var mark = -1;
      for (int i = 0; i < PARENTHETICAL_MARKS.length(); i++) {
        mark = Math.max(mark, lead.lastIndexOf(PARENTHETICAL_MARKS.charAt(i)));
      }
      return mark >= 0 && ONE_RUN.matcher(lead).region(mark + 1, lead.length()).matches();
    }

    /**
     * The text from {@link #settled} to {@code end} with each {@link #PARENTHETICAL} replaced by a
     * blank; {@code taken} receives where each one stood in the text.
     */
    private String withoutParentheticals(int end, List<int[]> taken) {
      var tail = new StringBuilder(end - settled);
      var parenthetical = PARENTHETICAL.matcher(text).region(settled, end);
      var at = settled;
      while (parenthetical.find()) {
        tail.append(text, at, parenthetical.start()).append(' ');
        taken.add(new int[] {parenthetical.start(), parenthetical.end()});
        at = parenthetical.end();
      }
      return tail.append(text, at, end).toString();
    }

    /** Moves {@link #settled} to the break that ends at {@code breakEnd} of the lead just read. */
    private void settleAt(int breakEnd, List<int[]> taken) {
      var textAt = settled;
      var leadAt = 0;
      for (var parenthetical : taken) {
        var kept = parenthetical[0] - textAt;
        if (breakEnd <= leadAt + kept) {
          break;
        }
        leadAt += kept + 1;
        textAt = parenthetical[1];
      }
      settled = textAt + breakEnd - leadAt;
    }

    /**
     * Whether {@code text} between {@code from} and {@code to} holds a clause of its own: a
     * negation, a removal verb, an {@link #ADDITION} verb where a verb stands, or a subject or
     * auxiliary word ({@link #VERB_LEAD}, "it", "is", "then"). Whichever it is stays one in a
     * longer lead. A verb read as one for being the lead's last word is followed there by an
     * artifact's "a", "an" or "new", which a verb stands before ({@link #OBJECT_LEAD}). The
     * artifact's word boundary knows only ASCII letters, so a letter outside them can stand right
     * before the article ("éa settings page"); the lead's last word then ends in that letter and
     * was no verb form to begin with.
     */
    private static Opening opening(String text, int from, int to) {
      var segment = text.substring(from, to);
      // Read from the break on, so an inflected verb opening the segment opens a clause ("…,
      // removing old settings", "— drops admin screens") and its last word still sees what follows
      // it. A bare form opening it continues a list of verbs ("does not add, ship or modify a …").
      var length = to - from;
      if (NEGATION.matcher(segment).find()) {
        return Opening.SETTLED;
      }
      var word = WORD.matcher(segment);
      while (word.find()) {
        if (VERB_LEAD.contains(word.group().toLowerCase(Locale.ROOT))) {
          return Opening.SETTLED;
        }
      }
      var read = Words.of(text, from, length);
      return Stream.concat(
                  verbs(read, REMOVAL, REMOVAL_BARE).stream(),
                  verbs(read, ADDITION, ADDITION_BARE).stream())
              .anyMatch(verb -> verb.start() < length && !continuesVerbList(verb, segment))
          ? Opening.SETTLED
          : Opening.NONE;
    }

    /** Whether {@code verb} is a bare form opening {@code segment}, after a list of verbs. */
    private static boolean continuesVerbList(Verb verb, String segment) {
      return (REMOVAL_BARE.contains(verb.word()) || ADDITION_BARE.contains(verb.word()))
          && segment.substring(0, verb.start()).isBlank();
    }
  }

  /** Whether a break starts a clause, and whether it does so whatever text follows the lead. */
  private enum Opening {
    NONE,
    HERE,
    SETTLED
  }

  /**
   * What the artifact's own clause, {@code text} from {@code from} up to its first break, says
   * about it: {@link Passive#ADDED} for a passive addition ("is added", "gets built", "is now
   * introduced"), {@link Passive#DENIED} for a negated one ("is not added", "isn't built", "was
   * never shipped").
   */
  private static Passive passiveAfter(String text, int from) {
    var breaks = CLAUSE_END.matcher(text).region(from, text.length());
    var clauseEnd = breaks.find() ? breaks.start() : text.length();
    var words = new ArrayList<String>();
    var word = WORD.matcher(text).region(from, clauseEnd);
    while (word.find()) {
      words.add(word.group().toLowerCase(Locale.ROOT));
    }
    for (var i = 0; i < words.size(); i++) {
      var passive = PASSIVE_LEAD.contains(words.get(i)) ? passiveFrom(words, i) : Passive.NONE;
      if (passive != Passive.NONE) {
        return passive;
      }
    }
    return Passive.NONE;
  }

  /**
   * The passive the {@link #PASSIVE_LEAD} at {@code lead} opens, within {@value #PASSIVE_REACH}.
   */
  private static Passive passiveFrom(List<String> words, int lead) {
    var last = Math.min(words.size() - 1, lead + PASSIVE_REACH + 1);
    for (var j = lead + 1; j <= last; j++) {
      if (ADDITION_PARTICIPLE.contains(words.get(j))) {
        return words.subList(lead + 1, j).stream().anyMatch(PASSIVE_NEGATION::contains)
            ? Passive.DENIED
            : Passive.ADDED;
      }
    }
    return Passive.NONE;
  }

  /**
   * What the change holds, as words: those of each changed path, and those of each added line.
   *
   * @param pathWords the words of each changed path, camel humps split
   * @param addedLines the words of each added line, camel humps split, in order
   * @param linesComplete whether every added file's lines are known: false when GitHub sent no
   *     patch for a text file that adds lines
   */
  record Change(
      List<List<String>> pathWords, List<List<String>> addedLines, boolean linesComplete) {

    static Change of(List<GitHubPullRequestClient.FileDiff> files) {
      var paths = new ArrayList<List<String>>();
      var added = new ArrayList<List<String>>();
      var complete = true;
      for (var file : files) {
        // A deleted file is not something the change adds.
        if (!"removed".equals(file.status())) {
          paths.add(words(file.filename()));
          // GitHub sends no patch for an oversized file: its added lines are unknown. A binary
          // file has none to know.
          complete &=
              file.patch() != null
                  || file.additions() == 0
                  || BINARY.matcher(file.filename()).find();
        }
        var patch = Objects.requireNonNullElse(file.patch(), "");
        for (var line : patch.split("\n", -1)) {
          if (line.startsWith("+")) {
            added.add(words(line.substring(1)));
          }
        }
      }
      return new Change(paths, added, complete);
    }

    /**
     * Whether the change backs an artifact of {@code kind} that {@code qualifier} names. With an
     * added file whose lines are unknown, a page, screen or endpoint counts as backed; a migration
     * is still judged, since a changed path names it as often as a line does.
     */
    boolean backs(List<String> qualifier, String kind) {
      if (!linesComplete && !"migration".equals(kind)) {
        return true;
      }
      return switch (kind) {
        case "migration" ->
            Stream.concat(pathWords.stream(), addedLines.stream())
                .anyMatch(words -> holdsFamily(words, "migrat"));
        case "endpoint" ->
            addedLines.stream()
                .anyMatch(words -> qualifier.stream().anyMatch(q -> holdsFamily(words, q)));
        default ->
            pathWords.stream()
                    .anyMatch(words -> qualifier.stream().anyMatch(q -> holdsFamily(words, q)))
                || addedLines.stream()
                    .anyMatch(
                        words ->
                            holdsFamily(words, kind)
                                && qualifier.stream().anyMatch(q -> holdsFamily(words, q)));
      };
    }

    private static boolean holdsFamily(List<String> words, String wanted) {
      return words.stream().anyMatch(word -> family(word, wanted));
    }
  }

  /** Whether two lower-case words are one, or one of them starts the other. */
  static boolean family(String word, String other) {
    if (word.equals(other)) {
      return true;
    }
    var wordFirst = word.length() <= other.length();
    var shorter = wordFirst ? word : other;
    var longer = wordFirst ? other : word;
    return shorter.length() >= MIN_FAMILY_CHARS && longer.startsWith(shorter);
  }

  /** The lower-case words of {@code text}, camel humps split ("SettingsPage" is two). */
  static List<String> words(String text) {
    return Arrays.stream(WORD_SPLIT.split(CAMEL_HUMP.matcher(text).replaceAll(" ")))
        .filter(word -> !word.isEmpty())
        .map(word -> word.toLowerCase(Locale.ROOT))
        .toList();
  }
}
