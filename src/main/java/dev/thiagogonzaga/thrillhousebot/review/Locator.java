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

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A finding's {@code path:line} as a comment read from GitHub holds it ({@link ReadBack}), in two
 * forms: as written, and as the bot posts it as a name ({@link MarkdownSafe#codeSpan}), without the
 * characters a posted name leaves out (an invisible character, a backtick, a run of blanks made
 * one). A comment copied from what the bot posted names the finding by the second; the two are one
 * form for every path that holds none of those characters. The comment that names it came in with
 * its runs of combining marks cut. {@link #namesLocator} and {@link #namesWholeLocator}, the two
 * lookups of a locator in a comment's text, take one of these and nothing else, and the only way to
 * make one is {@link #of}, from the path and the line: no caller can hand them a locator it joined
 * itself. A locator that is only compared with another held value (a key in a set) is not one of
 * these and stays a plain string.
 *
 * <p>Two paths that differ only past the bound read as one here, so a directive naming one names
 * the other as well; a file path with a run of more than {@code CombiningMarks.MAX_RUN} marks is
 * the cost. Two findings with different paths or lines whose locators post as one name are named by
 * no conversation directive ({@link FollowUpAnalyzer#sharedAcrossRounds}): a title is matched as a
 * part of the comment, so one title can be read inside the other's. Two findings with the same path
 * and line are one locator, and a directive names them.
 */
final class Locator {

  private final String asRead;
  private final String posted;

  private Locator(String asRead, String posted) {
    this.asRead = asRead;
    this.posted = posted;
  }

  static Locator of(String path, int line) {
    var written = path + ":" + line;
    // The line keeps the name visible, so codeSpan writes a span or a code element, and the
    // element reads back as a span of the same name.
    var span = MarkdownProse.withCodeSpans(MarkdownSafe.codeSpan(written));
    return new Locator(ReadBack.of(written), ReadBack.of(span.substring(1, span.length() - 1)));
  }

  /** The locator as written, with its runs of combining marks cut as a comment read back has. */
  String asRead() {
    return asRead;
  }

  /** The locator as the bot posts it for a reader to copy. */
  String posted() {
    return posted;
  }

  /** Each form a comment may name the finding by: as written, then as posted. */
  Stream<String> forms() {
    return Stream.of(asRead, posted).distinct();
  }

  /**
   * Whether {@code namingText} names the finding here by both this locator, whole, and {@code
   * anchor}, its own content: the naming both conversation directives require.
   */
  boolean isNamedWithContentIn(String namingText, String anchor) {
    return namesFinding(namingText, this, anchor);
  }

  /** Whether {@code namingText} names this locator, whole, whatever it says of the finding. */
  boolean isNamedIn(String namingText, String anchor) {
    return namesPathAndLine(namingText, this, anchor);
  }

  /** Whether {@code naming} carries this locator as a whole token ({@link #namesWholeLocator}). */
  boolean isWholeIn(String naming) {
    return namesWholeLocator(naming, this);
  }

  /**
   * The shape every locator has — a path, a colon, a line number. Only ever used to prove a
   * <em>negative</em>; see {@link #namesALocator}.
   *
   * <p>Written as a lookbehind rather than the obvious {@code \S+:\d+}, which is the same predicate
   * but quadratic on this input. {@code :} is itself a {@code \S}, so in the obvious form every
   * colon gives the engine another way to split the same prefix and the body — arbitrary text from
   * a PR comment — drives the backtracking. The two forms accept exactly the same strings: {@code
   * \S+:\d+} matches iff some colon has a non-space character before it and a digit after it, which
   * is what this states directly, with no quantifier to backtrack over.
   */
  static final Pattern LOCATOR_SHAPE = Pattern.compile("(?<=\\S):\\d");

  /**
   * How much horizontal space may sit either side of a range's separator before the text stops
   * reading as one range. A separator is spaced off its operands by a character or two at most; a
   * longer run is two separate thoughts, and the bound keeps the scan over untrusted comment prose
   * linear.
   */
  private static final int MAX_RANGE_SPACING = 16;

  /**
   * Whether {@code body} names anything locator-shaped at all. This is a <em>necessary</em>
   * condition of {@link FollowUpAnalyzer#clearedInConversation}, never a sufficient one: clearing a
   * finding requires its exact {@code path:line}, so a comment carrying no {@code path:line} token
   * whatsoever provably clears nothing, while one that carries such a token may still match no
   * finding.
   *
   * <p>That asymmetry is the whole point. {@link MaintainerReplyService} answers a directive before
   * any review has run, with no prior round loaded and no findings to match against — it cannot
   * decide whether a clear will happen, and guessing would be worse than silence. It can, however,
   * state the one thing derivable from the comment alone: that a directive naming no locator will
   * clear nothing, so a maintainer who wrote the directive but forgot (or mistyped away) the
   * locator is told immediately rather than after the next review quietly changes nothing.
   *
   * <p>"Locator-shaped" has to mean the same thing here as it does at clearing time. Shape alone —
   * any {@code :<digit>} anywhere — counts {@code src/A.java:1-3} as a naming, and {@link
   * #namesLocator} then refuses to clear it, so the maintainer is promised a closure that never
   * comes. That is the promise-without-delivery this service exists to avoid, arrived at from the
   * other side, so the guards {@link #continuesLocator} and {@link #startsSpacedRange} apply here
   * too: a body names a locator when at least one locator-shaped token in it is whole.
   */
  static boolean namesALocator(String body) {
    return strongestNaming(body) == LocatorNaming.WHOLE;
  }

  /**
   * Whether the strongest locator-shaped naming in {@code body} is an ambiguous spaced range — the
   * one rejection an ack cannot stand behind. The documented {@code path:line — <title>} form with
   * a digit-leading title is spelled exactly like a spaced range, and telling them apart takes the
   * finding set, which the reply path does not have (#548): the clearing path resolves the
   * ambiguity by matching the text after the separator against the finding's own title ({@link
   * #separatorLeadsOwnContent}), so the ack for this shape must name the ambiguity rather than
   * claim no finding was named (#653).
   */
  static boolean namesOnlyAmbiguousRanges(String body) {
    return strongestNaming(body) == LocatorNaming.AMBIGUOUS_RANGE;
  }

  /** What {@link #namesALocator} and {@link #namesOnlyAmbiguousRanges} tell apart. */
  private enum LocatorNaming {
    WHOLE,
    AMBIGUOUS_RANGE,
    NONE
  }

  private static LocatorNaming strongestNaming(String body) {
    if (body == null) {
      return LocatorNaming.NONE;
    }
    var text = ConversationDirectives.namingText(body);
    var shapes = LOCATOR_SHAPE.matcher(text);
    var strongest = LocatorNaming.NONE;
    while (shapes.find()) {
      // The match starts at the ':'; the line number is the digit run after it. ASCII only, to
      // match the shape pattern's own \d and the clearing side: Character.isDigit accepts the
      // full-width digits, which continuesLocator reads as continuing the token rather than as the
      // line number, and a locator the two sides parse differently is one they disagree about.
      var after = shapes.start() + 1;
      while (after < text.length() && text.charAt(after) >= '0' && text.charAt(after) <= '9') {
        after++;
      }
      if (after >= text.length() || !continuesLocator(text, after)) {
        if (after < text.length() && startsSpacedRange(text, after)) {
          strongest = LocatorNaming.AMBIGUOUS_RANGE;
        } else {
          return LocatorNaming.WHOLE;
        }
      }
    }
    return strongest;
  }

  /**
   * The posted locators ({@link Locator#posted}) that two of {@code findings} with different paths
   * or lines share. A directive copied from what the bot posted for one of them reads the same for
   * the other, so neither is taken as named by a conversation directive: holding both is the safe
   * reading.
   */
  static Set<String> sharedPostedLocators(Stream<Locator> findings) {
    var written = new HashMap<String, Set<String>>();
    findings.forEach(
        locator ->
            written.computeIfAbsent(locator.posted(), k -> new HashSet<>()).add(locator.asRead()));
    return written.entrySet().stream()
        .filter(entry -> entry.getValue().size() > 1)
        .map(Map.Entry::getKey)
        .collect(Collectors.toSet());
  }

  /**
   * Whether {@code namingText} names the finding by both its whole locator and its own content —
   * the two-part naming both conversation directives require.
   */
  private static boolean namesFinding(String namingText, Locator locator, String anchor) {
    return printedForms(anchor)
        .anyMatch(form -> namesLocator(namingText, locator, form) && namingText.contains(form));
  }

  private static boolean namesPathAndLine(String namingText, Locator locator, String anchor) {
    return printedForms(anchor).anyMatch(form -> namesLocator(namingText, locator, form));
  }

  /**
   * The anchor as written, and as the summary's raw markdown carries it ({@link
   * MarkdownSafe#inline}): a comment built by copying the source, as an agent reading the comment
   * through the API does, holds the escaped form (#1463).
   */
  static Stream<String> printedForms(String anchor) {
    return Stream.of(anchor, MarkdownSafe.inline(anchor)).distinct();
  }

  /**
   * Whether {@code body} names {@code path:line} as a whole locator. A bare {@code contains} would
   * let a comment about {@code src/A.java:10} clear the distinct finding at {@code src/A.java:1},
   * whose locator is a prefix of it — an over-clear, and the direction that must never happen — so
   * a match the following character continues is skipped and the scan continues.
   *
   * <p>Rejecting only a following <em>digit</em> was too narrow: it left every other continuation
   * of the line-number token reading as a whole match. {@code src/A.java:10-12} (a maintainer
   * naming a range) and {@code src/A.java:10x} both cleared the finding at line 10, and a locator
   * whose printed form the summary never emits is not a naming this hatch may act on. The summary
   * prints {@code path:line} followed by a space, a backtick or an em dash, and the documented
   * directive form ({@code @thrillhousebot resolved path/to/File.java:42 — <title>}) is spelled the
   * same way, so no legitimate naming ends in one of these characters — under-clearing here only
   * leaves the finding held for one more round, which is the safe direction.
   *
   * <p>One spaced-range reading is overruled: the documented {@code path:line — <title>} form with
   * a title that opens with a digit ({@code src/A.java:1 — 2 call sites of this SQL injection}) is
   * spelled exactly like a spaced range, and it is the very form the summary prints (#653). Only
   * the clearing path can tell the two apart, because only it holds the finding: when the em dash
   * the summary prints is followed by this finding's full {@code anchor}, the comment is the
   * printed row itself — a range's end line is a number, not the finding's title — so the match
   * counts ({@link #separatorLeadsOwnContent}).
   */
  private static boolean namesLocator(String body, Locator named, String anchor) {
    return named.forms().anyMatch(locator -> findsForm(body, locator, anchor));
  }

  /** {@link #namesLocator} for one of a {@link Locator}'s forms, which is all it is handed. */
  private static boolean findsForm(String body, String locator, String anchor) {
    for (var at = body.indexOf(locator); at >= 0; at = body.indexOf(locator, at + 1)) {
      var after = at + locator.length();
      if (after >= body.length()) {
        return true;
      }
      if (!continuesLocator(body, after)
          && (!startsSpacedRange(body, after) || separatorLeadsOwnContent(body, after, anchor))) {
        return true;
      }
    }
    return false;
  }

  /** The separator the summary prints between a finding's locator and its title: the em dash. */
  private static final char PRINTED_SEPARATOR = '—';

  /**
   * Whether the text after a locator reads as the summary's own printed row: the em dash separator
   * followed by this finding's full content anchor, exactly as printed. Only {@link
   * #PRINTED_SEPARATOR} qualifies — a spaced hyphen or en dash is how a range is typed, and a range
   * whose end line happens to equal the title's leading digits ({@code :1 - 2 call sites …} for a
   * finding titled {@code 2 call sites …}) must stay a range; the summary never prints those
   * separators, so refusing them costs no printed-form naming. {@code ..} is git range syntax and
   * never the printed separator either, so a dotted range stays a range whatever follows it.
   *
   * <p>Only called on a spaced-range reading, which puts a separator character past the spacing —
   * {@code skipSpacing} is deterministic, so {@code at} lands on it and never past the end.
   */
  private static boolean separatorLeadsOwnContent(String body, int after, String anchor) {
    var at = skipSpacing(body, after);
    if (body.charAt(at) != PRINTED_SEPARATOR) {
      return false;
    }
    at = skipSpacing(body, at + 1);
    return body.startsWith(anchor, at);
  }

  /**
   * A line range whose separator is not adjacent to the line number: {@code :1 - 3}, {@code :1 –
   * 3}, {@code :1..3}. {@link #continuesLocator} catches only the adjacent spellings, and a range
   * is written both ways about equally often.
   *
   * <p>The trailing digit is what tells a range apart from the documented {@code path:line —
   * <title>} separator, which is spelled identically up to that point, so it is required rather
   * than optional: {@code :1 — SQL injection} still clears the finding. A title that opens with a
   * digit ({@code :1 — 2 call sites}) therefore reads as a range here; the clearing path recovers
   * that case by matching the text after the separator against the finding's own title ({@link
   * #separatorLeadsOwnContent}), and where no finding set is available the rejection stays — an
   * under-clear holds the finding one more round, whereas an over-clear drops it silently.
   *
   * <p>Written as a scan rather than a pattern so the separator test is literally {@link #isDash},
   * the one {@link #continuesLocator} applies to the adjacent spelling. An enumerated character
   * class drifts from the category test the moment either is edited, and the two guards disagreeing
   * about the same character means a dash rejected adjacent is accepted spaced — the over-clear
   * this exists to stop, arrived at through the fix for it.
   */
  private static boolean startsSpacedRange(String body, int after) {
    var at = skipSpacing(body, after);
    if (at < body.length() && isDash(body.charAt(at))) {
      at++;
    } else if (at + 1 < body.length() && body.charAt(at) == '.' && body.charAt(at + 1) == '.') {
      // The whole run, not two: 1...3 is git's own triple-dot range, and stopping at two would
      // leave the third dot where the end line is expected and read the range as a whole locator.
      while (at < body.length() && body.charAt(at) == '.') {
        at++;
      }
    } else {
      return false;
    }
    at = skipSpacing(body, at);
    return at < body.length() && Character.isDigit(body.charAt(at));
  }

  /**
   * Index of the first character at or after {@code from} that is not range spacing.
   *
   * <p>Spacing is every horizontal space, not just the ASCII one: a no-break space or a narrow
   * no-break space reaches comment text through copy-paste and locale-aware autocorrect, and a
   * separator this does not step over stops reading as a range and clears a finding the comment
   * only named the start of. Line terminators are deliberately excluded even though {@link
   * Character#isWhitespace} counts them — a {@code - 3} on the next line is a markdown list item,
   * and reading it as a range would under-clear on ordinary prose rather than on a range.
   */
  private static int skipSpacing(String body, int from) {
    var at = from;
    var limit = Math.min(body.length(), from + MAX_RANGE_SPACING);
    while (at < limit) {
      var c = body.codePointAt(at);
      if (!isHorizontalSpace(c)) {
        break;
      }
      at += Character.charCount(c);
    }
    return at;
  }

  /**
   * Whether code point {@code c} spaces text apart on one line. {@code isSpaceChar} misses only the
   * tab.
   *
   * <p>Format characters ({@code Cf}) count as spacing here, the same category {@link
   * #continuesLocator} counts as a continuation: an invisible character inside a range's spacing
   * ({@code :1 -<U+200B>3}) otherwise fails the trailing-digit test, the range stops being
   * recognized, and {@code :1} reads as a whole locator — the over-clear direction. Stepping over
   * it keeps the range reading, which at worst under-clears.
   */
  private static boolean isHorizontalSpace(int c) {
    return Character.isSpaceChar(c) || c == '\t' || Character.getType(c) == Character.FORMAT;
  }

  /**
   * Whether {@code c} extends the locator's line-number token rather than ending it: any letter or
   * digit, the {@code _} an identifier continues with, or any dash a line range continues with.
   *
   * <p>Every dash counts, not just the ASCII hyphen: smart-punctuation autocorrect rewrites a typed
   * {@code 1-3} to an en dash, and a range copied out of prose can carry an em dash or a minus
   * sign. Missing one of those clears a finding the comment only named the start of, which is the
   * over-clear direction this guard exists to stop; treating a dash that turns out not to be a
   * range as a continuation only under-clears, and the maintainer can say so again.
   *
   * <p>Format characters ({@code Cf}: a zero-width space or joiner, a soft hyphen, a BOM) count as
   * continuations too. They are neither letters nor dashes nor {@code Zs} space, so without this a
   * U+200B between the line number and the range dash left {@code :1} reading as a whole locator,
   * over-clearing the finding at line 1 even though the comment names a range. A soft hyphen is
   * what some editors insert at a hyphenation point, and the zero-width characters arrive by
   * copy-paste from rendered pages; reading them as continuations errs safe — the locator stops
   * being whole and the finding is held.
   *
   * <p>Classified by code point, not UTF-16 char: a supplementary-plane {@code Cf} such as U+E0001
   * arrives as a surrogate pair, and {@code Character.getType(char)} on either half reports a
   * surrogate rather than {@code FORMAT}, which would let an astral format character end the token
   * and over-clear the same way.
   */
  static boolean continuesLocator(String body, int at) {
    var c = body.codePointAt(at);
    return Character.isLetterOrDigit(c)
        || c == '_'
        || isDash(c)
        || Character.getType(c) == Character.FORMAT;
  }

  /**
   * Whether {@code c} is a dash a line range may be written with — the whole {@code Pd} category
   * plus the minus sign, which Unicode files under {@code Sm} but readers and autocorrect treat as
   * a hyphen.
   *
   * <p>The category test rather than an enumeration: {@code Pd} holds a fullwidth hyphen-minus and
   * a wave dash as well as the four dashes anyone lists from memory, and a range typed on a CJK
   * keyboard is not a rarer input than one carrying an en dash from smart punctuation. Both places
   * that ask this question call here, so neither can drift into accepting a dash the other rejects.
   */
  private static boolean isDash(int c) {
    return Character.getType(c) == Character.DASH_PUNCTUATION || c == '−';
  }

  /**
   * Whether {@code naming} carries {@code locator} as a whole token: not continued after it (as
   * {@link #namesLocator} reads the end, with no spaced range) and not a longer path before it, so
   * {@code other/src/A.java:5} does not name {@code src/A.java:5}.
   */
  private static boolean namesWholeLocator(String naming, Locator named) {
    return named.forms().anyMatch(locator -> findsWholeForm(naming, locator));
  }

  /** {@link #namesWholeLocator} for one of a {@link Locator}'s forms, which is all it is handed. */
  private static boolean findsWholeForm(String naming, String locator) {
    for (var at = naming.indexOf(locator); at >= 0; at = naming.indexOf(locator, at + 1)) {
      var after = at + locator.length();
      var whole =
          (at == 0 || !isPathChar(naming.charAt(at - 1)))
              && (after >= naming.length()
                  || (!continuesLocator(naming, after) && !startsSpacedRange(naming, after)));
      if (whole) {
        return true;
      }
    }
    return false;
  }

  /** A character a repository path can hold, so one before a locator makes it a longer path. */
  private static boolean isPathChar(char c) {
    return Character.isLetterOrDigit(c) || c == '/' || c == '.' || c == '_' || c == '-';
  }
}
