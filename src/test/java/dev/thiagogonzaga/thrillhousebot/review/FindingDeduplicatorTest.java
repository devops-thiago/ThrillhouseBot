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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

class FindingDeduplicatorTest {

  private final FindingDeduplicator deduplicator = new FindingDeduplicator();

  private static ReviewResponse.Finding finding(
      String risk, String file, int line, String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence("high")
        .file(file)
        .line(line)
        .title(title)
        .description(description)
        .suggestionOld("old")
        .suggestionNew("new")
        .build();
  }

  private static ReviewResponse response(ReviewResponse.Finding... findings) {
    int critical = 0;
    for (var f : findings) {
      if ("critical".equals(f.risk())) critical++;
    }
    return ReviewResponse.builder()
        .findings(List.of(findings))
        .summary(
            ReviewResponse.Summary.builder()
                .totalFindings(findings.length)
                .critical(critical)
                .overallAssessment("assessment")
                .prPurpose("purpose")
                .build())
        .build();
  }

  @Test
  void mergesSameDefectReportedAtThreeSeveritiesIntoMedian() {
    var response =
        response(
            finding("low", "src/Prompt.java", 42, "Literal backslash-n instead of newline", "a"),
            finding(
                "medium",
                "src/Prompt.java",
                43,
                "Literal backslash-n used instead of newline",
                "a longer description of the same defect"),
            finding("high", "src/Prompt.java", 44, "Backslash-n literal instead of newline", "b"));

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
    var merged = result.findings().get(0);
    assertEquals("medium", merged.risk());
    assertEquals("a longer description of the same defect", merged.description());
    assertEquals(1, result.summary().totalFindings());
  }

  @Test
  void keepsDistinctFindingsUntouched() {
    var response =
        response(
            finding("high", "src/A.java", 10, "SQL injection in query builder", "a"),
            finding("high", "src/A.java", 12, "Missing null check on user input", "b"),
            finding("high", "src/B.java", 10, "SQL injection in query builder", "c"));

    assertSame(response, deduplicator.dedupe(response));
  }

  @Test
  void lineDistanceBeyondToleranceIsNotADuplicate() {
    var response =
        response(
            finding("high", "src/A.java", 10, "Missing null check", "a"),
            finding("high", "src/A.java", 20, "Missing null check", "b"));

    assertSame(response, deduplicator.dedupe(response));
  }

  @Test
  void singleFindingPassesThrough() {
    var response = response(finding("low", "src/A.java", 1, "Title", "d"));

    assertSame(response, deduplicator.dedupe(response));
  }

  @Test
  void twoDuplicatesKeepTheMoreSevereSeverity() {
    var response =
        response(
            finding("critical", "src/A.java", 5, "Unbounded recursion in parser", "short"),
            finding("high", "src/A.java", 5, "Unbounded recursion in parser", "short too"));

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
    assertEquals("critical", result.findings().get(0).risk());
  }

  @Test
  void evenClusterTakesTheMoreSevereOfTheTwoCentralSeverities() {
    var response =
        response(
            finding("critical", "src/A.java", 5, "Unbounded recursion in parser", "a"),
            finding("high", "src/A.java", 5, "Unbounded recursion in parser", "b"),
            finding("medium", "src/A.java", 6, "Unbounded recursion in parser", "c"),
            finding("low", "src/A.java", 6, "Unbounded recursion in parser", "d"));

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
    assertEquals("high", result.findings().get(0).risk());
  }

  @Test
  void mergesOnlyTheDuplicatePairAndKeepsTheRest() {
    var response =
        response(
            finding("high", "src/A.java", 5, "Unbounded recursion in parser", "first"),
            finding("medium", "src/A.java", 6, "Unbounded recursion in parser", null),
            finding("low", "src/B.java", 90, "Unrelated finding", "kept as is"),
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .line(1)
                .title("No file on this one")
                .description("kept too")
                .build());

    var result = deduplicator.dedupe(response);

    assertEquals(3, result.findings().size());
    assertEquals("Unbounded recursion in parser", result.findings().get(0).title());
    assertEquals("first", result.findings().get(0).description());
    assertEquals("Unrelated finding", result.findings().get(1).title());
    assertEquals("No file on this one", result.findings().get(2).title());
  }

  @Test
  void filelessFindingFirstNeverAnchorsACluster() {
    var response =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .line(1)
                .title("No file on this one")
                .description("kept")
                .build(),
            finding("high", "src/A.java", 5, "Unbounded recursion in parser", "first"),
            finding("medium", "src/A.java", 6, "Unbounded recursion in parser", null));

    var result = deduplicator.dedupe(response);

