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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Collapses duplicate findings within a single review response. The model occasionally reports one
 * underlying defect several times at different severities. Findings are considered duplicates when
 * they sit on the same file within a small line tolerance and their titles describe the same thing;
 * the merged finding keeps the richest description and the cluster's median severity (the more
 * severe of the two central values for an even cluster), so a single outlier cannot decide the
 * posted severity or downgrade a blocking finding.
 */
@ApplicationScoped
public class FindingDeduplicator {

  static final int LINE_TOLERANCE = 3;
  static final double TITLE_SIMILARITY_THRESHOLD = 0.6;

  public ReviewResponse dedupe(ReviewResponse response) {
    List<ReviewResponse.Finding> findings = response.findings();
    if (findings.size() < 2) {
      return response;
    }
    List<List<ReviewResponse.Finding>> clusters = cluster(findings);
    if (clusters.size() == findings.size()) {
      return response;
    }
    var merged = new ArrayList<ReviewResponse.Finding>(clusters.size());
    for (List<ReviewResponse.Finding> cluster : clusters) {
      if (cluster.size() > 1) {
        Log.infof(
            "Merging %d duplicate findings at %s:%d ('%s')",
            cluster.size(),
            LogSafe.oneLine(cluster.get(0).file()),
            cluster.get(0).line(),
            LogSafe.oneLine(cluster.get(0).title()));
      }
      merged.add(merge(cluster));
    }
    return ReviewResponse.builder()
        .findings(merged)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(FindingVerificationService.recount(response.summary(), merged))
        .build();
  }

  private static List<List<ReviewResponse.Finding>> cluster(List<ReviewResponse.Finding> findings) {
    var clusters = new ArrayList<List<ReviewResponse.Finding>>();
    for (ReviewResponse.Finding finding : findings) {
      List<ReviewResponse.Finding> home = null;
      for (List<ReviewResponse.Finding> cluster : clusters) {
        // Compare against every member, not just the anchor: chained duplicates can each sit
        // within the line tolerance of their neighbour but beyond it from the first member
        if (cluster.stream().anyMatch(member -> sameDefect(member, finding))) {
          home = cluster;
          break;
        }
      }
      if (home == null) {
        home = new ArrayList<>();
        clusters.add(home);
      }
      home.add(finding);
    }
    return clusters;
  }

  static boolean sameDefect(ReviewResponse.Finding a, ReviewResponse.Finding b) {
    return a.file() != null
        && FilePaths.same(a.file(), b.file())
        && Math.abs(a.line() - b.line()) <= LINE_TOLERANCE
        && titleSimilarity(a.title(), b.title()) >= TITLE_SIMILARITY_THRESHOLD;
  }

  /**
   * Paraphrased re-raises can evade title matching while keeping most of their substance. The
   * overlap coefficient over combined title and description tokens separates those pairs from
   * genuinely distinct same-file claims.
   */
  static final double CONTENT_OVERLAP_THRESHOLD = 0.45;

  /**
   * Below this many tokens the overlap coefficient is statistically meaningless — a five-token
   * title shares three tokens with half the findings in its file. Real findings carry long
   * descriptions; degenerate ones fall back to the strict location-based matching.
   */
  static final int MIN_CONTENT_TOKENS = 8;

  /** Overlap coefficient (intersection over smaller set) of title+description tokens. */
  static double contentOverlap(ReviewResponse.Finding a, ReviewResponse.Finding b) {
    Set<String> tokensA = tokens(combinedText(a));
    Set<String> tokensB = tokens(combinedText(b));
    if (Math.min(tokensA.size(), tokensB.size()) < MIN_CONTENT_TOKENS) {
      return 0.0;
    }
    var intersection = new HashSet<>(tokensA);
    intersection.retainAll(tokensB);
    return (double) intersection.size() / Math.min(tokensA.size(), tokensB.size());
  }

  /**
   * The share of content words a MEDIUM or LOW finding must have in common with an earlier one to
   * be dropped as its repeat on shared content ({@link FollowUpAnalyzer#isRepeat}, #1771). Lower
   * than {@link #CONTENT_OVERLAP_THRESHOLD}: function words, which every two findings share, no
   * longer count on either side. On the corpus the true repeats the token overlap took share at
   * least 0.423 of their content words (#303 {@code zig/Dockerfile:2}); the lowest pair it took,
   * #303's two different defects on {@code zig/src/reading.zig:17} and {@code :19}, shares 0.400,
   * and the #296 cooldown and webhook findings share 6 of 21, 0.29.
   */
  static final double CONTENT_WORD_OVERLAP_THRESHOLD = 0.41;

