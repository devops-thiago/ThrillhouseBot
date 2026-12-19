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

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * What a {@code resolved} or {@code declined} comment names among the findings on record (#1463,
 * #1760), so its acknowledgement says which open ones matched, which open ones were named by
 * locator alone, and which named findings are no longer open on record, instead of leaving a
 * mistyped title or a closed finding to be discovered from a review that changes nothing. It reads
 * the stored rows and applies the review's own naming rule; the review still decides.
 */
final class DirectiveFeedback {

  /** Findings listed per group before the rest become a count. */
  static final int MAX_LISTED = 20;

  private DirectiveFeedback() {}

  /**
   * The acknowledgement for {@code body}, or empty when no open finding is on record and the
   * comment names no stored non-open finding either, so nothing can be said about what it names.
   *
   * @param clear {@code true} for {@code resolved}, {@code false} for {@code declined}
   */
  static Optional<String> ack(String body, boolean clear, Collection<FindingLedger.Row> rows) {
    List<FindingLedger.Subject> open =
        rows.stream()
            .filter(row -> FindingLedger.OPEN.equals(row.status().value()))
            .map(FindingLedger.Row::subject)
            .filter(DirectiveFeedback::isNameable)
            .toList();
    List<FindingLedger.Row> closed =
        rows.stream()
            .filter(row -> !FindingLedger.OPEN.equals(row.status().value()))
            .filter(row -> isNameable(row.subject()))
            .toList();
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
    var naming = FollowUpAnalyzer.CommentNaming.of(body);
    var notOpen =
        closed.stream()
            .filter(row -> !shared.contains(locatorOf(row.subject()).posted()))
            .filter(
                row ->
                    naming.names(row.subject().file(), row.subject().line(), row.subject().title()))
            .toList();
    if (open.isEmpty()) {
      if (notOpen.isEmpty()) {
        return Optional.empty();
      }
      var ack = new StringBuilder(OutdatedOutputHider.NOT_OPEN_FINDING_OPENING);
      listNotOpen(ack, notOpen);
      return Optional.of(ack.toString());
    }
    open = open.stream().filter(s -> !shared.contains(locatorOf(s).posted())).toList();
    var matched = open.stream().filter(s -> naming.names(s.file(), s.line(), s.title())).toList();
    var matchedLocators = new HashSet<String>();
    matched.forEach(s -> matchedLocators.add(locator(s)));
    notOpen.forEach(row -> matchedLocators.add(locator(row.subject())));
    var locatorOnly =
        open.stream()
            .filter(s -> !matchedLocators.contains(locator(s)))
            .filter(s -> naming.namesPathAndLine(s.file(), s.line(), s.title()))
            .toList();
    var ack = new StringBuilder();
    if (matched.isEmpty()) {
      ack.append(
          OutdatedOutputHider.NO_OPEN_FINDING_OPENING + " by both its `path:line` and title.");
    } else {
      ack.append(
          clear
              ? OutdatedOutputHider.NEXT_REVIEW_OPENING
                  + "close these, named by `path:line` and title:"
              : OutdatedOutputHider.NEXT_REVIEW_OPENING
                  + "record these as declined, checking each reason against the"
                  + " reviewed code:");
      list(ack, matched);
    }
    if (!locatorOnly.isEmpty()) {
      ack.append("\n\nNamed by `path:line` but not by title, so not matched. The title on record:");
      list(ack, locatorOnly);
    } else if (matched.isEmpty() && notOpen.isEmpty()) {
      ack.append(" Copy both from the summary comment.");
    }
    if (!notOpen.isEmpty()) {
      ack.append("\n\n").append(OutdatedOutputHider.NOT_OPEN_FINDING_OPENING);
      listNotOpen(ack, notOpen);
    }
    return Optional.of(ack.append("\n\nAnything not matched stays open.").toString());
  }

  private static boolean isNameable(FindingLedger.Subject subject) {
    return subject.file() != null && subject.title() != null && !subject.title().isBlank();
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
        .append(MarkdownSafe.codeSpan(subject.file() + ":" + subject.line()))
        .append(" — ")
        .append(MarkdownSafe.inline(subject.title()));
  }
}
