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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Which entries of the summary's findings manifest have an inline thread (#1433): what a round
 * expects to open before its review posts, and what the review did open. {@link ReviewPublisher}
 * writes the manifest line from the first and corrects it from the second.
 */
final class ManifestThreads {

  private ManifestThreads() {}

  /**
   * What a round knows of a finding's inline thread. {@link #UNKNOWN} is the answer for a finding
   * carried from an earlier round whose thread was looked for among inline comments that were not
   * all read and was not found there ({@link InlineComments}). It is never said to be {@link
   * #ABSENT}: no surface states that such a finding has no thread. The comment that clears an item
   * with no thread is still given for it, since that sentence is conditional and nothing else on
   * the pull request would say it; every surface asks only whether the thread is {@link #PRESENT}.
   */
  enum Presence {
    PRESENT,
    ABSENT,
    UNKNOWN;

    static Presence of(boolean thread) {
      return thread ? PRESENT : ABSENT;
    }
  }

  /**
   * {@link #openFindings}, computed when asked. Static so the supplier holds only what it reads,
   * not the caller and everything it references.
   */
  static Supplier<OpenFindings> openFindingsWhenAsked(
      ReviewResult result,
      PostedThreads posted,
      BlockingStrictness strictness,
      Function<Finding, Presence> carriedThread) {
    return () -> openFindings(result, posted, strictness, carriedThread);
  }

  /**
   * The open set the summary comment's manifest lists for {@code result} (#1433), over the same
   * scrubbed findings, so its keys match the comment's. {@code posted} is what {@link
   * ReviewPublisher#postReview} returned for the round, so {@code thread} says which threads the
   * review opened, and {@code carriedThread} says it of an entry carried from an earlier round
   * ({@link #onThePullRequest}). A finding raised again is graded as {@code strictness} shows it.
   */
  static OpenFindings openFindings(
      ReviewResult result,
      PostedThreads posted,
      BlockingStrictness strictness,
      Function<Finding, Presence> carriedThread) {
    var scrubbed = PromptLabelScrubber.scrub(result);
    return FindingsManifest.collect(
        PrSummaryGenerator.currentState(scrubbed, strictness),
        posted(scrubbed, posted, carriedThread));
  }

  /**
   * Whether a finding carried from an earlier round has its thread on the pull request: the bot's
   * own root comment for it is among {@code inlineComments} ({@link
   * FollowUpAnalyzer#openFindingThread}). A thread that is found is {@link Presence#PRESENT}; one
   * that is not found is {@link Presence#ABSENT} only when the read is known to be complete, and
   * {@link Presence#UNKNOWN} when it failed or stopped at its limit. This is the one answer the
   * manifest, the summary's sentence on clearing an item with no thread, the check-run summary and
   * the review body's open list ({@link OpenFindingNames#threadReference}) give for such a finding.
   * Its grade does not tell: a critical, high or confident finding is rated for a thread ({@link
   * Finding#postsInline}), and has none when it was past the comment cap or GitHub refused it. Ask
   * with the finding as it is posted (after {@link PromptLabelScrubber}), since a thread's marker
   * is written from that text.
   */
  static Function<Finding, Presence> onThePullRequest(
      InlineComments inlineComments, BotIdentity botIdentity) {
    return finding -> {
      var found =
          FollowUpAnalyzer.openFindingThread(finding, inlineComments.comments(), botIdentity);
      if (found.isPresent()) {
        return Presence.PRESENT;
      }
      return inlineComments.complete() ? Presence.ABSENT : Presence.UNKNOWN;
    };
  }

  /**
   * The round's findings whose thread reached the pull request, by {@link #manifestKey}: what
   * {@link ReviewPublisher#postReview} opened, as opposed to what {@link #announced} said before it
   * ran.
   */
  record PostedThreads(Set<String> keys) {

    /** A round that opened no thread. */
    static final PostedThreads NONE = new PostedThreads(Set.of());

    PostedThreads {
      keys = Set.copyOf(keys);
    }

    static PostedThreads of(List<Finding> threaded) {
      return new PostedThreads(
          threaded.stream().map(ManifestThreads::manifestKey).collect(Collectors.toSet()));
    }
  }

  /**
   * Which manifest entries {@link ReviewPublisher#postReview} is set to open an inline thread for
   * (#1433): of the round's own findings, in the order they are posted, those that post inline on a
   * changed file ({@link DiffLineResolver#isChangedFile}), up to {@code maxReviewComments}, the
   * same rules the publisher's inline posting applies. Entries are matched by {@link
   * SuggestionFormatter#findingKey}, so a re-raised finding the summary lists at an earlier
   * severity still matches. An entry carried from an earlier round, which this round does not post,
   * has a thread when {@code carriedThread} finds it ({@link #onThePullRequest}). The summary is
   * written before the review, so this is what the round expects: it cannot know which posts GitHub
   * will refuse, nor that a refusal frees a cap slot for a finding it put past the cap. The
   * publisher rewrites the line from {@link #posted} once the review has posted and the two
   * disagree. {@code lineResolver} is the round's diff and is never {@code null}: every summary and
   * review is published for a round that has one.
   */
  static Function<Finding, Presence> announced(
      ReviewResult round,
      DiffLineResolver lineResolver,
      IntSupplier maxReviewComments,
      Function<Finding, Presence> carriedThread) {
    return roundRule(
        round, setToPost(round.findings(), lineResolver, maxReviewComments), carriedThread);
  }

  /**
   * The keys of the round's findings the publisher is set to open a thread for: in posting order,
   * those rated for a thread on a file the pull request changes, up to the comment cap. The one
   * decision the manifest, the verdict's replacement of a double-check item and the delta's "now
   * posted as threads" line all read.
   */
  static Set<String> setToPost(
      List<Finding> round, DiffLineResolver lineResolver, IntSupplier maxReviewComments) {
    var candidates =
        round.stream()
            .filter(finding -> finding.postsInline() && lineResolver.isChangedFile(finding.file()))
            .toList();
    if (candidates.isEmpty()) {
      return new HashSet<>();
    }
    // The cap is read only when a finding could take a thread.
    return candidates.stream()
        .limit(Math.max(0, maxReviewComments.getAsInt()))
        .map(ManifestThreads::manifestKey)
        .collect(Collectors.toCollection(HashSet::new));
  }

  /**
   * {@link #announced} after the review posted: a finding of the round has a thread when one landed
   * for it. A carried entry is still asked of {@code carriedThread}.
   */
  static Function<Finding, Presence> posted(
      ReviewResult round, PostedThreads opened, Function<Finding, Presence> carriedThread) {
    return roundRule(round, opened.keys(), carriedThread);
  }

  private static Function<Finding, Presence> roundRule(
      ReviewResult round, Set<String> threadKeys, Function<Finding, Presence> carriedThread) {
    var roundKeys =
        round.findings().stream().map(ManifestThreads::manifestKey).collect(Collectors.toSet());
    return finding -> {
      var key = manifestKey(finding);
      return roundKeys.contains(key)
          ? Presence.of(threadKeys.contains(key))
          : carriedThread.apply(finding);
    };
  }

  static String manifestKey(Finding finding) {
    return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
  }
}
