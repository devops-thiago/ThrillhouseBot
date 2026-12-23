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

import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Whether two findings describe the same defect. One predicate answers it for every surface that
 * pairs findings (#972): a later finding replaces an earlier "Things to double-check" item that is
 * the same defect (#951, #961), the open-thread guard drops a new item restating an open finding,
 * and the summary marks a double-check bullet "Same issue as" the inline finding it pairs with.
 * When two of those surfaces judged one pair two ways, the counts held one defect twice while the
 * summary called them one.
 *
 * <p>Two findings near each other are not the same defect just because they are close. On a
 * configuration table, adjacent rows document different keys, and their descriptions use the same
 * words ("doc", "operator", "default", the config class). The overlap test {@link
 * FollowUpAnalyzer#isSameFinding} uses for re-raises read the TRACKED_PORTS separator finding on
 * row 8 as the POLL_INTERVAL unit item on row 9 and dropped the item. The opposite also happened.
 * An events-table finding and a schema item on the same line, worded differently, stayed two
 * entries. Nor do common title words make a pair: "dequeue scans the whole job list on every job"
 * is not the approval-list finding twelve lines up (#964). So two findings are the same defect only
 * when one of these holds:
 *
 * <ul>
 *   <li>in the same file, the same line and the same title: the summary's own fold ({@link
 *       PrSummaryGenerator#reRaises});
 *   <li>in the same file, a line within {@link FollowUpAnalyzer#DUPLICATE_LINE_TOLERANCE}, and
 *       similar titles or one title sharing a run of words with the other's description;
 *   <li>in the same file, the same line, and either the titles share {@value #SHARED_TITLE_WORDS}
 *       content words, or one title names an identifier the other finding's title or description
 *       names too;
 *   <li>in the same file, titles that restate each other: a shared run of words and most of the
 *       shorter title's words ({@link SummarySurfaceDeduplicator#titlesRestate});
 *   <li>in any file, both titles name the same subject (a config key, a symbol, or the class the
 *       other finding's file is named after) and share a claim about it, another content word or a
 *       defect class ("What counts as a claim" below): a restatement on the paired doc or code file
 *       (#956) or on the file that calls the code (#972);
 *   <li>in any file, one finding's description cites the other's {@code file:line} and names a
 *       symbol from its title, and the titles share two content words or a defect class that make a
 *       claim as above (the words of a key both titles name are not a claim, #1634), or name
 *       {@value #SHARED_IDENTIFIERS} of the same identifiers;
 *   <li>in the same file, both quote one line of code of at least {@link
 *       FollowUpAnalyzer#MIN_FIX_LINE_CHARS} characters in their {@code suggestion_old}, and the
 *       titles share two content words or a defect class: the same flagged code, raised again at a
 *       line that moved (#1319);
 *   <li>in any file, both name the same set of sites, at least {@value #SHARED_SITES} long code
 *       names ({@link #SITE_NAME}) in their titles and descriptions, those shared being at least
 *       three quarters of the shorter list, and the titles share two content words or a defect
 *       class: one defect reported again from another of the files it spans, as #1315's "repository
 *       lookup in every candidate loop" was on two of the four resolvers it names (#1317).
 * </ul>
 *
 * <p>The two arms across files never pair a finding on a test file with one on the code it tests. A
 * test finding is about the test: its fake, its assertions, what it leaves out. "FakeSink accepts
 * empty-zone alerts the real WebhookSink rejects" names the type the fake stands in for, and so
 * does "WebhookSink never delivers alerts", but the two are separate defects (#1198).
 *
 * <p>What counts as a claim (#1634), where two titles name one subject or one description cites the
 * other finding: a shared word that says where a setting appears ("documented", "docs", "readme",
 * "parsed", "defined", "read") counts only when both titles deny it, by a negator before it in the
 * same clause or as "undocumented"; every other shared word counts, and the documentation class
 * never does. The rule holds for two findings that together read as English, titles and
 * descriptions; any others are compared on all their words, as before it.
 *
 * <p>The rule has a cost both ways. A gap one title puts without such a denial is listed twice:
 * "README does not mention HOLD_TTL" or "HOLD_TTL is missing from the docs" beside "HOLD_TTL is not
 * documented", "HOLD_TTL documentation is missing" beside "HOLD_TTL has no documentation", or a
 * "dirty read" beside "reads uncommitted rows", where the word is the defect itself. And two
 * defects still pair when both titles deny one place ("has no unit in the docs", "has no default in
 * the docs"; "no code applies the documented KEY", "KEY is not documented") or share a word one of
 * them denies ("never applied", "the default the code applies").
 *
 * <p>One question has a wider answer: whether a thread takes the place of a double-check item.
 * There {@link #restatesCitedLines} is asked too, for a thread some lines from the item (#1630). It
 * is not part of {@link #sameDefect}, because text alone does not always tell one defect cited by
 * its lines from the same mistake in two places, and the other callers drop a finding on the
 * answer.
 *
 * <p>Two vetoes come first, whatever the arm. Two titles that each name identifiers (a backticked
 * span, an {@code UPPER_SNAKE} or {@code snake_case} name, a {@code camelCase} name) and share none
 * are never the same defect. Nor are two titles that each name a defect class (a race, an
 * off-by-one, a hardcoded credential, a documentation gap, …) and share none: a check-then-act race
 * and an off-by-one on the same limit check are two defects however many words they share (#964). A
 * key named only in a description never pairs two findings. A false match removes an open finding
 * from the counts, while a missed one only lists a defect twice, so ambiguous pairs stay separate.
 */
final class DefectIdentity {

  private DefectIdentity() {}

  /** Content words two same-line titles must share when neither names a common identifier. */
  static final int SHARED_TITLE_WORDS = 2;

  /** Identifiers two titles must both name for a citation between the two to pair them (#1634). */
  static final int SHARED_IDENTIFIERS = 2;

  /** Claim words two titles must share when one finding cites the other's lines (#1630). */
  static final int SHARED_CITED_WORDS = 4;

  /** Long code names two findings must both name before they name one set of sites (#1317). */
  static final int SHARED_SITES = 3;

  /** The fewest characters a code name needs to count as a site: short names recur by chance. */
  static final int MIN_SITE_NAME = 12;

  /**
   * A code name of two words or more in {@code camelCase} or {@code PascalCase}, such as {@code
   * getRepository} or {@code RepoSettingsResolver}: the methods, tests and types a finding names as
   * the places its defect sits. Bounded like {@link #IDENTIFIER_SHAPES}.
   */
  static final Pattern SITE_NAME =
      Pattern.compile("\\b([A-Za-z][a-z0-9]{0,63}(?:[A-Z][a-z0-9]{1,63}){1,16})\\b");

  /**
   * Identifier shapes in a finding title, in order of preference where two start at the same
   * character: a backticked span, an underscore-joined name in either case, or a {@code camelCase}
   * name. Group 1 of each is the name. Every quantifier is bounded, as in {@code
   * ConfigKeyContextResolver}, so a crafted title cannot drive the matcher into deep recursion.
   */
  private static final List<Pattern> IDENTIFIER_SHAPES =
      List.of(
          Pattern.compile("`([^`\\n]{1,120})`"),
          Pattern.compile("\\b([A-Za-z][A-Za-z0-9]{0,63}(?:_[A-Za-z0-9]{1,64}){1,16})\\b"),
          Pattern.compile("\\b([a-z][a-z0-9]{0,63}(?:[A-Z][a-z0-9]{0,63}){1,16})\\b"));

  /**
   * Symbol shapes in a title that name code but are too broad for {@link #IDENTIFIER_SHAPES}'s veto
   * (two titles naming two classes may still be one defect): a dotted member such as {@code
   * PortEvent.parse}, a call such as {@code topN()}, and a {@code PascalCase} name of two or more
   * words such as {@code ZoneQuota}. They are positive evidence only.
   */
  private static final List<Pattern> SYMBOL_SHAPES =
      List.of(
          Pattern.compile("\\b([A-Za-z_]\\w{1,63}(?:\\.[A-Za-z_]\\w{1,63}){1,4})"),
          Pattern.compile("\\b([A-Za-z_]\\w{1,63})\\(\\)"),
          Pattern.compile("\\b([A-Z][a-z0-9]{1,63}(?:[A-Z][a-z0-9]{0,63}){1,16})\\b"));

  /** The word, and the defect class, that says no more than that a finding is about the docs. */
  private static final String DOCUMENTATION = "documentation";

  /**
   * The defect classes a title can name, each by words that name nothing else. Generic words that
   * documentation findings use as often as the class would suggest ({@code lock}, {@code token},
   * {@code page}, {@code key}) are left out: a class only vetoes or supports a pair when both
   * titles name one.
   */
  private static final Map<String, Pattern> DEFECT_CLASSES =
      Map.of(
          "concurrency",
          classPattern(
              "races?|racy|concurren\\w{0,12}|(?:un)?synchroni[sz]\\w{0,12}|thread-?safe\\w{0,6}"
                  + "|atomic\\w{0,6}|deadlocks?|mutex\\w{0,4}|check-then-act|simultaneous\\w{0,2}"
                  + "|in parallel|at once|at the same time|interleav\\w{0,4}|toctou"),
          "off-by-one",
          classPattern("off[- ]by[- ]one|fencepost"),
          "injection",
          classPattern("injection|injects?|injected"),
          "credential",
          classPattern("credentials?|secrets?|passwords?|hard-?coded"),
          DOCUMENTATION,
          classPattern("documentation|documented|documents?|undocumented|docs?|readme|docstrings?"),
          "complexity",
          classPattern("quadratic|complexity|o\\(n[^)]{0,8}\\)"),
          "pagination",
          classPattern("pagination|paginat\\w{0,6}|first page|next page"),
          "crash",
          classPattern("crash\\w{0,4}|panics?|panicking"),
          "unbounded",
          classPattern("unbounded|without bound|leaks?|leaking"),
          "nullness",
          classPattern("null|nil|npe|nullpointer\\w{0,9}|nullable|dereferenc\\w{0,4}"));

  /**
   * The words that say where a setting appears, not what is wrong with it, each with the place it
   * names; every word for the docs names one place. "RAIL_ZONES and RAIL_API_TOKEN are parsed and
   * documented but never applied" and "RAIL_API_TOKEN documented default is 'none' but the code
   * falls back to a built-in token" are two defects of one key (#1634), while a place both titles
   * deny ("undocumented", "has no docs"; "never read", "no code ever reads it") is one defect.
   * Stemmed as {@link SummarySurfaceDeduplicator#claim} stems a word.
   *
   * <p>The words are English, as the negators {@code claim} knows are. Portuguese has neither here:
   * "não" and "nunca" deny nothing, and "no" ("in the") reads as the English negator, so "não está
   * no README" and "ausente do README" would share no claim. They are therefore used only for two
   * findings that together read as English ({@link #readAsEnglish}).
   */
  private static final Map<String, String> LOCATION_WORDS =
      Map.of(
          stem("documented"), "docs",
          stem(DOCUMENTATION), "docs",
          stem("docs"), "docs",
          stem("readme"), "docs",
          stem("undocumented"), "docs",
          stem("parsed"), "parser",
          stem("defined"), "definition",
          stem("read"), "reader");

  /** The one location word that denies its place by itself. */
  private static final String UNDOCUMENTED = stem("undocumented");

  /** Where a negator stops reaching: "never applied, as documented" denies nothing of the docs. */
  private static final Pattern CLAUSE_BREAK =
      Pattern.compile(
          "[.,;:]\\s|[()]|\\s[-\u2013\u2014]\\s|\\b(?:and|as|but|while|despite|though|although)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * Where a sentence of a description ends: a line of a list does too, and the dot of a file name
   * has no space after it.
   */
  private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?;])\\s|\\n");

  private static String stem(String word) {
    return SummarySurfaceDeduplicator.claim(word).words().getFirst();
  }

  private static Pattern classPattern(String words) {
    return Pattern.compile("(?<![a-z0-9_])(?:" + words + ")(?![a-z0-9_])");
  }

  /** Whether {@code finding} and {@code prior}, an earlier finding, describe the same defect. */
  static boolean sameDefect(ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    return sameDefect(Finding.fromAiResponse(finding), Finding.fromAiResponse(prior));
  }

  /**
   * Whether two findings describe the same defect. Symmetric: the summary pairs a bullet with an
   * inline finding in whichever order the round lists them, and replacement asks it of a later
   * finding and an earlier one, so the two must agree on every pair.
   */
  static boolean sameDefect(Finding a, Finding b) {
    if (a.file() == null || b.file() == null) {
      return false;
    }
    if (namesDifferentIdentifiers(a.title(), b.title()) || classesConflict(a.title(), b.title())) {
      return false;
    }
    if (FilePaths.same(a.file(), b.file()) && sameDefectInFile(a, b)) {
      return true;
    }
    if (ReviewDiffFormatter.isTestFile(a.file()) != ReviewDiffFormatter.isTestFile(b.file())) {
      return false;
    }
    return sharesSubject(a, b)
        || citesLocation(a, b)
        || citesLocation(b, a)
        || namesSameSites(a, b);
  }

  /** The arms that need both findings in one file. */
  private static boolean sameDefectInFile(Finding a, Finding b) {
    if (PrSummaryGenerator.reRaises(a, b)) {
      return true;
    }
    if (Math.abs(a.line() - b.line()) <= FollowUpAnalyzer.DUPLICATE_LINE_TOLERANCE
        && (FindingDeduplicator.titleSimilarity(a.title(), b.title())
                >= FindingDeduplicator.TITLE_SIMILARITY_THRESHOLD
            || SummarySurfaceDeduplicator.titleSharesPhraseWith(a.title(), b.description())
            || SummarySurfaceDeduplicator.titleSharesPhraseWith(b.title(), a.description())
            || SummarySurfaceDeduplicator.titlesStateOneClaim(a.title(), b.title()))) {
      return true;
    }
    if (a.line() == b.line()
        && (sharedTitleWords(a.title(), b.title()) >= SHARED_TITLE_WORDS
            || namesIdentifierOf(a.title(), b)
            || namesIdentifierOf(b.title(), a))) {
      return true;
    }
    return SummarySurfaceDeduplicator.titlesRestate(a.title(), b.title()) || sharesAnchor(a, b);
  }

  /**
   * Whether one of two findings in one file cites the lines the other is on and says the same thing
   * of them (#1630), asked only when a thread may take the place of a double-check item ({@link
   * FollowUpAnalyzer#replaces}). "saveBucket assumes a buckets table that nothing in this change
   * creates", on line 22 and citing "store.zig lines 25-31", is the thread on line 27, "INSERT
   * targets a buckets table nothing in this change creates" (ThrillhouseBot-test#303). The two
   * {@link #sameDefect vetoes} hold here too, only findings that read as English are compared, and
   * all of these are needed:
   *
   * <ul>
   *   <li>the titles share {@value #SHARED_CITED_WORDS} {@link #claimWords}, two thirds of the
   *       shorter title's words. Neither a key both name nor "documented" counts: "{@code
   *       FERRY_MAX_QUEUE} is parsed into MaxQueue but never applied" and "Invalid {@code
   *       FERRY_HOLD_TTL} and {@code FERRY_MAX_QUEUE} values are silently ignored" share only the
   *       key, under a range over the line (ThrillhouseBot-test#304);
   *   <li>each description names a word that only the other's title has. The thread above says
   *       "saveBucket", and the item quotes the INSERT;
   *   <li>the descriptions {@link #descriptionsAgree agree};
   *   <li>one of them {@link #restatesWhereItCites cites the other's line} in a sentence that says
   *       what is wrong there and names its own subject.
   * </ul>
   *
   * <p>The second and the last tell one defect from the same mistake in two places, which reads
   * alike and is often cited to compare. They do not always: any sentence of either finding that
   * cites the other place, says what is wrong there and names the citing finding's own subject
   * passes. "Like the limit of a user (quota.ts:30-36), the team quota ignores pending uploads", in
   * a finding on the team quota, replaces the item on the user limit when that one names the team
   * quota too.
   */
  static boolean restatesCitedLines(Finding a, Finding b) {
    if (!FilePaths.same(a.file(), b.file())
        || namesDifferentIdentifiers(a.title(), b.title())
        || classesConflict(a.title(), b.title())
        || !titlesShareMostClaims(a, b)
        || !readAsEnglish(a, b)) {
      return false;
    }
    var onlyInA = wordsOnlyIn(a.title(), b.title());
    var onlyInB = wordsOnlyIn(b.title(), a.title());
    var textA = ownDescription(a);
    var textB = ownDescription(b);
    var wordsA = contentWords(textA);
    var wordsB = contentWords(textB);
    return namesAnyOf(onlyInA, wordsB)
        && namesAnyOf(onlyInB, wordsA)
        && descriptionsAgree(wordsA, wordsB)
        && (restatesWhereItCites(textA, onlyInA, b, wordsB)
            || restatesWhereItCites(textB, onlyInB, a, wordsA));
  }

  /**
   * Whether the titles share {@value #SHARED_CITED_WORDS} {@link #claimWords}, the subjects both
   * name aside, that are two thirds of the shorter title's content words.
   */
  private static boolean titlesShareMostClaims(Finding a, Finding b) {
    var shared = sharedClaimWords(a, b, sharedSubjects(a, b), LOCATION_WORDS).size();
    var shorter = Math.min(contentWords(a.title()).size(), contentWords(b.title()).size());
    return shared >= SHARED_CITED_WORDS && shared * 3 >= shorter * 2;
  }

  /** The content words of {@code title} that {@code otherTitle} does not have. */
  private static Set<String> wordsOnlyIn(String title, String otherTitle) {
    var words = new HashSet<>(contentWords(title));
    words.removeAll(contentWords(otherTitle));
    return words;
  }

  private static boolean namesAnyOf(Set<String> subject, Set<String> words) {
    return subject.stream().anyMatch(words::contains);
  }

  private static Set<String> contentWords(String text) {
    return SummarySurfaceDeduplicator.claim(text).wordSet();
  }

  /**
   * Whether a sentence of {@code description} that cites a {@link CitedLines#isShortRange short
   * range} over {@code cited}'s line {@link #descriptionsAgree agrees} by itself with {@code
   * citedWords}, those of what that finding says, and names one of {@code own}, the words only the
   * title of the citing finding has. A sentence that compares another place mostly fails one of the
   * two: "The credit note handler has the same gap (handlers.py:40-46)" says nothing of the gap,
   * and "The primary (rds.tf:30-38) does not set storage_encrypted either, so its disk is in clear
   * text too" says nothing of the replica the finding is on.
   */
  private static boolean restatesWhereItCites(
      String description, Set<String> own, Finding cited, Set<String> citedWords) {
    var citation = citationOf(cited.file());
    return SENTENCE_END
        .splitAsStream(description)
        .filter(
            sentence ->
                citedLines(sentence, cited.file(), citation).stream()
                    .anyMatch(lines -> lines.isShortRange() && lines.holds(cited.line(), 0)))
        .map(DefectIdentity::contentWords)
        .anyMatch(words -> namesAnyOf(own, words) && descriptionsAgree(words, citedWords));
  }

  /**
   * Whether the content words of two {@link #ownDescription own descriptions}, or of a sentence of
   * one, share the part of the shorter side's that {@link FindingDeduplicator#sharesContent} asks
   * of one claim reworded. The titles are left out: they were compared, and would carry a
   * description of a few words.
   */
  private static boolean descriptionsAgree(Set<String> words, Set<String> otherWords) {
    var shorter = Math.min(words.size(), otherWords.size());
    var shared = words.stream().filter(otherWords::contains).count();
    return shorter >= FindingDeduplicator.MIN_CONTENT_TOKENS
        && shared >= shorter * FindingDeduplicator.CONTENT_WORD_OVERLAP_THRESHOLD;
  }

  /**
   * Whether two findings in one file quote the same line of flagged code, one of at least {@link
   * FollowUpAnalyzer#MIN_FIX_LINE_CHARS} non-whitespace characters, and their titles share {@value
   * #SHARED_TITLE_WORDS} content words or a defect class (#1319). The anchor follows the code when
   * a later push moves it, where the line number does not: a round that raises a finding again five
   * lines down still quotes the same code.
   */
  static boolean sharesAnchor(Finding a, Finding b) {
    var lines = anchorLines(a.suggestionOld());
    lines.retainAll(anchorLines(b.suggestionOld()));
    return !lines.isEmpty() && titlesAgree(a.title(), b.title());
  }

  /** The stripped lines of {@code anchor} long enough to identify the code they quote. */
  private static Set<String> anchorLines(String anchor) {
    var lines = new HashSet<String>();
    if (anchor == null) {
      return lines;
    }
    for (var line : anchor.split("\n", -1)) {
      var stripped = line.strip();
      if (stripped.codePoints().filter(c -> !Character.isWhitespace(c)).count()
          >= FollowUpAnalyzer.MIN_FIX_LINE_CHARS) {
        lines.add(stripped);
      }
    }
    return lines;
  }

  /**
   * Whether two findings name the same set of sites (#1317): each names at least {@value
   * #SHARED_SITES} {@link #sites}, at least {@value #SHARED_SITES} of them are named by both and
   * make up three quarters of the shorter list, and the titles share {@value #SHARED_TITLE_WORDS}
   * content words or a defect class. The same defect reported once from each of the files it spans
   * names the same methods and types, while two defects that merely touch the same class rarely
   * share three of its long names and most of their own.
   */
  private static boolean namesSameSites(Finding a, Finding b) {
    var sitesA = sites(a);
    var sitesB = sites(b);
    var shared = new HashSet<>(sitesA);
    shared.retainAll(sitesB);
    return shared.size() >= SHARED_SITES
        && shared.size() * 4 >= Math.min(sitesA.size(), sitesB.size()) * 3
        && titlesAgree(a.title(), b.title());
  }

  /**
   * The long code names ({@link #SITE_NAME}, at least {@link #MIN_SITE_NAME} characters) a
   * finding's title and own description name, lowercased.
   */
  static Set<String> sites(Finding finding) {
    var names = new HashSet<String>();
    var text =
        Objects.toString(finding.title(), "") + " " + Objects.toString(ownDescription(finding), "");
    var matcher = SITE_NAME.matcher(text);
    while (matcher.find()) {
      var name = matcher.group(1);
      if (name.length() >= MIN_SITE_NAME) {
        names.add(name.toLowerCase(Locale.ROOT));
      }
    }
    return names;
  }

  /** Whether two titles share {@value #SHARED_TITLE_WORDS} content words or a defect class. */
  private static boolean titlesAgree(String title, String otherTitle) {
    return sharedTitleWords(title, otherTitle) >= SHARED_TITLE_WORDS
        || sharesClass(title, otherTitle);
  }

  /**
   * Whether both titles name one subject — a key, a symbol, or the class one finding's file is
   * named after — and share a claim about it: a content word beyond that subject's own that is not
   * one of the {@link #LOCATION_WORDS}, or a defect class other than {@code documentation} (#956,
   * #972, #1634). The subject alone is not enough: a docs finding about {@code
   * COLDCHAIN_MAX_BATCH}'s blank default and a code finding that it is never enforced name the same
   * key and are two defects, also when both titles say it is documented.
   *
   * <p>A subject that is only a file's class name is as common as prose ("Auth rejects valid tokens
   * when the cache is cold", "Auth always rejects the first valid token after startup"; "Main
   * thread races …" on two unrelated files), so a shared word or defect class beside it is not
   * enough: it pairs two findings only when one finding's description names a symbol of the other's
   * title (the waitlist finding on {@code BedAllocator.java} explains that nothing calls {@code
   * Waitlist.ordered()} or {@code topN()}, the symbols the {@code Waitlist.java} item's title
   * names).
   */
  private static boolean sharesSubject(Finding a, Finding b) {
    var shared = sharedSubjects(a, b);
    if (shared.isEmpty()) {
      return false;
    }
    if (!sharesClaim(a, b, shared, 1)) {
      return false;
    }
    var symbols = symbols(a.title());
    symbols.addAll(symbols(b.title()));
    return shared.stream().anyMatch(symbols::contains)
        || namesSymbolOf(ownDescription(a), b)
        || namesSymbolOf(ownDescription(b), a);
  }

  /** The {@link #subjects} of either finding that both titles name. */
  private static Set<String> sharedSubjects(Finding a, Finding b) {
    var shared = new HashSet<String>();
    collectNamed(subjects(a), b.title(), shared);
    return collectNamed(subjects(b), a.title(), shared);
  }

  /**
   * Whether the titles share {@code enough} {@link #claimWords}, the words of the {@code subjects}
   * they both name aside, or a defect class that makes a claim: any but {@link #DOCUMENTATION}.
   * Unless the two {@link #readAsEnglish read as English}, every word and class counts, as before
   * #1634.
   */
  private static boolean sharesClaim(Finding a, Finding b, Set<String> subjects, int enough) {
    var english = readAsEnglish(a, b);
    var classes = sharedClasses(a.title(), b.title());
    if (english) {
      classes.remove(DOCUMENTATION);
    }
    if (!classes.isEmpty()) {
      return true;
    }
    var locations = english ? LOCATION_WORDS : Map.<String, String>of();
    return sharedClaimWords(a, b, subjects, locations).size() >= enough;
  }

  /** The {@link #claimWords} both titles have, those of the {@code subjects} left out. */
  private static Set<String> sharedClaimWords(
      Finding a, Finding b, Set<String> subjects, Map<String, String> locations) {
    var subjectWords = new HashSet<String>();
    subjects.forEach(
        subject -> subjectWords.addAll(SummarySurfaceDeduplicator.claim(subject).wordSet()));
    var words = claimWords(a.title(), subjectWords, locations);
    words.retainAll(claimWords(b.title(), subjectWords, locations));
    return words;
  }

  /** Whether the titles and own descriptions of the two, taken together, read as English. */
  private static boolean readAsEnglish(Finding a, Finding b) {
    var text =
        Stream.of(a.title(), ownDescription(a), b.title(), ownDescription(b))
            .filter(Objects::nonNull)
            .collect(Collectors.joining("\n"));
    return ProseLanguage.of(text) == ProseLanguage.ENGLISH;
  }

  /**
   * What {@code title} says of the setting it names: its content words, except that one of the
   * {@code locations} counts only where the title denies it, after a negator in the same clause or
   * as "undocumented", and then as its place denied. So "is not documented" and "has no docs" say
   * one thing, and "is documented" says nothing. The {@code subjectWords} are left out.
   */
  private static Set<String> claimWords(
      String title, Set<String> subjectWords, Map<String, String> locations) {
    var said = new HashSet<String>();
    for (var clause : CLAUSE_BREAK.split(Objects.toString(title, ""))) {
      var claim = SummarySurfaceDeduplicator.claim(clause);
      var words = claim.words();
      var deniedFrom = claim.negatedAt().stream().min(Integer::compare).orElse(words.size());
      for (var i = 0; i < words.size(); i++) {
        var word = words.get(i);
        var place = locations.get(word);
        var denied = i >= deniedFrom || UNDOCUMENTED.equals(word);
        if (place == null) {
          said.add(word);
        } else if (denied && !subjectWords.contains(word)) {
          said.add("not in " + place);
        }
      }
    }
    said.removeAll(subjectWords);
    return said;
  }

  /** Whether {@code text} names a symbol of {@code other}'s title. */
  private static boolean namesSymbolOf(String text, Finding other) {
    return !collectNamed(symbols(other.title()), text, new HashSet<>()).isEmpty();
  }

  /**
   * Whether {@code citing}'s description cites {@code cited}'s location — its file name followed by
   * a line, or a line range, within {@link FollowUpAnalyzer#DUPLICATE_LINE_TOLERANCE} of it — and
   * names a symbol of {@code cited}'s title, while the two titles share {@value
   * #SHARED_TITLE_WORDS} words or a defect class that make a claim ({@link #claimWords}). A finding
   * that explains its defect by quoting the earlier finding's own code is restating it from the
   * caller's side (#972).
   *
   * <p>The words of a subject both titles name are not counted: {@code HIVE_IDS} alone brings two,
   * and paired the docs finding on its missing separator with the one on the loaded value nothing
   * uses, whose line it cites (#1634). Two titles that name {@value #SHARED_IDENTIFIERS} of the
   * same identifiers do pair: the later thread on {@code hive_ids} and {@code flush_interval} is
   * the earlier item on those two. Where the findings do not read as English, a key's own words
   * count, as before #1634.
   */
  private static boolean citesLocation(Finding citing, Finding cited) {
    var description = ownDescription(citing);
    if (description == null || cited.title() == null) {
      return false;
    }
    if (citedLines(description, cited.file(), citationOf(cited.file())).stream()
            .noneMatch(
                lines -> lines.holds(cited.line(), FollowUpAnalyzer.DUPLICATE_LINE_TOLERANCE))
        || collectNamed(subjects(cited), description, new HashSet<>()).isEmpty()) {
      return false;
    }
    var aside = readAsEnglish(citing, cited) ? sharedSubjects(citing, cited) : Set.<String>of();
    return sharesClaim(citing, cited, aside, SHARED_TITLE_WORDS)
        || sharesIdentifiers(citing.title(), cited.title());
  }

  /** Whether both titles name {@value #SHARED_IDENTIFIERS} of the same identifiers. */
  private static boolean sharesIdentifiers(String title, String otherTitle) {
    var names = identifiers(title);
    names.retainAll(identifiers(otherTitle));
    return names.size() >= SHARED_IDENTIFIERS;
  }

  /** The lines a text cites, {@code from} the lower; one line is a range of itself. */
  private record CitedLines(int from, int to) {

    boolean holds(int line, int tolerance) {
      return line >= from - tolerance && line <= to + tolerance;
    }

    /**
     * Whether these are two lines or more, and few enough to point at one place: a range over a
     * whole file or table holds every finding in it. {@link FollowUpAnalyzer#REPEAT_WINDOW} is the
     * reach within which a repeat is told by its content, and 152 of the 161 ranges the posted
     * findings cite in their own file are no longer.
     */
    boolean isShortRange() {
      return from < to && to - from < FollowUpAnalyzer.REPEAT_WINDOW;
    }
  }

  private static String fileName(String file) {
    return file.substring(file.lastIndexOf('/') + 1);
  }

  /**
   * What a citation of lines of {@code file} looks like, by its path or its name alone. Groups 1 to
   * 3 are the path and the lines after it, groups 4 to 6 the lines and the path after them.
   */
  private static Pattern citationOf(String file) {
    var path = "((?:[^\\s`\"'(),;:<>]{1,200}/)?" + Pattern.quote(fileName(file)) + ")";
    var range = "(\\d{1,6})(?:\\s{0,2}(?:[-–]|\\.\\.|to)\\s{0,2}(\\d{1,6}))?";
    return Pattern.compile(
        "(?<![\\w/])"
            + path
            + "(?::|,?\\s{1,2}lines?\\s{1,2})"
            + range
            + "|\\blines?\\s{1,2}"
            + range
            + "\\s{1,2}(?:of|in)\\s{1,2}[`\"']?"
            + path,
        Pattern.CASE_INSENSITIVE);
  }

  /**
   * The lines of {@code file} that {@code text} cites as {@code pattern}, {@link #citationOf} it.
   */
  private static List<CitedLines> citedLines(String text, String file, Pattern pattern) {
    if (fileName(file).isBlank()) {
      return List.of();
    }
    var citation = pattern.matcher(text);
    var cited = new ArrayList<CitedLines>();
    while (citation.find()) {
      var pathGroup = citation.group(1) != null ? 1 : 6;
      var mentionedPath = citation.group(pathGroup).toLowerCase(Locale.ROOT);
      if (mentionedPath.indexOf('/') >= 0
          && !FilePaths.same(mentionedPath, file.toLowerCase(Locale.ROOT))) {
        continue;
      }
      var first = pathGroup == 1 ? 2 : 4;
      var from = Integer.parseInt(citation.group(first));
      var to =
          citation.group(first + 1) == null ? from : Integer.parseInt(citation.group(first + 1));
      cited.add(new CitedLines(Math.min(from, to), Math.max(from, to)));
    }
    return cited;
  }

  /**
   * The subjects a finding's title names, lowercased: its {@link #symbols}, and the class its own
   * file is named after when the title names it ({@code Waitlist} for a finding on {@code
   * Waitlist.java} titled "Waitlist is never served"). Names under three characters say nothing.
   */
  static Set<String> subjects(Finding finding) {
    var title = Objects.toString(finding.title(), "");
    var names = symbols(title);
    var file = Objects.toString(finding.file(), "");
    var stem = file.substring(file.lastIndexOf('/') + 1);
    var dot = stem.indexOf('.');
    stem = (dot > 0 ? stem.substring(0, dot) : stem).toLowerCase(Locale.ROOT);
    if (stem.length() >= 3 && namesWhole(title.toLowerCase(Locale.ROOT), stem)) {
      names.add(stem);
    }
    return names;
  }

  /**
   * The code names a title carries, lowercased: its identifiers and the broader {@link
   * #SYMBOL_SHAPES}. Names under three characters say nothing.
   */
  static Set<String> symbols(String title) {
    var names = identifiers(title);
    if (title != null) {
      for (var shape : SYMBOL_SHAPES) {
        var matcher = shape.matcher(title);
        while (matcher.find()) {
          names.add(matcher.group(1).toLowerCase(Locale.ROOT));
        }
      }
    }
    names.removeIf(name -> name.length() < 3);
    return names;
  }

  /**
   * Adds to {@code into} each of {@code names} that {@code text} names whole; returns {@code into}.
   */
  private static Set<String> collectNamed(Set<String> names, String text, Set<String> into) {
    if (text == null) {
      return into;
    }
    var lower = text.toLowerCase(Locale.ROOT);
    for (var name : names) {
      if (namesWhole(lower, name)) {
        into.add(name);
      }
    }
    return into;
  }

  /** The defect classes {@code title} names. */
  static Set<String> defectClasses(String title) {
    var classes = new HashSet<String>();
    if (title == null) {
      return classes;
    }
    var lower = title.toLowerCase(Locale.ROOT);
    DEFECT_CLASSES.forEach(
        (name, pattern) -> {
          if (pattern.matcher(lower).find()) {
            classes.add(name);
          }
        });
    return classes;
  }

  /** Whether both titles name a defect class and they share none. */
  static boolean classesConflict(String title, String otherTitle) {
    var classes = defectClasses(title);
    var otherClasses = defectClasses(otherTitle);
    return !classes.isEmpty()
        && !otherClasses.isEmpty()
        && classes.stream().noneMatch(otherClasses::contains);
  }

  private static boolean sharesClass(String title, String otherTitle) {
    return !sharedClasses(title, otherTitle).isEmpty();
  }

  private static Set<String> sharedClasses(String title, String otherTitle) {
    var classes = defectClasses(title);
    classes.retainAll(defectClasses(otherTitle));
    return classes;
  }

  /**
   * Whether both titles name identifiers and none of them is the same name, so the two findings are
   * about different things: two config keys, two tables, two methods. One name containing the other
   * ({@code poll_interval} and {@code poll_interval_seconds}) counts as the same name.
   */
  static boolean namesDifferentIdentifiers(String title, String otherTitle) {
    var names = identifiers(title);
    var otherNames = identifiers(otherTitle);
    if (names.isEmpty() || otherNames.isEmpty()) {
      return false;
    }
    for (var name : names) {
      for (var other : otherNames) {
        if (name.contains(other) || other.contains(name)) {
          return false;
        }
      }
    }
    return true;
  }

  /** The identifiers {@code title} names, lowercased. */
  static Set<String> identifiers(String title) {
    var names = new HashSet<String>();
    if (title == null) {
      return names;
    }
    var shapes = IDENTIFIER_SHAPES.stream().map(shape -> shape.matcher(title)).toList();
    var found = new boolean[shapes.size()];
    for (var i = 0; i < shapes.size(); i++) {
      found[i] = shapes.get(i).find();
    }
    for (var next = firstFrom(shapes, found); next != null; next = firstFrom(shapes, found)) {
      var name = next.group(1);
      if (!name.isBlank()) {
        names.add(name.strip().toLowerCase(Locale.ROOT));
      }
      skipTo(shapes, found, next.end());
    }
    return names;
  }

  /**
   * The match that starts first among {@code shapes}' current ones, the earlier shape winning a
   * tie, as one pattern alternating the shapes in that order would find it; {@code null} when none
   * has a match left.
   */
  private static Matcher firstFrom(List<Matcher> shapes, boolean[] found) {
    Matcher first = null;
    for (var i = 0; i < shapes.size(); i++) {
      if (found[i] && (first == null || shapes.get(i).start() < first.start())) {
        first = shapes.get(i);
      }
    }
    return first;
  }

  /** Moves every shape whose current match starts before {@code at} on to its next one from it. */
  private static void skipTo(List<Matcher> shapes, boolean[] found, int at) {
    for (var i = 0; i < shapes.size(); i++) {
      if (found[i] && shapes.get(i).start() < at) {
        found[i] = shapes.get(i).find(at);
      }
    }
  }

  /** Whether {@code finding}'s title or description names an identifier from {@code title}. */
  private static boolean namesIdentifierOf(String title, Finding finding) {
    var text =
        (Objects.toString(finding.title(), "")
                + " "
                + Objects.toString(ownDescription(finding), ""))
            .toLowerCase(Locale.ROOT);
    return identifiers(title).stream().anyMatch(name -> namesWhole(text, name));
  }

  /**
   * A finding's description without the unverified note a fail-open round appends to every finding
   * it kept (#885): the note is shared verbatim, so it would pair any two such findings and says
   * nothing about either defect. The summary's claim matching strips it the same way.
   */
  private static String ownDescription(Finding finding) {
    return FindingVerificationService.withoutUnverifiedNote(finding.description());
  }

  /**
   * Whether {@code text} names {@code name} as a whole word: no letter, digit or underscore runs on
   * from it at a word-character edge, so {@code events} is not found inside "prevents". An edge
   * that is itself punctuation ({@code user.name()}) needs no boundary.
   */
  static boolean namesWhole(String text, String name) {
    for (var at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + 1)) {
      var end = at + name.length();
      if ((at == 0 || !continuesWord(name.charAt(0), text.charAt(at - 1)))
          && (end == text.length()
              || !continuesWord(name.charAt(name.length() - 1), text.charAt(end)))) {
        return true;
      }
    }
    return false;
  }

  private static boolean continuesWord(char edge, char neighbour) {
    return isWordChar(edge) && isWordChar(neighbour);
  }

  private static boolean isWordChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_';
  }

  private static int sharedTitleWords(String title, String otherTitle) {
    var words = new HashSet<>(SummarySurfaceDeduplicator.claim(title).wordSet());
    words.retainAll(SummarySurfaceDeduplicator.claim(otherTitle).wordSet());
    return words.size();
  }
}