  /**
   * {@link #contentOverlap} over content words only: the title and description read as {@link
   * SummarySurfaceDeduplicator#claim} reads them, without stop words, negators, numbers and single
   * characters, and with crude stems. A short description shares "the", "is", "so" and "as" with
   * any long one, which the token overlap counts as shared substance (#1771). 0.0 when either side
   * has fewer than {@link #MIN_CONTENT_TOKENS} content words, too few to measure.
   */
  static double contentWordOverlap(ReviewResponse.Finding a, ReviewResponse.Finding b) {
    var stopwords = stopwordsFor(a, b);
    Set<String> wordsA = contentWords(a, stopwords);
    Set<String> wordsB = contentWords(b, stopwords);
    return measurable(wordsA, wordsB) ? coefficient(wordsA, wordsB) : 0.0;
  }

  /**
   * Whether two findings share enough content to be one claim reworded, for a drop ({@link
   * FollowUpAnalyzer#isRepeat}). It depends on how many content words each has, {@link
   * #MIN_CONTENT_TOKENS} being enough:
   *
   * <ul>
   *   <li>both have enough: at least {@link #CONTENT_WORD_OVERLAP_THRESHOLD} of the shorter side's
   *       content words are shared;
   *   <li>neither has enough: at least {@link #CONTENT_OVERLAP_THRESHOLD} of the shorter side's
   *       tokens are shared, as before #1771. "Unused variable count" reworded as "Variable count
   *       is never read", seven content words each, is still that finding;
   *   <li>one has enough and the other not: never. The short side's tokens are mostly function
   *       words, which any long description holds: "Cooldown is hardcoded", six content words,
   *       shares half its tokens with the webhook finding two lines up on ThrillhouseBot-test#296
   *       (71 content words). Kept, it is a second finding, which can be seen and answered.
   * </ul>
   *
   * <p>The English stop words only pick the arm: how many content words a side has under them
   * routes a pair to the content-word arm or the token arm, as before #1774, so a Portuguese
   * finding that loses its function words to the Portuguese list is not sent into the raw token
   * overlap, which counts those words again. Inside the content-word arm a pair is measured with
   * the stop words of its language and needs {@link #MIN_CONTENT_TOKENS} content words on each side
   * under them, the rule {@link #contentWordOverlap} applies too, so that a pair left with too few
   * of them is kept, and two different findings that share only their phrasing are not one claim.
   */
  static boolean sharesContent(ReviewResponse.Finding a, ReviewResponse.Finding b) {
    var enoughA =
        contentWords(a, SummarySurfaceDeduplicator.STOPWORDS).size() >= MIN_CONTENT_TOKENS;
    var enoughB =
        contentWords(b, SummarySurfaceDeduplicator.STOPWORDS).size() >= MIN_CONTENT_TOKENS;
    if (enoughA != enoughB) {
      return false;
    }
    if (!enoughA) {
      return contentOverlap(a, b) >= CONTENT_OVERLAP_THRESHOLD;
    }
    var stopwords = stopwordsFor(a, b);
    Set<String> wordsA = contentWords(a, stopwords);
    Set<String> wordsB = contentWords(b, stopwords);
    return measurable(wordsA, wordsB)
        && coefficient(wordsA, wordsB) >= CONTENT_WORD_OVERLAP_THRESHOLD;
  }

  /**
   * The stop words a pair of findings is measured with: the Portuguese ones too when either reads
   * as Portuguese. Each finding is told by {@link ProseLanguage} on its own text, since the review
   * language does not reach these static comparisons; a pair of English findings is measured as
   * before.
   */
  private static Set<String> stopwordsFor(ReviewResponse.Finding a, ReviewResponse.Finding b) {
    return isPortuguese(a) || isPortuguese(b)
        ? SummarySurfaceDeduplicator.PORTUGUESE_STOPWORDS
        : SummarySurfaceDeduplicator.STOPWORDS;
  }

  private static boolean isPortuguese(ReviewResponse.Finding f) {
    return ProseLanguage.of(combinedText(f)) == ProseLanguage.PORTUGUESE;
  }

