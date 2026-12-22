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
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * What {@code resolved} or {@code declined} directives in a comment name among the findings on
 * record (#1463, #1760), so its acknowledgement says which open ones matched under each verb, which
 * open ones were named by locator alone, and which named findings are no longer open on record,
 * instead of leaving a mistyped title or a closed finding to be found out from a review that
 * changes nothing. It reads the stored rows and applies the review's own per-directive naming rule;
 * the review still decides.
 */
final class DirectiveFeedback {

  /** Findings listed per group before the rest become a count. */
  static final int MAX_LISTED = 20;

  private DirectiveFeedback() {}

  /**
   * The acknowledgement for {@code body}, or empty when no open finding is on record and the
   * comment names no stored non-open finding either, so nothing can be said about what it names.
   */
  static Optional<String> ack(
      String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    List<FindingLedger.Subject> open =
        rows.stream()
            .filter(row -> FindingLedger.OPEN.equals(row.status().value()))
            .map(FindingLedger.Row::subject)
            .filter(DirectiveFeedback::isNameable)
            .toList();
    List<FindingLedger.Row> closed =
        rows.stream().filter(DirectiveFeedback::isNameableClosed).toList();
    if (open.isEmpty() && closed.isEmpty()) {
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
    var directives = FollowUpAnalyzer.ConversationDirectives.of(body, botIdentity);
    var eligibleOpen = open.stream().filter(s -> !shared.contains(locatorOf(s).posted())).toList();
    var cleared =
        eligibleOpen.stream()
            .filter(s -> directives.clears(s.file(), s.line(), s.title()))
            .toList();
    var declined =
        eligibleOpen.stream()
            .filter(s -> directives.declines(s.file(), s.line(), s.title()))
            .toList();
    var clearedTitles = matchedTitlesByLocator(cleared);
    var declinedTitles = matchedTitlesByLocator(declined);
    var eligibleClosed =
        closed.stream().filter(row -> !shared.contains(locatorOf(row.subject()).posted())).toList();
    var notOpenCleared =
        eligibleClosed.stream()
            .filter(
                row ->
                    directives.clears(
                        row.subject().file(), row.subject().line(), row.subject().title()))
            .filter(row -> !shadowedByOpenMatch(row.subject(), clearedTitles))
            .toList();
    var notOpenDeclined =
        eligibleClosed.stream()
            .filter(
                row ->
                    directives.declines(
                        row.subject().file(), row.subject().line(), row.subject().title()))
            .filter(row -> !shadowedByOpenMatch(row.subject(), declinedTitles))
            .toList();
    boolean hasNotOpen = !notOpenCleared.isEmpty() || !notOpenDeclined.isEmpty();
    if (open.isEmpty()) {
      if (!hasNotOpen) {
        return Optional.empty();
      }
      var ack = new StringBuilder();
      appendNotOpen(ack, notOpenCleared, notOpenDeclined);
      return Optional.of(ack.toString());
    }
    var matchedLocators = new HashSet<>(clearedTitles.keySet());
    matchedLocators.addAll(declinedTitles.keySet());
    var locatorOnly =
        eligibleOpen.stream()
            .filter(s -> !matchedLocators.contains(locator(s)))
            .filter(s -> directives.namesPathAndLine(s.file(), s.line(), s.title()))
            .toList();
    var ack = new StringBuilder();
    appendOpenOutcome(ack, cleared, declined, locatorOnly, hasNotOpen);
    appendNotOpen(ack, notOpenCleared, notOpenDeclined);
    return Optional.of(ack.append("\n\nAnything not matched stays open.").toString());
  }

  private static void appendOpenOutcome(
      StringBuilder ack,
      List<FindingLedger.Subject> cleared,
      List<FindingLedger.Subject> declined,
      List<FindingLedger.Subject> locatorOnly,
      boolean hasNotOpen) {
    if (cleared.isEmpty() && declined.isEmpty()) {
      ack.append(
          OutdatedOutputHider.NO_OPEN_FINDING_OPENING + " by both its `path:line` and title.");
    } else {
      if (!cleared.isEmpty()) {
        appendSection(
            ack,
            OutdatedOutputHider.NEXT_REVIEW_OPENING
                + "close these, named by `path:line` and title:");
        list(ack, cleared);
      }
      if (!declined.isEmpty()) {
        appendSection(
            ack,
            OutdatedOutputHider.NEXT_REVIEW_OPENING
                + "record these as declined, checking each reason against the reviewed code:");
        list(ack, declined);
      }
    }
    if (!locatorOnly.isEmpty()) {
      appendSection(
          ack, "Named by `path:line` but not by title, so not matched. The title on record:");
      list(ack, locatorOnly);
    } else if (cleared.isEmpty() && declined.isEmpty() && !hasNotOpen) {
      ack.append(" Copy both from the summary comment.");
    }
  }

  private static void appendNotOpen(
      StringBuilder ack, List<FindingLedger.Row> cleared, List<FindingLedger.Row> declined) {
    if (!cleared.isEmpty()) {
      appendSection(ack, OutdatedOutputHider.NOT_OPEN_RESOLVED_OPENING);
      listNotOpen(ack, cleared);
    }
    if (!declined.isEmpty()) {
      appendSection(ack, OutdatedOutputHider.NOT_OPEN_DECLINED_OPENING);
      listNotOpen(ack, declined);
    }
  }

  private static void appendSection(StringBuilder ack, String heading) {
    if (!ack.isEmpty()) {
      ack.append("\n\n");
    }
    ack.append(heading);
  }

  private static boolean isNameable(FindingLedger.Subject subject) {
    return subject.file() != null && subject.title() != null && !subject.title().isBlank();
  }

  private static boolean isNameableClosed(FindingLedger.Row row) {
    var status = row.status().value();
    return status != null
        && !status.isBlank()
        && !FindingLedger.OPEN.equals(status)
        && isNameable(row.subject());
  }

  private record MatchedTitle(String raw, String inline) {}

  private static Map<String, List<MatchedTitle>> matchedTitlesByLocator(
      List<FindingLedger.Subject> matchedOpen) {
    return matchedOpen.stream()
        .collect(
            Collectors.groupingBy(
                DirectiveFeedback::locator,
                Collectors.mapping(
                    s -> new MatchedTitle(s.title(), MarkdownSafe.inline(s.title())),
                    Collectors.toList())));
  }

  private static boolean shadowedByOpenMatch(
      FindingLedger.Subject closed, Map<String, List<MatchedTitle>> matchedOpenByLocator) {
    var titles = matchedOpenByLocator.get(locator(closed));
    if (titles == null) {
      return false;
    }
    var closedInline = MarkdownSafe.inline(closed.title());
    return titles.stream()
        .anyMatch(
            open -> open.raw().contains(closed.title()) || open.inline().contains(closedInline));
  }

  private static FollowUpAnalyzer.Locator locatorOf(FindingLedger.Subject subject) {
    return FollowUpAnalyzer.Locator.of(subject.file(), subject.line());
  }

  private static String locator(FindingLedger.Subject subject) {
    return subject.file() + ":" + subject.line();
  }

  private static void list(StringBuilder ack, List<FindingLedger.Subject> subjects) {
    listItems(ack, subjects, DirectiveFeedback::appendSubject);
  }

  private static void listNotOpen(StringBuilder ack, List<FindingLedger.Row> rows) {
    listItems(
        ack,
        rows,
        (sb, row) -> {
          appendSubject(sb, row.subject());
          sb.append(" (").append(MarkdownSafe.codeSpan(row.status().value())).append(')');
        });
  }

  private static <T> void listItems(
      StringBuilder ack, List<T> items, BiConsumer<StringBuilder, T> appendItem) {
    ack.append('\n');
    items.stream().limit(MAX_LISTED).forEach(item -> appendItem.accept(ack, item));
    if (items.size() > MAX_LISTED) {
      ack.append("\n- and ").append(items.size() - MAX_LISTED).append(" more");
    }
  }

  private static void appendSubject(StringBuilder ack, FindingLedger.Subject subject) {
    ack.append("\n- ")
        .append(MarkdownSafe.codeSpan(locator(subject)))
        .append(" — ")
        .append(MarkdownSafe.inline(subject.title()));
  }
}
