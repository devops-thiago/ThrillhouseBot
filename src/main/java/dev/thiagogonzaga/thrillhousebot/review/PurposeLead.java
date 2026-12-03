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
 * PathMentions} and the summary check each cut a lead. The cut stays, and a lead computed from the
 * changed files ({@link #computed}) is put in front of what is left: it names the main areas the
 * change touches and states no count (#1323). A sentence an earlier round wrote is never reused:
 * this round's screens and check did not see it, and it may make the very claim that was cut. The
 * ribbon reads the purpose the round stores, so it follows the same lead.
 */
final class PurposeLead {

  /** The most areas a computed lead names; the rest are "other places". */
  static final int MAX_AREAS = 3;

  /** The longest area a computed lead names, slashes included; a longer one is "other places". */
  static final int MAX_AREA_CHARS = 80;

  /** What a computed lead opens with. */
  private static final String OPENING = "This pull request changes files under ";

  /** The lead for a change whose areas cannot be named in a sentence of their own. */
  static final String GENERIC = "This pull request changes the files listed below.";

  /** The area of a file at the top of the repository. */
  private static final String ROOT = "the repository root";

  /**
   * Path segments of letters, digits, dots, hyphens and underscores, each ending in a slash; a
   * segment neither starts nor ends with an underscore, which GitHub could read as emphasis.
   */
  private static final Pattern PLAIN_PATH = Pattern.compile("(?:(?!_)[A-Za-z0-9._-]++(?<!_)/)++");

  /** A web address or an issue reference GitHub would link. */
  private static final Pattern LINKED = Pattern.compile("(?i)www\\.|\\bgh-\\d");

  /** A run of hexadecimal digits GitHub could link as a commit. */
  private static final Pattern COMMIT_LIKE =
      Pattern.compile("(?<![0-9A-Za-z])[0-9a-f]{7,40}(?![0-9A-Za-z])");

  /**
   * The first place a purpose sentence can end under any reading of one: a full stop, question or
   * exclamation mark (and a closing quote or bracket) before a blank, or a line break.
   */
  private static final Pattern FIRST_BREAK = Pattern.compile("[.!?][\"'”’)\\]]?\\s|\\R");

  private PurposeLead() {}

  /**
   * Whether {@code after}, the summary check's answer to {@code before}, lost the purpose's first
   * sentence. The check only takes whole sentences out and keeps the rest as written, so the lead
   * stands when {@code after}'s purpose still opens with the text up to the first place a sentence
   * of {@code before}'s can end; nothing of the purpose left is no lead to replace.
   */
  static boolean cutLead(ReviewResponse.Summary before, ReviewResponse.Summary after) {
    if (before == after || before == null || after == null) {
      return false;
    }
    var was = before.prPurpose();
    var is = after.prPurpose();
    if (isBlank(was) || isBlank(is)) {
      return false;
    }
    var stripped = was.strip();
    var end = FIRST_BREAK.matcher(stripped);
    var opening = stripped.substring(0, end.find() ? end.start() : stripped.length());
    return !opening.isEmpty() && !is.strip().startsWith(opening);
  }

  /**
   * {@code summary} with its purpose opened by the lead {@link #computed} from {@code files} when
   * {@code leadCut}; {@code summary} itself when the lead stands or nothing of the purpose is left.
   */
  static ReviewResponse.Summary opened(
      ReviewResponse.Summary summary,
      boolean leadCut,
      List<GitHubPullRequestClient.FileDiff> files) {
    if (!leadCut || summary == null || isBlank(summary.prPurpose())) {
      return summary;
    }
    return withPurpose(summary, computed(files) + " " + summary.prPurpose().strip());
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
   * Whether an area reads as a plain name wherever GitHub renders it: the repository root, or at
   * most {@link #MAX_AREA_CHARS} characters of path segments ({@link #PLAIN_PATH}) that hold no web
   * address ({@code www.}), no issue reference ({@code GH-1}) and no run that could be a commit id.
   */
  private static boolean plain(String area) {
    return area.equals(ROOT)
        || (area.length() <= MAX_AREA_CHARS
            && PLAIN_PATH.matcher(area).matches()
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
