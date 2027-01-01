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
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What the {@code resolved} and {@code declined} directives of a comment name among the findings on
 * record (#1463, #1760), as the comment's acknowledgement. Each directive is answered, matched or
 * not (#1652, #1714, #1724), and what did not match comes with directives ready to paste. For each
 * directive one decision ({@link #answer}) says what stands at the place it names; what the next
 * review will do is said of nothing but what the review's own reading matches. The review still
 * decides, and nothing here clears a finding.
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
          "\\P{L}{0,16}(?:\\[x])?\\P{L}{0,16}(?:(resolved|declined)\\P{L}{1,16})?\\S*",
          Pattern.CASE_INSENSITIVE);

  /** What may stand against a path that is still that file: the root, or a side of a diff. */
  private static final Set<String> PATH_PREFIXES = Set.of("", "_", "/", "./", "a/", "b/");

  /** The address of a repository's files, from its colon on. */
  private static final Pattern FILES_ADDRESS = Pattern.compile("//[^/]+/[^/]+/[^/]+/blob/[^/]+/");

  /** What sets a path off from the text before it, besides a blank that breaks a line. */
  private static final String BEFORE_PATH = "\u00A0`*\"'<>([|,;=:";

  /**
   * A place whose line number goes on to another one, which the review reads as a range: after a
   * dash or dots, or an em dash with no blank beside it, as one with blanks sets the title off.
   */
  private static final Pattern RANGE =
      Pattern.compile(
          "[^\\n]*?:(\\d{1,9})(?:[ \\t]*(?:[-\u2010-\u2013\u2015\u2212\uFE63\uFF0D]|\\.{2,3})[ \\t]*|\u2014)(\\d{1,9})");

  /** An em dash that sets a title off: beside a digit with no blank it is a range's. */
  private static final Pattern TITLE_FOLLOWS = Pattern.compile("—(?!\\d)|\\s++—");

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
    RUNS_ON("The line number runs on, as in a range, so no finding is matched at:"),
    LINE_ALONE("", "With the line alone"),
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
    DECLINE_WITHOUT_PLACE(
        "Without a `path:line`, so matched to no finding. The lines below a `declined` one are read"
            + " as its reason:"),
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
      return (heading + " " + shownWith).strip() + reason;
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

    /** Whether {@code line} alone names it, by the review's rule. */
    boolean isNamedOn(String line) {
      return titled()
          && locator.forms().anyMatch(line::contains)
          && reading(line).clears(locator, subject().title());
    }

    private static FollowUpAnalyzer.ConversationDirectives reading(String line) {
      return new FollowUpAnalyzer.ConversationDirectives(List.of(line), List.of());
    }

    /**
     * Where its {@code path:line} ends in {@code text}, or -1. One behind a longer path is another
     * file's, unless the review will act on this finding for it.
     */
    int endIn(String text) {
      for (var form : locator.forms().toList()) {
        for (int at = text.indexOf(form); at >= 0; at = text.indexOf(form, at + 1)) {
          int end = at + form.length();
          if ((end == text.length() || !Character.isDigit(text.charAt(end)))
              && (startsPath(text, at) || (open() && isNamedOn(text)))) {
            return end;
          }
        }
      }
      return -1;
    }

    /** Whether the line number goes on in {@code text}, so that the review reads no line. */
    boolean runsOnIn(String text) {
      return !reading(text).namesPathAndLine(locator, titled() ? subject().title() : "")
          && !TITLE_FOLLOWS.matcher(text.substring(endIn(text))).lookingAt();
    }

    /** Whether {@code place}, a {@code path:line} or a file, is in its file. */
    boolean isInFileOf(String place) {
      var named = place + ":";
      return locator
          .forms()
          .map(form -> named.indexOf(form.substring(0, form.lastIndexOf(':') + 1)))
          .anyMatch(at -> at >= 0 && startsPath(named, at));
    }

    private static boolean startsPath(String text, int at) {
      int start = at;
      while (start > 0 && !endsWord(text.charAt(start - 1))) {
        start--;
      }
      var prefix = text.substring(start, at);
      return PATH_PREFIXES.contains(prefix) || FILES_ADDRESS.matcher(prefix).matches();
    }

    private static boolean endsWord(char c) {
      return Character.isWhitespace(c) || BEFORE_PATH.indexOf(c) >= 0;
    }

    String posted() {
      return locator.posted();
    }

    String name() {
      return MarkdownSafe.codeSpan(subject().file() + ":" + subject().line());
    }

    String described() {
      var named = name() + " — " + MarkdownSafe.inline(subject().title());
      var status = Objects.requireNonNullElse(row.status().value(), "");
      return open() ? named : named + " (" + STATUSES.getOrDefault(status, "not open") + ")";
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

  /** Each directive's own line, as {@link #lineOf} resolves it for a {@code resolved} one. */
  private final List<String> directiveLines = new ArrayList<>();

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
   * The acknowledgement for {@code body}, or empty when nothing is on record to read it against.
   */
  static Optional<String> ack(
      String body, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    if (rows.isEmpty()) {
      return Optional.empty();
    }
    var feedback = new DirectiveFeedback(body, botIdentity, rows);
    feedback.match();
    feedback.answerAll();
    return Optional.of(feedback.render());
  }

  /** The open findings {@code question} names by place, for the model that answers it. */
  static String openNamedIn(
      String question, BotIdentity botIdentity, Collection<FindingLedger.Row> rows) {
    var named =
        new DirectiveFeedback(question, botIdentity, rows)
            .onRecord.stream()
                .filter(known -> known.open() && known.titled() && known.endIn(question) >= 0)
                .limit(MAX_LISTED)
                .map(Known::subject)
                .map(s -> s.file() + ":" + s.line() + " — " + s.title())
                .map(line -> "\n- " + MarkdownSafe.oneLine(line))
                .collect(Collectors.joining());
    return named.isEmpty() ? "" : "Open findings of yours that the message names:" + named;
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
      if (canBeOffered(known)
          && (isDeclined(known)
              || directives.clears(subject.file(), subject.line(), subject.title()))) {
        matched.add(known);
        list(isDeclined(known) ? Part.DECLINE : Part.CLOSE, known.described());
      }
    }
  }

  /** Resolves each directive's own line before answering, so {@link #isMatchedBy} sees them all. */
  private void answerAll() {
    var othersByUse =
        uses.stream()
            .map(use -> use.others().lines().map(String::stripTrailing).distinct().toList())
            .toList();
    for (var i = 0; i < uses.size(); i++) {
      var use = uses.get(i);
      directiveLines.add(
          RESOLVED.equals(use.word())
              ? lineOf(use.naming(), use.wrapped(), othersByUse.get(i))
              : use.naming());
    }
    for (var i = 0; i < uses.size(); i++) {
      answer(uses.get(i), directiveLines.get(i), othersByUse.get(i));
    }
  }

  /**
   * Answers a directive: its own line in full, by what is on record at the first place it names,
   * and every other place and line by no more than {@link #answerAside}. For a {@code resolved} one
   * whose line gives no place, a {@code ?}-ending line wrapped below it that names a finding on
   * record, or else the first line of its text that gives a place and is not a question naming no
   * finding on record, stands for it.
   */
  private void answer(FollowUpAnalyzer.DirectiveUse use, String text, List<String> others) {
    var places = placesOn(text);
    var named = FollowUpAnalyzer.firstPlaceIn(text);
    var offer = new Offer(use.read() ? Part.OTHER_TITLE : Part.LISTED, use.word());
    if (!places.isEmpty()) {
      var first = places.firstEntry().getValue();
      boolean matches = places.values().stream().anyMatch(place -> isMatchedBy(text, place));
      for (var place : places.values()) {
        if (!matches && place.equals(first)) {
          answerFirst(text, place, offer);
        } else {
          answerAside(text, place, offer);
        }
      }
    } else if (named.isPresent()) {
      answerInFile(use.word(), named.get().locator(), text);
    } else {
      answerWithoutLine(use);
    }
    others.forEach(line -> answerBelow(use.word(), line));
  }

  /**
   * The line that names the finding of a {@code resolved} directive: its own, or a {@code ?}-ending
   * line wrapped below a bare one when it names a finding on record, or else the first of {@code
   * others} that opens with a place or has a finding at one, skipping lines ending in {@code ?}
   * unless they name a finding on record.
   */
  private String lineOf(String own, String wrapped, List<String> others) {
    if (FollowUpAnalyzer.firstPlaceIn(own).isPresent() || !placesOn(own).isEmpty()) {
      return own;
    }
    if (namesKnown(wrapped)) {
      return wrapped;
    }
    var statements =
        others.stream().filter(line -> !line.endsWith("?") || namesKnown(line)).toList();
    return statements.stream()
        .filter(DirectiveFeedback::opensWithAPlace)
        .findFirst()
        .or(() -> statements.stream().filter(line -> !placesOn(line).isEmpty()).findFirst())
        .orElse(own);
  }

  private boolean namesKnown(String line) {
    return onRecord.stream().anyMatch(known -> known.isNamedOn(line));
  }

  private static boolean opensWithAPlace(String line) {
    return FollowUpAnalyzer.firstPlaceIn(line)
        .filter(place -> LEAD.matcher(line.substring(0, place.start())).matches())
        .isPresent();
  }

  /** The findings on record at each place {@code text} names, by where the place ends. */
  private TreeMap<Integer, List<Known>> placesOn(String text) {
    var places = new TreeMap<Integer, List<Known>>();
    for (var known : onRecord) {
      int end = known.endIn(text);
      if (end >= 0) {
        places.computeIfAbsent(end, _ -> new ArrayList<>()).add(known);
      }
    }
    places.replaceAll((_, place) -> ofLongestPath(place, text));
    return places;
  }

  /**
   * Answers a line around a directive of {@code word}, which is part of its reason or a note, by
   * the place it opens with. A {@code resolved} comment names findings on every line.
   */
  private void answerBelow(String word, String line) {
    var part = DECLINED.equals(word) ? Part.NOT_READ : Part.OTHER_TITLE;
    var places = placesOn(line);
    if (places.isEmpty() || line.endsWith("?")) {
      return;
    }
    var first = places.firstEntry();
    int start = Math.max(0, first.getKey() - first.getValue().getFirst().posted().length());
    var lead = LEAD.matcher(line.substring(0, start));
    if (lead.matches()) {
      var own = lead.group(1) == null ? word : lead.group(1).toLowerCase(Locale.ROOT);
      answerAside(line, first.getValue(), new Offer(part, own));
    }
  }

  /**
   * Offers the directive for an open finding at {@code place}, which a line names beside what it is
   * about. Nothing is said against such a line: it may well be a sentence.
   */
  private void answerAside(String text, List<Known> place, Offer offer) {
    boolean isReason = offer.part() == Part.NOT_READ;
    if ((isReason || !listNotOpen(text, place, offer))
        && place.stream().noneMatch(matched::contains)
        && !place.getFirst().runsOnIn(text)) {
      offer(place, offer);
    }
  }

  /** Those of the longest path, which leaves the least before it, and those {@code text} names. */
  private static List<Known> ofLongestPath(List<Known> found, String text) {
    int longest = found.stream().mapToInt(k -> k.subject().file().length()).max().orElse(0);
    return found.stream()
        .filter(k -> k.subject().file().length() == longest || k.isNamedOn(text))
        .toList();
  }

  /**
   * Whether an open finding of {@code place} is what the directive's own line names: it is matched,
   * and by this line, or by no directive's line, when a {@code resolved} comment gives its title on
   * another one, or the line gives no title.
   */
  private boolean isMatchedBy(String text, List<Known> place) {
    var named = place.stream().filter(known -> known.isNamedOn(text)).toList();
    if (!named.isEmpty()) {
      return named.stream().anyMatch(matched::contains);
    }
    return place.stream()
        .filter(matched::contains)
        .anyMatch(
            known ->
                directiveLines.stream().noneMatch(known::isNamedOn)
                    || text.substring(known.endIn(text))
                        .codePoints()
                        .noneMatch(Character::isLetter));
  }

  /** Answers a directive by the findings at the place it is about, none of which it matched. */
  private void answerFirst(String text, List<Known> place, Offer offer) {
    var first = place.getFirst();
    var titled = place.stream().filter(Known::titled).toList();
    boolean runsOn = first.runsOnIn(text);
    if (first.shared()) {
      list(Part.AMBIGUOUS, MarkdownSafe.codeSpan(first.posted()));
    } else if (titled.isEmpty()) {
      list(Part.WITHOUT_TITLE, first.name());
    } else if (!listNotOpen(text, place, offer)) {
      if (runsOn) {
        list(Part.RUNS_ON, first.name());
      }
      if (titled.stream().noneMatch(Known::open)) {
        titled.forEach(known -> list(Part.NOT_OPEN_THERE, known.described()));
      } else if (!runsOn && place.stream().anyMatch(matched::contains)) {
        list(Part.TITLE_NOT_THERE, first.name());
      }
    }
    if (!offer(place, runsOn ? new Offer(Part.LINE_ALONE, offer.word()) : offer)) {
      listOpenUnder(offer.word());
    }
  }

  /**
   * Lists the closed findings of {@code place} that {@code text} names, and says whether there are
   * any. One whose title is part of an open one's that the text names is not meant.
   */
  private boolean listNotOpen(String text, List<Known> place, Offer offer) {
    var named = place.stream().filter(known -> known.isNamedOn(text)).toList();
    if (named.stream().anyMatch(matched::contains)) {
      return false;
    }
    var closed = named.stream().filter(known -> !known.open()).toList();
    for (var known : closed) {
      var part = isDeclined(known) ? Part.NOT_OPEN_DECLINED : Part.NOT_OPEN_RESOLVED;
      list(offer.part() == Part.OTHER_TITLE ? part : Part.NOT_OPEN_THERE, known.described());
    }
    return !closed.isEmpty();
  }

  private boolean isDeclined(Known known) {
    var subject = known.subject();
    return directives.declines(subject.file(), subject.line(), subject.title());
  }

  /** Answers a directive with no {@code path:line}, which may still name a file. */
  private void answerWithoutLine(FollowUpAnalyzer.DirectiveUse use) {
    var said = WORD.splitAsStream(use.naming()).skip(1).collect(Collectors.joining(" "));
    var file = said.split("[\\s`]", 2)[0];
    if (onRecord.stream().anyMatch(known -> known.isInFileOf(file))) {
      answerInFile(use.word(), file, "");
    } else {
      list(
          DECLINED.equals(use.word()) ? Part.DECLINE_WITHOUT_PLACE : Part.WITHOUT_PLACE,
          quoted(use.word() + " " + said));
      listOpenUnder(use.word());
    }
  }

  /**
   * Answers {@code named}, at which nothing is on record, by the findings of its file: those still
   * open, and, when {@code text} gives it as a range, the closed ones no open one is beside there.
   */
  private void answerInFile(String word, String named, String text) {
    var inFile = ofLongestPath(onRecord.stream().filter(k -> k.isInFileOf(named)).toList(), "");
    var range = RANGE.matcher(text.substring(Math.max(0, text.indexOf(named))));
    boolean isRange = range.lookingAt();
    boolean runsOn =
        isRange || !(text.isEmpty() || Character.isDigit(named.charAt(named.length() - 1)));
    var notThere = runsOn ? Part.RUNS_ON : Part.OTHER_LINE;
    list(inFile.isEmpty() ? Part.NOTHING : notThere, quoted(named));
    if (isRange) {
      int from = Integer.parseInt(range.group(1));
      int to = Integer.parseInt(range.group(2));
      var inside =
          inFile.stream()
              .filter(Known::titled)
              .filter(known -> known.subject().line() >= from && known.subject().line() <= to)
              .toList();
      if (inside.stream().noneMatch(Known::open)) {
        inside.forEach(known -> list(Part.NOT_OPEN_THERE, known.described()));
      }
    }
    if (!offer(inFile, new Offer(Part.SAME_FILE, word))) {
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
  private boolean offer(List<Known> findings, Offer offer) {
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
      uses.stream().findFirst().ifPresent(use -> listOpenUnder(use.word()));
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
      offer(open, new Offer(Part.OPEN, word));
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
    var blocks =
        offered.stream()
            .filter(entry -> isWhole(entry.getKey().subject()))
            .map(entry -> directive(entry.getValue().word(), entry.getKey()))
            .toList();
    if (!blocks.isEmpty()) {
      section(part.over(offered.stream().anyMatch(e -> DECLINED.equals(e.getValue().word()))));
      int left = offered.size() - append(blocks, MAX_DIRECTIVES);
      if (left > 0) {
        section(left + " not shown here." + COPY_HINT);
      }
    } else if (!offered.isEmpty()) {
      section((part.heading + " The directive is too long to show here.").strip() + COPY_HINT);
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
