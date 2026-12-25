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
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What the {@code resolved} and {@code declined} directives of a comment name among the findings on
 * record (#1463, #1760), as the comment's acknowledgement. Each directive is answered, matched or
 * not (#1652, #1714, #1724), and what did not match comes with directives ready to paste. A line is
 * asked, by the review's own rule, which stored findings it names; its text is read for a place
 * only when it names none. The review still decides, and nothing here clears a finding.
 *
 * <p>The directives the reply shows stand in fenced blocks, which are read as documentation, so
 * neither the reply nor a {@code >} quote of it starts one.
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

  private static final String COPY_HINT =
      " Copy the `path:line` and title from the summary comment or from the finding's own thread.";

  /** The word a directive is, and what may stand between it and what it names. */
  private static final Pattern WORD =
      Pattern.compile("\\b(?:resolved|declined)\\b[\\s:,`*]*", Pattern.CASE_INSENSITIVE);

  /** What may stand before a listed finding: a bullet, a task box, a word, a path's prefix. */
  private static final Pattern LEAD =
      Pattern.compile(
          "\\P{L}{0,16}(?:\\[x])?\\P{L}{0,16}(?:(?:resolved|declined)\\P{L}{1,16})?\\S*",
          Pattern.CASE_INSENSITIVE);

  /** What a stored status means for a reader. A row does not keep how a finding was resolved. */
  private static final Map<String, String> STATUSES =
      Map.of(
          FindingLedger.RESOLVED, "fixed or cleared",
          FindingLedger.JUSTIFIED, "declined",
          FindingLedger.SUPERSEDED, "its code left the diff",
          FindingLedger.REPLACED, "raised again as another finding");

  /** The parts of the reply in order. A finding offered for two reasons is under the first. */
  private enum Part {
    CLOSE(OutdatedOutputHider.NEXT_REVIEW_OPENING + "close these, named by `path:line` and title:"),
    DECLINE(
        OutdatedOutputHider.NEXT_REVIEW_OPENING
            + "record these as declined, checking each reason against the reviewed code:"),
    OTHER_TITLE(
        "Named by `path:line` but not by title, so not matched.", "With the title on record"),
    RUNS_ON("The line number runs on, as in a range, so not matched.", "With the line alone"),
    LISTED("For the findings it names:"),
    NOT_READ(
        "Read as part of the reason above it, since the line does not start with the mention.",
        "With the mention"),
    NOT_OPEN_RESOLVED(OutdatedOutputHider.NOT_OPEN_RESOLVED_OPENING),
    NOT_OPEN_DECLINED(OutdatedOutputHider.NOT_OPEN_DECLINED_OPENING),
    NOT_OPEN_THERE("On record at that `path:line`, but no longer open:"),
    TITLE_NOT_THERE("That title is not on record at:"),
    AMBIGUOUS(
        "Two findings on record read as the same `path:line`, so a comment here matches neither."
            + " Reply on the finding's own thread:"),
    WITHOUT_TITLE(
        "On record without a title, so this reply cannot tell whether the comment names it:"),
    OTHER_LINE("The file has findings on record, but none at:"),
    SAME_FILE("Open in the same file:"),
    NOTHING("No finding is on record at:"),
    WITHOUT_PLACE("Without a `path:line`, so matched to no finding:"),
    OPEN("Open on record and not named here:");

    private final String heading;

    /** What the directives shown differ in, for a part that says first why there was no match. */
    private final String shownWith;

    Part(String heading) {
      this(heading, "");
    }

    Part(String heading, String shownWith) {
      this.heading = heading;
      this.shownWith = shownWith;
    }

    /** The heading over directives, {@code withReason} when one of them has a line for it. */
    String over(boolean withReason) {
      if (shownWith.isEmpty()) {
        return heading;
      }
      var reason = withReason ? ", and the reason below a `declined` line:" : ":";
      return heading + " " + shownWith + reason;
    }
  }

  /**
   * A finding on record. One without a title can be named only by a description no row keeps.
   *
   * @param shared whether another one is posted under its {@code path:line}, so that a comment
   *     names neither
   */
  private record Known(FindingLedger.Row row, FollowUpAnalyzer.Locator locator, boolean shared) {

    FindingLedger.Subject subject() {
      return row.subject();
    }

    boolean titled() {
      return subject().title() != null && !subject().title().isBlank();
    }

    boolean open() {
      return FindingLedger.OPEN.equals(row.status().value());
    }

    /** Whether {@code line} names its {@code path:line}, by the review's rule. */
    boolean isOn(String line) {
      return formIn(line).isPresent()
          && reading(line).namesPathAndLine(locator, titled() ? subject().title() : "");
    }

    /** Whether {@code line} alone names it, by the review's rule. */
    boolean isNamedOn(String line) {
      return titled() && isOn(line) && reading(line).clears(locator, subject().title());
    }

    private static FollowUpAnalyzer.ConversationDirectives reading(String line) {
      return new FollowUpAnalyzer.ConversationDirectives(List.of(line), List.of());
    }

    /** The form of its {@code path:line} that {@code text} holds, whatever stands around it. */
    private Optional<String> formIn(String text) {
      return locator.forms().filter(text::contains).findFirst();
    }

    int startIn(String text) {
      return text.indexOf(formIn(text).orElseThrow());
    }

    /** What follows its {@code path:line} in {@code text}. */
    private Optional<String> after(String text) {
      return formIn(text).map(form -> text.substring(text.indexOf(form) + form.length()));
    }

    boolean hasTextAfter(String line) {
      return after(line).orElseThrow().codePoints().anyMatch(Character::isLetter);
    }

    /** Whether {@code place} is its {@code path:line} with more than the line number to it. */
    boolean runsOnAt(String place) {
      return after(place)
          .filter(rest -> rest.isEmpty() || !Character.isDigit(rest.charAt(0)))
          .isPresent();
    }

    /** Whether {@code matches} holds for its file, as written or as posted. */
    boolean hasFile(Predicate<String> matches) {
      return locator
          .forms()
          .map(form -> form.substring(0, form.lastIndexOf(':')))
          .anyMatch(matches);
    }

    String name() {
      return MarkdownSafe.codeSpan(subject().file() + ":" + subject().line());
    }

    String described() {
      var named = name() + " — " + MarkdownSafe.inline(subject().title());
      return open()
          ? named
          : named + " (" + STATUSES.getOrDefault(row.status().value(), "not open") + ")";
    }
  }

  /**
   * A line of the comment that may name findings.
   *
   * @param own whether it is the directive's own, which is answered whatever it names. On another
   *     line a place inside a sentence is answered only when it can be matched
   */
  private record Line(String word, boolean read, String text, boolean own) {

    /** Whether the place at {@code start} is what the line is about. */
    boolean isAbout(int start) {
      return own || LEAD.matcher(text.substring(0, start)).matches();
    }
  }

  /** Why the directive for a finding is shown, and with which word. */
  private record Offer(Part part, String word) {}

  private final BotIdentity botIdentity;
  private final List<Known> onRecord;
  private final FollowUpAnalyzer.ConversationDirectives directives;
  private final List<FollowUpAnalyzer.DirectiveUse> uses;

  /** Whether any of the {@link #uses} is a directive. */
  private final boolean anyRead;

  /** The open findings the next review acts on. */
  private final Set<Known> matched = new LinkedHashSet<>();

  /** Of those, the ones a single line names. */
  private final Set<Known> matchedOnALine = new HashSet<>();

  private final Map<Known, Offer> offers = new LinkedHashMap<>();
  private final Map<Part, Set<String>> lists = new EnumMap<>(Part.class);
  private final StringBuilder reply = new StringBuilder();

  /** The word to list the open findings under, once a directive named none that is open. */
  private String wordForOpen;

  private DirectiveFeedback(
      String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    this.botIdentity = botIdentity;
    this.directives = FollowUpAnalyzer.ConversationDirectives.of(body, botIdentity);
    this.uses = FollowUpAnalyzer.directiveUses(body, botIdentity);
    this.anyRead = uses.stream().anyMatch(FollowUpAnalyzer.DirectiveUse::read);
    var withFile = rows.stream().filter(row -> row.subject().file() != null).toList();
    // As the review reads it over every stored round, whatever the status.
    var shared =
        FollowUpAnalyzer.sharedPostedLocators(
            withFile.stream().map(row -> locatorOf(row.subject())));
    this.onRecord =
        withFile.stream()
            .filter(row -> row.status().value() != null && !row.status().value().isBlank())
            .map(
                row -> {
                  var locator = locatorOf(row.subject());
                  return new Known(row, locator, shared.contains(locator.posted()));
                })
            .toList();
  }

  private static FollowUpAnalyzer.Locator locatorOf(FindingLedger.Subject subject) {
    return FollowUpAnalyzer.Locator.of(subject.file(), subject.line());
  }

  /**
   * The acknowledgement for {@code body}, or empty when no finding a directive can name is on
   * record, or the comment names no place in the code, so nothing can be said beyond the form.
   */
  static Optional<String> ack(
      String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    var feedback = new DirectiveFeedback(body, botIdentity, rows);
    if (feedback.onRecord.stream().noneMatch(Known::titled)) {
      return Optional.empty();
    }
    feedback.match();
    boolean namesAPlace = false;
    for (var use : feedback.uses) {
      namesAPlace |= feedback.answer(use);
    }
    return namesAPlace ? Optional.of(feedback.render()) : Optional.empty();
  }

  /** {@code reply}, which says that {@code body} names nothing, with what it could have named. */
  static String withOpenFindings(
      String reply, String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    var feedback = new DirectiveFeedback(body, botIdentity, rows);
    feedback.reply.append(reply);
    feedback.uses.stream().findFirst().ifPresent(use -> feedback.appendOpen(use.word()));
    return feedback.reply.toString();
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

  /** Lists the open findings the next review acts on. */
  private void match() {
    for (var known : onRecord) {
      var subject = known.subject();
      boolean declined = isDeclined(known);
      if (canBeOffered(known)
          && (declined || directives.clears(subject.file(), subject.line(), subject.title()))) {
        matched.add(known);
        list(declined ? Part.DECLINE : Part.CLOSE, known.described());
      }
    }
    uses.stream()
        .flatMap(use -> Stream.concat(Stream.of(use.naming()), use.others().lines()))
        .distinct()
        .forEach(
            line -> matched.stream().filter(k -> k.isNamedOn(line)).forEach(matchedOnALine::add));
  }

  /** Answers {@code use}, and says whether it names a place in the code. */
  private boolean answer(FollowUpAnalyzer.DirectiveUse use) {
    boolean named = answer(new Line(use.word(), use.read(), use.naming(), true));
    for (var line : use.others().lines().distinct().toList()) {
      named |= answer(new Line(use.word(), use.read(), line, false));
    }
    return named || answerWithoutLine(use);
  }

  private boolean answer(Line line) {
    var text = line.text();
    var places =
        onRecord.stream()
            .filter(known -> known.isOn(text))
            .collect(
                Collectors.groupingBy(
                    known -> known.startIn(text), TreeMap::new, Collectors.toList()));
    if (places.isEmpty()) {
      return answerElsewhere(line);
    }
    var unmatched = places.values().stream().filter(place -> !isMatchedBy(text, place)).toList();
    // A line is about its first place, and about none once it has named a finding.
    boolean about = unmatched.size() == places.size() && line.isAbout(places.firstKey());
    for (var place : unmatched) {
      answerUnmatched(line, place, about && place.equals(places.firstEntry().getValue()));
    }
    return true;
  }

  /**
   * Whether an open finding of {@code place} is what {@code text} names: it is matched, and by this
   * line, by a comment that gives its title on another one, or the line gives no title.
   */
  private boolean isMatchedBy(String text, List<Known> place) {
    var named = place.stream().filter(known -> known.isNamedOn(text)).toList();
    if (!named.isEmpty()) {
      return named.stream().anyMatch(matched::contains);
    }
    return place.stream()
        .filter(matched::contains)
        .anyMatch(known -> !matchedOnALine.contains(known) || !known.hasTextAfter(text));
  }

  private void answerUnmatched(Line line, List<Known> place, boolean about) {
    var closed =
        place.stream().filter(known -> !known.open() && known.isNamedOn(line.text())).toList();
    if (place.getFirst().shared()) {
      list(Part.AMBIGUOUS, MarkdownSafe.codeSpan(place.getFirst().locator().posted()));
    } else if (place.stream().noneMatch(Known::titled)) {
      list(Part.WITHOUT_TITLE, place.getFirst().name());
    } else if (!closed.isEmpty()) {
      closed.forEach(known -> list(notOpenPart(line, known), known.described()));
    } else if (about && place.stream().anyMatch(matched::contains)) {
      list(Part.TITLE_NOT_THERE, place.getFirst().name());
    } else if (about && place.stream().noneMatch(Known::open)) {
      place.forEach(known -> list(Part.NOT_OPEN_THERE, known.described()));
    }
    if (!offer(place, line.read() ? Part.OTHER_TITLE : Part.NOT_READ, line.word()) && about) {
      listOpenUnder(line.word());
    }
  }

  private Part notOpenPart(Line line, Known known) {
    if (!line.read()) {
      return Part.NOT_OPEN_THERE;
    }
    return isDeclined(known) ? Part.NOT_OPEN_DECLINED : Part.NOT_OPEN_RESOLVED;
  }

  private boolean isDeclined(Known known) {
    var subject = known.subject();
    return directives.declines(subject.file(), subject.line(), subject.title());
  }

  /** Answers a line with the {@code path:line} of no finding, and says whether it has one. */
  private boolean answerElsewhere(Line line) {
    var found = FollowUpAnalyzer.firstPlaceIn(line.text());
    if (found.isEmpty()) {
      return false;
    }
    var place = found.get();
    if (line.isAbout(place.start())) {
      var there = onRecord.stream().filter(known -> known.runsOnAt(place.locator())).toList();
      if (!offer(there, Part.RUNS_ON, line.word())) {
        answerInFile(line.word(), place.locator(), file -> place.locator().contains(file + ":"));
      }
    }
    return true;
  }

  /** Answers a directive with no {@code path:line}, and says whether it names a file on record. */
  private boolean answerWithoutLine(FollowUpAnalyzer.DirectiveUse use) {
    var said = WORD.splitAsStream(use.naming()).skip(1).collect(Collectors.joining(" "));
    var file = said.split("[\\s`]", 2)[0];
    if (onRecord.stream().anyMatch(known -> known.hasFile(file::equals))) {
      answerInFile(use.word(), file, file::equals);
      return true;
    }
    list(Part.WITHOUT_PLACE, quoted(use.word() + " " + said));
    listOpenUnder(use.word());
    return false;
  }

  /** Answers {@code named}, at which nothing is on record, by the findings of its file. */
  private void answerInFile(String word, String named, Predicate<String> isItsFile) {
    var inFile = onRecord.stream().filter(known -> known.hasFile(isItsFile)).toList();
    list(inFile.isEmpty() ? Part.NOTHING : Part.OTHER_LINE, quoted(named));
    if (!offer(inFile, Part.SAME_FILE, word)) {
      listOpenUnder(word);
    }
  }

  private void list(Part part, String item) {
    lists.computeIfAbsent(part, _ -> new LinkedHashSet<>()).add(item);
  }

  /**
   * Offers a directive for each of {@code findings} that is open and not matched, once, and says
   * whether there is one.
   */
  private boolean offer(List<Known> findings, Part part, String word) {
    var offer = new Offer(part == Part.NOT_READ && !anyRead ? Part.LISTED : part, word);
    var open = findings.stream().filter(this::canBeOffered).toList();
    open.forEach(
        known ->
            offers.merge(
                known,
                offer,
                (one, other) -> one.part().compareTo(other.part()) <= 0 ? one : other));
    return !open.isEmpty();
  }

  private boolean canBeOffered(Known known) {
    return known.open() && known.titled() && !known.shared() && !matched.contains(known);
  }

  private void listOpenUnder(String word) {
    if (wordForOpen == null) {
      wordForOpen = word;
    }
  }

  private static String quoted(String named) {
    var line = MarkdownSafe.oneLine(named);
    return MarkdownSafe.codeSpan(
        line.length() <= MAX_QUOTED ? line : line.substring(0, MAX_QUOTED) + "…");
  }

  private String render() {
    if (!anyRead) {
      reply.append(unreadDirectiveAck(botIdentity));
    } else if (matched.isEmpty()) {
      reply
          .append(OutdatedOutputHider.NO_OPEN_FINDING_OPENING)
          .append(" by both its `path:line` and title.");
    }
    if (matched.isEmpty() && offers.isEmpty()) {
      listOpenUnder(uses.getFirst().word());
    }
    for (var part : Part.values()) {
      appendList(part, lists.getOrDefault(part, Set.of()));
      appendDirectives(part);
    }
    if (wordForOpen != null) {
      appendOpen(wordForOpen);
    }
    if (anyRead && onRecord.stream().anyMatch(Known::open)) {
      section("Anything not matched stays open.");
    }
    return reply.toString();
  }

  /** The open findings the reply does not name yet, or, when there are many, where they are. */
  private void appendOpen(String word) {
    var open =
        onRecord.stream()
            .filter(this::canBeOffered)
            .filter(known -> !offers.containsKey(known))
            .toList();
    if (open.size() > MAX_DIRECTIVES) {
      section(open.size() + " findings not named here are open on record." + COPY_HINT);
    } else {
      offer(open, Part.OPEN, word);
      appendDirectives(Part.OPEN);
    }
  }

  private void section(String text) {
    reply.append(reply.isEmpty() ? "" : "\n\n").append(text);
  }

  private void appendList(Part part, Set<String> items) {
    if (items.isEmpty()) {
      return;
    }
    section(part.heading + "\n");
    int left = items.size() - append(items.stream().map("\n- "::concat).toList(), MAX_LISTED);
    if (left > 0) {
      reply.append("\n- and ").append(left).append(" more");
    }
  }

  private void appendDirectives(Part part) {
    var offered = offers.entrySet().stream().filter(e -> e.getValue().part() == part).toList();
    var directives =
        offered.stream()
            .filter(entry -> isWhole(entry.getKey().subject()))
            .map(entry -> directive(entry.getValue().word(), entry.getKey()))
            .toList();
    if (!directives.isEmpty()) {
      section(part.over(offered.stream().anyMatch(e -> DECLINED.equals(e.getValue().word()))));
      int left = offered.size() - append(directives, MAX_DIRECTIVES);
      if (left > 0) {
        section(left + " not shown here." + COPY_HINT);
      }
    } else if (!offered.isEmpty()) {
      section(part.heading + " The directive is too long to show here." + COPY_HINT);
    }
  }

  /** Appends the first {@code items}, up to {@code limit} and the room left, and counts them. */
  private int append(List<String> items, int limit) {
    int shown = 0;
    while (shown < Math.min(limit, items.size())
        && reply.length() + items.get(shown).length() <= ROOM) {
      reply.append(items.get(shown));
      shown++;
    }
    return shown;
  }

  /** The directive that names {@code known}, in a block of its own under an empty line. */
  private String directive(String word, Known known) {
    var line =
        "@%s %s %s — %s"
            .formatted(
                botIdentity.primaryMention(),
                word,
                known.name(),
                titleToPaste(known.subject().title()));
    var reason = DECLINED.equals(word) ? "\n" + FollowUpAnalyzer.REASON_PLACEHOLDER : "";
    return "\n\n" + MarkdownSafe.fencedBlock(line + reason).strip();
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
}
