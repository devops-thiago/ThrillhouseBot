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
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The sentence "What this PR does" opens with once a screen cut the one the summary call wrote
 * (#1626). The call writes its second sentence to follow its first ("The change set also includes
 * …", "Supporting work spans …"), so the rest of the paragraph, and the ribbon's excerpt of its
 * first sentence, opened mid-thought on round 20 after {@link CountStatements}, {@link
 * PathMentions} and the summary check each cut a lead. The cut stays; a lead that stands alone is
 * put in front of what is left, in this order:
 *
 * <ol>
 *   <li>the first sentence the previous round wrote, on the head that round reviewed, when this
 *       round's screens keep it whole ({@link #previous}) and, with the summary check on, the check
 *       judged it in the same call and did not contradict it. A sentence the check never saw is not
 *       used: it may make the very claim the check cut;
 *   <li>otherwise a lead computed from the changed files ({@link #computed}), naming the main areas
 *       the change touches and stating no count (#1323).
 * </ol>
 *
 * The ribbon reads the purpose the round stores, so it follows the same lead.
 */
final class PurposeLead {

  /** The most areas a computed lead names; the rest are "other places". */
  static final int MAX_AREAS = 3;

  /** What a computed lead opens with. */
  private static final String OPENING = "This pull request changes files under ";

  /** The lead for a change whose areas cannot be named in a sentence of their own. */
  static final String GENERIC = "This pull request changes the files listed below.";

  /** The area of a file at the top of the repository. */
  private static final String ROOT = "the repository root";

  /** Path segments of letters, digits, dots, hyphens and underscores, each ending in a slash. */
  private static final Pattern PLAIN_PATH = Pattern.compile("(?:[A-Za-z0-9._-]++/)++");

  /** A web address or an issue reference GitHub would link. */
  private static final Pattern LINKED = Pattern.compile("(?i)www\\.|\\bgh-\\d");

  /** A run of hexadecimal digits GitHub could link as a commit. */
  private static final Pattern COMMIT_LIKE =
      Pattern.compile("(?<![0-9A-Za-z])[0-9a-f]{7,40}(?![0-9A-Za-z])");

  /**
   * How a sentence telling what the change "also" does opens: it follows another and leads nothing.
   * An earlier round stored before #1626 may open with one after its own lead was cut.
   */
  private static final Pattern ALSO_OPENING =
      Pattern.compile("(?i)^\\P{L}*+(?:\\p{L}[\\p{L}'-]*+\\s++){0,3}also\\b");

  private PurposeLead() {}

  /** The screens a lead must pass: the ones this round's purpose passed, run without logging. */
  @FunctionalInterface
  interface Screens {
    ReviewResponse.Summary screen(ReviewResponse.Summary summary, PurposeCuts cuts);
  }

  /**
   * The first sentence of the previous round's purpose as {@code screens} leave it, on the head
   * that round reviewed; {@code null} when the head moved, nothing of {@code current}'s purpose is
   * left to lead, that round wrote no purpose, its first sentence tells what the change "also" does
   * ({@link #ALSO_OPENING}), a screen cut the sentence, or {@code current}, the purpose this round
   * keeps, already holds it.
   */
  static String previous(
      ReviewContextLoader.ReviewContext ctx, Screens screens, ReviewResponse.Summary current) {
    var kept = current == null ? null : current.prPurpose();
    // With nothing of the purpose left there is nothing to lead, and no statement to send.
    if (!ctx.previousRoundHeadUnchanged() || isBlank(kept)) {
      return null;
    }
    var prior = PriorOverviewCarryover.previousRoundSummary(ctx.priorAiResponses());
    var stated = prior == null ? null : CiFailureOverview.withoutCiVerdicts(prior.prPurpose());
    if (isBlank(stated)) {
      return null;
    }
    var first = OverviewScreen.sentences(stated).getFirst();
    if (ALSO_OPENING.matcher(first).find()) {
      return null;
    }
    // The sentence alone is screened: the rest of that round's summary is not this lead's.
    var screened =
        screens.screen(
            new ReviewResponse.Summary(0, 0, 0, 0, 0, null, first, List.of()), PurposeCuts.quiet());
    var lead = screened == null ? null : screened.prPurpose();
    if (isBlank(lead)) {
      return null;
    }
    return OverviewScreen.sentences(kept).contains(lead.strip()) ? null : lead.strip();
  }

  /**
   * {@code summary} with its purpose opened by {@code earlier}, or by the lead {@link #computed}
   * from {@code files} when that is {@code null}, when {@code leadCut}; {@code summary} itself when
   * the lead stands or nothing of the purpose is left.
   */
  static ReviewResponse.Summary opened(
      ReviewResponse.Summary summary,
      boolean leadCut,
      String earlier,
      List<GitHubPullRequestClient.FileDiff> files) {
    if (!leadCut || summary == null || isBlank(summary.prPurpose())) {
      return summary;
    }
    var lead = earlier != null ? earlier : computed(files);
    return withPurpose(summary, lead + " " + summary.prPurpose().strip());
  }

  /**
   * A lead naming the main areas {@code files} change: the directories under the one they all
   * share, the most files first, at most {@link #MAX_AREAS}. A directory's name is the pull
   * request's own, so only one that reads as a plain name ({@link #plain}) is named; the rest are
   * "other places". It states no count: when no area can be named, or the names would make it read
   * as a count ({@link CountStatements}), it is {@link #GENERIC}.
   */
  static String computed(List<GitHubPullRequestClient.FileDiff> files) {
    var paths =
        files.stream()
            .map(GitHubPullRequestClient.FileDiff::filename)
            .filter(path -> !isBlank(path))
            .toList();
    if (paths.isEmpty()) {
      return GENERIC;
    }
    var shared = sharedDirectory(paths);
    var counts = new LinkedHashMap<String, Integer>();
    for (var path : paths) {
      var rest = path.substring(shared.length());
      var slash = rest.indexOf('/');
      var area = slash < 0 ? shared : shared + rest.substring(0, slash + 1);
      counts.merge(area.isEmpty() ? ROOT : area, 1, Integer::sum);
    }
    // A stable sort, so areas with as many files keep the order the pull request lists them in.
    var areas =
        counts.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
            .map(Map.Entry::getKey)
            .toList();
    var named =
        new ArrayList<>(areas.stream().filter(PurposeLead::plain).limit(MAX_AREAS).toList());
    if (named.isEmpty()) {
      return GENERIC;
    }
    if (named.size() < areas.size()) {
      named.add("other places");
    }
    var list =
        named.size() == 1
            ? named.getFirst()
            : String.join(", ", named.subList(0, named.size() - 1)) + " and " + named.getLast();
    var lead = OPENING + list + ".";
    return CountStatements.statesCount(lead) ? GENERIC : lead;
  }

  /**
   * Whether an area reads as a plain name wherever GitHub renders it: the repository root, or path
   * segments of letters, digits, dots, hyphens and underscores that hold no web address ({@code
   * www.}), no issue reference ({@code GH-1}) and no run that could be a commit id.
   */
  private static boolean plain(String area) {
    return area.equals(ROOT)
        || (PLAIN_PATH.matcher(area).matches()
            && !LINKED.matcher(area).find()
            && !COMMIT_LIKE.matcher(area).find());
  }

  /** The directory, ending in a slash, that holds every one of {@code paths}; "" for none. */
  private static String sharedDirectory(List<String> paths) {
    var first = paths.getFirst();
    var end = first.lastIndexOf('/') + 1;
    for (var path : paths) {
      while (end > 0 && !path.startsWith(first.substring(0, end))) {
        end = first.lastIndexOf('/', end - 2) + 1;
      }
    }
    return first.substring(0, end);
  }

  private static ReviewResponse.Summary withPurpose(
      ReviewResponse.Summary summary, String purpose) {
    return new ReviewResponse.Summary(
        summary.totalFindings(),
        summary.critical(),
        summary.high(),
        summary.medium(),
        summary.low(),
        summary.overallAssessment(),
        purpose,
        summary.descriptionGaps(),
        summary.suggestedLabels(),
        summary.fileSummaries(),
        summary.walkthroughDiagram(),
        summary.addressedGaps());
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }
}
