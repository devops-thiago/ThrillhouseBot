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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The summary overview's sentence on each failing CI check, computed rather than written by the
 * summary call (#1075).
 *
 * <p>The call was asked to say, for each failing check, which finding explains it or that none
 * does, and it wrote "CI on this commit fails the check 'test' (failing test 'returns exactly
 * `slots` applications…'), which no finding among the three verified above explains" over a summary
 * whose Key Findings listed the finding that names that test. The call sees only this round's
 * findings, and an explaining finding still open from an earlier round is not among them. So the
 * overview's sentences of that kind are removed, and one sentence per failing check is added from
 * {@link CiFailureCitations#overviewSentences}, over every finding the summary lists. It runs when
 * the summary is rendered, so a carried overview loses a stale sentence too: the call's, and a
 * computed one, which need not speak of a finding at all (#1091). The computed sentences are handed
 * to the summary beside the call's purpose, not inside it ({@link Overview}).
 */
final class CiFailureOverview {

  /**
   * A sentence tying a CI failure to the findings: it speaks of a finding explaining something, of
   * CI, a check, a job or a test, and of a failure. A sentence on what the change does lacks one of
   * them: "Adds a bounds check and explains the finding that flagged the wrap" names no failure.
   */
  private static final Pattern EXPLAINS =
      Pattern.compile("\\bexplain(?:s|ed|ing)?\\b", Pattern.CASE_INSENSITIVE);

  private static final Pattern FINDING =
      Pattern.compile("\\bfindings?\\b", Pattern.CASE_INSENSITIVE);

  private static final Pattern CI_RUN =
      Pattern.compile("\\b(?:CI|checks?|jobs?|tests?)\\b", Pattern.CASE_INSENSITIVE);

  private static final Pattern FAILURE =
      Pattern.compile("\\bfail(?:s|ed|ing|ures?)?\\b", Pattern.CASE_INSENSITIVE);

  private CiFailureOverview() {}

  /**
   * What the summary renders of the overview: the call's {@code summary} without its own sentences
   * on CI, and the computed sentences apart. The two are never joined before they are posted: the
   * purpose is prose a model wrote and is escaped as prose, while the sentences are the bot's own
   * text with each name already written as a name, so escaping them again would break those.
   *
   * @param summary the call's summary, {@code null} when it wrote none
   * @param ciSentences the sentences on the failing checks, empty when the call wrote no purpose
   */
  record Overview(ReviewResponse.Summary summary, String ciSentences) {}

  /**
   * {@code summary} with the call's own sentences on whether a finding explains a CI failure
   * removed from its assessment and purpose, and the computed sentences beside it when the call
   * wrote a purpose, even one that held only its own CI verdict. The summary is the same instance
   * when nothing was removed; {@code null} stays {@code null}.
   *
   * @param open the findings the summary lists: this round's, then the earlier rounds' still open
   */
  static Overview apply(
      ReviewResponse.Summary summary, CiFailureCitations citations, List<Finding> open) {
    if (summary == null) {
      return new Overview(null, "");
    }
    var wrote = summary.prPurpose() != null && !summary.prPurpose().isBlank();
    return new Overview(withoutCiVerdicts(summary), wrote ? citations.overviewSentences(open) : "");
  }

  private static ReviewResponse.Summary withoutCiVerdicts(ReviewResponse.Summary summary) {
    var assessment = withoutCiVerdicts(summary.overallAssessment());
    var purpose = withoutCiVerdicts(summary.prPurpose());
    if (Objects.equals(assessment, summary.overallAssessment())
        && Objects.equals(purpose, summary.prPurpose())) {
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

  /**
   * {@code text} without its sentences on whether a finding explains a CI failure, and without the
   * computed sentences on the failing checks.
   */
  static String withoutCiVerdicts(String text) {
    if (text == null
        || (!EXPLAINS.matcher(text).find()
            && !text.contains(CiFailureCitations.SENTENCE_OPENING))) {
      return text;
    }
    var sentences = OverviewScreen.sentences(text);
    var kept = sentences.stream().filter(s -> !isCiVerdict(s)).toList();
    return kept.size() == sentences.size() ? text : String.join(" ", kept);
  }

  private static boolean isCiVerdict(String sentence) {
    return sentence.startsWith(CiFailureCitations.SENTENCE_OPENING)
        || (EXPLAINS.matcher(sentence).find()
            && FINDING.matcher(sentence).find()
            && CI_RUN.matcher(sentence).find()
            && FAILURE.matcher(sentence).find());
  }
}
