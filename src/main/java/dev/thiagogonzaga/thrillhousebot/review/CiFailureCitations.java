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

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The checks a review's CI-failure section records as failed on the head commit, and which of the
 * review's findings cite one of them (#952).
 *
 * <p>The review call is given that section and the verifier is not, so a finding tied to a failing
 * test reached the verifier as a claim that a test fails, which its prompt treats as unsettled
 * arithmetic: two HIGH off-by-ones the failing test confirmed were posted as low-confidence items.
 * A finding that cites a failing check therefore carries a note naming it, through {@link
 * ContextEvidenceResolver}, and {@link FindingVerificationService#floorEstablishedConfidence} keeps
 * it off confidence "low".
 *
 * <p>The section is read back from its rendered text, as {@code CiFailureContextResolver} writes
 * it, because what counts is what the reviewer was shown. A finding cites a check when one sentence
 * of it says something failed and names that check AS a check: quoted ({@code "test"}, but not as a
 * key, {@code "test": …}), or beside the word that makes it one ({@code test check}, {@code test
 * (conclusion: failure)}, {@code the unit-tests job}). The check and the failure in two sentences
 * are often about two things (#1194). A bare co-occurrence is not a citation: a check named {@code
 * test} would otherwise be cited by any finding that says a test would fail in CI. Naming a check
 * the section does not record cites nothing, so a finding cannot buy the floor by saying "CI
 * fails".
 *
 * <p>A finding also cites a check through a failing test its job log names (#1075): the section
 * lists the runner's line for each one ("✖ returns exactly `slots` applications (1.5ms)", "[ERROR]
 * WaitlistServiceTest.topCandidatesReturnsAtMostLimit:67 expected: &lt;2&gt;"), and a finding that
 * names the test without the check is tied to the same measured failure. Only a name distinctive
 * enough to be that test counts: a phrase of several words or a compound identifier, never one
 * plain word. The same reading decides the summary's sentence on each failing check ({@link
 * #overviewSentences}), so that sentence and the floor cannot disagree about which finding explains
 * a failure — except that for the sentence a finding naming a failing test need not also say it
 * fails (#1091): the review prompt has a finding predict a failure ("CI will confirm") rather than
 * state it, and such a finding named the very test CI reports failing. A finding that names no
 * failing test or check says nothing about it, so the sentence then states the failure alone.
 *
 * <p>Whether a named test or check is this finding's to explain is read in the clause that names
 * it: a clause that calls the failure another finding's ("reported separately") cites nothing, and
 * in another clause that wording is about something else. A finding that states no failure and uses
 * a pass word anywhere does not cite a failing test; only a pass word inside that test's own name,
 * when the name is one identifier and written as such, is not counted. Of several findings citing
 * one failing test the sentence names none, and two entries are one finding when their file, title
 * and description are the same.
 *
 * <p>A finding that quotes one of a failing test's assertions cites that test as if it named it
 * (#952): rust ThrillhouseBot-test#279's finding quoted the failing test's {@code assert!} line and
 * never named the test, whose log printed only "got 4". The assertions are read from the test's
 * body in the pull request's changed files ({@link TestAssertions}), so a section parsed without
 * them ({@link #parse(String)}) cites by name only. A failing test's name may also be a label its
 * test function prints, as a C harness's {@code CHECK("name", …)} does; a finding naming that
 * function names the test (#1194, {@link TestAssertions#functionsLabelling}).
 */
final class CiFailureCitations implements FindingVerificationService.FailingChecks {

  /** A review whose CI-failure section was empty or absent. */
  static final CiFailureCitations NONE = new CiFailureCitations(List.of());

  /** The heading each detailed check opens with, as {@code CiFailureContextResolver} renders it. */
  private static final String CHECK_HEADING = CiFailureContextResolver.CHECK_HEADING;

  /** What follows a detailed check's name on its heading line. */
  private static final String CONCLUSION = CiFailureContextResolver.CONCLUSION;

  /** The line naming the failing checks the section did not detail. */
  private static final String NOT_DETAILED = CiFailureContextResolver.NOT_DETAILED;

  /** The prefix of each check named under {@link #NOT_DETAILED}, and of each failing test. */
  private static final String NAMED_ONLY = CiFailureContextResolver.NAMED_ONLY;

  /** The line a detailed check's failing tests are listed under. */
  private static final String FAILING_TESTS = CiFailureContextResolver.FAILING_TESTS;

  /** How the line a detailed check's annotations are listed under opens. */
  private static final String ANNOTATIONS = CiFailureContextResolver.ANNOTATIONS;

  /** Annotation locations named on a finding's basis; a check lists eight at most. */
  static final int MAX_ANNOTATION_LOCATIONS = 3;

  /** Characters of a check name repeated in a note; names are output the pull request controls. */
  static final int MAX_NAME_CHARS = 120;

  /** Characters of a test name's words below which the name is too common to cite a test by. */
  static final int MIN_TEST_NAME_CHARS = 8;

  /** How the summary's sentence on each failing check opens ({@link #overviewSentences}). */
  static final String SENTENCE_OPENING = "CI on this commit fails the check ";

  /** Failing tests named per check in the summary's sentence; the rest are counted. */
  static final int MAX_TESTS_NAMED = 2;

  /** Findings named per check in the summary's sentence; the rest are counted. */
  static final int MAX_FINDINGS_NAMED = 2;

  /** What joins the last name of a list to the one before it, or to the count of the rest. */
  private static final String AND = " and ";

  /** A finding that cites a check says it failed. */
  private static final List<String> FAILURE_WORDS =
      phrases("fail", "fails", "failed", "failing", "failure", "failures");

  /**
   * What a finding says when it mentions a failure without tying itself to it: the failure denied
   * ("does not fail") or set aside ("unrelated to the failing check"). Either one in the finding
   * withdraws the citation; under-citing only leaves the finding where it was.
   */
  private static final List<String> DISCLAIMERS =
      phrases(
          "not fail",
          "does not fail",
          "doesnt fail",
          "dont fail",
          "wont fail",
          "isnt failing",
          "arent failing",
          "never fails",
          "no failure",
          "unrelated to",
          "not related to",
          "not caused by",
          "not the cause");

  /**
   * What a finding says when it holds that a test passes. A finding that names a failing test
   * without saying it fails explains that failure only when it does not say the test passes either:
   * "the test passes as written" names the test and contradicts the failure (#1091). Any of these
   * words withdraws the tie, wherever it stands in the finding and whatever stands around it,
   * unless it is part of the failing test's own name written as one identifier ({@link
   * FailingTest#without}): a name that is a phrase, and an identifier's words written as prose, are
   * read as the finding's own. Nothing read here tells a supposed pass ("may pass only if") from a
   * stated one ("is expected to pass, and does"), and a finding wrongly left untied only lacks a
   * link, while one wrongly tied says a finding explains a failure it denies.
   */
  private static final List<String> PASS_WORDS =
      phrases("pass", "passes", "passed", "passing", "succeeds", "succeeded");

  /**
   * What a finding says when it names a failure as another finding's or as reported elsewhere: "the
   * CI-failing off-by-one reported separately". Read in the clause that names the test or the
   * check, where it says the failure is not this finding's; in another clause it is about something
   * else. Each phrase names a report or a finding: an adverb alone ("counted separately") is the
   * finding's own subject. c ThrillhouseBot-test#302's second finding named the failing test this
   * way and took the summary's sentence, and the confidence floor, from the finding that explains
   * the failure.
   */
  private static final List<String> SET_ASIDE =
      phrases(
          "reported separately",
          "tracked separately",
          "flagged separately",
          "covered separately",
          "raised separately",
          "filed separately",
          "listed separately",
          "addressed separately",
          "handled separately",
          "reported elsewhere",
          "flagged elsewhere",
          "covered elsewhere",
          "separate finding",
          "another finding",
          "other finding",
          "different finding",
          "separate issue",
          "another issue");

  /** The words that make a name next to them the name of a check. */
  private static final List<String> CHECK_WORDS =
      List.of("check", "checks", "conclusion", "job", "workflow");

  /** The quote pairs a finding names a check between, opening mark first. */
  private static final List<String> QUOTES = List.of("\"\"", "``", "''", "\u201C\u201D");

  private static final Pattern NOT_A_WORD = Pattern.compile("[^a-z0-9]+");

  /**
   * The marks that end a finding's sentence or clause when whitespace follows ({@link #sentences}).
   */
  private static final String SENTENCE_MARKS = ".!?;";

  /**
   * The dotted abbreviations whose closing stop ends no sentence: "fails at COPY, i.e. the "test"
   * check …". Only these: a stop after "etc." or "no." ends a sentence as often as not, and a cut
   * that should not have been made can only lose a tie, never make a wrong one.
   */
  private static final Set<String> ABBREVIATIONS = Set.of("i.e", "e.g");

  /** The apostrophes a contraction is written with, dropped so "doesn't" reads as "doesnt". */
  private static final Pattern APOSTROPHE = Pattern.compile("['\u2019]");

  /**
   * Maven's level and TAP's "not ok N" before a failed test's name. This and {@link #COUNTER_LEAD}
   * are anchored and possessive, so no line the pull request's code prints can make them backtrack.
   */
  private static final Pattern LOGGED_LEAD = Pattern.compile("^(?:\\[ERROR]\\s++|not ok \\d++ )");

  /**
   * The level sbt opens every line with, before ScalaTest's "- name *** FAILED ***" (#1194). Left
   * on, the name was cut at its first " - " and read as "[info]".
   */
  private static final Pattern SBT_LEAD = Pattern.compile("^\\[(?:info|error)]\\s++");

  /** The mark Vitest opens a failed test's line with: "× capacity > marks a shift full 6ms". */
  private static final String VITEST_MARK = "\u00D7 ";

  /** The plain marks and words a runner prints before a failed test's name, tried in order. */
  private static final List<String> TEST_LINE_LEADS =
      List.of(
          "- ",
          "\u2716 ",
          "\u2715 ",
          VITEST_MARK,
          "\u25CF ",
          "--- FAIL: ",
          "FAILED ",
          "ERROR ",
          "Failed ",
          "FAIL: ",
          "FAIL ",
          "error: '",
          "ERROR: ",
          "==> X ",
          "test ");

  /** The counters CTest and Zig print before a test's name, CTest's "Test #N: " included. */
  private static final Pattern COUNTER_LEAD =
      Pattern.compile("^(?:\\d++/\\d++ (?:Test #\\d++: )?+|Test \\[\\d++/\\d++] |\\d++ - )");

  /**
   * A bare elapsed time ending the line after two or more blanks, as munit prints it after the test
   * ("findByContainer", two blanks, "0.012s"); one blank is a name's own words ("waits 30s").
   */
  private static final Pattern TRAILING_DURATION =
      Pattern.compile("(?<!\\s)\\s{2,}+\\d++(?:\\.\\d++)?+m?s$");

  /**
   * A bare elapsed time after one blank in milliseconds or fractional seconds, as Vitest prints it
   * ("marks a shift full when signups reach capacity 6ms", #1091); a whole number of seconds stays
   * a name's own words.
   */
  private static final Pattern TRAILING_FINE_DURATION =
      Pattern.compile("\\s(?:\\d++ms|\\d++\\.\\d++m?s)$");

  /**
   * The dot leader CTest prints between a test's name and its status: "booking_test ....". Like
   * {@link #TRAILING_DURATION} it is tried only where a run of blanks starts. The run is taken
   * whole wherever the try starts, so a try further into it reads the same text to the same end,
   * and without that guard a line ending in a long run of blanks was read once per blank.
   */
  private static final Pattern TRAILING_DOTS = Pattern.compile("(?<!\\s)\\s++\\.{2,}+$");

  /**
   * What a runner prints after a failed test's name, cut at its first occurrence. Each is the
   * marker together with the status or timing that follows it (Surefire's " <<< FAILURE!" and " --
   * Time elapsed", Zig's and cargo's "...FAIL", ScalaTest's " *** FAILED", CTest's "***Failed"), so
   * a name's own " -- ", "..." or "***" stays. A duration or status in a group is cut only where it
   * closes the line ({@link #withoutTail}), so a name's own parenthetical stays too.
   */
  private static final List<String> TEST_LINE_TAILS =
      List.of(
          " <<< FAILURE!",
          " <<< ERROR!",
          " -- Time elapsed",
          "  Time elapsed",
          "...FAIL",
          "... FAIL",
          " *** FAILED",
          "***Failed",
          "***Exception",
          "***Timeout",
          "' failed:");

  /** The status Gradle and Karma end a failed test's line with. */
  private static final String FAILED_STATUS = " FAILED";

  /** The separators between a test's suites and its own name: Jest, pytest and cargo. */
  private static final Pattern TEST_PATH_SEPARATOR = Pattern.compile(" \u203A |::");

  /**
   * The separator between a test's suites and its own name that Gradle and Vitest print. Gradle's
   * is cut only on a line its status ends: elsewhere " > " is a test name's own comparison
   * ("expects 1 > 0"). Vitest's is kept, and each name after one is a phrase the test is cited by
   * ({@link #phrasesOf}), since only the finding shows where the suites end.
   */
  private static final String GRADLE_SEPARATOR = " > ";

  /** Maven's level, opening the Surefire line a JUnit test's class-qualified name is on. */
  private static final String MAVEN_ERROR = "[ERROR]";

  /**
   * The class a Surefire line qualifies a test's name with: lower-case package segments, then the
   * class, capitalised. A display name may itself hold a dot ("v1.2 is inclusive"), so the cut ends
   * at the class, not at the last dot; a qualifier of any other shape is left in the name.
   */
  private static final Pattern CLASS_QUALIFIER =
      Pattern.compile("^(?:[a-z_][\\w$]*+\\.)*+[A-Z][\\w$]*+\\.(?=\\S)");

  /** A {@code file:line} or {@code Class.method:line} position ending a test's token. */
  private static final Pattern LINE_POSITION = Pattern.compile(":\\d");

  /**
   * A failing test the job log names: its name as read, and the padded words of each phrase a
   * phrase-shaped name is matched on: the name, and for a Vitest path each distinctive tail of it.
   * A name written as one identifier ({@code test_validates_the_input}, {@code
   * topCandidatesReturnsAtMostLimit}) is matched only as that identifier, a whole token of the
   * finding's lower-cased text: its words are ordinary prose ("validates the input"), which a
   * finding about something else can say.
   */
  private record FailingTest(
      String name, List<String> phrases, List<String> assertions, List<String> functions) {

    /** Whether the finding names this test, or a test function that prints its name (#1194). */
    boolean namedIn(String raw, String text) {
      boolean byName =
          name.indexOf(' ') >= 0
              ? phrases.stream().anyMatch(text::contains)
              : namesIdentifier(raw, name);
      return byName || functions.stream().anyMatch(function -> namesIdentifier(raw, function));
    }

    private static boolean namesIdentifier(String raw, String name) {
      String identifier = name.toLowerCase(Locale.ROOT);
      for (int at = raw.indexOf(identifier); at >= 0; at = raw.indexOf(identifier, at + 1)) {
        int end = at + identifier.length();
        if (!identifierChar(raw, at - 1) && !identifierChar(raw, end)) {
          return true;
        }
      }
      return false;
    }

    private static boolean identifierChar(String text, int at) {
      if (at < 0 || at >= text.length()) {
        return false;
      }
      char c = text.charAt(at);
      return Character.isLetterOrDigit(c) || c == '_';
    }

    /**
     * {@code raw}, a finding's lower-cased text, without this test's name when it is one identifier
     * and without the names of the functions that print it, each only as written, a whole token
     * with its separators, so that a word of such a name ({@code test_pass_through_quota}) is not
     * read as the finding's own. The name's words written as prose ("the test login passes") stay,
     * and so does a name that is a phrase of ordinary words: a finding says those in its own words
     * too ("the request passes validation" for a test called "passes validation").
     */
    String without(String raw) {
      String rest = name.indexOf(' ') < 0 ? withoutIdentifier(raw, name) : raw;
      for (String function : functions) {
        rest = withoutIdentifier(rest, function);
      }
      return rest;
    }

    /** {@code raw} with a blank for every whole-token occurrence of {@code name}. */
    private static String withoutIdentifier(String raw, String name) {
      String identifier = name.toLowerCase(Locale.ROOT);
      var rest = new StringBuilder();
      int from = 0;
      for (int at = raw.indexOf(identifier); at >= 0; at = raw.indexOf(identifier, at + 1)) {
        int end = at + identifier.length();
        if (at >= from && !identifierChar(raw, at - 1) && !identifierChar(raw, end)) {
          rest.append(raw, from, at).append(' ');
          from = end;
        }
      }
      return rest.append(raw, from, raw.length()).toString();
    }

    /** Whether one of {@code quotes} is part of one of this test's assertion lines. */
    boolean quotesAnAssertion(List<String> quotes) {
      return quotes.stream()
          .anyMatch(quote -> assertions.stream().anyMatch(a -> a.contains(quote)));
    }
  }

  /**
   * Each failing check: its name as rendered, as the padded words a finding is matched on, the
   * failing tests its job log names, and its annotation lines as the section lists them.
   */
  private record Check(
      String name, String words, List<FailingTest> tests, List<String> annotations) {}

  /**
   * What a finding cites: a check by its name ({@code test} null), or by one of its tests, named or
   * through one of its assertions the finding quotes ({@code byAssertion}).
   */
  private record Citation(Check check, FailingTest test, boolean byAssertion) {}

  private final List<Check> checks;

  private CiFailureCitations(List<Check> checks) {
    this.checks = checks;
  }

  /** The failing checks the rendered section records; {@link #NONE} for a blank section. */
  static CiFailureCitations parse(String section) {
    return parse(section, List.of());
  }

  /**
   * {@link #parse(String)}, with each failing test's assertions read from its body in {@code
   * files}, the pull request's changed files, so a finding quoting one cites the test.
   */
  static CiFailureCitations parse(String section, List<GitHubPullRequestClient.FileDiff> files) {
    if (section == null || section.isBlank()) {
      return NONE;
    }
    var reader = new SectionReader();
    for (String line : section.split("\n")) {
      reader.read(line);
    }
    var sources =
        reader.testLines.stream().allMatch(List::isEmpty)
            ? TestAssertions.NONE
            : TestAssertions.of(files);
    var checks = new ArrayList<Check>();
    for (int i = 0; i < reader.names.size(); i++) {
      String name = reader.names.get(i).strip();
      if (!normalized(name).isBlank()) {
        checks.add(
            new Check(
                name,
                normalized(name),
                failingTests(reader.testLines.get(i), sources),
                List.copyOf(reader.annotationLines.get(i))));
      }
    }
    return checks.isEmpty() ? NONE : new CiFailureCitations(List.copyOf(checks));
  }

  /** Which list the section's {@code "- "} lines currently belong to. */
  private enum Listing {
    NONE,
    NAMED_ONLY,
    FAILING_TESTS,
    ANNOTATIONS
  }

  /**
   * Reads the rendered section line by line: each check's name, its failing-test lines and its
   * annotation lines.
   */
  private static final class SectionReader {
    private final List<String> names = new ArrayList<>();
    private final List<List<String>> testLines = new ArrayList<>();
    private final List<List<String>> annotationLines = new ArrayList<>();
    private Listing listing = Listing.NONE;

    /**
     * Whether the last check read was detailed: only a detailed check's job log names failing
     * tests, so a failing-test list after a check named only is read as no check's.
     */
    private boolean lastIsDetailed;

    void read(String line) {
      int conclusion = line.lastIndexOf(CONCLUSION);
      if (line.startsWith(CHECK_HEADING) && conclusion > CHECK_HEADING.length()) {
        names.add(line.substring(CHECK_HEADING.length(), conclusion));
        testLines.add(new ArrayList<>());
        annotationLines.add(new ArrayList<>());
        lastIsDetailed = true;
        listing = Listing.NONE;
      } else if (line.equals(NOT_DETAILED)) {
        listing = Listing.NAMED_ONLY;
      } else if (line.equals(FAILING_TESTS) && lastIsDetailed) {
        listing = Listing.FAILING_TESTS;
      } else if (line.startsWith(ANNOTATIONS) && lastIsDetailed) {
        listing = Listing.ANNOTATIONS;
      } else if (listing != Listing.NONE && line.startsWith(NAMED_ONLY)) {
        listItem(line.substring(NAMED_ONLY.length()));
      } else {
        listing = Listing.NONE;
      }
    }

    private void listItem(String item) {
      if (listing == Listing.NAMED_ONLY) {
        names.add(item);
        testLines.add(List.of());
        annotationLines.add(List.of());
        lastIsDetailed = false;
      } else if (listing == Listing.ANNOTATIONS) {
        annotationLines.getLast().add(item);
      } else {
        testLines.getLast().add(item);
      }
    }
  }

  /**
   * The distinctive test names among one check's failing-test lines, each once, with the assertions
   * {@code sources} holds for it.
   */
  private static List<FailingTest> failingTests(List<String> lines, TestAssertions sources) {
    var tests = new ArrayList<FailingTest>();
    var seen = new HashSet<String>();
    for (String line : lines) {
      String name = testName(line);
      if (name != null && distinctive(name) && seen.add(normalized(name))) {
        tests.add(
            new FailingTest(
                name,
                phrasesOf(name, line.strip().startsWith(VITEST_MARK)),
                sources.assertionsOf(name),
                sources.functionsLabelling(name).stream()
                    .filter(CiFailureCitations::distinctive)
                    .toList()));
      }
    }
    return List.copyOf(tests);
  }

  /**
   * The padded words a test's name is cited by: the whole name, and on a Vitest line also each
   * distinctive tail after a " > " (#1091). Vitest prints "timers > skips the run when count >
   * limit", and only a finding's own words show whether "count > limit" ends a suite path or is the
   * name's comparison: a finding naming "skips the run when count > limit" cites it, while the bare
   * "limit" is too common to.
   */
  private static List<String> phrasesOf(String name, boolean vitest) {
    var phrases = new ArrayList<String>();
    phrases.add(normalized(name));
    for (int at = name.indexOf(GRADLE_SEPARATOR);
        vitest && at >= 0;
        at = name.indexOf(GRADLE_SEPARATOR, at + 1)) {
      String tail = name.substring(at + GRADLE_SEPARATOR.length());
      if (distinctive(tail)) {
        phrases.add(normalized(tail));
      }
    }
    return List.copyOf(phrases);
  }

  /**
   * The test a runner's failed-test line names, without the runner's decoration around it, or
   * {@code null} for a line that names a file or a tally rather than a test. A suite path keeps
   * only the test's own name ("Pool › returns exactly `slots`" is "returns exactly `slots`"), and a
   * qualified method only the method ({@code WaitlistServiceTest.topCandidatesReturnsAtMostLimit}
   * is {@code topCandidatesReturnsAtMostLimit}), which is how a finding names it.
   */
  static String testName(String line) {
    String s = line.strip();
    if (CiFailureContextResolver.isExpectedTapOutcome(s)) {
      return null;
    }
    int comment = s.indexOf(" # ");
    if (s.startsWith("rspec ")) {
      // RSpec names the example after " # "; without one the line names only a spec file.
      return comment > 0 ? s.substring(comment + 3).strip() : null;
    }
    // Jest's and Vitest's "FAIL src/app.test.ts" names a file, unlike a harness's "FAIL test_x";
    // Surefire's tally names no test.
    if ((s.startsWith("FAIL ") && !CiFailureContextResolver.BARE_FAIL.matcher(s).matches())
        || s.contains("Tests run:")) {
      return null;
    }
    boolean maven = s.startsWith(MAVEN_ERROR);
    s = cutAtTails(withoutLead(s));
    boolean gradle = s.endsWith(FAILED_STATUS);
    s = withoutTail(gradle ? s.substring(0, s.length() - FAILED_STATUS.length()) : s);
    if (gradle && s.contains(GRADLE_SEPARATOR)) {
      s = s.substring(s.lastIndexOf(GRADLE_SEPARATOR) + GRADLE_SEPARATOR.length());
    }
    var segments = TEST_PATH_SEPARATOR.split(s);
    s = segments[segments.length - 1].strip();
    // A Kotlin test's name of several words keeps Surefire's class before it (#1091).
    String name = ownName(maven ? CLASS_QUALIFIER.matcher(s).replaceFirst("") : s);
    // node:test heads its list of failed tests "✖ failing tests:", which names none of them.
    return name == null || name.endsWith(":") ? null : name;
  }

  /** {@code line} cut at the first of the {@link #TEST_LINE_TAILS} it holds. */
  private static String cutAtTails(String line) {
    String s = line;
    for (String tail : TEST_LINE_TAILS) {
      int at = s.indexOf(tail);
      if (at > 0) {
        s = s.substring(0, at);
      }
    }
    return s;
  }

  /**
   * {@code line} without the rest of what the runner printed after the test's name: pytest's " -
   * AssertionError…" after a node id (a token with no space), and a group that closes the line
   * ("(1.5ms)", "[12 ms]", "(module.Case)"). A name's own parenthetical, dash or ellipsis stays:
   * "renders empty (when no rows are eligible) (2ms)" keeps it, and so does "returns 404 -- empty
   * payload (3ms)".
   */
  private static String withoutTail(String line) {
    String s =
        TRAILING_DOTS
            .matcher(
                TRAILING_FINE_DURATION
                    .matcher(TRAILING_DURATION.matcher(line).replaceFirst(""))
                    .replaceFirst(""))
            .replaceFirst("");
    int dash = s.indexOf(" - ");
    if (dash > 0 && s.lastIndexOf(' ', dash - 1) < 0) {
      s = s.substring(0, dash);
    }
    return withoutClosingGroup(withoutClosingGroup(s, " (", ')'), " [", ']');
  }

  /** {@code s} without the group opened by the last {@code open} when that group ends it. */
  private static String withoutClosingGroup(String s, String open, char close) {
    int at = s.lastIndexOf(open);
    return at > 0 && s.charAt(s.length() - 1) == close ? s.substring(0, at) : s;
  }

  /** {@code line} without what the runner printed before the test's name. */
  private static String withoutLead(String line) {
    var sbt = SBT_LEAD.matcher(line);
    if (sbt.find()) {
      return withoutLead(line.substring(sbt.end()));
    }
    var logged = LOGGED_LEAD.matcher(line);
    if (logged.find()) {
      String rest = line.substring(logged.end());
      return rest.startsWith("- ") ? rest.substring(2) : rest;
    }
    for (String lead : TEST_LINE_LEADS) {
      if (line.startsWith(lead)) {
        return line.substring(lead.length());
      }
    }
    return COUNTER_LEAD.matcher(line).replaceFirst("");
  }

  /**
   * A test's own name from its last path segment: a qualified token loses its position, its
   * arguments, its parameters and its qualifier; a name of several words loses Zig's {@code test.}
   * prefix.
   */
  private static String ownName(String segment) {
    String s = segment;
    var position = LINE_POSITION.matcher(s);
    if (position.find() && !hasSpaceBefore(s, position.start())) {
      s = s.substring(0, position.start());
    }
    int arguments = s.indexOf('(');
    if (arguments > 0 && !hasSpaceBefore(s, arguments) && closesTheName(s, arguments)) {
      s = s.substring(0, arguments);
    }
    if (s.indexOf(' ') < 0) {
      // Go names a subtest "TestParent/case": the parent is the function a finding names.
      int subtest = s.indexOf('/');
      s = subtest > 0 ? s.substring(0, subtest) : s;
      int parameters = s.indexOf('[');
      s = parameters > 0 ? s.substring(0, parameters) : s;
      s = s.substring(s.lastIndexOf('.') + 1);
    } else {
      int zig = s.indexOf("test.");
      if (zig >= 0 && !hasSpaceBefore(s, zig)) {
        s = s.substring(zig + "test.".length());
      }
    }
    s = s.strip();
    return s.isEmpty() ? null : s;
  }

  private static boolean hasSpaceBefore(String s, int at) {
    return s.lastIndexOf(' ', at) >= 0;
  }

  /**
   * Whether the group opened at {@code open} closes {@code s}: an argument list ending a method
   * ({@code Addition(x: 0, y: 1)}), not a call a test's prose opens with ("debounce(0) keeps rows
   * busy").
   */
  private static boolean closesTheName(String s, int open) {
    int depth = 0;
    for (int i = open; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')' && --depth == 0) {
        return i == s.length() - 1;
      }
    }
    return false;
  }

  /**
   * Whether a test name is specific enough that a finding naming it names that test: words of
   * {@link #MIN_TEST_NAME_CHARS} characters or more, and several words or a compound identifier
   * ({@code wardIsEscaped}). One plain word ("overflow") is any finding's vocabulary.
   */
  private static boolean distinctive(String name) {
    String words = normalized(name).strip();
    if (words.length() < MIN_TEST_NAME_CHARS) {
      return false;
    }
    if (words.contains(" ")) {
      return true;
    }
    for (int i = 1; i < name.length(); i++) {
      if (Character.isUpperCase(name.charAt(i)) && Character.isLowerCase(name.charAt(i - 1))) {
        return true;
      }
    }
    return false;
  }

  @Override
  public boolean cites(ReviewResponse.Finding finding) {
    return !citations(finding.title(), finding.description(), false).isEmpty();
  }

  /** The failing checks and tests a finding's words cite, as its basis names them (#1435). */
  List<String> citedNames(String title, String description) {
    return citations(title, description, false).stream()
        .map(
            citation ->
                citation.test() == null
                    ? "failing check " + posted(citation.check().name())
                    : "failing test "
                        + posted(citation.test().name())
                        + " of check "
                        + posted(citation.check().name()))
        .distinct()
        .toList();
  }

  /**
   * Where the checks a finding cites annotated {@code file}, the finding's own (#1435): each {@code
   * path:line} once, in the section's order, {@link #MAX_ANNOTATION_LOCATIONS} at most. Only an
   * annotation on that file counts, so what is named is a path the review already holds and a line
   * number, never text the check wrote.
   */
  List<String> annotatedLocations(String file, String title, String description) {
    if (file == null || file.isBlank()) {
      return List.of();
    }
    return citations(title, description, false).stream()
        .flatMap(citation -> citation.check().annotations().stream())
        .map(annotation -> locationOn(annotation, file))
        .filter(location -> !location.isEmpty())
        .distinct()
        .limit(MAX_ANNOTATION_LOCATIONS)
        .map(CiFailureCitations::posted)
        .toList();
  }

  /** The {@code path:line} an annotation line opens with when its path is {@code file}, or "". */
  private static String locationOn(String annotation, String file) {
    if (!annotation.startsWith(file)) {
      return "";
    }
    int end = file.length();
    if (annotation.startsWith(":", end)) {
      int digits = end + 1;
      while (digits < annotation.length() && Character.isDigit(annotation.charAt(digits))) {
        digits++;
      }
      end = digits > end + 1 ? digits : end;
    }
    return end == annotation.length() || annotation.charAt(end) == ' '
        ? annotation.substring(0, end)
        : "";
  }

  /**
   * The note attached to a finding that cites a failing check, or {@code null} when it cites none.
   * It states what the section records and nothing more: the check failed on this commit, and its
   * job log names the test, which is CI's own measurement, while whether the flagged line is what
   * makes it fail stays the verifier's call.
   */
  String noteFor(ReviewResponse.Finding finding) {
    var cited = citations(finding.title(), finding.description(), false);
    if (cited.isEmpty()) {
      return null;
    }
    var checkNames = new LinkedHashSet<String>();
    var testNames = new LinkedHashSet<String>();
    for (var citation : cited) {
      if (citation.test() == null) {
        checkNames.add(quoted(citation.check().name()));
      } else {
        testNames.add(
            quoted(citation.test().name())
                + " (check "
                + quoted(citation.check().name())
                + ")"
                + (citation.byAssertion() ? ", whose assertion the finding quotes," : ""));
      }
    }
    var records = new ArrayList<String>();
    if (!checkNames.isEmpty()) {
      records.add("records " + String.join(", ", checkNames) + " as completed without passing");
    }
    if (!testNames.isEmpty()) {
      records.add(
          "names the failing test "
              + String.join(", ", testNames)
              + " in the job log of a check that completed without passing");
    }
    return "This review's CI context "
        + String.join(", and ", records)
        + " on this commit, and the finding cites it. That outcome is CI's own measurement, not a"
        + " count anyone made: it settles that the check fails. Whether the flagged line is what"
        + " makes it fail is judged on the code.";
  }

  /**
   * One sentence for every failing check the section records, in its order: the check, the failing
   * tests its job log names, and the one finding of {@code open} that cites the check or names one
   * of those tests (#1075), judged for each failing test on its own ({@link #explaining}), so it
   * reads the same whatever order {@code open} is in. Empty when the section recorded no check. The
   * summary call, asked for this sentence, wrote "no finding explains it" beside the finding that
   * did; it is decided here instead, by the reading that floors that finding's confidence, so the
   * two cannot disagree. A finding that names a failing test explains it whether or not it also
   * says the test fails; with none citing the check the sentence states the failure and claims
   * nothing about the findings, since one may describe the failing assertion without naming its
   * test (#1091).
   *
   * @param open the findings the summary lists: this round's, then the earlier rounds' still open
   */
  String overviewSentences(List<Finding> open) {
    if (checks.isEmpty()) {
      return "";
    }
    // Each finding's citations once; what a sentence names does not depend on their order.
    var citedBy = new ArrayList<List<Citation>>(open.size());
    open.forEach(finding -> citedBy.add(citations(finding.title(), finding.description(), true)));
    var sentences = new ArrayList<String>();
    for (Check check : checks) {
      sentences.add(
          SENTENCE_OPENING
              + posted(check.name())
              + testsNamed(check.tests())
              + explainedBy(explaining(check, open, citedBy)));
    }
    return String.join(" ", sentences);
  }

  /**
   * The findings a check's sentence names: for each of its failing tests, in the section's order,
   * the one finding that cites that test. A test several findings cite is tied to none of them: one
   * may explain it and another name it in passing, and nothing read here says which is which. When
   * no finding cites any of the tests, the one finding that cites the check by its name is named;
   * what the job log names is the closer evidence, so it is asked first.
   */
  private static List<Finding> explaining(
      Check check, List<Finding> open, List<List<Citation>> citedBy) {
    var byTest = new DistinctFindings();
    boolean aTestIsCited = false;
    for (FailingTest test : check.tests()) {
      var citing = citing(open, citedBy, citation -> citation.test() == test);
      aTestIsCited |= !citing.isEmpty();
      if (citing.size() == 1) {
        byTest.add(citing.getFirst());
      }
    }
    if (aTestIsCited) {
      return List.copyOf(byTest.listed);
    }
    // Every citation of one of the check's tests was counted above, so what cites the check now
    // cites it by its name.
    var byName = citing(open, citedBy, citation -> citation.check() == check);
    return byName.size() == 1 ? List.copyOf(byName) : List.of();
  }

  /**
   * The distinct findings of {@code open} one of whose citations ({@code citedBy}) matches, each as
   * first listed. {@code open} can hold one finding twice: an earlier round's entry is left out
   * only when it equals one of this round's in every field, so a finding raised again at another
   * line, confidence or severity, in the same words, is listed beside itself ({@link
   * DistinctFindings}).
   */
  private static List<Finding> citing(
      List<Finding> open, List<List<Citation>> citedBy, Predicate<Citation> matching) {
    var citing = new DistinctFindings();
    for (int i = 0; i < open.size(); i++) {
      if (citedBy.get(i).stream().anyMatch(matching)) {
        citing.add(open.get(i));
      }
    }
    return citing.listed;
  }

  /**
   * Findings told apart as the sentence counts them, each as first listed. Two entries are one
   * finding when they have the same file, the same title and the same description, ignoring
   * surrounding space and the title's case: a finding raised again at another line or grade keeps
   * its words, and two under one title that say different things are two. Each entry is read once
   * and looked up by its {@link Key}, so it is compared by path only with the entries that have its
   * key; a path is matched by its trailing segments ({@link FilePaths#same}), which a key cannot
   * hold.
   */
  private static final class DistinctFindings {
    private final List<Finding> listed = new ArrayList<>();
    private final Map<Key, List<String>> filesByKey = new HashMap<>();

    /**
     * What two entries that are one finding share: the file's name, the last segment of its path,
     * which {@link FilePaths#same} matches only between paths that end in it; the title in one
     * case; and the description.
     */
    private record Key(String lastSegment, String title, String description) {}

    void add(Finding finding) {
      var file = finding.file();
      var key =
          new Key(
              file == null ? null : file.substring(file.lastIndexOf('/') + 1),
              folded(finding.title()),
              words(finding.description()));
      var files = filesByKey.computeIfAbsent(key, k -> new ArrayList<>());
      if (files.stream().noneMatch(listedFile -> FilePaths.same(listedFile, file))) {
        files.add(file);
        listed.add(finding);
      }
    }

    /**
     * The title in one case, character by character as {@link String#equalsIgnoreCase} compares it,
     * so two titles give one key exactly when that comparison holds.
     */
    private static String folded(String title) {
      var folded = new StringBuilder();
      words(title)
          .codePoints()
          .map(c -> Character.toLowerCase(Character.toUpperCase(c)))
          .forEach(folded::appendCodePoint);
      return folded.toString();
    }

    private static String words(String text) {
      return text == null ? "" : text.strip();
    }
  }

  /** How a sentence ends: with the findings that explain the failure, or with the failure alone. */
  private static String explainedBy(List<Finding> findings) {
    if (findings.isEmpty()) {
      return ".";
    }
    if (findings.size() == 1) {
      return ", which the finding " + label(findings.getFirst()) + " explains.";
    }
    var named = findings.stream().limit(MAX_FINDINGS_NAMED).map(CiFailureCitations::label).toList();
    int more = findings.size() - named.size();
    return ", which the findings "
        + (more > 0 ? String.join(", ", named) + AND + more + " more" : String.join(AND, named))
        + " explain.";
  }

  /** The failing tests a check's sentence names, " (failing test …)", or nothing when none. */
  private static String testsNamed(List<FailingTest> tests) {
    if (tests.isEmpty()) {
      return "";
    }
    var named = tests.stream().limit(MAX_TESTS_NAMED).map(t -> posted(t.name())).toList();
    var more = tests.size() - named.size();
    return (tests.size() == 1 ? " (failing test " : " (failing tests ")
        + String.join(", ", named)
        + (more > 0 ? AND + more + " more" : "")
        + ")";
  }

  /**
   * A finding as the sentence names it: its title, which is prose a model wrote, escaped as {@link
   * MarkdownSafe#inline} escapes it and quoted; or where it is when it has none, which is a name.
   */
  private static String label(Finding finding) {
    String title = finding.title();
    return title == null || title.isBlank()
        ? "at " + posted(finding.file() + ":" + finding.line())
        : "\"" + MarkdownSafe.inline(CiFailureContextResolver.clip(title, MAX_NAME_CHARS)) + "\"";
  }

  /**
   * A name the pull request chooses (a check, a failing test, a file's path), clipped to a bounded
   * length and written as a posted comment shows a name ({@link MarkdownSafe#codeSpan}, the writer
   * behind {@code CiCheck.postedName}). The summary's sentence it is written into is the bot's own
   * and is posted as it is, never escaped again; a finding's basis line is posted with the
   * description, through {@link MarkdownSafe#prose}, which keeps a name written this way.
   */
  private static String posted(String name) {
    return MarkdownSafe.codeSpan(CiFailureContextResolver.clip(name, MAX_NAME_CHARS));
  }

  /** A name as a note to a model's prompt repeats it: quoted and clipped to a bounded length. */
  private static String quoted(String name) {
    return "\"" + CiFailureContextResolver.clip(name, MAX_NAME_CHARS) + "\"";
  }

  /**
   * The failing checks a finding's own words cite, by name or by one of their failing tests.
   *
   * @param testNameSuffices whether a failing test named without a failure word cites its check, as
   *     it does for the summary's sentence and not for the confidence floor
   */
  private List<Citation> citations(String title, String description, boolean testNameSuffices) {
    if (checks.isEmpty()) {
      return List.of();
    }
    String raw =
        ((title == null ? "" : title) + "\n" + (description == null ? "" : description))
            .toLowerCase(Locale.ROOT);
    String text = normalized(raw);
    boolean failureStated = states(text, FAILURE_WORDS);
    if ((!failureStated && !testNameSuffices) || states(text, DISCLAIMERS)) {
      return List.of();
    }
    var reading =
        new Reading(raw, text, sentences(raw), TestAssertions.quotesIn(raw), !failureStated);
    var cited = new ArrayList<Citation>();
    for (Check check : checks) {
      if (failureStated && namedAsAFailingCheck(check, reading.clauses())) {
        cited.add(new Citation(check, null, false));
      }
      cited.addAll(testCitations(check, reading));
    }
    return cited;
  }

  /**
   * A finding's words as its citations are read from them: lower-cased ({@code raw}), as padded
   * words ({@code text}), cut into clauses ({@link #sentences}), and the code it quotes. {@code
   * noFailureStated} is whether the finding states no failure, so that a pass word withdraws a
   * failing test from it (#1091), except inside that test's name written as one identifier.
   */
  private record Reading(
      String raw,
      String text,
      List<String> clauses,
      List<String> quotes,
      boolean noFailureStated) {}

  /**
   * The failing tests of {@code check} a finding names, or whose assertion it quotes. A test the
   * finding names is cited only when {@link #namedToExplain}; one it names and sets aside is not
   * cited through an assertion either.
   */
  private static List<Citation> testCitations(Check check, Reading reading) {
    var cited = new ArrayList<Citation>();
    for (FailingTest test : check.tests()) {
      if ((reading.noFailureStated() && states(normalized(test.without(reading.raw())), PASS_WORDS))
          || saidToPass(test, reading)) {
        continue;
      }
      if (test.namedIn(reading.raw(), reading.text())) {
        if (namedToExplain(test, reading)) {
          cited.add(new Citation(check, test, false));
        }
      } else if (test.quotesAnAssertion(reading.quotes())) {
        cited.add(new Citation(check, test, true));
      }
    }
    return cited;
  }

  /**
   * Whether the clauses that name {@code test} say it passes and none says it fails: "A passes as
   * written; B fails" holds that A passes, whatever it says of B. A pass word in the test's own
   * name says nothing ({@link FailingTest#without}), and a clause that says the test fails keeps it
   * tied whatever else it says ("A fails: the loop passes len+1").
   */
  private static boolean saidToPass(FailingTest test, Reading reading) {
    var naming =
        reading.clauses().stream()
            .filter(clause -> test.namedIn(clause, normalized(clause)))
            .map(clause -> normalized(test.without(clause)))
            .toList();
    return naming.stream().noneMatch(clause -> states(clause, FAILURE_WORDS))
        && naming.stream().anyMatch(clause -> states(clause, PASS_WORDS));
  }

  /**
   * Whether a clause that names {@code test} leaves its failure with the finding: it does not set
   * the failure aside as another finding's ({@link #SET_ASIDE}). That is read in the clause that
   * names the test, since in another clause it is often about something else, as a failure word is
   * for a check (#1194). A name no one clause holds, because a cut fell inside it, is read against
   * the whole finding.
   */
  private static boolean namedToExplain(FailingTest test, Reading reading) {
    var naming =
        reading.clauses().stream()
            .filter(clause -> test.namedIn(clause, normalized(clause)))
            .map(CiFailureCitations::normalized)
            .toList();
    return (naming.isEmpty() ? List.of(reading.text()) : naming)
        .stream().anyMatch(clause -> !states(clause, SET_ASIDE));
  }

  /**
   * Whether one sentence of the finding both says something failed and names this check as a check
   * (#1194). Across sentences the two are often about different things: node
   * ThrillhouseBot-test#299's finding quoted the package.json script {@code "test"} in one sentence
   * and said "docker build fails" in another, and was credited with the failing {@code test} check
   * its job never reached the Dockerfile in. A sentence that names the check's failure as another
   * finding's ({@link #SET_ASIDE}) does not cite it.
   */
  private static boolean namedAsAFailingCheck(Check check, List<String> clauses) {
    for (String sentence : clauses) {
      String text = normalized(sentence);
      if (states(text, FAILURE_WORDS)
          && !states(text, SET_ASIDE)
          && namesAsACheck(check, sentence, text)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The finding's sentences and clauses: cut at a line break, and at a stop, a semicolon, a
   * question or an exclamation mark that whitespace follows, except inside quoted code, whose code
   * may hold "; ", or at the stop closing "i.e." or "e.g." (#1194). Quoted code is a backtick or
   * single-quote span that closes on the same line, a single quote opening one only after no letter
   * or digit, so neither a contraction's apostrophe nor a stray backtick quotes anything.
   */
  static List<String> sentences(String raw) {
    var sentences = new ArrayList<String>();
    int start = 0;
    int i = 0;
    while (i < raw.length()) {
      if (opensAQuote(raw, i)) {
        // opensAQuote found the closing quote before the line ends, so this jump stays on the line.
        i = raw.indexOf(raw.charAt(i), i + 1) + 1;
        continue;
      }
      if (raw.charAt(i) == '\n' || endsASentence(raw, i)) {
        sentences.add(raw.substring(start, i));
        start = i + 1;
      }
      i++;
    }
    sentences.add(raw.substring(start));
    return sentences;
  }

  /**
   * Whether a backtick or a single quote at {@code at} opens a span that closes before the line
   * ends; a single quote right after a letter or digit is an apostrophe and opens none.
   */
  private static boolean opensAQuote(String raw, int at) {
    char quote = raw.charAt(at);
    if ((quote != '`' && quote != '\'')
        || (quote == '\'' && at > 0 && Character.isLetterOrDigit(raw.charAt(at - 1)))) {
      return false;
    }
    int close = raw.indexOf(quote, at + 1);
    int lineEnd = raw.indexOf('\n', at + 1);
    return close > 0 && (lineEnd < 0 || close < lineEnd);
  }

  private static boolean endsASentence(String raw, int at) {
    return SENTENCE_MARKS.indexOf(raw.charAt(at)) >= 0
        && at + 1 < raw.length()
        && Character.isWhitespace(raw.charAt(at + 1))
        && !(raw.charAt(at) == '.' && closesAnAbbreviation(raw, at));
  }

  /** Whether the stop at {@code dot} closes one of the {@link #ABBREVIATIONS}. */
  private static boolean closesAnAbbreviation(String raw, int dot) {
    int from = dot;
    while (from > 0 && (Character.isLetter(raw.charAt(from - 1)) || raw.charAt(from - 1) == '.')) {
      from--;
    }
    return ABBREVIATIONS.contains(raw.substring(from, dot).toLowerCase(Locale.ROOT));
  }

  /**
   * Whether the finding names this check quoted, or beside a word that makes it a check. A quoted
   * name followed by a colon is a key ({@code "test": "node --test"}), not the check.
   */
  private static boolean namesAsACheck(Check check, String raw, String text) {
    String name = check.name().toLowerCase(Locale.ROOT);
    return QUOTES.stream()
            .anyMatch(pair -> quotedNotAsAKey(raw, pair.charAt(0) + name + pair.charAt(1)))
        || besideACheckWord(check.words().strip(), text)
        || namesEveryWordOfACompoundName(check.words().strip(), text);
  }

  private static boolean quotedNotAsAKey(String raw, String quoted) {
    for (int at = raw.indexOf(quoted); at >= 0; at = raw.indexOf(quoted, at + 1)) {
      String after = raw.substring(at + quoted.length()).stripLeading();
      if (!after.startsWith(":")) {
        return true;
      }
    }
    return false;
  }

  private static boolean besideACheckWord(String core, String text) {
    return CHECK_WORDS.stream()
        .anyMatch(
            word ->
                text.contains(" " + core + " " + word + " ")
                    || text.contains(" " + word + " " + core + " "));
  }

  /**
   * A name of several words ({@code lint / eslint}) said in the finding's own order with other
   * words between ("the lint and eslint checks fail"): every word of the name is in the text, and
   * its last word stands beside a check word.
   */
  private static boolean namesEveryWordOfACompoundName(String core, String text) {
    String[] words = core.split(" ");
    return words.length > 1
        && Arrays.stream(words).allMatch(word -> text.contains(" " + word + " "))
        && besideACheckWord(words[words.length - 1], text);
  }

  private static boolean states(String normalized, List<String> words) {
    return words.stream().anyMatch(normalized::contains);
  }

  private static List<String> phrases(String... words) {
    return Arrays.stream(words).map(word -> " " + word + " ").toList();
  }

  /** Lower-case words separated by single spaces and padded, so a phrase matches whole words. */
  private static String normalized(String text) {
    String contracted = APOSTROPHE.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
    String words = NOT_A_WORD.matcher(contracted).replaceAll(" ").strip();
    return words.isEmpty() ? "" : " " + words + " ";
  }
}
