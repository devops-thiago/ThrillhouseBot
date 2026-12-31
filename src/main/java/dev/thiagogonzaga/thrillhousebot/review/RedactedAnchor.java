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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Matches one line of a finding's content anchor (its persisted {@code suggestion_old}) against a
 * right-side diff line when the anchor carries a redaction (#932).
 *
 * <p>The security scan scrubs every credential literal out of a model finding's stored text, anchor
 * included ({@link SecurityScan.Scrubber}), so a finding that quoted a secret is persisted with
 * {@code [redacted: zKXq…, 40 chars]} where the literal stood. The diff still carries the literal,
 * so an exact comparison never finds that line again and the next round reads the finding as gone.
 * This matcher compares the redacted form instead: each marker stands for any literal the scrub
 * would have rewritten to that same marker — the shown prefix followed by the remaining characters
 * of the stated length, none of them whitespace or a quote — and the text around it must match
 * exactly. That is the diff line scrubbed the same way, judged without ever holding the literal:
 * the anchor keeps only what the scrub already let through, and no value is stored, logged, or
 * rebuilt here.
 *
 * <p>A line with no marker matches by plain equality, exactly as before. A malformed marker (a
 * length shorter than its own prefix) is left as literal text, so it matches only itself. The
 * matcher can accept a different value of the same prefix and length; that reads the finding as
 * present, the holding direction every presence check here leans to.
 */
final class RedactedAnchor {

  /**
   * The two forms the scrub writes: a matched or assigned value's {@link SecretScanner#redact}
   * form, whose shown prefix is never longer than {@link SecretScanner#REDACTED_PREFIX}, and the
   * fixed replacement for a private key's base64 body.
   */
  private static final Pattern MARKER =
      Pattern.compile(
          "\\[redacted: (.{0,"
              + SecretScanner.REDACTED_PREFIX
              + "}?)…, (\\d{1,9}) chars]|"
              + Pattern.quote(SecurityScan.PEM_MATERIAL_REDACTION));

  /** The shortest base64 run {@link SecurityScan} scrubs as private key material. */
  private static final int KEY_MATERIAL_MIN = 40;

  /**
   * How many times over a diff line may be read to match one anchor line against it. Each piece
   * reads only the stretch of the line it can start and end in, and what the pieces read between
   * them is added up: past this many times the line's length the line is given up ({@link
   * Read#gaveUp}). The sum is looked at after each piece, so the most a line costs is this many
   * readings and the piece being read then; an anchor read two ways ({@link #lineMatcher}) shares
   * the one cap between them and may read one piece more for the second way. So the pieces of an
   * anchor never set what a diff line costs to read.
   *
   * <p>Text and a redacted value end in one place for each place they start, so a line of any
   * number of them is read once in all. Only key material can end in many places, and it comes back
   * to one at the first text its run does not hold. What is given up is an anchor whose key
   * material markers leave many places open piece after piece. A scrubbed line can be one: the
   * scrub replaces a private key's body line wherever it occurs, also inside a longer base64 run,
   * and then every marker shares that run. So giving up is not an answer of "another line": the
   * caller is told, and holds the finding ({@link LineMatcher#gaveUp}).
   */
  static final int MAX_READINGS = 64;

  /** What no redacted value holds after its shown prefix: the scrub's whitespace, and a quote. */
  private static final String NOT_IN_A_VALUE = " \t\n\u000B\f\r\"'`";

  /** Places in a diff line, added in rising order: where the pieces read so far can end. */
  private static final class Places {
    private final boolean[] at;
    private int first = -1;
    private int last = -1;

    Places(String line) {
      this.at = new boolean[line.length() + 1];
    }

    void add(int place) {
      at[place] = true;
      first = first < 0 ? place : first;
      last = place;
    }

    boolean none() {
      return last < 0;
    }

    void clear() {
      Arrays.fill(at, first, last + 1, false);
      first = -1;
      last = -1;
    }
  }

  /** One piece of an anchor line, in the order the line holds them. */
  private sealed interface Piece {

    /**
     * Adds to {@code ends} where this piece ends when it starts at one of {@code starts}, reading
     * the line from the first start no further than the last one makes it, and gives how many
     * characters it read.
     */
    int after(String line, Places starts, Places ends);

    /** Whether {@code line} can start with this piece, as far as its first characters tell. */
    default boolean canStart(String line) {
      return true;
    }

    /** Whether {@code line} can end with this piece, as far as its last characters tell. */
    default boolean canEnd(String line) {
      return true;
    }

    /** The least key material this piece stands for; none when it is not key material. */
    default long keyMaterial() {
      return 0;
    }
  }

  /**
   * Text that stands in the diff line as it stands in the anchor. Its fallback table is worked out
   * here, once for the anchor line, because the same text is looked for in every diff line.
   */
  private static final class Text implements Piece {
    private final String literal;
    private final int[] fallback;

    Text(String literal) {
      this.literal = literal;
      this.fallback = new int[literal.length()];
      int held = 0;
      for (int at = 1; at < literal.length(); at++) {
        held = carriedOn(held, literal.charAt(at));
        fallback[at] = held;
      }
    }

    @Override
    public boolean canStart(String line) {
      return line.startsWith(literal);
    }

    @Override
    public boolean canEnd(String line) {
      return line.endsWith(literal);
    }

    /**
     * After key material the starts can be nearly every place in the line, so the text is not
     * compared at each of them. Every place it occurs from the first start on is found in one pass:
     * {@code held} is how much of the text ends at the character just read, and when the next
     * character does not carry it on, it falls back to the longest shorter start of the text that
     * still ends there ({@code fallback}, by the length of the start). The pass stops where the
     * text would end if it started at the last start.
     */
    @Override
    public int after(String line, Places starts, Places ends) {
      int stop =
          line.length() - starts.last < literal.length()
              ? line.length()
              : starts.last + literal.length();
      int held = 0;
      for (int at = starts.first; at < stop; at++) {
        held = carriedOn(held, line.charAt(at));
        if (held == literal.length()) {
          int end = at + 1;
          // Half of a pair in the anchor is not the first half of a whole pair in the line.
          if (starts.at[end - held] && !insidePair(line, end)) {
            ends.add(end);
          }
          held = fallback[held - 1];
        }
      }
      return stop - starts.first;
    }

    /** Whether {@code at}, where a text of one character or more ends, splits a pair. */
    private static boolean insidePair(String line, int at) {
      return at < line.length()
          && Character.isHighSurrogate(line.charAt(at - 1))
          && Character.isLowSurrogate(line.charAt(at));
    }

    /** How much of the text ends at {@code next}, when {@code held} of it ended just before. */
    private int carriedOn(int held, char next) {
      int kept = held;
      while (kept > 0 && literal.charAt(kept) != next) {
        kept = fallback[kept - 1];
      }
      return literal.charAt(kept) == next ? kept + 1 : kept;
    }
  }

  /**
   * A redacted value's characters after its shown prefix: code points, as {@link
   * SecretScanner#redact} counts the length it states.
   */
  private record Value(int characters) implements Piece {

    /**
     * Adds to {@code ends} where a value of {@code characters} code points ends. A start and its
     * end move through the line together, that many characters apart, from the first start to the
     * last, and the start counts when nothing between the two is whitespace or a quote. Every start
     * is where a character starts, so moving by characters from the first one meets them all.
     */
    @Override
    public int after(String line, Places starts, Places ends) {
      int start = starts.first;
      int end = start;
      // Where the last character before the end that no value holds starts.
      int lastOther = -1;
      for (int read = 0; read < characters; read++) {
        if (end == line.length()) {
          return end - starts.first;
        }
        lastOther = inAValue(line.codePointAt(end)) ? lastOther : end;
        end = line.offsetByCodePoints(end, 1);
      }
      while (true) {
        if (starts.at[start] && lastOther < start) {
          ends.add(end);
        }
        if (start == starts.last || end == line.length()) {
          return end - starts.first;
        }
        lastOther = inAValue(line.codePointAt(end)) ? lastOther : end;
        end = line.offsetByCodePoints(end, 1);
        start = line.offsetByCodePoints(start, 1);
      }
    }

    private static boolean inAValue(int codePoint) {
      return NOT_IN_A_VALUE.indexOf(codePoint) < 0;
    }
  }

  /** Private key material: a base64 run of {@code min} characters or more. */
  private record KeyMaterial(long min) implements Piece {

    /**
     * Adds to {@code ends} where key material ends: anywhere in a base64 run that is {@code min}
     * characters or more past the earliest start the run holds. The line is read from the first
     * start to the end of the run the last one is in.
     */
    @Override
    public int after(String line, Places starts, Places ends) {
      int earliest = -1;
      int at = starts.first;
      while (at <= line.length()) {
        if (at > starts.first && !base64(line.charAt(at - 1))) {
          earliest = -1;
        }
        if (earliest < 0 && at > starts.last) {
          break;
        }
        if (earliest < 0 && starts.at[at]) {
          earliest = at;
        }
        if (earliest >= 0 && at - earliest >= min) {
          ends.add(at);
        }
        at++;
      }
      return at - starts.first;
    }

    private static boolean base64(char c) {
      return (c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '+'
          || c == '/'
          || c == '=';
    }

    @Override
    public long keyMaterial() {
      return min;
    }
  }

  private RedactedAnchor() {}

  /** Whether the scrub wrote a redaction marker into {@code text}. */
  static boolean holdsMarker(String text) {
    return MARKER.matcher(text).find();
  }

  /**
   * What reading one diff line came to.
   *
   * @param matched whether the line is the anchor line's
   * @param spent what the pieces cost: one each and the characters each read
   * @param gaveUp whether the reading stopped at {@link #MAX_READINGS} with the line neither
   *     matched nor ruled out
   */
  record Read(boolean matched, long spent, boolean gaveUp) {}

  /** One anchor line, to be tried on the lines one search reads. Made for each search. */
  static final class LineMatcher implements Predicate<String> {
    private final String anchorLine;
    private final List<List<Piece>> readings;
    private boolean gaveUp;

    private LineMatcher(String anchorLine, List<List<Piece>> readings) {
      this.anchorLine = anchorLine;
      this.readings = readings;
    }

    @Override
    public boolean test(String line) {
      return read(line).matched();
    }

    /**
     * Whether a line this matcher was tried on was given up. A search that then found no line has
     * not shown the anchor's line to be gone: one of the lines it could not read to the end may be
     * it.
     */
    boolean gaveUp() {
      return gaveUp;
    }

    /**
     * Reads {@code line}. A line that is the anchor line's own text is the anchor's line whatever
     * it holds: a diff can hold a redaction marker as text, and the scrub leaves such a line as it
     * is. Otherwise the pieces of the anchor are read, in each way its markers can be read, all
     * within {@link #MAX_READINGS} readings of the line.
     */
    Read read(String line) {
      if (anchorLine.equals(line)) {
        return new Read(true, 0, false);
      }
      long most = (long) MAX_READINGS * (line.length() + 2);
      long spent = 0;
      for (var pieces : readings) {
        var read = RedactedAnchor.read(pieces, line, most - spent);
        spent += read.spent();
        if (read.matched() || read.gaveUp()) {
          gaveUp |= read.gaveUp();
          return new Read(read.matched(), spent, read.gaveUp());
        }
      }
      return new Read(false, spent, false);
    }
  }

  /**
   * A matcher for one trimmed anchor line against a trimmed line of a diff or of a head file.
   *
   * <p>The anchor is the model's text, so it may hold any number of markers in any order. Each
   * piece takes the places the pieces before it can end at and gives the places it can end at, so a
   * line is never read again for each way two markers could share a run of characters between them,
   * and a piece reads only from the first of those places to where the last lets it end. A line is
   * read {@value #MAX_READINGS} times over and one piece more at most, two pieces more for an
   * anchor read both ways, whatever the anchor holds. That is the bound for one anchor line on one
   * line; a search tries the anchor's first line on every line it reads, so it costs at most that
   * for each of them.
   *
   * <p>A value marker states its length in characters (code points), shown prefix included, as
   * {@link SecretScanner#redact} writes it. Markers written before that counted UTF-16 units, which
   * differs when the shown prefix holds a character of two units; an anchor with such a prefix is
   * read both ways. Read that way, a marker written in characters also stands for a value as many
   * characters shorter as its prefix holds characters of two units: a match the finding did not
   * mean, in the holding direction.
   */
  static LineMatcher lineMatcher(String anchorLine) {
    var counted = pieces(anchorLine, false);
    if (counted.isEmpty()) {
      return new LineMatcher(anchorLine, List.of());
    }
    boolean readBothWays =
        MARKER
            .matcher(anchorLine)
            .results()
            .map(marker -> marker.group(1))
            .anyMatch(
                prefix ->
                    prefix != null && prefix.length() != prefix.codePointCount(0, prefix.length()));
    var inUnits = readBothWays ? pieces(anchorLine, true) : List.<Piece>of();
    return new LineMatcher(
        anchorLine, inUnits.isEmpty() ? List.of(counted) : List.of(counted, inUnits));
  }

  /**
   * The pieces of an anchor line, none when it holds no marker a scrub could have written.
   *
   * @param prefixInUnits whether a marker's length counts its shown prefix in UTF-16 units
   */
  private static List<Piece> pieces(String anchorLine, boolean prefixInUnits) {
    var marker = MARKER.matcher(anchorLine);
    var pieces = new ArrayList<Piece>();
    int last = 0;
    while (marker.find()) {
      var shape = shapeOf(marker, prefixInUnits);
      if (shape != null) {
        addText(pieces, anchorLine.substring(last, marker.start()));
        if (shape instanceof Value) {
          addText(pieces, marker.group(1));
        }
        add(pieces, shape);
        last = marker.end();
      }
    }
    if (last == 0) {
      return List.of();
    }
    addText(pieces, anchorLine.substring(last));
    return pieces;
  }

  /** What one marker stands for, or {@code null} when it cannot be a scrub's output. */
  private static Piece shapeOf(Matcher marker, boolean prefixInUnits) {
    var length = marker.group(2);
    if (length == null) {
      return new KeyMaterial(KEY_MATERIAL_MIN);
    }
    var prefix = marker.group(1);
    // In code points, as the scrub states the length and as the value is read in the line; in
    // units for a marker written while the scrub counted those.
    int shown = prefixInUnits ? prefix.length() : prefix.codePointCount(0, prefix.length());
    int rest = Integer.parseInt(length) - shown;
    return rest < 0 ? null : new Value(rest);
  }

  /**
   * Adds text as a piece of its own, never joined to the text before it: a value's shown prefix
   * that starts on the second half of a pair does not make a whole character with a first half the
   * anchor holds before the marker.
   */
  private static void addText(List<Piece> pieces, String text) {
    if (!text.isEmpty()) {
      pieces.add(new Text(text));
    }
  }

  /** Key material right after key material is one run, as long as the two together or longer. */
  private static void add(List<Piece> pieces, Piece shape) {
    if (shape.keyMaterial() > 0 && !pieces.isEmpty() && pieces.getLast().keyMaterial() > 0) {
      pieces.set(
          pieces.size() - 1, new KeyMaterial(pieces.getLast().keyMaterial() + shape.keyMaterial()));
    } else {
      pieces.add(shape);
    }
  }

  /**
   * Reads {@code pieces}, one after the other, as the whole of {@code line}. Each piece costs one
   * and the characters it read; the reading is given up once the pieces have cost {@code most}.
   */
  private static Read read(List<Piece> pieces, String line, long most) {
    // Nearly every diff line is some other line, and where it starts or ends is enough to tell.
    if (!pieces.getFirst().canStart(line) || !pieces.getLast().canEnd(line)) {
      return new Read(false, 0, false);
    }
    long spent = 0;
    // Where in the line the pieces read so far can end.
    var ends = new Places(line);
    var next = new Places(line);
    ends.add(0);
    for (var piece : pieces) {
      spent += 1 + piece.after(line, ends, next);
      if (next.none()) {
        return new Read(false, spent, false);
      }
      if (spent > most) {
        return new Read(false, spent, true);
      }
      ends.clear();
      var read = ends;
      ends = next;
      next = read;
    }
    return new Read(ends.last == line.length(), spent, false);
  }
}
