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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * All {@code resolved} and {@code declined} directives in one PR conversation comment. Each {@code
 * declined} directive owns only its own naming lines and the reason lines up to the next directive.
 * A comment with only {@code resolved} directives reads the whole body; in a mixed comment, {@code
 * resolved} reads everything except the {@code declined} directives' own naming and reason lines
 * ({@link #withoutDeclines}), so findings listed above a {@code resolved} mention still clear while
 * declined findings and reasons stay out. When the same finding is named by both verbs in one
 * comment, {@code declined} wins so a decline cannot be skipped by {@code resolved} without its
 * re-check.
 */
record ConversationDirectives(List<String> clears, List<Decline> declines) {

  ConversationDirectives {
    clears = List.copyOf(clears);
    declines = List.copyOf(declines);
  }

  static ConversationDirectives of(String body, BotIdentity botIdentity) {
    if (body == null) {
      return new ConversationDirectives(List.of(), List.of());
    }
    var text = withoutMentionGuard(body);
    var lines = List.of(text.split("\n", -1));
    var lineStarts = lineStarts(text);
    var spans = directiveSpans(text, lines, lineStarts, botIdentity);
    boolean hasClear = false;
    var declines = new ArrayList<Decline>();
    for (var i = 0; i < spans.size(); i++) {
      var span = spans.get(i);
      if (span.clear()) {
        hasClear = true;
      } else {
        declines.add(
            new Decline(
                namingText(ownNaming(text, lineStarts, spans, i)),
                linesBelow(lines, spans, i).strip()));
      }
    }
    if (!hasClear) {
      return new ConversationDirectives(List.of(), declines);
    }
    var read = declines.isEmpty() ? text : withoutDeclines(text, lineStarts, spans);
    return new ConversationDirectives(List.of(namingText(read)), declines);
  }

  boolean clears(String file, int line, String anchor) {
    return clears(Locator.of(file, line), anchor);
  }

  boolean clears(Locator locator, String anchor) {
    return !declines(locator, anchor)
        && clears.stream().anyMatch(naming -> locator.isNamedWithContentIn(naming, anchor));
  }

  boolean declines(String file, int line, String anchor) {
    return declines(Locator.of(file, line), anchor);
  }

  boolean declines(Locator locator, String anchor) {
    return declines.stream()
        .anyMatch(decline -> locator.isNamedWithContentIn(decline.naming(), anchor));
  }

  boolean namesPathAndLine(Locator locator, String anchor) {
    return clears.stream().anyMatch(naming -> locator.isNamedIn(naming, anchor))
        || declines.stream().anyMatch(decline -> locator.isNamedIn(decline.naming(), anchor));
  }

  /**
   * Compiled clear directives, one per {@link BotIdentity}. A deployment has exactly one identity,
   * so this holds a single entry in production; caching it here keeps the pattern compiled once per
   * config rather than once per comment while letting the static directive predicates stay shared
   * with {@link MaintainerReplyService}.
   */
  private static final Map<BotIdentity, Pattern> CLEAR_DIRECTIVES = new ConcurrentHashMap<>();

  /** Compiled decline directives, cached per {@link BotIdentity} exactly as the clear ones are. */
  private static final Map<BotIdentity, Pattern> DECLINE_DIRECTIVES = new ConcurrentHashMap<>();

  /** Compiled clear+decline directives, cached per {@link BotIdentity}. */
  private static final Map<BotIdentity, Pattern> CONVERSATION_DIRECTIVES =
      new ConcurrentHashMap<>();

  /** The word that makes a mention the clearing directive ({@link #clearDirective}). */
  static final String CLEAR_WORD = "resolved";

  /** The word that makes a mention the decline directive ({@link #declineDirective}). */
  static final String DECLINE_WORD = "declined";

  /**
   * The directive a maintainer writes in a PR conversation comment to clear findings the review
   * threads cannot reach. Mirrors the {@code @thrillhousebot <word>} mention form every other
   * command uses, but deliberately spells the word {@code resolved} rather than {@code resolve}, so
   * it is not the existing {@code /resolve} command (which resolves GitHub review threads) under a
   * second name — {@code TriggerDetector}'s {@code resolve} pattern ends in a word boundary and
   * therefore does not fire on {@code resolved}.
   *
   * <p>The mention names come from the configured bot logins ({@link BotIdentity#mentionNames}),
   * not a hardcoded slug, so an install whose GitHub App runs under a different login still
   * recognizes its maintainers' directives (#679). Each name is {@link Pattern#quote}d — a login is
   * data, never regex. The leading anchor requires the {@code @} to open the comment or follow a
   * non-word character, the way a GitHub mention is written — an email address's local part
   * ("root@thrillhousebot resolved …") never mentions the bot and must not clear anything.
   *
   * <p>The separator admits Unicode space separators ({@code \p{Zs}}) alongside {@code \s}: pasted
   * text carries non-breaking spaces, and a directive is a directive whichever space the maintainer
   * pasted. The interrogative guard additionally skips format characters ({@code \p{Cf}}): a
   * zero-width character smuggled before the {@code ?} must not turn a question into a clearing
   * order — the same over-clear direction the locator guards already refuse (#654). The asymmetry
   * is deliberate: a format character <em>inside the separator</em> still fails the match, which
   * merely holds the finding — the safe direction.
   *
   * <p>The trailing lookahead rejects the interrogative: a word boundary holds before {@code ?}, so
   * "@thrillhousebot resolved? `src/A.java:10` — SQL injection" — a maintainer <em>asking</em>
   * whether a finding was fixed, while quoting it well enough to name it — otherwise parses as an
   * instruction and closes the very finding the question is about. Asking is not deciding, and this
   * is the over-clear direction, so a token immediately followed by a question mark (whitespace
   * aside) is not a directive. The lookahead cannot skip past the naming, so a genuine directive
   * that happens to end in a question ("…— fixed in abc123, ok?") still counts.
   */
  private static Pattern clearDirective(BotIdentity botIdentity) {
    return CLEAR_DIRECTIVES.computeIfAbsent(
        botIdentity, identity -> directive(identity, CLEAR_WORD));
  }

  /**
   * The directive a maintainer writes in a PR conversation comment to <em>decline</em> a finding
   * the review threads cannot reach, with the reason on the lines that follow (#709). It is the
   * clearing directive's sibling — the same mention, the same anchoring, the same interrogative
   * guard — under a different word, so the two read as the two decisions they are: {@code resolved}
   * closes a finding with no re-check, {@code declined} records it justified and hands its reason
   * to the same re-check a reply on a thread gets ({@link FollowUpAnalyzer#recheckDeclines}).
   * {@code declined} rather than {@code decline} for the reason {@code resolved} is not {@code
   * resolve}: it is a statement about the finding, not a command to run, and no slash command
   * spells it.
   */
  private static Pattern declineDirective(BotIdentity botIdentity) {
    return DECLINE_DIRECTIVES.computeIfAbsent(
        botIdentity, identity -> directive(identity, DECLINE_WORD));
  }

  private static Pattern conversationDirective(BotIdentity botIdentity) {
    return CONVERSATION_DIRECTIVES.computeIfAbsent(
        botIdentity, identity -> directive(identity, "(" + CLEAR_WORD + "|" + DECLINE_WORD + ")"));
  }

  /** The directive pattern for one bot identity and one directive word; see the two callers. */
  private static Pattern directive(BotIdentity identity, String word) {
    return Pattern.compile(
        mention(identity) + "[\\s\\p{Zs}]+" + word + "\\b(?![\\s\\p{Zs}\\p{Cf}]*\\?)",
        Pattern.CASE_INSENSITIVE);
  }

  /** A mention of the bot under one of its names, as a pattern. */
  private static String mention(BotIdentity identity) {
    return "(?:^|[^\\w@])@(?:"
        + identity.mentionNames().stream().map(Pattern::quote).collect(Collectors.joining("|"))
        + ")";
  }

  /** Fenced code blocks, dropped before a conversation comment is read as a directive. */
  private static final Pattern FENCED_CODE = Pattern.compile("(?s)```.*?```|~~~.*?~~~");

  /** Markdown blockquote lines — what GitHub's "Quote reply" produces. */
  private static final Pattern BLOCKQUOTE_LINE = Pattern.compile("(?m)^[ \\t]*>.*$");

  /**
   * Inline code spans, dropped only when looking for the directive token itself. The delimiter is
   * {@code `+} rather than a single backtick so the double-backtick form documentation uses to show
   * a span that itself contains a backtick is recognized too.
   */
  private static final Pattern INLINE_CODE = Pattern.compile("`+[^`\\n]*`+");

  /**
   * Whether {@code body} <em>uses</em> the clearing directive, as opposed to quoting it. Shared
   * with {@link MaintainerReplyService} so the conversational-reply path recognizes exactly the
   * text {@link FollowUpAnalyzer} acts on.
   *
   * <p>The token is looked for in {@link #directiveText}: outside blockquotes, code fences <em>and
   * inline code</em>. Explaining the feature to a colleague — "comment {@code `@thrillhousebot
   * resolved src/A.java:10 — the title`}" — is documentation, not a decision, and a rule that fired
   * on it would let the project's own docs close findings. Marking up the directive is the
   * universal way to show rather than issue a command, so it is the line drawn here.
   */
  static boolean isClearDirective(String body, BotIdentity botIdentity) {
    return body != null && clearDirective(botIdentity).matcher(directiveText(body)).find();
  }

  /**
   * Whether {@code body} <em>uses</em> the decline directive rather than quoting it — the same
   * reading as {@link #isClearDirective}, for the same reasons, over {@link #declineDirective}.
   */
  static boolean isDeclineDirective(String body, BotIdentity botIdentity) {
    return body != null && declineDirective(botIdentity).matcher(directiveText(body)).find();
  }

  /**
   * One use of the decline directive in a comment: the line(s) the directive itself spans, which is
   * where it names the finding, and the reason written below it.
   *
   * <p>The naming is confined to the directive's own line(s) and the reason to the lines that
   * follow, up to the next directive, for two reasons a whole-comment reading cannot serve. The
   * directive line names the finding by its title, and the title is the bot's own text about the
   * defect — "check-then-insert race", say — not the maintainer's premise, so it must never reach
   * {@link RebuttalContradiction} as the reason, or a finding argues against itself. And one
   * comment may decline several findings, each with its own reason: a reason read as "the whole
   * comment minus the directive lines" would hand finding A's re-check the claim made for finding
   * B, and a contradiction in B's reason would re-open A. Quoted blocks and inline code are not
   * dropped from the reason: the re-check strips them itself, in the same way it strips them from a
   * reply on a thread, so the two paths read one text.
   *
   * @param naming the directive's own line(s) as {@link #namingText}, matched against the finding
   * @param reason the lines below the directive up to the next one, stripped; empty when none
   */
  record Decline(String naming, String reason) {}

  private record DirectiveSpan(boolean clear, int firstLine, int lastLine, int at) {}

  /** Where each directive of {@code text} stands, in order. */
  private static List<DirectiveSpan> directiveSpans(
      String text, List<String> lines, int[] lineStarts, BotIdentity botIdentity) {
    var masked = quotedTextBlanked(text);
    var spans = new ArrayList<DirectiveSpan>();
    var matches = conversationDirective(botIdentity).matcher(masked);
    while (matches.find()) {
      // The match opens on the character before the '@' (or at the start of the text), which for
      // a directive that begins a line is the previous line's feed; the directive's first line is
      // the mention's own.
      var at = masked.indexOf('@', matches.start());
      var clear = CLEAR_WORD.equalsIgnoreCase(matches.group(1));
      spans.add(
          new DirectiveSpan(
              clear,
              lineAt(lineStarts, at),
              namingLine(text, lines, lineStarts, matches.end()),
              at));
    }
    return spans;
  }

  /**
   * The line that stands for the reason in the directives the bot shows ({@link
   * DirectiveFeedback}). Pasted as it is, it gives none, so the decline counts as a bare one.
   */
  static final String REASON_PLACEHOLDER = "<why this is not a problem>";

  /** The lines between directive {@code i} and the next one, a {@link #REASON_PLACEHOLDER} out. */
  private static String linesBelow(List<String> lines, List<DirectiveSpan> spans, int i) {
    var afterLast = spans.get(i).lastLine() + 1;
    // Two directives on one line share it: the second opens where the first's line ends.
    var next =
        i + 1 < spans.size() ? Math.max(afterLast, spans.get(i + 1).firstLine()) : lines.size();
    return lines.subList(afterLast, next).stream()
        .filter(line -> !REASON_PLACEHOLDER.equals(line.strip()))
        .collect(Collectors.joining("\n"));
  }

  /**
   * One directive of a conversation comment as its acknowledgement answers it ({@link
   * DirectiveFeedback}): which one, and where it may name a finding. It decides nothing; what a
   * comment clears or declines is read from {@link ConversationDirectives} alone.
   *
   * @param word {@code resolved} or {@code declined}
   * @param read whether it is a directive; {@code false} for a line that opens with the word and
   *     goes on with a {@code path:line}, as a directive would, but not right after the mention
   * @param naming its own line(s) as {@link #namingText}
   * @param others the lines below it up to the next directive: for {@code declined} its reason, for
   *     {@code resolved} more lines it names findings on, which for the comment's first one are
   *     also those above every directive
   */
  record DirectiveUse(String word, boolean read, String naming, String others) {}

  /**
   * Every directive in {@code body}, or, in a comment with none, the lines meant as one that no
   * review reads as one ({@link #listUnderMention}).
   */
  static List<DirectiveUse> directiveUses(String body, BotIdentity botIdentity) {
    var text = withoutMentionGuard(body);
    var lines = List.of(text.split("\n", -1));
    var lineStarts = lineStarts(text);
    var spans = directiveSpans(text, lines, lineStarts, botIdentity);
    if (spans.isEmpty()) {
      return listUnderMention(text, botIdentity);
    }
    var above = String.join("\n", lines.subList(0, spans.getFirst().firstLine()));
    var uses = new ArrayList<DirectiveUse>();
    for (var i = 0; i < spans.size(); i++) {
      var naming = namingText(ownNaming(text, lineStarts, spans, i));
      var below = linesBelow(lines, spans, i);
      if (spans.get(i).clear()) {
        uses.add(new DirectiveUse(CLEAR_WORD, true, naming, namingText(above + "\n" + below)));
        above = "";
      } else {
        uses.add(new DirectiveUse(DECLINE_WORD, true, naming, namingText(below)));
      }
    }
    return uses;
  }

  /**
   * The lines meant as directives under a mention that stands alone. Any other text of the author's
   * makes the comment a question for the model, and so does a line that ends in one; an indented
   * line below an item is part of the item.
   */
  private static List<DirectiveUse> listUnderMention(String text, BotIdentity botIdentity) {
    var mention =
        Pattern.compile(mention(botIdentity) + "\\b", Pattern.CASE_INSENSITIVE)
            .matcher(quotedTextBlanked(text));
    var written = blanked(text, List.of(FENCED_CODE, BLOCKQUOTE_LINE));
    if (!mention.find() || hasWords(written.substring(0, mention.start()))) {
      return List.of();
    }
    var uses = new ArrayList<DirectiveUse>();
    for (var line : written.substring(mention.end()).lines().toList()) {
      var item = unreadUse(line);
      uses.addAll(item);
      if (line.stripTrailing().endsWith("?")
          || (item.isEmpty()
              && hasWords(line)
              && (uses.isEmpty() || !Character.isWhitespace(line.charAt(0))))) {
        return List.of();
      }
    }
    return uses;
  }

  private static boolean hasWords(String text) {
    return text.codePoints().anyMatch(Character::isLetterOrDigit);
  }

  /**
   * A line that opens with a directive's word, whatever bullet, number, task box or punctuation
   * comes before it. One in backticks is documentation, as a marked up directive is.
   */
  private static final Pattern UNREAD_DIRECTIVE =
      Pattern.compile(
          "[^\\p{L}`]{0,16}(?:\\[x])?[^\\p{L}`]{0,4}"
              + "(resolved|declined)\\b[*_:,]{0,4}[\\s\\p{Zs}](.*)",
          Pattern.CASE_INSENSITIVE);

  /** {@code line} when it is meant as a directive: its word, then at once a {@link Place}. */
  private static List<DirectiveUse> unreadUse(String line) {
    var item = UNREAD_DIRECTIVE.matcher(line.stripTrailing());
    if (!item.matches()) {
      return List.of();
    }
    var named = namingText(item.group(2));
    var place = firstPlaceIn(named);
    return place.isEmpty() || hasWords(named.substring(0, place.get().start()))
        ? List.of()
        : List.of(
            new DirectiveUse(
                item.group(1).toLowerCase(Locale.ROOT), false, namingText(line.strip()), ""));
  }

  /**
   * A {@code path:line} as a comment writes it, whatever stands behind it.
   *
   * @param start where the text it is written in starts, a code span's opening backtick included
   */
  record Place(int start, String locator) {}

  /** A code span's content, or text with no blank and nothing that sets it off from a path. */
  private static final Pattern PLACE_TEXT = Pattern.compile("`([^`\\n]+)`|[^\\s\\p{Zs}`*\"'<>]+");

  /**
   * The first {@code path:line} in {@code namingText}, for telling a maintainer what was read where
   * no finding is. A web address, a host with its port and a time of day are none ({@link
   * #mayBeFile}). Never a naming: a finding is named by a {@link Locator} looked for in the text.
   */
  static Optional<Place> firstPlaceIn(String namingText) {
    var texts = PLACE_TEXT.matcher(namingText);
    while (texts.find()) {
      var text = texts.group(1) == null ? texts.group() : texts.group(1);
      var line = LINE_NUMBER.matcher(text);
      var path = line.find() ? text.substring(0, line.start()) : "";
      if (mayBeFile(path)) {
        boolean runsOn = line.end() < text.length() && Locator.continuesLocator(text, line.end());
        var from = OPENED.matcher(path).find() ? 1 : 0;
        return Optional.of(
            new Place(texts.start(), text.substring(from, runsOn ? text.length() : line.end())));
      }
    }
    return Optional.empty();
  }

  /**
   * Whether {@code path}, written before a line number, reads as a file and not as a host: it has a
   * directory, an extension or, as {@code Dockerfile} has, a capital.
   */
  private static boolean mayBeFile(String path) {
    return !path.contains("://")
        && !path.endsWith(":")
        && path.codePoints().anyMatch(Character::isLetter)
        && path.codePoints().anyMatch(c -> c == '/' || c == '.' || Character.isUpperCase(c));
  }

  private static final Pattern LINE_NUMBER = Pattern.compile(":\\d+");

  /** A path in brackets that do not close in it, as a sentence or a link sets it off. */
  private static final Pattern OPENED = Pattern.compile("^[(\\[][^)\\]]*$");

  /**
   * Every use of the decline directive in {@code body}, in order. The directive is located over the
   * body with its quoted text blanked in place ({@link #quotedTextBlanked}) rather than dropped, so
   * a match's offsets are offsets into the body itself and the lines it spans can be told from the
   * lines around it. A match may span two lines — the separator between the mention and the word
   * admits a line feed — and a directive may wrap once more after the word ({@link #namingLine});
   * every line it touches is the directive's, none of them the reason's, so the finding's title
   * cannot survive into the reason on a line break.
   */
  static List<Decline> conversationDeclines(String body, BotIdentity botIdentity) {
    return ConversationDirectives.of(body, botIdentity).declines();
  }

  /**
   * The last line of a directive whose word ends at {@code wordEnd}: the word's own line, or, when
   * nothing follows the word on it, the next line with text. A maintainer who wraps after the word
   * puts the {@code path:line} and title on that line, and it is the directive's — the naming is
   * read from it and the reason begins below it — the same way the line before the word is the
   * directive's when the wrap comes before it. Without this the wrapped naming fell into the
   * reason, the directive named nothing and did nothing, and the acknowledgement, which sees the
   * locator wherever it sits in the comment, had promised a decline the review then never applied.
   */
  private static int namingLine(String body, List<String> lines, int[] lineStarts, int wordEnd) {
    var lineEnd = body.indexOf('\n', wordEnd);
    var last = lineAt(lineStarts, wordEnd - 1);
    if (!body.substring(wordEnd, lineEnd < 0 ? body.length() : lineEnd).isBlank()) {
      return last;
    }
    var next = last + 1;
    while (next < lines.size() && lines.get(next).isBlank()) {
      next++;
    }
    return next < lines.size() ? next : last;
  }

  /** The 0-based line {@code index} falls on in {@code text}: the line feeds before it. */
  private static int lineAt(int[] lineStarts, int index) {
    var found = Arrays.binarySearch(lineStarts, index);
    return found >= 0 ? found : -found - 2;
  }

  /**
   * {@code text} with every {@code declined} directive's own naming and reason lines blanked in
   * place (line feeds kept), so {@code resolved} directives in a mixed comment read everything else
   * — including findings listed above the {@code resolved} mention — without ever reading a {@code
   * declined} directive's finding or reason.
   */
  private static String withoutDeclines(String text, int[] lineStarts, List<DirectiveSpan> spans) {
    var kept = new StringBuilder(text);
    for (var i = 0; i < spans.size(); i++) {
      if (!spans.get(i).clear()) {
        var start = declineStart(lineStarts, spans, i);
        blank(kept, start, declineEnd(text, lineStarts, spans, i, start));
      }
    }
    return kept.toString();
  }

  /** Where directive {@code i} starts: its line, or its mention on a line it shares. */
  private static int declineStart(int[] lineStarts, List<DirectiveSpan> spans, int i) {
    var span = spans.get(i);
    return i > 0 && spans.get(i - 1).lastLine() == span.firstLine()
        ? span.at()
        : lineStarts[span.firstLine()];
  }

  /** Where the reason of directive {@code i} ends: at the next directive, or with the text. */
  private static int declineEnd(
      String text, int[] lineStarts, List<DirectiveSpan> spans, int i, int start) {
    if (i + 1 >= spans.size()) {
      return text.length();
    }
    var span = spans.get(i);
    var next = spans.get(i + 1);
    // namingLine stops at or before next.firstLine(); <= and Math.max keep the slice valid
    // locally without inspecting namingLine.
    var boundary =
        next.firstLine() <= span.lastLine() ? next.at() : lineStarts[next.firstLine()] - 1;
    return Math.max(start, boundary);
  }

  /** Overwrites {@code text} from {@code start} to {@code end} with spaces, line feeds kept. */
  private static void blank(StringBuilder text, int start, int end) {
    for (var pos = start; pos < end; pos++) {
      if (text.charAt(pos) != '\n') {
        text.setCharAt(pos, ' ');
      }
    }
  }

  /**
   * The naming text of directive {@code i}: the lines its span covers, clipped to its own part of a
   * line it shares with a neighbouring directive. Without the clip, two directives on one line were
   * each named by the whole line, so each carried the other's locator and title, every finding on
   * the line collected two reasons, and two reasons read as the maintainer's second answer — the
   * re-check was skipped for a finding declined once (#823 review).
   */
  private static String ownNaming(String body, int[] lineStarts, List<DirectiveSpan> spans, int i) {
    var span = spans.get(i);
    var first = span.firstLine();
    var last = span.lastLine();
    var start = lineStarts[first];
    var end = last + 1 < lineStarts.length ? lineStarts[last + 1] - 1 : body.length();
    var clipped = false;
    if (i > 0 && spans.get(i - 1).lastLine() == first) {
      start = span.at();
      clipped = true;
    }
    if (i + 1 < spans.size() && spans.get(i + 1).firstLine() == last) {
      end = spans.get(i + 1).at();
      clipped = true;
    }
    var naming = body.substring(start, end);
    return clipped ? naming.strip() : naming;
  }

  /**
   * The offset each line of {@code text} starts at, in order. Built once per comment so {@link
   * #lineAt} is a binary search: counting line feeds from the start of the body for every directive
   * made a comment dense with directives quadratic in its length, and a maintainer's comment is not
   * bounded by the diff (#823 review).
   */
  private static int[] lineStarts(String text) {
    var starts = new ArrayList<Integer>();
    starts.add(0);
    for (var i = 0; i < text.length(); i++) {
      if (text.charAt(i) == '\n') {
        starts.add(i + 1);
      }
    }
    return starts.stream().mapToInt(Integer::intValue).toArray();
  }

  /**
   * {@code body} with fenced code, blockquote lines and inline code spans overwritten by spaces,
   * one per character, line feeds kept — preserving offsets into the mention-guard-stripped text
   * shared with {@link #directiveText} and {@link ConversationDirectives#of}. The three passes run
   * in order, each over the text the previous one blanked.
   */
  private static String quotedTextBlanked(String body) {
    return blanked(body, List.of(FENCED_CODE, BLOCKQUOTE_LINE, INLINE_CODE));
  }

  private static String blanked(String body, List<Pattern> quotedText) {
    var masked = new StringBuilder(body);
    for (var quoted : quotedText) {
      var found = quoted.matcher(masked.toString());
      while (found.find()) {
        blank(masked, found.start(), found.end());
      }
    }
    return masked.toString();
  }

  /**
   * The comment body with quoted <em>blocks</em> removed: fenced code and blockquote lines.
   * Dropping blockquotes is what keeps GitHub's "Quote reply" from clearing findings — quoting the
   * summary's "Things to double-check" list reproduces every row verbatim, and matching inside it
   * would clear findings the maintainer never named.
   *
   * <p>Inline code is deliberately <em>kept</em> here: the summary prints each finding's locator as
   * {@code `path:line`}, so a maintainer who copies the row must still be naming the finding. This
   * is the text the locator and content are matched against, never the directive token.
   */
  static String namingText(String body) {
    // A name the bot posted as a code element (MarkdownSafe.codeSpan, a name holding a "|") reads
    // as the span it stands for when copied from the comment's source.
    return MarkdownProse.withCodeSpans(unquoted(body));
  }

  /**
   * Removes the zero-width space the bot posts after {@code @} ({@link MarkdownSafe}) so a mention
   * or title copied from the rendered page reads like the raw text.
   */
  private static String withoutMentionGuard(String body) {
    return body.replace("@\u200B", "@");
  }

  /**
   * {@code body} without fenced code and blockquote lines, with the mention guard a title copied
   * from the rendered page carries taken off. A code element stays as written: decoded, its
   * references could spell a directive the maintainer only quoted.
   */
  private static String unquoted(String body) {
    return withoutMentionGuard(
        BLOCKQUOTE_LINE.matcher(FENCED_CODE.matcher(body).replaceAll(" ")).replaceAll(" "));
  }

  /**
   * The text the directive token must appear in: {@link #withoutMentionGuard} with fenced code,
   * blockquote lines and inline code spans blanked in place ({@link #quotedTextBlanked}), and no
   * code element read back, so a directive quoted inside one stays a quote. Shared between {@link
   * #isClearDirective}, {@link #isDeclineDirective} and {@link ConversationDirectives#of} so
   * recognizing and parsing read the exact same text.
   */
  private static String directiveText(String body) {
    return quotedTextBlanked(withoutMentionGuard(body));
  }
}