    assertEquals(2, result.findings().size());
    assertEquals("No file on this one", result.findings().get(0).title());
  }

  @Test
  void mergePreservesBlockingConfidenceOfTheMedianRisk() {
    var response =
        response(
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("high")
                .file("src/A.java")
                .line(5)
                .title("Auth bypass in token check")
                .description("terse")
                .suggestionOld("o")
                .suggestionNew("n")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("low")
                .file("src/A.java")
                .line(6)
                .title("Auth bypass in token check")
                .description("a very long hedged description of the same defect")
                .suggestionOld("o")
                .suggestionNew("n")
                .build());

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
    assertEquals("critical", result.findings().get(0).risk());
    assertEquals("high", result.findings().get(0).confidence());
    assertEquals(
        "a very long hedged description of the same defect",
        result.findings().get(0).description());
  }

  @Test
  void mergeDoesNotPairMedianRiskWithAnotherMembersConfidence() {
    var response =
        response(
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("low")
                .file("src/A.java")
                .line(5)
                .title("Race condition in cache")
                .description("longest text here")
                .suggestionOld("o")
                .suggestionNew("n")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("low")
                .file("src/A.java")
                .line(6)
                .title("Race condition in cache")
                .description("short")
                .suggestionOld("o")
                .suggestionNew("n")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("high")
                .file("src/A.java")
                .line(7)
                .title("Race condition in cache")
                .description("mid")
                .suggestionOld("o")
                .suggestionNew("n")
                .build());

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
    assertEquals("critical", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void chainedDuplicatesMergeIntoOneCluster() {
    var response =
        response(
            finding("high", "src/A.java", 10, "Missing null check on request", "a"),
            finding("high", "src/A.java", 12, "Missing null check on request", "b"),
            finding("high", "src/A.java", 14, "Missing null check on request", "c"));

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
  }

  @Test
  void mergeTakesSiblingSuggestionWhenRichestHasNone() {
    var response =
        response(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("src/A.java")
                .line(5)
                .title("Unbounded recursion in parser")
                .description("much longer richest description")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("src/A.java")
                .line(5)
                .title("Unbounded recursion in parser")
                .description("short")
                .suggestionOld("verbatim old")
                .suggestionNew("verbatim new")
                .build());

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
    assertEquals("much longer richest description", result.findings().get(0).description());
    assertEquals("verbatim old", result.findings().get(0).suggestionOld());
    assertEquals("verbatim new", result.findings().get(0).suggestionNew());
  }

  @Test
  void mergeKeepsNoSuggestionWhenNoMemberHasOne() {
    var response =
        response(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("src/A.java")
                .line(5)
                .title("Unbounded recursion in parser")
                .description("longer")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("src/A.java")
                .line(5)
                .title("Unbounded recursion in parser")
                .description("s")
                .build());

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
    assertEquals(null, result.findings().get(0).suggestionOld());
  }

  @Test
  void pathVariantsOfTheSameFileAreDuplicates() {
    var response =
        response(
            finding("high", "nested/path/B.java", 5, "Unbounded recursion in parser", "longer a"),
            finding("high", "path/B.java", 6, "Unbounded recursion in parser", "b"));

    var result = deduplicator.dedupe(response);

    assertEquals(1, result.findings().size());
  }

  @Test
  void filePathsHelperMatchesAtDirectoryBoundariesOnly() {
    assertTrue(FilePaths.same("src/B.java", "src/B.java"));
    assertTrue(FilePaths.same("nested/path/B.java", "path/B.java"));
    assertFalse(FilePaths.same("B.java", "nested/path/B.java"));
    assertFalse(FilePaths.same("path/B.java", "path/C.java"));
    assertFalse(FilePaths.same("MyB.java", "B.java"));
    assertFalse(FilePaths.same(null, "B.java"));
    assertFalse(FilePaths.same("B.java", null));
  }

  @Test
  void titleSimilarityIgnoresLeadingSeparatorsAndPunctuation() {
    assertTrue(
        FindingDeduplicator.titleSimilarity("--- Missing null check!", "missing null check")
            >= FindingDeduplicator.TITLE_SIMILARITY_THRESHOLD);
  }

  @Test
  void contentOverlapSeparatesParaphrasesFromDistinctClaims() {
    var raised =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("f")
            .line(144)
            .title("Deduplicator may throw NullPointerException for unrecognized risk strings")
            .description(
                "merge maps each risk string via RiskLevel.fromString which may return null;"
                    + " sorted can then throw NullPointerException")
            .build();
    var paraphrase =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("f")
            .line(115)
            .title("Potential NullPointerException if risk string is not a recognized enum value")
            .description(
                "merge calls RiskLevel.fromString then sorts the list; fromString may return null"
                    + " and sorting a null throws NullPointerException")
            .build();
    var distinct =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("f")
            .line(60)
            .title("Cluster anchor comparison misses chained duplicates")
            .description(
                "deduplication compares each finding only to the first cluster member so chains"
                    + " split into several clusters")
            .build();

    assertTrue(
        FindingDeduplicator.contentOverlap(raised, paraphrase)
            >= FindingDeduplicator.CONTENT_OVERLAP_THRESHOLD);
    assertTrue(
        FindingDeduplicator.contentOverlap(raised, distinct)
            < FindingDeduplicator.CONTENT_OVERLAP_THRESHOLD);
    assertEquals(
        0.0,
        FindingDeduplicator.contentOverlap(
            raised,
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("f")
                .line(1)
                .build()));
  }

  @Test
  void contentWordOverlapCountsNoFunctionWords() {
    // #1771: two claims about different things, written in the same function words.
    var first =
        finding(
            "medium",
            "f",
            1,
            "Retry delay is fixed",
            "It is so that the retry delay value is set as it was in the scheduler and is not read"
                + " from the store at all.");
    var second =
        finding(
            "medium",
            "f",
            3,
            "Webhook host placeholder",
            "It is so that the webhook host is set as it was in the sink builder and is not taken"
                + " from the config at all.");
    assertTrue(
        FindingDeduplicator.contentOverlap(first, second)
            >= FindingDeduplicator.CONTENT_OVERLAP_THRESHOLD);
    assertTrue(
        FindingDeduplicator.contentWordOverlap(first, second)
            < FindingDeduplicator.CONTENT_WORD_OVERLAP_THRESHOLD);
    assertEquals(
        1.0,
        FindingDeduplicator.contentWordOverlap(
            first, finding("low", "f", 2, first.title(), first.description())));
    assertEquals(
        0.0,
        FindingDeduplicator.contentWordOverlap(
            first, finding("low", "f", 2, "Retry delay", "It is the delay.")),
        "too few content words to measure");

    assertFalse(FindingDeduplicator.sharesContent(first, second));
    assertTrue(FindingDeduplicator.sharesContent(first, first));
  }

  @Test
  void sharesContentFallsBackToEveryTokenBelowTheContentWordsItNeeds() {
    var open =
        finding(
            "medium",
            "f",
            10,
            "Unused variable count",
            "The variable count is assigned but it is never read anywhere in this function.");
    var reworded =
        finding(
            "medium",
            "f",
            15,
            "Variable count is never read",
            "count is assigned here but it is never used afterwards.");
    var other = finding("medium", "f", 12, "Loop bound off", "The range ends early.");

    assertEquals(0.0, FindingDeduplicator.contentWordOverlap(reworded, open));
    assertTrue(FindingDeduplicator.sharesContent(reworded, open), "8 of 11 tokens");
    assertFalse(FindingDeduplicator.sharesContent(other, open), "both short, few tokens shared");

    var longer =
        finding(
            "medium",
            "f",
            11,
            "Unused variable count in the report builder",
            "The variable count is assigned by the report builder but it is never read anywhere"
                + " in this function, so the summary row prints a stale total.");
    assertTrue(FindingDeduplicator.contentOverlap(reworded, longer) >= 0.45, "tokens agree");
    assertFalse(FindingDeduplicator.sharesContent(reworded, longer), "one side too short");
    assertFalse(FindingDeduplicator.sharesContent(longer, reworded));
  }

  @Test
  void aPortugueseFindingDoesNotShareItsFunctionWordsWithAnotherDefect() {
    var open =
        finding(
            "medium",
            "f",
            1,
            "Host do webhook provisório",
            "Isso faz com que o host do webhook seja definido como estava no construtor do destino"
                + " e que ele nunca seja lido da configuração para uso.");
    var otherDefect =
        finding(
            "medium",
            "f",
            3,
            "Atraso de nova tentativa fixo",
            "Isso faz com que o atraso de nova tentativa seja definido como estava no agendador e"
                + " que ele nunca seja lido do armazenamento para uso.");
    var reworded =
        finding(
            "medium",
            "f",
            3,
            "Webhook usa host provisório no construtor",
            "O host do webhook é definido no construtor do destino e a configuração nunca é lida"
                + " para ele.");

    assertTrue(
        FindingDeduplicator.contentWordOverlap(otherDefect, open)
            < FindingDeduplicator.CONTENT_WORD_OVERLAP_THRESHOLD,
        "3 of 9 content words");
    assertFalse(FindingDeduplicator.sharesContent(otherDefect, open));
    assertFalse(FollowUpAnalyzer.isRepeat(otherDefect, open));

    assertTrue(FindingDeduplicator.sharesContent(reworded, open), "8 of 10 content words");
    assertTrue(FollowUpAnalyzer.isRepeat(reworded, open));
  }

  @Test
  void thePortugueseListHoldsTheUnaccentedFormsOfBeHaveAndDoNotOnlyTheCommonOnes() {
    for (var word :
        List.of(
            "sido", "sendo", "somos", "temos", "tenho", "tendo", "teve", "fez", "estou", "houve",
            "aqueles", "aquelas", "ter", "tenha", "tenham", "haver", "haja", "hajam", "esteja",
            "estejam")) {
      assertTrue(SummarySurfaceDeduplicator.PORTUGUESE_STOPWORDS.contains(word), word);
    }
  }

  @Test
  void aShortPortuguesePairIsKeptWhenOnlyOneSideHasEnoughContentWords() {
    var timeout =
        finding(
            "medium",
            "f",
            1,
            "Timeout fixo",
            "O timeout do cliente é fixo e não é lido da configuração para o ambiente.");
    var port =
        finding(
            "medium",
            "f",
            3,
            "Porta fixa",
            "A porta do servidor é fixa e não é lida do arquivo para o ambiente.");

    assertFalse(FindingDeduplicator.sharesContent(port, timeout));
    assertFalse(FindingDeduplicator.sharesContent(timeout, port));
    assertFalse(FollowUpAnalyzer.isRepeat(port, timeout));
  }

  @Test
  void aPortuguesePairWithTooFewContentWordsLeftIsKept() {
    var cache =
        finding(
            "medium",
            "f",
            1,
            "Cache fixo",
            "Isso faz com que ele seja fixo pelo servidor e que esse valor tem sido na carga.");
    var port =
        finding(
            "medium",
            "f",
            3,
            "Porta aberta",
            "Isso faz com que ele seja aberta pelo servidor e que esse valor tem lido na carga.");

    assertFalse(FindingDeduplicator.sharesContent(port, cache));
    assertFalse(FindingDeduplicator.sharesContent(cache, port));
  }

  @Test
  void aPairIsMeasuredTheSameWhicheverFindingIsTheOnlyPortugueseOne() {
    var portuguese =
        finding(
            "medium",
            "f",
            1,
            "Host do webhook provisório",
            "Isso faz com que o host do webhook seja definido como estava no construtor do destino"
                + " e que ele nunca seja lido da configuração para uso.");
    var english =
        finding(
            "medium",
            "f",
            3,
            "Retry delay is fixed",
            "This makes the retry delay stay fixed in the scheduler and never read from storage.");

    assertEquals(
        FindingDeduplicator.contentWordOverlap(english, portuguese),
        FindingDeduplicator.contentWordOverlap(portuguese, english));
    assertFalse(FindingDeduplicator.sharesContent(english, portuguese));
    assertFalse(FindingDeduplicator.sharesContent(portuguese, english));
  }

  @Test
  void contentOverlapDoesNotReadTheSharedUnverifiedNoteAsCommonSubstance() {
    // #885: a whole round on the verifier's fail-open path gives every finding the same note. It
    // says something about the round, not the defect, so two distinct claims must not look alike
    // because both carry it.
    var first =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("f")
            .line(60)
            .title("Cluster anchor comparison misses chained duplicates")
            .description("deduplication compares each finding only to the first cluster member")
            .build();
    var second =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("f")
            .line(61)
            .title("Token spend is recorded before the response is unwrapped")
            .description("a truncated response was billed, so the ledger counts its usage first")
            .build();

    assertEquals(
        FindingDeduplicator.contentOverlap(first, second),
        FindingDeduplicator.contentOverlap(
            FindingVerificationService.markUnscreened(first),
            FindingVerificationService.markUnscreened(second)));
  }

  @Test
  void titleSimilarityIsTokenBased() {
    assertTrue(
        FindingDeduplicator.titleSimilarity(
                "Literal backslash-n instead of newline", "literal BACKSLASH-N instead of newline")
            >= FindingDeduplicator.TITLE_SIMILARITY_THRESHOLD);
    assertTrue(
        FindingDeduplicator.titleSimilarity("SQL injection", "Missing null check")
            < FindingDeduplicator.TITLE_SIMILARITY_THRESHOLD);
    assertEquals(0.0, FindingDeduplicator.titleSimilarity(null, "x"));
    assertEquals(0.0, FindingDeduplicator.titleSimilarity("x", "  "));
  }
}
