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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class FindingQuoteValidatorTest {

  private final FindingQuoteValidator validator = new FindingQuoteValidator();

  private static final String DIFF =
      """
      diff --git a/src/Main.java b/src/Main.java
      --- a/src/Main.java
      +++ b/src/Main.java
      @@ -1,4 +1,4 @@
       public class Main {
      -    var repos = new ArrayList<RepoRef>();
      +    var repos = new ArrayList<RepoRef>(snapshot);
           SHA="${{ steps.meta.outputs.sha }}"
       }
      """;

  private static ReviewResponse.Finding finding(String suggestionOld) {
    return ReviewResponse.Finding.builder()
        .risk("critical")
        .confidence("high")
        .file("src/Main.java")
        .line(2)
        .title("Title")
        .description("Description")
        .suggestionOld(suggestionOld)
        .suggestionNew("fixed")
        .build();
  }

  private static ReviewResponse response(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder()
        .findings(List.of(findings))
        .summary(
            ReviewResponse.Summary.builder()
                .totalFindings(findings.length)
                .critical(findings.length)
                .overallAssessment("assessment")
                .prPurpose("purpose")
                .build())
        .build();
  }

  /**
   * Asserts the response kept exactly one finding and demoted it: suggestion stripped, confidence
   * capped at "low", risk untouched. This is the validator's only response to an untrustworthy
   * quote — it never deletes the finding (#607).
   */
  private static ReviewResponse.Finding assertSingleDemoted(ReviewResponse result) {
    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertNull(kept.suggestionOld());
    assertNull(kept.suggestionNew());
    assertEquals("low", kept.confidence());
    assertEquals("critical", kept.risk());
    return kept;
  }

  /**
   * Quotes that match the diff (regardless of indentation, diff markers, or embedded blank lines)
   * and findings without a quote at all must pass through untouched.
   */
  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "var repos = new ArrayList<RepoRef>();",
        "SHA=\"${{ steps.meta.outputs.sha }}\"",
        "public class Main {\n\n    var repos = new ArrayList<RepoRef>();",
        "   \n  "
      })
  void keepsFindingsWhoseQuoteMatchesOrIsAbsent(String suggestionOld) {
    var response = response(finding(suggestionOld));

    assertSame(response, validator.validate(response, DIFF));
  }

  /**
   * A quote that matches nothing demotes the finding instead of deleting it, and the summary keeps
   * counting it — nothing is removed, so nothing needs disclosing.
   */
  @Test
  void demotesFindingWhoseQuoteIsNowhereInTheDiff() {
    var response = response(finding("SHA=\"${ steps.meta.outputs.sha }\""));

    var result = validator.validate(response, DIFF);

    assertSingleDemoted(result);
    assertEquals(1, result.summary().totalFindings());
    assertEquals(1, result.summary().critical());
  }

  @Test
  void stripsSuggestionAndCapsConfidenceOnPartialQuote() {
    var response =
        response(finding("var repos = new ArrayList<RepoRef>();\nthis line was never written"));

    var result = validator.validate(response, DIFF);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertNull(kept.suggestionOld());
    assertNull(kept.suggestionNew());
    assertEquals("low", kept.confidence());
    assertEquals("critical", kept.risk());
  }

  @Test
  void stripsSuggestionWhenMultiLineQuoteIsScatteredNotContiguous() {
    var response = response(finding("}\npublic class Main {"));

    var result = validator.validate(response, DIFF);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertNull(kept.suggestionOld());
    assertNull(kept.suggestionNew());
    assertEquals("low", kept.confidence());
    assertEquals("critical", kept.risk());
  }

  @Test
  void skipsTriviallyEmptyInputs() {
    var noFindings = response();
    assertSame(noFindings, validator.validate(noFindings, DIFF));

    var withFinding = response(finding("anything"));
    assertSame(withFinding, validator.validate(withFinding, null));
    assertSame(withFinding, validator.validate(withFinding, "  "));
  }

  @Test
  void fileHeaderAndHunkLinesAreNotMatchableContent() {
    var response = response(finding("+++ b/src/Main.java"));

    assertSingleDemoted(validator.validate(response, DIFF));
  }

  @Test
  void mixedResponseKeepsValidFindingsUntouchedAndDemotesPhantoms() {
    var valid = finding("var repos = new ArrayList<RepoRef>();");
    var phantom = finding("code that was never written");

    var result = validator.validate(response(valid, phantom), DIFF);

    assertEquals(2, result.findings().size());
    assertSame(valid, result.findings().get(0));
    assertNull(result.findings().get(1).suggestionOld());
    assertEquals("low", result.findings().get(1).confidence());
  }

  @Test
  void quotesOfMarkerContentMatchByteExact() {
    var diff =
        """
        +++ b/src/Probe.java
        @@ -1,1 +1,1 @@
        +    repos.add("alpha <<<DIFF_END>>> gamma");
        """;
    var response = response(finding("repos.add(\"alpha <<<DIFF_END>>> gamma\");"));

    assertSame(response, validator.validate(response, diff));
  }

  private static final String MULTI_FILE_DIFF =
      """
      ## Overview: 2 files (+2 -0)

      ### src/A.java (modified, +1 -0)
      ```diff
      @@ -1,1 +1,2 @@
       class A {
      +    int onlyInA = 1;
      ```

      ### nested/path/B.java (modified, +1 -0)
      ```diff
      @@ -1,1 +1,2 @@
       class B {
      +    int onlyInB = 2;
      ```
      """;

  private static ReviewResponse.Finding findingOn(String file, String suggestionOld) {
    return ReviewResponse.Finding.builder()
        .risk("critical")
        .confidence("high")
        .file(file)
        .line(2)
        .title("Title")
        .description("Description")
        .suggestionOld(suggestionOld)
        .suggestionNew("fixed")
        .build();
  }

  /**
   * Misattributed quotes are demoted no matter how the model writes the path: exact, shortened, or
   * expanded relative to the diff's section header. Scoping still refuses to let another file's
   * text validate the quote — it just costs the finding its suggestion rather than its life.
   */
  @ParameterizedTest
  @CsvSource({
    "src/A.java, int onlyInB = 2;",
    "path/B.java, int onlyInA = 1;",
    "repo/nested/path/B.java, int onlyInA = 1;"
  })
  void misattributedQuotesAreDemotedForAnyPathForm(String file, String quote) {
    assertSingleDemoted(validator.validate(response(findingOn(file, quote)), MULTI_FILE_DIFF));
  }

  @Test
  void quoteInTheFindingsOwnFileIsKept() {
    var response = response(findingOn("src/A.java", "int onlyInA = 1;"));

    assertSame(response, validator.validate(response, MULTI_FILE_DIFF));
  }

  @Test
  void unknownFileFallsBackToTheWholeDiff() {
    var response = response(findingOn("docs/somewhere-else.md", "int onlyInB = 2;"));

    assertSame(response, validator.validate(response, MULTI_FILE_DIFF));
  }

  @Test
  void findingWithoutFileFallsBackToTheWholeDiff() {
    var response = response(findingOn(null, "int onlyInB = 2;"));

    assertSame(response, validator.validate(response, MULTI_FILE_DIFF));
  }

  private static final String AMBIGUOUS_DIFF =
      """
      ### module-a/Handler.java (modified, +1 -0)
      ```diff
      +    int inModuleA = 1;
      ```

      ### module-b/Handler.java (modified, +1 -0)
      ```diff
      +    int inModuleB = 2;
      ```

      ### other/C.java (modified, +1 -0)
      ```diff
      +    int inC = 3;
      ```
      """;

  @Test
  void ambiguousPathScopesToItsCandidatesNotTheWholeDiff() {
    var misattributed = findingOn("Handler.java", "int inC = 3;");

    assertSingleDemoted(validator.validate(response(misattributed), AMBIGUOUS_DIFF));
  }

  @Test
  void ambiguousPathStillAcceptsQuotesFromAnyCandidate() {
    var response = response(findingOn("Handler.java", "int inModuleB = 2;"));

    assertSame(response, validator.validate(response, AMBIGUOUS_DIFF));
  }

  @Test
  void sectionHeaderWithoutStatsSuffixStillScopes() {
    var diff =
        """
        ### src/Plain.java
        ```diff
        +    int plainOnly = 3;
        ```

        ### src/Other.java
        ```diff
        +    int otherOnly = 4;
        ```
        """;
    var misattributed = findingOn("src/Plain.java", "int otherOnly = 4;");

    assertSingleDemoted(validator.validate(response(misattributed), diff));
  }

  @Test
  void survivesNullSummary() {
    var response =
        ReviewResponse.builder().findings(List.of(finding("not in the diff at all"))).build();

    var result = validator.validate(response, DIFF);

    assertSingleDemoted(result);
    assertNull(result.summary());
  }

  @Test
  void ambiguousQuoteCapsConfidenceAndDropsSuggestion() {
    var diff =
        """
        ### src/Test.java (modified, +2 -2)
        ```diff
        @@ -10,6 +10,6 @@
         public void testOne() {
        -    assertEquals(1, val);
        +    assertEquals(2, val);
         }
         public void testTwo() {
        -    assertEquals(1, val);
        +    assertEquals(2, val);
         }
        ```
        """;
    var finding =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("src/Test.java")
            .line(12)
            .title("Title")
            .description("Description")
            .suggestionOld("assertEquals(1, val);")
            .suggestionNew("assertEquals(2, val);")
            .build();
    var response = response(finding);

    var result = validator.validate(response, diff);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertNull(kept.suggestionOld());
    assertNull(kept.suggestionNew());
    assertEquals("low", kept.confidence());
  }

  private static final String DUPLICATE_QUOTE_DIFF =
      """
      ### src/Test.java (modified, +2 -2)
      ```diff
      @@ -10,3 +10,3 @@
       public void testOne() {
      -    assertEquals(1, val);
      +    assertEquals(2, val);
       }
      @@ -20,3 +20,3 @@
       public void testTwo() {
      -    assertEquals(1, val);
      +    assertEquals(2, val);
       }
      ```
      """;

  private static final String DUPLICATE_QUOTE_DIFF_TRAILING_HEADER =
      """
      ### src/Test.java (modified, +2 -2)
      ```diff
      @@ -10,3 +10,3 @@ public void testOne() {
       public void testOne() {
      -    assertEquals(1, val);
      +    assertEquals(2, val);
       }
      @@ -20,3 +20,3 @@ public void testTwo() {
       public void testTwo() {
      -    assertEquals(1, val);
      +    assertEquals(2, val);
       }
      ```
      """;

  static Stream<Arguments> uniquelySelectedDuplicateQuotes() {
    return Stream.of(
        arguments(DUPLICATE_QUOTE_DIFF, 21),
        arguments(DUPLICATE_QUOTE_DIFF, 11),
        arguments(DUPLICATE_QUOTE_DIFF_TRAILING_HEADER, 21));
  }

  /**
   * When a quote appears in multiple locations but the finding's line uniquely selects one (within
   * the 3-line tolerance), the finding is kept intact regardless of the hunk-header form.
   */
  @ParameterizedTest
  @MethodSource("uniquelySelectedDuplicateQuotes")
  void uniqueQuoteAmongDuplicatesIsKept(String diff, int line) {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("src/Test.java")
            .line(line)
            .title("Title")
            .description("Description")
            .suggestionOld("assertEquals(1, val);")
            .suggestionNew("assertEquals(2, val);")
            .build();

    var result = validator.validate(response(finding), diff);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertEquals("assertEquals(1, val);", kept.suggestionOld());
    assertEquals("high", kept.confidence());
  }

  @Test
  void quoteWithInterleavedAdditionsIsKept() {
    var diff =
        """
        ### src/Test.java (modified, +1 -0)
        ```diff
        @@ -10,4 +10,5 @@
         public void run() {
             stepOne();
        +    insertedStep();
             stepTwo();
         }
        ```
        """;
    var quote = "stepOne();\nstepTwo();";
    var finding =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("src/Test.java")
            .line(11)
            .title("Title")
            .description("Description")
            .suggestionOld(quote)
            .suggestionNew("replacement")
            .build();
    var response = response(finding);

    var result = validator.validate(response, diff);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertEquals(quote, kept.suggestionOld());
    assertEquals("high", kept.confidence());
  }

  @Test
  void multiLineQuoteOfContiguousAddedCodeIsKept() {
    var diff =
        """
        ### src/New.java (modified, +2 -0)
        ```diff
        @@ -1,1 +1,3 @@
         existing();
        +    addedOne();
        +    addedTwo();
        ```
        """;
    var quote = "addedOne();\naddedTwo();";
    var finding =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("src/New.java")
            .line(2)
            .title("Title")
            .description("Description")
            .suggestionOld(quote)
            .suggestionNew("replacement")
            .build();

    var result = validator.validate(response(finding), diff);

    assertEquals(1, result.findings().size());
    assertEquals(quote, result.findings().get(0).suggestionOld());
    assertEquals("high", result.findings().get(0).confidence());
  }

  @Test
  void ambiguousAcrossFilesWhenFindingFileUnresolved() {
    var diff =
        """
        ### src/A.java (modified, +1 -1)
        ```diff
        @@ -10,3 +10,3 @@
         public void a() {
        -    doThing();
        +    doThingElse();
         }
        ```
        ### src/B.java (modified, +1 -1)
        ```diff
        @@ -10,3 +10,3 @@
         public void b() {
        -    doThing();
        +    doThingElse();
         }
        ```
        """;
    var finding =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("src/Unknown.java")
            .line(11)
            .title("Title")
            .description("Description")
            .suggestionOld("doThing();")
            .suggestionNew("doThingElse();")
            .build();
    var response = response(finding);

    var result = validator.validate(response, diff);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertNull(kept.suggestionOld());
    assertEquals("low", kept.confidence());
  }

  @Test
  void unparseableHunkHeaderIsIgnored() {
    var diff =
        """
        ### src/Test.java (modified, +1 -1)
        ```diff
        @@ this is not a valid hunk header @@
         public void run() {
        -    doThing();
        +    doThingElse();
         }
        ```
        """;
    var finding =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("src/Test.java")
            .line(1)
            .title("Title")
            .description("Description")
            .suggestionOld("doThing();")
            .suggestionNew("doThingElse();")
            .build();
    var response = response(finding);

    var result = validator.validate(response, diff);

    assertEquals(1, result.findings().size());
    assertEquals("doThing();", result.findings().get(0).suggestionOld());
  }

  @Test
  void blankFileFallsBackToTheWholeDiff() {
    var response = response(findingOn("   ", "int onlyInB = 2;"));

    assertSame(response, validator.validate(response, MULTI_FILE_DIFF));
  }

  private static final String DESCRIPTION_DIFF =
      """
      ### DashboardAccessChecker.java (modified, +1 -1)
      ```diff
      @@ -220,3 +220,3 @@
       public List<RepoRef> installedRepos(String accountOwner) {
      -    return repos.stream().filter(r -> r.owner().equals(accountOwner)).toList();
      +    return repos.stream().filter(r -> r.owner().equalsIgnoreCase(accountOwner)).toList();
       }
      ```
      """;

  private static final String MATCHED_OLD =
      "return repos.stream().filter(r -> r.owner().equals(accountOwner)).toList();";

  private static ReviewResponse.Finding describedFinding(String suggestionOld, String description) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("high")
        .file("DashboardAccessChecker.java")
        .line(221)
        .title("Potential NullPointerException when accountOwner is null")
        .description(description)
        .suggestionOld(suggestionOld)
        .suggestionNew("fixed")
        .build();
  }

  /**
   * When {@code suggestion_old} quotes the real changed line (a FULL match) but the description's
   * supporting mechanism is a chained call that exists nowhere, the finding is kept but demoted —
   * suggestion stripped, confidence capped — exactly like a partial quote.
   */
  @Test
  void demotesFindingWhenDescriptionCitesPhantomChainedCall() {
    var finding =
        describedFinding(
            MATCHED_OLD,
            "accountOwner is obtained from `dashboardConfig.accountOwner().orElse(null)` in"
                + " evaluateAccess(), so it can be null here.");
    var response = response(finding);

    var result = validator.validate(response, DESCRIPTION_DIFF);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertNull(kept.suggestionOld());
    assertNull(kept.suggestionNew());
    assertEquals("low", kept.confidence());
    assertEquals("medium", kept.risk());
  }

  /**
   * A description that cites no absent chained call leaves the finding untouched: an absent (null
   * or blank) description, a chained call genuinely in the diff, a bare method name, or a dotted
   * field access without a call all pass through unchanged. This also covers face (b): a full
   * nested lambda chain present in the diff is one whole citation (its inner predicate is not
   * surfaced separately), and malformed candidates — unbalanced parentheses or an unterminated
   * string literal — consume no argument list and are never flagged.
   */
  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "   ",
        "The filter `r.owner().equals(accountOwner)` is case-sensitive, which misses matches.",
        "accountOwner flows from installedRepos() and evaluateAccess(); it may be null.",
        "The configured `dashboardConfig.accountOwner` default is applied here.",
        "The filter `repos.stream().filter(r -> r.owner().equals(accountOwner)).toList()` is"
            + " case-sensitive, which misses matches.",
        "The incomplete call `obj.process(arg` appears only in the prose.",
        "It mentions `obj.run(\"oops` without ever closing the quote.",
        "Guard `owner == null || accountOwner == null` before"
            + " `r.owner().equals(accountOwner)`, which is present.",
        "The value `requireNonNull(r.owner().equals(accountOwner))` is recomputed each call."
      })
  void keepsFindingWhenDescriptionHasNoAbsentChainedCall(String description) {
    var response = response(describedFinding(MATCHED_OLD, description));

    assertSame(response, validator.validate(response, DESCRIPTION_DIFF));
  }

  /**
   * A description comes in with its runs of combining marks cut, and the diff does not. A chain it
   * cites from a line that holds a longer run is still found there, across a line break too, and a
   * chain that differs only past the cut is still told apart by the rest of it.
   */
  @Test
  void aCitedChainIsFoundOnADiffLineThatHoldsALongRunOfCombiningMarks() {
    var marks = "\u0301".repeat(40);
    var diff =
        DESCRIPTION_DIFF.replace(
            "equalsIgnoreCase(accountOwner)",
            "equalsIgnoreCase(\"a" + marks + "\n+        " + marks + "\")");
    assertTrue(diff.contains("equalsIgnoreCase(\"a" + marks + "\n+        " + marks + "\")"), diff);
    var present =
        response(
            describedFinding(
                null,
                "The filter `r.owner().equalsIgnoreCase(\"a" + marks + marks + "\")` is wrong."));
    var absent =
        response(
            describedFinding(
                null, "The filter `r.owner().equalsIgnoreCase(\"b" + marks + "\")` is wrong."));

    // Cited as the diff wraps it: the two runs are one once the whitespace is out.
    var wrapped =
        response(
            describedFinding(
                null,
                "The filter `r.owner().equalsIgnoreCase(\"a"
                    + marks
                    + " "
                    + marks
                    + "\")` is wrong."));
    // Absent from the diff, and the fix the finding proposes: its suggestion holds the run uncut.
    var proposed =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("high")
                .file("DashboardAccessChecker.java")
                .line(221)
                .title("Title")
                .description("Use `r.owner().matches(\"c" + marks + "\")` instead.")
                .suggestionNew("return r.owner().matches(\"c" + marks + "\");")
                .build());

    assertSame(present, validator.validate(present, diff));
    assertSame(wrapped, validator.validate(wrapped, diff));
    assertSame(proposed, validator.validate(proposed, diff));
    assertEquals("low", validator.validate(absent, diff).findings().get(0).confidence());
  }

  /** A phantom citation demotes even a finding that carries no suggestion_old of its own. */
  @Test
  void demotesQuotelessFindingWhenDescriptionCitesPhantomChainedCall() {
    var finding =
        describedFinding(
            null,
            "The value from `config.lookup().orElse(null)` is never null-checked before use.");
    var response = response(finding);

    var result = validator.validate(response, DESCRIPTION_DIFF);

    assertEquals(1, result.findings().size());
    assertEquals("low", result.findings().get(0).confidence());
  }

  /**
   * The NO_QUOTE keep-branch: a finding with no suggestion_old whose description cites no absent
   * code (a present chained call, or none at all) passes through untouched — distinct from the
   * FULL-arm keep tests, which all carry a matching suggestion_old.
   */
  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "The filter `r.owner().equals(accountOwner)` is case-sensitive, which misses matches.",
        "accountOwner may be null at this point."
      })
  void keepsQuotelessFindingWhenDescriptionHasNoAbsentChainedCall(String description) {
    var response = response(describedFinding(null, description));

    assertSame(response, validator.validate(response, DESCRIPTION_DIFF));
  }

  /**
   * face (a): a citation whose argument is itself a call or a lambda (nested parentheses) used to
   * be either truncated to a paren-less fragment and dropped unchecked, or split so the chain's
   * fabricated tail was never seen — in both cases the phantom escaped at full confidence. The
   * whole chain is now extracted as one citation and, being absent from the diff, is demoted.
   * Covers a nested-call argument, a lambda chain sharing a real prefix but ending in an invented
   * tail, a receiver that is itself a call, and a string literal whose escaped quote must not end
   * it early.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "accountOwner comes from `config.lookup(getKey()).orElse(null)`, so it may be null.",
        "It evaluates `repos.stream().filter(r -> r.owner().equals(accountOwner))"
            + ".orElseThrow(IllegalStateException::new)` on every request.",
        "The value `getConfig().lookup(key).orElse(null)` is never null-checked before use.",
        "It validates with `pattern_2.match(\"a\\\"b\").orElseThrow()` before continuing.",
        "Two call sites exist. The `path.split('/')` output (the $tmp local) is never checked.",
        "accountOwner is `dashboardConfig.lookup(the user's key).orElse(null)`, which may be null.",
        "It is wrapped as `requireNonNull(config.fetch(accountId))`, which can throw."
      })
  void demotesFindingWhenDescriptionCitesAbsentNestedCallChain(String description) {
    var result =
        validator.validate(response(describedFinding(MATCHED_OLD, description)), DESCRIPTION_DIFF);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertNull(kept.suggestionOld());
    assertNull(kept.suggestionNew());
    assertEquals("low", kept.confidence());
    assertEquals("medium", kept.risk());
  }

  private static final String LITERAL_DIFF =
      """
      ### src/Router.java (modified, +1 -1)
      ```diff
      @@ -3,3 +3,3 @@
       void route() {
      -    handlers.put(label(")"), fallback).register();
      +    handlers.put(label(")"), primary).register();
       }
      ```
      """;

  /**
   * A parenthesis inside a string literal must not be counted as a bracket: the {@code ")"} literal
   * argument is spanned whole, so a present chain that embeds it matches the diff and is kept. A
   * naive depth counter would truncate the citation at the literal's parenthesis and wrongly
   * demote.
   */
  @Test
  void keepsFindingWhenDescriptionCitesPresentChainWithLiteralParenArgument() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("src/Router.java")
            .line(4)
            .title("Title")
            .description(
                "It registers via `handlers.put(label(\")\"), fallback).register()` at startup.")
            .suggestionOld("handlers.put(label(\")\"), fallback).register();")
            .suggestionNew("fixed")
            .build();
    var response = response(finding);

    assertSame(response, validator.validate(response, LITERAL_DIFF));
  }

  /**
   * Mechanism (a): a chain the description cites that is also the finding's own {@code
   * suggestion_new} is the proposed fix — a hypothetical, absent from the diff by definition. The
   * chain is still extracted, but since it is absent from {@code DESCRIPTION_DIFF} and restated in
   * {@code suggestion_new}, it is not counted as a fabricated mechanism (the deterministic form of
   * that case's "existing code, not the suggested fix"), so a finding that describes its own fix is
   * not demoted. Its absence from the diff is what makes the {@code suggestion_new} restatement the
   * only thing keeping it.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The corrected expression is `%s`, which handles the null owner.",
        "Guard the dereference; the fix is `%s` applied at the call site."
      })
  void keepsFindingWhenDescriptionRestatesItsSuggestionNew(String descriptionTemplate) {
    var fix = "Optional.ofNullable(accountOwner).map(Owner::name).orElse(null)";
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("DashboardAccessChecker.java")
            .line(221)
            .title("Potential NullPointerException when accountOwner is null")
            .description(descriptionTemplate.formatted(fix))
            .suggestionOld(MATCHED_OLD)
            .suggestionNew(fix)
            .build();
    var response = response(finding);

    assertSame(response, validator.validate(response, DESCRIPTION_DIFF));
  }

  /**
   * Mechanism (b): a description that cites a present core mechanism keeps its suggestion even when
   * an incidental off-diff helper is cited <em>first</em> — the guard must not short-circuit to a
   * demotion on the first absent chain.
   */
  @Test
  void keepsFindingWhenCoreCitedChainIsPresentDespiteOffDiffHelper() {
    var finding =
        describedFinding(
            MATCHED_OLD,
            "The off-diff helper `logger.atDebug().log()` traces it, but"
                + " `r.owner().equals(accountOwner)` is the case-sensitive filter that misses"
                + " matches.");
    var response = response(finding);

    assertSame(response, validator.validate(response, DESCRIPTION_DIFF));
  }

  /**
   * Mechanism (b): when EVERY cited chain is absent the finding is still demoted — the all-absent
   * semantics must not be inverted into "keep if any chain is absent".
   */
  @Test
  void demotesFindingWhenEveryCitedChainIsAbsent() {
    var finding =
        describedFinding(
            MATCHED_OLD,
            "The mechanism `cfg.first().orElse(null)` and `cfg.second().get()` are both dereferenced"
                + " unguarded.");
    var response = response(finding);

    var result = validator.validate(response, DESCRIPTION_DIFF);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertNull(kept.suggestionOld());
    assertNull(kept.suggestionNew());
    assertEquals("low", kept.confidence());
  }

  /**
   * Mechanism (a)+(b) interaction: a chain that is BOTH verbatim-present in the diff AND restated
   * in {@code suggestion_new} (the common "the fix wraps the existing call" shape) must not be
   * subtracted as the proposed fix — its diff presence grounds the finding. Naming a separate
   * off-diff helper alongside it must not demote. Diff presence wins over fix-restatement.
   */
  @Test
  void keepsFindingWhenPresentChainIsAlsoRestatedInSuggestionNew() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("DashboardAccessChecker.java")
            .line(221)
            .title("Potential NullPointerException when accountOwner is null")
            .description(
                "`r.owner().equals(accountOwner)` is case-sensitive; `cfg.opts().get()` set the owner.")
            .suggestionOld(MATCHED_OLD)
            .suggestionNew("r != null && r.owner().equals(accountOwner)")
            .build();
    var response = response(finding);

    assertSame(response, validator.validate(response, DESCRIPTION_DIFF));
  }

  /**
   * Mechanism (a): a finding with no {@code suggestion_new} to subtract still demotes when its only
   * cited chain is a phantom. The null-suggestion path must be a no-op (nothing to subtract), not
   * an accidental keep — covering the {@code suggestionNew == null} branch.
   */
  @Test
  void demotesPhantomCitationWhenFindingHasNoSuggestionNew() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("DashboardAccessChecker.java")
            .line(221)
            .title("Potential NullPointerException when accountOwner is null")
            .description("It dereferences `dashboardConfig.accountOwner().orElse(null)` unguarded.")
            .suggestionOld(MATCHED_OLD)
            .build();
    var response = response(finding);

    var result = validator.validate(response, DESCRIPTION_DIFF);

    assertEquals(1, result.findings().size());
    assertEquals("low", result.findings().get(0).confidence());
  }

  /**
   * (a) The cited chain {@code obj.method().chain(null)} is present, but the source wraps it across
   * two physical diff lines. Matching each line in isolation would miss it and wrongly demote;
   * because the compacted scope is joined in diff order, the wrapped chain is still found and the
   * finding is kept intact.
   */
  @Test
  void keepsFindingWhenDescriptionCitesAChainTheSourceWrapsAcrossLines() {
    var diff =
        """
        ### Wrap.java (modified, +1 -1)
        ```diff
        @@ -1,5 +1,5 @@
         public class Wrap {
             var x = obj.method()
                 .chain(null);
        -    int unrelated = 1;
        +    int unrelated = 2;
         }
        ```
        """;
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("Wrap.java")
            .line(4)
            .title("Title")
            .description(
                "The result of `obj.method().chain(null)` is dereferenced without a guard.")
            .suggestionOld("int unrelated = 1;")
            .suggestionNew("fixed")
            .build();
    var response = response(finding);

    assertSame(response, validator.validate(response, diff));
  }

  /**
   * (b) The cited chain carries a non-breaking space (U+00A0) inside its argument list. An
   * ASCII-only {@code \\s} would leave the space in place so the needle no longer matched its
   * ASCII-spaced source, wrongly demoting the finding; Unicode-aware compaction normalizes it and
   * the finding is kept.
   */
  @Test
  void keepsFindingWhenDescriptionCitesAChainWithUnicodeWhitespace() {
    var diff =
        """
        ### Config.java (modified, +1 -1)
        ```diff
        @@ -1,3 +1,3 @@
         public class Config {
        -    return config.value().orElse(null);
        +    return config.value().orElseGet(Config::fallback);
         }
        ```
        """;
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("Config.java")
            .line(2)
            .title("Title")
            .description("The expression `config.value().orElse(\u00A0null)` can return null here.")
            .suggestionOld("return config.value().orElse(null);")
            .suggestionNew("fixed")
            .build();
    var response = response(finding);

    assertSame(response, validator.validate(response, diff));
  }

  /**
   * The conservative trade: a description that cites a string/char literal differing from the real
   * code only by spacing <em>inside</em> the literal ({@code cache.put("a b")} vs the source's
   * {@code cache.put("ab")}) is kept, not demoted. Distinguishing a genuine literal interior from
   * an incidental quote can't be done reliably on diff text alone, so the guard never demotes on
   * intra-literal spacing — a deliberate false negative in the safe direction.
   */
  @Test
  void keepsFindingWhoseCitedLiteralDiffersOnlyByIntraLiteralSpacing() {
    var diff =
        """
        ### Cache.java (modified, +1 -1)
        ```diff
        @@ -1,3 +1,3 @@
         public class Cache {
        -    int unrelated = 1;
        +    cache.put("ab");
         }
        ```
        """;
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("Cache.java")
            .line(2)
            .title("Title")
            .description("The entry from `cache.put(\"a b\")` is overwritten on the next call.")
            .suggestionOld("int unrelated = 1;")
            .suggestionNew("fixed")
            .build();
    var response = response(finding);

    assertSame(response, validator.validate(response, diff));
  }

  /**
   * An apostrophe or stray quote in a comment near the cited chain must not break the match. The
   * whole scope is compared with all whitespace removed, so the comment's punctuation is
   * irrelevant: the cited {@code config.value().orElse(null)} is found and the finding is kept.
   */
  @Test
  void keepsFindingWhenScopeHasCommentApostropheNearCitedChain() {
    var diff =
        """
        ### Foo.java (modified, +1 -1)
        ```diff
        @@ -1,4 +1,4 @@
         public class Foo {
             // can't fix config.value() .orElse(null) but here's why
        -    int unrelated = 1;
        +    int unrelated = 2;
         }
        ```
        """;
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("Foo.java")
            .line(3)
            .title("Title")
            .description("The value `config.value().orElse(null)` can be null here.")
            .suggestionOld("int unrelated = 1;")
            .suggestionNew("fixed")
            .build();
    var response = response(finding);

    assertSame(response, validator.validate(response, diff));
  }

  @Test
  void noNewlineIndicatorIsNotQuotableContent() {
    var diff =
        """
        ### src/Test.java (modified, +1 -1)
        ```diff
        @@ -1,1 +1,1 @@
        -oldValue
        +newValue
        \\ No newline at end of file
        ```
        """;
    var response = response(findingOn("src/Test.java", "\\ No newline at end of file"));

    assertSingleDemoted(validator.validate(response, diff));
  }

  /**
   * Verbatim section for a wholly-added Go file from the round-4 corpus (ThrillhouseBot-test #28).
   * Line 32 is the SQL literal the dropped finding quoted.
   */
  private static final String ADDED_GO_FILE_DIFF =
      """
      ### internal/store/store.go (added, +64 -0)
      ```diff
      @@ -0,0 +1,64 @@
      +// Package store persists certificate check results.
      +package store
      +
      +// Insert records a single check result using a parameterized query.
      +func (s *Store) Insert(r CheckRecord) error {
      +\t_, err := s.db.Exec(
      +\t\t`INSERT INTO cert_checks (domain, checked_at, days_remaining, near_expiry) VALUES (?, ?, ?, ?)`,
      +\t\tr.Domain, r.CheckedAt, r.DaysRemaining, r.NearExpiry,
      +\t)
      +\tif err != nil {
      +\t\treturn fmt.Errorf("inserting check record: %w", err)
      +\t}
      +\treturn nil
      +}
      ```
      """;

  /**
   * Verbatim section for a wholly-added Python file from the round-4 corpus (ThrillhouseBot-test
   * #27). Lines 11-17 hold the alert the dropped finding quoted, with its f-string implicitly
   * concatenated across two physical lines.
   */
  private static final String ADDED_PYTHON_FILE_DIFF =
      """
      ### src/cert_monitor/alerts.py (added, +27 -0)
      ```diff
      @@ -0,0 +1,27 @@
      +\"\"\"Sends notifications about certificate health.\"\"\"
      +
      +
      +def send_connectivity_alert(unreachable_domains):
      +    \"\"\"Notify on-call when domains could not be reached at all.\"\"\"
      +    if unreachable_domains:
      +        print(
      +            f"ALERT: {len(unreachable_domains)} domain(s) could not be reached: "
      +            f"{', '.join(unreachable_domains)}"
      +        )
      +        return True
      +    return False
      ```
      """;

  /**
   * A wholly-added file is indexed like any other section — a byte-exact quote of one of its lines
   * validates. This rules out "added files are never fed to the matcher" as the cause of #607 and
   * pins the surviving behavior.
   */
  @Test
  void byteExactQuoteOfAWhollyAddedFileIsKept() {
    var response =
        response(
            findingOn(
                "internal/store/store.go",
                "`INSERT INTO cert_checks (domain, checked_at, days_remaining, near_expiry)"
                    + " VALUES (?, ?, ?, ?)`,"));

    assertSame(response, validator.validate(response, ADDED_GO_FILE_DIFF));
  }

  /**
   * #607, instance 1: the model rewrapped a multi-line Go call — the same characters, joined onto
   * one line and with the trailing comma Go requires before a newline dropped — so no quoted line
   * equals any diff line. The quoted code is unambiguously in the diff (the whole file is), and the
   * finding was true. It must survive, demoted rather than deleted.
   */
  @Test
  void rewrappedQuoteOfAWhollyAddedFileIsKeptDemoted() {
    var response =
        response(
            findingOn(
                "internal/store/store.go",
                "_, err := s.db.Exec(`INSERT INTO cert_checks (domain, checked_at, days_remaining,"
                    + " near_expiry) VALUES (?, ?, ?, ?)`, r.Domain, r.CheckedAt, r.DaysRemaining,"
                    + " r.NearExpiry)"));

    var kept = assertSingleDemoted(validator.validate(response, ADDED_GO_FILE_DIFF));

    assertEquals("Title", kept.title());
  }

  /**
   * #607, instance 2: the model collapsed an implicitly-concatenated f-string into a single literal
   * — dropping the {@code " f"} the source needs between the fragments — so again no quoted line
   * equals a diff line. This was the corpus's planted producer-consumer defect.
   */
  @Test
  void collapsedFStringQuoteOfAWhollyAddedFileIsKeptDemoted() {
    var response =
        response(
            findingOn(
                "src/cert_monitor/alerts.py",
                "        print(f\"ALERT: {len(unreachable_domains)} domain(s) could not be reached:"
                    + " {', '.join(unreachable_domains)}\")"));

    var kept = assertSingleDemoted(validator.validate(response, ADDED_PYTHON_FILE_DIFF));

    assertEquals("Title", kept.title());
  }
}
