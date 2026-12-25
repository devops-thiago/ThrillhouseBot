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
import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What the {@code resolved} and {@code declined} directives of a comment name among the findings on
 * record (#1463, #1760), as the comment's acknowledgement. Each directive is answered, matched or
 * not (#1652, #1714, #1724): it names an open finding, one that is no longer open, a {@code
 * path:line} under another title, a file but no line of it that is on record, or nothing. What did
 * not match comes with directives ready to paste. The rows are read under the review's own naming
 * rule; the review still decides, and nothing here clears a finding.
 *
 * <p>The directives the reply shows stand in fenced blocks, which are read as documentation, so
 * neither the reply nor a quote of it starts one.
 */
final class DirectiveFeedback {

  /** Findings listed per group before the rest become a count. */
  static final int MAX_LISTED = 20;

  /** Directives shown per group; with more findings open, the summary comment is named instead. */
  static final int MAX_DIRECTIVES = 5;

  /** Characters the lists may fill, which leaves room for the headings and the last line. */
  static final int ROOM = CommentBodyLimit.MAX_LENGTH - 4_000;

  /** Characters shown of what a comment names and nothing on record matches. */
  static final int MAX_QUOTED = 200;

  private static final String RESOLVED = FollowUpAnalyzer.CLEAR_WORD;
  private static final String DECLINED = FollowUpAnalyzer.DECLINE_WORD;
  private static final List<String> WORDS = List.of(RESOLVED, DECLINED);

  private static final String REASON_PLACEHOLDER = "<why this is not a problem>";

  private static final String COPY_HINT =
      " Copy the `path:line` and title from the summary comment or from the finding's own thread.";

  /** The word a directive is, and what may stand between it and what it names. */
  private static final Pattern WORD =
      Pattern.compile("\\b(?:resolved|declined)\\b[\\s:,`*]*", Pattern.CASE_INSENSITIVE);

  private static final Pattern NOT_LETTERS = Pattern.compile("\\P{L}+");

  /** The letters that may stand before a listed finding: none, a task box's, a directive's word. */
  private static final Set<String> LEADS = Set.of("", "x", RESOLVED, DECLINED);

  /** What a stored status means for a reader. A row does not keep how a finding was resolved. */
  private static final Map<String, String> STATUSES =
      Map.of(
          FindingLedger.RESOLVED, "fixed or cleared",
          FindingLedger.JUSTIFIED, "declined",
          FindingLedger.SUPERSEDED, "its code left the diff",
          FindingLedger.REPLACED, "raised again as another finding");

  private final BotIdentity botIdentity;
  private final List<FollowUpAnalyzer.DirectiveUse> uses;

  /** The stored findings a directive can name: those with a file, a title and a status. */
  private final List<FindingLedger.Row> onRecord;

  /** Those with a file and no title: the review reads one by a description no row keeps. */
  private final List<FindingLedger.Subject> untitled;

  /** Two findings on record posted as one name, open or not, are named by neither. */
  private final Set<String> shared;

  /** What the next review will do, by the word: the open findings the comment names. */
  private final Map<String, Set<FindingLedger.Row>> matched = byWord();

  /** Of those, the ones named on a single line of the comment, the way a directive names one. */
  private final Set<FindingLedger.Row> matchedOnALine = new HashSet<>();

  private final Map<String, Set<FindingLedger.Row>> notOpen = byWord();
  private final Map<String, Set<FindingLedger.Row>> otherTitle = byWord();
  private final Map<String, Set<FindingLedger.Row>> notRead = byWord();
  private final Map<String, Set<FindingLedger.Row>> sameFile = byWord();
  private final Set<FindingLedger.Row> notOpenThere = new LinkedHashSet<>();
  private final Set<String> ambiguous = new LinkedHashSet<>();
  private final Set<String> withoutTitle = new LinkedHashSet<>();
  private final Set<String> otherLine = new LinkedHashSet<>();
  private final Set<String> nothing = new LinkedHashSet<>();
  private final Set<String> withoutPlace = new LinkedHashSet<>();

  /** Whether the comment names any place at all, and the word to list the open findings under. */
  private boolean namesAPlace;

  private String listOpenUnder;

  private final StringBuilder ack = new StringBuilder();

  private DirectiveFeedback(
      String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    this.botIdentity = botIdentity;
    this.uses = FollowUpAnalyzer.directiveUses(body, botIdentity);
    this.onRecord = rows.stream().filter(DirectiveFeedback::isNameable).toList();
    this.untitled =
        rows.stream()
            .map(FindingLedger.Row::subject)
            .filter(s -> s.file() != null && !hasTitle(s))
            .toList();
    // As the review reads it over every stored round.
    this.shared =
        FollowUpAnalyzer.sharedPostedLocators(
            rows.stream()
                .map(FindingLedger.Row::subject)
                .filter(s -> s.file() != null)
                .map(DirectiveFeedback::locatorOf));
  }

  private static Map<String, Set<FindingLedger.Row>> byWord() {
    var groups = new HashMap<String, Set<FindingLedger.Row>>();
    WORDS.forEach(word -> groups.put(word, new LinkedHashSet<>()));
    return groups;
  }

  /**
   * The acknowledgement for {@code body}, or empty when no finding a directive can name is on
   * record, or the comment names no place in the code, so nothing can be said beyond the form.
   */
  static Optional<String> ack(
      String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    var feedback = new DirectiveFeedback(body, botIdentity, rows);
    if (feedback.onRecord.isEmpty()) {
      return Optional.empty();
    }
    feedback.match(FollowUpAnalyzer.ConversationDirectives.of(body, botIdentity));
    feedback.matchLines();
    feedback.uses.forEach(feedback::answer);
    return feedback.namesAPlace ? Optional.of(feedback.render()) : Optional.empty();
  }

  /** {@code reply}, which says that {@code body} names nothing, with what it could have named. */
  static String withOpenFindings(
      String reply, String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    var feedback = new DirectiveFeedback(body, botIdentity, rows);
    feedback.ack.append(reply);
    feedback.uses.stream().findFirst().ifPresent(use -> feedback.appendOpen(use.word()));
    return feedback.ack.toString().stripTrailing();
  }

  /** How the answer to a comment none of whose lines is a directive opens. */
  static String unreadDirectiveAck(BotIdentity botIdentity) {
    var mention = "`@" + botIdentity.primaryMention();
    return OutdatedOutputHider.UNREAD_DIRECTIVE_OPENING
        + ", so nothing in it will be cleared or declined. Each finding needs a line of its own"
        + " that starts with the mention: "
        + mention
        + " resolved <path>:<line> — <title>`, or "
        + mention
        + " declined <path>:<line> — <title>` with the reason on the lines below it.";
  }

  /** Sorts the findings the comment names by the review's own rule. */
  private void match(FollowUpAnalyzer.ConversationDirectives directives) {
    for (var word : WORDS) {
      var named =
          onRecord.stream()
              .filter(row -> !isShared(row))
              .filter(row -> isNamed(directives, word, row.subject()))
              .toList();
      named.stream().filter(DirectiveFeedback::isOpen).forEach(matched.get(word)::add);
      named.stream()
          .filter(row -> !isOpen(row))
          .filter(row -> matched.get(word).stream().noneMatch(open -> shadows(open, row)))
          .forEach(notOpen.get(word)::add);
    }
  }

  private void matchLines() {
    var lines =
        uses.stream()
            .flatMap(use -> Stream.concat(Stream.of(use.naming()), use.others().lines()))
            .map(DirectiveFeedback::reading)
            .toList();
    matched.values().stream()
        .flatMap(Set::stream)
        .filter(row -> lines.stream().anyMatch(line -> isNamed(line, RESOLVED, row.subject())))
        .forEach(matchedOnALine::add);
  }

  /** {@code line} on its own, read as the review reads what a directive names. */
  private static FollowUpAnalyzer.ConversationDirectives reading(String line) {
    return new FollowUpAnalyzer.ConversationDirectives(List.of(line), List.of());
  }

  private static boolean isNamed(
      FollowUpAnalyzer.ConversationDirectives directives,
      String word,
      FindingLedger.Subject subject) {
    return RESOLVED.equals(word)
        ? directives.clears(subject.file(), subject.line(), subject.title())
        : directives.declines(subject.file(), subject.line(), subject.title());
  }

  /** Whether the title {@code open} was matched by holds that of {@code closed}, at one place. */
  private static boolean shadows(FindingLedger.Row open, FindingLedger.Row closed) {
    var title = closed.subject().title();
    return locator(open.subject()).equals(locator(closed.subject()))
        && (open.subject().title().contains(title)
            || MarkdownSafe.inline(open.subject().title()).contains(MarkdownSafe.inline(title)));
  }

  /**
   * One {@code path:line} a directive names.
   *
   * @param line the text it was read in, where the title is looked for
   * @param locator the {@code path:line} as the comment writes it
   * @param meant whether it stands where a directive names its finding. One further along a line
   *     may be part of a sentence, so nothing is said when nothing is on record there
   */
  private record Named(
      FollowUpAnalyzer.DirectiveUse use, String line, String locator, boolean meant) {

    /** Whether the locator is that of {@code subject}, read as a range or not. */
    boolean isAt(FindingLedger.Subject subject) {
      var forms = locatorOf(subject).forms().toList();
      return forms.contains(locator)
          || (forms.stream().anyMatch(form -> form.endsWith(locator))
              && reading(line).namesPathAndLine(subject.file(), subject.line(), subject.title()));
    }
  }

  private void answer(FollowUpAnalyzer.DirectiveUse use) {
    var own = namedIn(use, use.naming(), true);
    var others = use.others().lines().flatMap(line -> namedIn(use, line, false).stream()).toList();
    own.forEach(this::answer);
    others.forEach(this::answer);
    if (own.isEmpty() && others.isEmpty()) {
      answerWithoutPlace(use);
    } else {
      namesAPlace = true;
    }
  }

  private static List<Named> namedIn(
      FollowUpAnalyzer.DirectiveUse use, String line, boolean itsOwn) {
    var named = new ArrayList<Named>();
    for (var place : FollowUpAnalyzer.placesIn(line)) {
      var first = named.isEmpty() && (itsOwn || opens(line.substring(0, place.start())));
      named.add(new Named(use, line, place.locator(), first));
    }
    return named;
  }

  /** Whether {@code before} is what may stand before a listed finding: a bullet, a task box. */
  private static boolean opens(String before) {
    return LEADS.contains(NOT_LETTERS.matcher(before).replaceAll("").toLowerCase(Locale.ROOT));
  }

  private void answer(Named named) {
    var there = onRecord.stream().filter(row -> named.isAt(row.subject())).toList();
    if (there.isEmpty()) {
      if (named.meant()) {
        answerElsewhere(named.use(), named.locator());
      }
    } else if (there.stream().allMatch(this::isShared)) {
      ambiguous.add(quoted(named.locator()));
    } else if (there.stream().noneMatch(row -> isAnswered(named, row))) {
      answerUnmatched(named, there);
    }
  }

  /**
   * Whether {@code row}, at the place {@code named}, is the open finding it matched: by its own
   * line, or as the only naming of it there is, when a {@code resolved} comment gives the title on
   * another one.
   */
  private boolean isAnswered(Named named, FindingLedger.Row row) {
    return isIn(matched, row)
        && (!matchedOnALine.contains(row)
            || isNamed(reading(named.line()), RESOLVED, row.subject()));
  }

  private void answerUnmatched(Named named, List<FindingLedger.Row> there) {
    var word = named.use().word();
    if (there.stream().anyMatch(DirectiveFeedback::isOpen)) {
      var group = named.use().read() ? otherTitle : notRead;
      there.stream().filter(this::canBeNamed).forEach(group.get(word)::add);
    } else if (named.meant()) {
      if (there.stream().noneMatch(row -> isIn(notOpen, row))) {
        notOpenThere.addAll(there);
      }
      listOpenUnder(word);
    }
  }

  /** Answers a directive at whose {@code path:line} nothing is on record. */
  private void answerElsewhere(FollowUpAnalyzer.DirectiveUse use, String locator) {
    var inFile = onRecord.stream().filter(row -> startsWithFile(locator, row.subject())).toList();
    if (untitled.stream().anyMatch(s -> locatorOf(s).forms().anyMatch(locator::equals))) {
      withoutTitle.add(quoted(locator));
    } else if (inFile.isEmpty()) {
      nothing.add(quoted(locator));
      listOpenUnder(use.word());
    } else {
      answerInFile(use, locator, inFile);
    }
  }

  private void answerInFile(
      FollowUpAnalyzer.DirectiveUse use, String named, List<FindingLedger.Row> inFile) {
    otherLine.add(quoted(named));
    var open = inFile.stream().filter(this::canBeNamed).toList();
    sameFile.get(use.word()).addAll(open);
    if (open.isEmpty()) {
      listOpenUnder(use.word());
    }
  }

  /** Answers a directive with no {@code path:line}, which may still start with a file. */
  private void answerWithoutPlace(FollowUpAnalyzer.DirectiveUse use) {
    var named = WORD.splitAsStream(use.naming()).skip(1).collect(Collectors.joining(" "));
    var inFile = onRecord.stream().filter(row -> startsWithFile(named, row.subject())).toList();
    if (inFile.isEmpty()) {
      withoutPlace.add(quoted(use.word() + " " + named));
      listOpenUnder(use.word());
      namesAPlace |= !use.read();
    } else {
      namesAPlace = true;
      answerInFile(use, inFile.getFirst().subject().file(), inFile);
    }
  }

  private void listOpenUnder(String word) {
    if (listOpenUnder == null) {
      listOpenUnder = word;
    }
  }

  /** Whether {@code named} starts with the file of {@code subject}, whole. */
  private static boolean startsWithFile(String named, FindingLedger.Subject subject) {
    return locatorOf(subject)
        .forms()
        .map(form -> form.substring(0, form.lastIndexOf(':')))
        .anyMatch(
            file ->
                named.startsWith(file)
                    && (named.length() == file.length()
                        || !continuesPath(named.charAt(file.length()))));
  }

  private static boolean continuesPath(char c) {
    return Character.isLetterOrDigit(c) || "._-/".indexOf(c) >= 0;
  }

  private static String quoted(String named) {
    var line = MarkdownSafe.oneLine(named);
    return MarkdownSafe.codeSpan(
        line.length() <= MAX_QUOTED ? line : line.substring(0, MAX_QUOTED) + "…");
  }

  private String render() {
    boolean noneRead = uses.stream().noneMatch(FollowUpAnalyzer.DirectiveUse::read);
    boolean noneMatched = matched.values().stream().allMatch(Set::isEmpty);
    if (noneRead) {
      ack.append(unreadDirectiveAck(botIdentity));
    } else if (noneMatched) {
      ack.append(OutdatedOutputHider.NO_OPEN_FINDING_OPENING)
          .append(" by both its `path:line` and title.");
    }
    if (noneMatched && offered().isEmpty()) {
      listOpenUnder(uses.getFirst().word());
    }
    appendMatched();
    appendOtherTitle();
    appendDirectives(
        noneRead
            ? "For the findings it names:"
            : "Read as part of the reason above it, since the line does not start with the mention."
                + " As a directive of its own:",
        notRead);
    appendNotOpen();
    appendUnmatched();
    if (listOpenUnder != null) {
      appendOpen(listOpenUnder);
    }
    if (!noneRead && onRecord.stream().anyMatch(DirectiveFeedback::isOpen)) {
      section("Anything not matched stays open.");
    }
    return ack.toString().stripTrailing();
  }

  private void appendMatched() {
    appendFindings(
        OutdatedOutputHider.NEXT_REVIEW_OPENING + "close these, named by `path:line` and title:",
        matched.get(RESOLVED));
    appendFindings(
        OutdatedOutputHider.NEXT_REVIEW_OPENING
            + "record these as declined, checking each reason against the reviewed code:",
        matched.get(DECLINED));
  }

  private void appendOtherTitle() {
    var heading = "Named by `path:line` but not by title, so not matched. With the title on record";
    appendDirectives(heading + ":", RESOLVED, otherTitle.get(RESOLVED));
    appendDirectives(
        heading + ", and the reason on the lines below it:", DECLINED, otherTitle.get(DECLINED));
  }

  private void appendNotOpen() {
    appendFindings(OutdatedOutputHider.NOT_OPEN_RESOLVED_OPENING, notOpen.get(RESOLVED));
    appendFindings(OutdatedOutputHider.NOT_OPEN_DECLINED_OPENING, notOpen.get(DECLINED));
    appendFindings("On record at that `path:line`, but no longer open:", notOpenThere);
  }

  private void appendUnmatched() {
    appendList(
        "Two findings on record read as the same `path:line`, so a comment here matches neither."
            + " Reply on the finding's own thread:",
        ambiguous);
    appendList(
        "On record without a title, so this reply cannot tell whether the comment names it:",
        withoutTitle);
    appendList("The file has findings on record, but none at:", otherLine);
    appendDirectives("Open in the same file:", sameFile);
    appendList("No finding is on record at:", nothing);
    appendList("Without a `path:line`, so matched to no finding:", withoutPlace);
  }

  /** The open findings the reply does not name yet, or, when there are many, where they are. */
  private void appendOpen(String word) {
    var offered = offered();
    var open =
        onRecord.stream().filter(this::canBeNamed).filter(row -> !offered.contains(row)).toList();
    if (open.size() > MAX_DIRECTIVES) {
      section(open.size() + " findings not named here are open on record." + COPY_HINT);
    } else {
      appendDirectives("Open on record and not named here:", word, open);
    }
  }

  /** The findings a directive is shown for. */
  private Set<FindingLedger.Row> offered() {
    return Stream.of(otherTitle, notRead, sameFile)
        .flatMap(group -> group.values().stream())
        .flatMap(Set::stream)
        .collect(Collectors.toSet());
  }

  private void section(String text) {
    if (!ack.isEmpty()) {
      if (ack.charAt(ack.length() - 1) == '\n') {
        ack.setLength(ack.length() - 1);
      }
      ack.append("\n\n");
    }
    ack.append(text);
  }

  private void appendFindings(String heading, Collection<FindingLedger.Row> rows) {
    appendList(heading, rows.stream().map(DirectiveFeedback::finding).toList());
  }

  private void appendList(String heading, Collection<String> items) {
    if (items.isEmpty()) {
      return;
    }
    section(heading + "\n");
    int left = items.size() - append(items.stream().map("\n- "::concat).toList(), MAX_LISTED);
    if (left > 0) {
      ack.append("\n- and ").append(left).append(" more");
    }
  }

  private void appendDirectives(String heading, Map<String, Set<FindingLedger.Row>> groups) {
    WORDS.forEach(word -> appendDirectives(heading, word, groups.get(word)));
  }

  private void appendDirectives(
      String heading, String word, Collection<FindingLedger.Row> findings) {
    if (findings.isEmpty()) {
      return;
    }
    section(heading + "\n");
    var directives =
        findings.stream()
            .map(FindingLedger.Row::subject)
            .filter(DirectiveFeedback::isWhole)
            .map(subject -> directive(word, subject))
            .toList();
    int left = findings.size() - append(directives, MAX_DIRECTIVES);
    if (left > 0) {
      ack.append("\n").append(left).append(" not shown here.").append(COPY_HINT);
    }
  }

  /** Appends the first {@code items}, up to {@code limit} and the room left, and counts them. */
  private int append(List<String> items, int limit) {
    int shown = 0;
    while (shown < Math.min(limit, items.size())
        && ack.length() + items.get(shown).length() <= ROOM) {
      ack.append(items.get(shown));
      shown++;
    }
    return shown;
  }

  /** The directive that names {@code subject}, in a block of its own to copy. */
  private String directive(String word, FindingLedger.Subject subject) {
    var line =
        "@"
            + botIdentity.primaryMention()
            + " "
            + word
            + " "
            + MarkdownSafe.codeSpan(locator(subject))
            + " — "
            + titleToPaste(subject.title());
    return MarkdownSafe.fencedBlock(
        DECLINED.equals(word) ? line + "\n" + REASON_PLACEHOLDER : line);
  }

  /**
   * {@code title} as a comment can hold it: as written when that is safe to post, which reads
   * better in a block, and otherwise in the form every other surface posts. The review reads both.
   */
  private static String titleToPaste(String title) {
    return title.equals(MarkdownSafe.proseLine(title)) && !title.contains("```")
        ? title
        : MarkdownSafe.inline(title);
  }

  /**
   * Whether the row holds the finding's file and title in full. A longer one was cut to its column,
   * and a directive with the cut title names nothing.
   */
  private static boolean isWhole(FindingLedger.Subject subject) {
    return subject.file().length() < FindingStates.FILE_LENGTH
        && subject.title().length() < FindingStates.TITLE_LENGTH;
  }

  private static boolean isNameable(FindingLedger.Row row) {
    var status = row.status().value();
    var subject = row.subject();
    return status != null && !status.isBlank() && subject.file() != null && hasTitle(subject);
  }

  private static boolean hasTitle(FindingLedger.Subject subject) {
    return subject.title() != null && !subject.title().isBlank();
  }

  private static boolean isOpen(FindingLedger.Row row) {
    return FindingLedger.OPEN.equals(row.status().value());
  }

  private boolean isShared(FindingLedger.Row row) {
    return shared.contains(locatorOf(row.subject()).posted());
  }

  private static boolean isIn(Map<String, Set<FindingLedger.Row>> groups, FindingLedger.Row row) {
    return groups.values().stream().anyMatch(rows -> rows.contains(row));
  }

  /** Whether a directive for {@code row} would add something: it is open and not matched yet. */
  private boolean canBeNamed(FindingLedger.Row row) {
    return isOpen(row) && !isShared(row) && !isIn(matched, row);
  }

  private static FollowUpAnalyzer.Locator locatorOf(FindingLedger.Subject subject) {
    return FollowUpAnalyzer.Locator.of(subject.file(), subject.line());
  }

  private static String locator(FindingLedger.Subject subject) {
    return subject.file() + ":" + subject.line();
  }

  private static String finding(FindingLedger.Row row) {
    var subject = row.subject();
    var named =
        MarkdownSafe.codeSpan(locator(subject)) + " — " + MarkdownSafe.inline(subject.title());
    return isOpen(row)
        ? named
        : named + " (" + STATUSES.getOrDefault(row.status().value(), "not open") + ")";
  }
}
