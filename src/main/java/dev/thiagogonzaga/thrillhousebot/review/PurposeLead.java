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
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryStatements;
import io.quarkus.logging.Log;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BinaryOperator;
import java.util.function.UnaryOperator;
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
 * ribbon reads the purpose the round stores, so it follows the same lead. When the summary check,
 * {@link UnconfirmedClaims} or {@link PurposeConformity} cut the whole purpose the lead is the
 * whole paragraph ({@link #standingAlone}, #1704, #1844). The first two run before the round is
 * stored, so the stored purpose is that lead and the ribbon reads it as any purpose of one
 * sentence; the conformity screen runs when the summary is rendered, and the ribbon then quotes
 * nothing.
 */
final class PurposeLead {

  /** The most areas a computed lead names; the rest are "other places". */
  static final int MAX_AREAS = 3;

  /** The longest area a computed lead names, slashes included; a longer one is "other places". */
  static final int MAX_AREA_CHARS = 80;

  /** What a computed lead opens with. */
  private static final String OPENING = "This pull request changes files under ";

  /**
   * The lead for a change whose areas cannot be named in a sentence of their own. It points at no
   * file list, which the summary can leave out.
   */
  static final String GENERIC = "This pull request changes files in the repository.";

  /** Who cut a lead, when a screen did. */
  private static final String BY_A_SCREEN = "a screen";

  private static final String BY_THE_CHECK = "the summary check";

  /** The area of a file at the top of the repository. */
  private static final String ROOT = "the repository root";

  /**
   * Path segments, each ending in a slash, of letters and digits joined by dots and hyphens, or by
   * single underscores; a segment may open with one dot ({@code .github}). An underscore stands
   * only between two letters or digits, where GitHub never reads it as emphasis.
   */
  private static final Pattern PLAIN_PATH =
      Pattern.compile("(?:\\.?+[A-Za-z0-9]++(?:(?:[.-]++|_)[A-Za-z0-9]++)*+/)++");

  /** A web address or an issue reference GitHub would link. */
  private static final Pattern LINKED = Pattern.compile("(?i)www\\.|\\bgh-\\d");

  /** A run of hexadecimal digits, in either case, GitHub could link as a commit. */
  private static final Pattern COMMIT_LIKE =
      Pattern.compile("(?<![0-9A-Za-z])[0-9a-fA-F]{7,40}(?![0-9A-Za-z])");

  /**
   * A line Markdown reads as the start of a block only at a line's start: a fence, a list item, a
   * heading, a quote or a table row.
   */
  private static final Pattern BLOCK_START =
      Pattern.compile("(?:```|~~~|[-*+] |\\d{1,9}[.)] |#{1,6} |>|\\|)");

  private PurposeLead() {}

  /**
   * The summary call's {@code answer} screened ({@link OverviewScreen}, {@link PathMentions},
   * {@link InventedArtifacts}, {@link UnconfirmedClaims}), checked by {@code check}, opened by a
   * lead computed from the changed files when a screen or the check cut its first sentence, or made
   * of that lead alone when the check cut every sentence the screens left (#1704), and handed to
   * {@code finish} with what the screens left (#1626). Each purpose cut is logged by its screen,
   * and a replaced lead here.
   *
   * @param session the review's ledger key, for the log
   * @param known the text that may name settings and keys ({@link OverviewScreen})
   * @param check the summary check, or the identity when it is off
   * @param finish what comes after: given the screened summary and the opened one
   */
  static ReviewResponse.Summary screenedAndOpened(
      long session,
      ReviewResponse.Summary answer,
      ReviewContextLoader.ReviewContext ctx,
      String known,
      PathMentions mentions,
      UnaryOperator<ReviewResponse.Summary> check,
      BinaryOperator<ReviewResponse.Summary> finish) {
    var cuts = PurposeCuts.logged();
    var files = ctx.files();
    var screened =
        UnconfirmedClaims.screen(
            InventedArtifacts.screen(
                mentions.screen(
                    OverviewScreen.screen(answer, files, known, cuts, ctx.reviewLanguage()), cuts),
                files,
                cuts),
            cuts,
            ctx.reviewLanguage());
    var checked = check.apply(screened);
    var cutByCheck = cutLead(screened, checked);
    if (cuts.emptied()) {
      return finish.apply(screened, replaced(session, checked, BY_A_SCREEN, files));
    }
    if (cutByCheck && isBlank(checked.prPurpose())) {
      var cutBy = cuts.leadCut() ? BY_A_SCREEN + " and " + BY_THE_CHECK : BY_THE_CHECK;
      return finish.apply(screened, replaced(session, checked, cutBy, files));
    }
    String cutBy = null;
    if (cuts.leadCut()) {
      cutBy = BY_A_SCREEN;
    } else if (cutByCheck) {
      cutBy = BY_THE_CHECK;
    }
    return finish.apply(screened, openedAfter(session, checked, cutBy, files));
  }

  /**
   * {@code checked}, of whose purpose nothing is left, with the lead that takes its place (#1704);
   * logged with {@code cutBy}, what cut the purpose. With no changed file there is no lead, and the
   * purpose stays empty.
   */
  private static ReviewResponse.Summary replaced(
      long session,
      ReviewResponse.Summary checked,
      String cutBy,
      List<GitHubPullRequestClient.FileDiff> files) {
    var lead = standingAlone(pathsOf(files));
    if (lead.isEmpty()) {
      return checked;
    }
    Log.infof(
        "Summary for session %d lost its whole purpose to %s; the paragraph is a lead computed from"
            + " the changed files",
        session, cutBy);
    return withPurpose(checked, lead);
  }

  /**
   * A salvaged summary with its counts and sizes cut ({@link CountStatements}, #1323), and what its
   * purpose says of unconfirmed claims ({@link UnconfirmedClaims}, #1703), opened by a lead
   * computed from {@code files} when a cut took its first sentence (#1626), or made of that lead
   * alone when nothing but unconfirmed claims was in it. Read in the review's {@code language}.
   */
  static ReviewResponse.Summary salvagedAndOpened(
      long session,
      ReviewResponse.Summary salvaged,
      List<GitHubPullRequestClient.FileDiff> files,
      String language) {
    var cuts = PurposeCuts.logged();
    var screened =
        UnconfirmedClaims.screen(CountStatements.screen(salvaged, cuts, language), cuts, language);
    return cuts.emptied()
        ? replaced(session, screened, BY_A_SCREEN, files)
        : openedAfter(session, screened, cuts.leadCut() ? BY_A_SCREEN : null, files);
  }

  /** {@code summary} {@link #opened} when {@code cutBy}, which cut its lead, is set; logged. */
  private static ReviewResponse.Summary openedAfter(
      long session,
      ReviewResponse.Summary summary,
      String cutBy,
      List<GitHubPullRequestClient.FileDiff> files) {
    var opened = opened(summary, cutBy != null, files);
    if (opened != summary) {
      Log.infof(
          "Summary for session %d lost its purpose's first sentence to %s; the paragraph opens"
              + " with a lead computed from the changed files",
          session, cutBy);
    }
    return opened;
  }

  /**
   * Whether {@code after}, the summary check's answer to {@code before}, lost the purpose's first
   * sentence: the two purposes open with different sentences, each read as the check reads it
   * ({@link SummaryStatements#firstSentence}). The check only takes whole sentences out and keeps
   * the rest and the breaks between them as written, so a kept lead reads the same. A purpose the
   * check left nothing of lost its first sentence too (#1704).
   */
  static boolean cutLead(ReviewResponse.Summary before, ReviewResponse.Summary after) {
    if (before == after || before == null || after == null) {
      return false;
    }
    var was = before.prPurpose();
    var is = after.prPurpose();
    if (isBlank(was)) {
      return false;
    }
    return !Objects.equals(
        SummaryStatements.firstSentence(was), SummaryStatements.firstSentence(is));
  }

  /**
   * {@code summary} with its purpose opened by the lead {@link #computed} from {@code files} when
   * {@code leadCut}; {@code summary} itself when the lead stands or nothing of the purpose is left.
   * The lead is a paragraph of its own when what is left opens with a block ({@link #BLOCK_START}).
   */
  static ReviewResponse.Summary opened(
      ReviewResponse.Summary summary,
      boolean leadCut,
      List<GitHubPullRequestClient.FileDiff> files) {
    if (!leadCut || summary == null || isBlank(summary.prPurpose())) {
      return summary;
    }
    return withLead(summary, computed(files));
  }

  /**
   * {@link #opened(ReviewResponse.Summary, boolean, List)} for a caller that holds the changed
   * files' paths rather than their diffs: {@link PrSummaryGenerator} renders the summary from its
   * own {@link PrSummaryGenerator.ChangedFile} list, and screens the purpose it renders (#1629).
   */
  static ReviewResponse.Summary openedFromPaths(
      ReviewResponse.Summary summary, boolean leadCut, List<String> paths) {
    if (!leadCut || summary == null || isBlank(summary.prPurpose())) {
      return summary;
    }
    return withLead(summary, computedFromPaths(paths));
  }

  /**
   * The lead that takes the place of a purpose the summary check (#1704), {@link UnconfirmedClaims}
   * (#1703) or {@link PurposeConformity} (#1844) cut whole, or "" when {@code paths} names no file:
   * there is then no change for it to describe.
   */
  static String standingAlone(List<String> paths) {
    return paths.stream().allMatch(PurposeLead::isBlank) ? "" : computedFromPaths(paths);
  }

  /** {@code summary} with its purpose opened by {@code lead}; what is left of it as it stands. */
  private static ReviewResponse.Summary withLead(ReviewResponse.Summary summary, String lead) {
    var rest = summary.prPurpose().strip();
    // A block that opened the paragraph must still open a line, or it renders as text.
    var gap = BLOCK_START.matcher(rest).lookingAt() ? "\n\n" : " ";
    return withPurpose(summary, lead + gap + rest);
  }

  /**
   * A lead naming the main areas {@code files} change: the directories under the one they all
   * share, the most files first, at most {@link #MAX_AREAS}. A directory's name is the pull
   * request's own, so only one that reads as a plain name ({@link #plain}) is named; the rest are
   * "other places". It states no count: when no area can be named, or the names would make it read
   * as a count ({@link CountStatements}), it is {@link #GENERIC}.
   */
  static String computed(List<GitHubPullRequestClient.FileDiff> files) {
    return computedFromPaths(pathsOf(files));
  }

  private static List<String> pathsOf(List<GitHubPullRequestClient.FileDiff> files) {
    return files.stream().map(GitHubPullRequestClient.FileDiff::filename).toList();
  }

  /** {@link #computed(List)} for the changed files' paths alone; a blank one is not a path. */
  private static String computedFromPaths(List<String> files) {
    var paths = files.stream().filter(path -> !isBlank(path)).toList();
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

  /** {@code summary} with {@code purpose} as its purpose paragraph; everything else as it was. */
  static ReviewResponse.Summary withPurpose(ReviewResponse.Summary summary, String purpose) {
    return summary.toBuilder().prPurpose(purpose).build();
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }
}