  private static Set<String> contentWords(ReviewResponse.Finding f, Set<String> stopwords) {
    return SummarySurfaceDeduplicator.claim(combinedText(f), stopwords).wordSet();
  }

  private static boolean measurable(Set<String> words, Set<String> otherWords) {
    return Math.min(words.size(), otherWords.size()) >= MIN_CONTENT_TOKENS;
  }

  /** Shared words over the shorter side's count. */
  private static double coefficient(Set<String> words, Set<String> otherWords) {
    long shared = words.stream().filter(otherWords::contains).count();
    return (double) shared / Math.min(words.size(), otherWords.size());
  }

  /**
   * Title and description as the overlap reads them. The unverified note a fail-open round appends
   * to every finding it keeps (#885) is left out: it is shared verbatim, so it would read as common
   * substance between findings that have none.
   */
  private static String combinedText(ReviewResponse.Finding f) {
    var description = FindingVerificationService.withoutUnverifiedNote(f.description());
    return (f.title() == null ? "" : f.title()) + " " + (description == null ? "" : description);
  }

  /** Token-overlap similarity of normalized titles (Jaccard index), 0.0 when either is blank. */
  static double titleSimilarity(String a, String b) {
    Set<String> tokensA = tokens(a);
    Set<String> tokensB = tokens(b);
    if (tokensA.isEmpty() || tokensB.isEmpty()) {
      return 0.0;
    }
    var intersection = new HashSet<>(tokensA);
    intersection.retainAll(tokensB);
    var union = new HashSet<>(tokensA);
    union.addAll(tokensB);
    return (double) intersection.size() / union.size();
  }

  private static Set<String> tokens(String title) {
    if (title == null || title.isBlank()) {
      return Set.of();
    }
    return Arrays.stream(title.toLowerCase(Locale.ROOT).split("[^a-z0-9]+"))
        .filter(token -> !token.isEmpty())
        .collect(Collectors.toCollection(HashSet::new));
  }

  /**
   * Richest description wins; severity is the cluster's median (for an even cluster, the more
   * severe of the two central values, so a single hedged duplicate cannot downgrade a blocking
   * finding). When the richest copy carries no suggestion (for example after quote validation
   * stripped it), the suggestion of another cluster member is kept instead of being lost in the
   * merge. A copy that takes its own defect back is left out while another one stands by it: were
   * its text the longest, the screen before the verifier would drop the merged finding (#1718).
   */
  private static ReviewResponse.Finding merge(List<ReviewResponse.Finding> cluster) {
    if (cluster.size() == 1) {
      return cluster.get(0);
    }
    var standing =
        cluster.stream().filter(f -> !FindingVerificationService.retractsItself(f)).toList();
    if (!standing.isEmpty() && standing.size() < cluster.size()) {
      return merge(standing);
    }
    ReviewResponse.Finding richest =
        cluster.stream()
            .max(
                Comparator.comparingInt(
                    f -> f.description() == null ? 0 : f.description().length()))
            .orElse(cluster.get(0));
    ReviewResponse.Finding suggestionSource =
        richest.suggestionOld() != null
            ? richest
            : cluster.stream().filter(f -> f.suggestionOld() != null).findFirst().orElse(richest);
    var ranked =
        cluster.stream()
            .map(f -> RiskLevel.fromString(f.risk()))
            .sorted(Comparator.naturalOrder())
            .toList();
    // RiskLevel natural order is most-severe-first (CRITICAL..LOW); an even cluster takes the more
    // severe of the two central values (the lower index).
    int mid = ranked.size() / 2;
    RiskLevel severity = ranked.get(ranked.size() % 2 == 0 ? mid - 1 : mid);
    // Confidence natural order is most-certain-first (HIGH < MEDIUM < LOW), so min() selects the
    // highest confidence among members carrying the chosen severity.
    Confidence confidence =
        cluster.stream()
            .filter(f -> RiskLevel.fromString(f.risk()) == severity)
            .map(f -> Confidence.fromString(f.confidence()))
            .min(Comparator.naturalOrder())
            .orElse(Confidence.fromString(richest.confidence()));
    return richest.with(
        severity.name().toLowerCase(Locale.ROOT),
        confidence.name().toLowerCase(Locale.ROOT),
        richest.file(),
        richest.line(),
        richest.title(),
        richest.description(),
        suggestionSource.suggestionOld(),
        suggestionSource.suggestionNew());
  }
}
