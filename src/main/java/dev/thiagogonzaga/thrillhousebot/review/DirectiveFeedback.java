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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/**
 * What {@code resolved} or {@code declined} directives in a comment name among the open findings on
 * record (#1463), so its acknowledgement says which ones matched under each verb instead of leaving
 * a mistyped title to be found out from a review that changes nothing. It reads the stored rows and
 * applies the review's own per-directive naming rule; the review still decides.
 */
final class DirectiveFeedback {

  /** Findings listed per group before the rest become a count. */
  static final int MAX_LISTED = 20;

  private DirectiveFeedback() {}

  /**
   * The acknowledgement for {@code body}, or empty when no open finding is on record, so nothing
   * can be said about what the comment names.
   */
  static Optional<String> ack(
      String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    List<FindingLedger.Subject> open =
        rows.stream()
            .filter(row -> FindingLedger.OPEN.equals(row.status().value()))
            .map(FindingLedger.Row::subject)
            .filter(s -> s.file() != null && s.title() != null && !s.title().isBlank())
            .toList();
    if (open.isEmpty()) {
      return Optional.empty();
    }
    // Two findings on record posted as one name, open or not, are named by neither, as the review
    // reads it over every stored round.
    var shared =
        FollowUpAnalyzer.sharedPostedLocators(
            rows.stream()
                .map(FindingLedger.Row::subject)
                .filter(s -> s.file() != null)
                .map(DirectiveFeedback::locatorOf));
    open = open.stream().filter(s -> !shared.contains(locatorOf(s).posted())).toList();
    var directives = FollowUpAnalyzer.ConversationDirectives.of(body, botIdentity);
    var cleared =
        open.stream().filter(s -> directives.clears(s.file(), s.line(), s.title())).toList();
    var declined =
        open.stream().filter(s -> directives.declines(s.file(), s.line(), s.title())).toList();
    var matchedLocators = new HashSet<String>();
    cleared.forEach(s -> matchedLocators.add(locator(s)));
    declined.forEach(s -> matchedLocators.add(locator(s)));
    var locatorOnly =
        open.stream()
            .filter(s -> !matchedLocators.contains(locator(s)))
            .filter(s -> directives.namesPathAndLine(s.file(), s.line(), s.title()))
            .toList();
    var ack = new StringBuilder();
    if (cleared.isEmpty() && declined.isEmpty()) {
      ack.append(
          OutdatedOutputHider.NO_OPEN_FINDING_OPENING + " by both its `path:line` and title.");
    } else {
      if (!cleared.isEmpty()) {
        ack.append(
            OutdatedOutputHider.NEXT_REVIEW_OPENING
                + "close these, named by `path:line` and title:");
        list(ack, cleared);
      }
      if (!declined.isEmpty()) {
        if (!cleared.isEmpty()) {
          ack.append("\n\n");
        }
        ack.append(
            OutdatedOutputHider.NEXT_REVIEW_OPENING
                + "record these as declined, checking each reason against the reviewed code:");
        list(ack, declined);
      }
    }
    if (!locatorOnly.isEmpty()) {
      ack.append("\n\nNamed by `path:line` but not by title, so not matched. The title on record:");
      list(ack, locatorOnly);
    } else if (cleared.isEmpty() && declined.isEmpty()) {
      ack.append(" Copy both from the summary comment.");
    }
    return Optional.of(ack.append("\n\nAnything not matched stays open.").toString());
  }

  private static FollowUpAnalyzer.Locator locatorOf(FindingLedger.Subject subject) {
    return FollowUpAnalyzer.Locator.of(subject.file(), subject.line());
  }

  private static String locator(FindingLedger.Subject subject) {
    return subject.file() + ":" + subject.line();
  }

  private static void list(StringBuilder ack, List<FindingLedger.Subject> subjects) {
    ack.append('\n');
    subjects.stream()
        .limit(MAX_LISTED)
        .forEach(
            s ->
                ack.append("\n- ")
                    .append(MarkdownSafe.codeSpan(s.file() + ":" + s.line()))
                    .append(" — ")
                    .append(MarkdownSafe.inline(s.title())));
    if (subjects.size() > MAX_LISTED) {
      ack.append("\n- and ").append(subjects.size() - MAX_LISTED).append(" more");
    }
  }
}
