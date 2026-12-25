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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Maps AI-reported file line numbers to lines that exist in the PR diff — required for GitHub
 * inline review comments (422 when the line is outside the diff).
 */
public final class DiffLineResolver {

  /**
   * Package-visible construction counter so tests can assert one build per review (and none when a
   * lazy supplier is never touched).
   */
  static final AtomicInteger CONSTRUCTION_COUNT = new AtomicInteger();

  /**
   * How far from the cited line {@link #locateQuote} still takes a quote's location as the one the
   * finding means, matching {@code FindingQuoteValidator}'s disambiguation tolerance.
   */
  static final int NEAR_CITED_LINE = 3;

  /** Which side of the diff a finding's anchor quotes. */
  public enum Side {
    /** The head file: added and context lines. */
    RIGHT,
    /** The base file: the lines the pull request removes, with the context around them. */
    LEFT
  }

  /**
   * Reads a changed file's lines at the review's head commit, so presence can look past the few
   * context lines a patch carries (#1321). Empty when the file cannot be read.
   */
  @FunctionalInterface
  public interface HeadFiles {

    /** Reads nothing: presence is judged from the patches alone. */
    HeadFiles NONE = path -> Optional.empty();

    Optional<List<String>> lines(String path);

    /**
     * These files for another reader, which counts what it reads apart, so neither reader can use
     * up the other's reads; a file either reads is still read once. This reader itself by default.
     */
    default HeadFiles withOwnBudget() {
      return this;
    }
  }

  /** Whether a file's content changed since the head an earlier round reviewed (#1319). */
  public enum FileChange {
    /** The file holds the same content as at that round's head. */
    UNCHANGED,
    /** The file's content differs from that round's head. */
    CHANGED,
    /** The comparison could not be made; the content checks decide as they did before. */
    UNKNOWN
  }

  /**
   * Tells whether a file changed since the head an earlier round reviewed (#1319), by the round's
   * position among the review's prior rounds, newest first, the order the review context holds them
   * in.
   */
  @FunctionalInterface
  public interface RoundChanges {

    /** Knows nothing: every answer is {@link FileChange#UNKNOWN}. */
    RoundChanges NONE = (round, path) -> FileChange.UNKNOWN;

    FileChange since(int round, String path);

    /**
     * How the finding with marker key {@code key} was anchored in the round that raised it, as
     * stored with it (#1319); empty when that is not known.
     */
    default Optional<RaisedAnchor> raisedAnchor(String key) {
      return Optional.empty();
    }

    /**
     * The lines of {@code path}, numbered as in the review's head, that were added or rewritten
     * since the head the prior round at {@code round} reviewed; none for a file that did not
     * change. Empty when that is not known.
     */
    default Optional<Set<Integer>> addedLinesSince(int round, String path) {
      return Optional.empty();
    }

    /**
     * Where the file at {@code path}, at the head the prior round at {@code round} reviewed, is
     * now, and whether it changed since. What only knows the change names no path but that of a
     * file that did not.
     */
    default Whereabouts whereabouts(int round, String path) {
      var change = since(round, path);
      return new Whereabouts(change, change == FileChange.UNCHANGED ? path : null, null, true);
    }
  }

  /**
   * Where a file an earlier round reviewed is at the review's head.
   *
   * @param change whether its content changed since
   * @param path the name it has now; {@code null} when nothing says: the heads could not be
   *     compared, the comparison lists the file as removed, or several files hold its content
   * @param blobSha its blob SHA now, as the comparison gives it; {@code null} when it gives none
   * @param linesCounted whether the comparison may count a changed line. {@code false} for a file
   *     it lists as renamed with none: that one was only moved, or GitHub takes it for binary and
   *     lists it so whatever changed in it
   */
  public record Whereabouts(FileChange change, String path, String blobSha, boolean linesCounted) {}

  /**
   * How a finding was anchored in the round that raised it (#1318, #1319).
   *
   * @param side the side of the diff its quote was on
   * @param matched whether its quote was present on that side in that round
   */
  public record RaisedAnchor(Side side, boolean matched) {}

  /** The review's one parse of every patch (#1321). */
  private final DiffIndex index;

  private final Map<String, FileSide> byFile;
  private final Set<String> changedFiles;

  /** The changed files GitHub lists without a patch: only the head file tells what they hold. */
  private final Set<String> withoutPatch;

  private final HeadFiles headFiles;

  /** The head files the stand-in screen reads, counted apart from presence's (#1631). */
  private final HeadFiles screenHeadFiles;

  private final RoundChanges roundChanges;

  /** What the stand-in screen reads of each file, built once per review (#1631). */
  private final Map<String, StandInFile> standInFiles = new ConcurrentHashMap<>();

  public DiffLineResolver(Map<String, String> patchesByFile) {
    this(patchesByFile, List.of());
  }

  /**
   * A resolver over {@code patchesByFile} that also knows every file the pull request changes,
   * including those with no patch to parse (binary, too large to diff), so {@link #diffPathFor} and
   * {@link #isChangedFile} answer for the whole pull request rather than for the patched files
   * only.
   */
  public DiffLineResolver(Map<String, String> patchesByFile, Collection<String> changedFiles) {
    this(patchesByFile, changedFiles, HeadFiles.NONE);
  }

  /**
   * A resolver that also reads a changed file at the head commit through {@code headFiles} when a
   * finding's anchor is not in that file's patch, so an anchor running past the patch's context is
   * not read as gone (#1318, #1321).
   */
  public DiffLineResolver(
      Map<String, String> patchesByFile, Collection<String> changedFiles, HeadFiles headFiles) {
    this(patchesByFile, changedFiles, headFiles, RoundChanges.NONE);
  }

  /**
   * A resolver that also knows, through {@code roundChanges}, which files changed since the head
   * each earlier round reviewed, so a finding whose file is unchanged since the round that raised
   * it is held open whatever its anchor reads (#1319).
   */
  public DiffLineResolver(
      Map<String, String> patchesByFile,
      Collection<String> changedFiles,
      HeadFiles headFiles,
      RoundChanges roundChanges) {
    this(patchesByFile, changedFiles, Set.of(), headFiles, roundChanges);
  }

  /**
   * A resolver that also knows which changed files GitHub lists without a patch, {@code
   * withoutPatch}: a text diff too large to display, or a file it treats as binary. Whether a
   * finding's code is in one of them is read from the file at the head, and a file that cannot be
   * read there, or is not text, leaves it unknown ({@link #isPresenceUnknown}). A file the pull
   * request removes is not one of them.
   */
  public DiffLineResolver(
      Map<String, String> patchesByFile,
      Collection<String> changedFiles,
      Collection<String> withoutPatch,
      HeadFiles headFiles,
      RoundChanges roundChanges) {
    CONSTRUCTION_COUNT.incrementAndGet();
    this.changedFiles = new HashSet<>(changedFiles);
    this.changedFiles.addAll(patchesByFile.keySet());
    this.changedFiles.addAll(withoutPatch);
    this.withoutPatch = new HashSet<>(withoutPatch);
    this.withoutPatch.removeAll(patchesByFile.keySet());
    this.headFiles = headFiles;
    this.screenHeadFiles = headFiles.withOwnBudget();
    this.roundChanges = roundChanges;
    this.index = DiffIndex.ofPatches(patchesByFile);
    this.byFile = new HashMap<>();
    index.files().forEach((file, patch) -> byFile.put(file, FileSide.of(patch)));
  }

  /** Every patch of the review, parsed once with both sides. */
  DiffIndex index() {
    return index;
  }

  /**
   * Whether {@code file} changed since the head the prior round at {@code round} (newest first)
   * reviewed (#1319); {@link FileChange#UNKNOWN} when that cannot be told.
   */
  public FileChange fileChangeSince(int round, String file) {
    return file == null ? FileChange.UNKNOWN : roundChanges.since(round, file);
  }

  /**
   * Where a finding is looked for now: this diff, under the name the finding's file has. For a file
   * the pull request does not list, the diff is one that knows no more than that file at the head.
   */
  public final class Place {

    private final String path;

    private Place(String path) {
      this.path = path;
    }

    /** The name the file has now; {@code null} for a finding with no file. */
    String path() {
      return path;
    }

    /** Whether the finding's code is there, or may be ({@link #isFindingStillPresent}). */
    boolean mayHold(ReviewResponse.Finding finding) {
      return isFindingStillPresent(finding, path);
    }

    /** Whether the head file cannot tell if it is ({@link #isPresenceUnknown}). */
    boolean isUnread(ReviewResponse.Finding finding) {
      return isPresenceUnknown(finding, path);
    }

    /** Whether no patch shows what changed in the file. */
    boolean isWithoutPatch() {
      return DiffLineResolver.this.isWithoutPatch(path);
    }

    /** {@link #addsEveryLineNear} in the file, around where {@code finding} quotes it. */
    boolean addsNear(ReviewResponse.Finding finding, Collection<String> lines, int margin) {
      return addsEveryLineNear(path, finding.suggestionOld(), finding.line(), lines, margin);
    }

    /** {@link #addsEveryLine} in the file. */
    boolean adds(Collection<String> lines) {
      return addsEveryLine(path, lines);
    }
  }

  /**
   * Where the file {@code file}, as the prior round at {@code round} (newest first) had it, is now
   * ({@link RoundChanges#whereabouts}): where its content stands, else where the comparison with
   * that round's head says it went. Only when neither tells is it asked of {@code renameTargets},
   * the pull request's own renames. Those are from the base branch, not from the round: the file
   * they say had that name once may be another, which moved away before this one was added.
   *
   * <p>A file moved to a name the pull request does not list is read at the head alone when the
   * comparison counts no line of it: moved back to where the base branch has it, it may hold the
   * code still. One edited on the way out of the pull request leaves it like any other file.
   */
  public Place placeNow(int round, String file, Map<String, String> renameTargets) {
    if (file == null) {
      return new Place(null);
    }
    var now = roundChanges.whereabouts(round, file);
    var path = now.path() == null ? renameTargets.getOrDefault(file, file) : now.path();
    return now.linesCounted() || changedFiles.contains(path)
        ? new Place(path)
        : new DiffLineResolver(Map.of(), List.of(), Set.of(path), headFiles, roundChanges)
        .new Place(path);
  }

  /**
   * Whether {@code file} still holds, under that very name, what it held at the head the prior
   * round at {@code round} (newest first) reviewed. A file that only moved is unchanged, and yet
   * what is at its old name now is another.
   */
  public boolean isUnchangedInPlace(int round, String file) {
    if (file == null) {
      return false;
    }
    var now = roundChanges.whereabouts(round, file);
    return now.change() == FileChange.UNCHANGED && file.equals(now.path());
  }

  /**
   * Whether a prior finding's flagged code is still present at {@code currentPath} (its file, or
   * the file it was renamed to), on the side its quote was on in the round that raised it (#1319).
   * A finding whose quote was not present even in that round is not read as gone now only because
   * it still is not, while its file is still one the pull request changes: its absence says nothing
   * about a fix (#1318). Nor is one whose presence is unknown ({@link #isPresenceUnknown}). A file
   * that left the pull request takes the finding with it. With nothing stored about the finding,
   * this is {@link #mayHoldCode}.
   */
  public boolean isFindingStillPresent(ReviewResponse.Finding finding, String currentPath) {
    var raised = raisedAnchor(finding);
    var side = raised.map(RaisedAnchor::side).orElse(Side.RIGHT);
    if (isFindingPresent(currentPath, finding.suggestionOld(), side)) {
      return true;
    }
    if (isPresenceUnknown(currentPath, finding.suggestionOld(), side)) {
      Log.infof(
          "GitHub lists %s without a patch and its text at the head could not be read; holding a"
              + " finding on it open",
          LogSafe.oneLine(currentPath));
      return true;
    }
    if (raised.isPresent() && !raised.get().matched() && isChangedFile(currentPath)) {
      Log.infof(
          "A finding on %s did not match the diff in the round that raised it either; holding it"
              + " open",
          LogSafe.oneLine(currentPath));
      return true;
    }
    return false;
  }

  /**
   * Whether the head file cannot tell if the code {@code anchor} quotes is still at {@code file}:
   * GitHub lists the file without a patch, the code is not found in it, and the file at the head
   * could not be read or is not text, so not finding the code there says nothing. The callers that
   * would close or leave behind a finding hold it then; one that asks whether the code was seen
   * asks {@link #isFindingPresent} instead.
   */
  public boolean isPresenceUnknown(String file, String anchor, Side side) {
    return !isFindingPresent(file, anchor, side)
        && namedWithoutPatch(file)
            .anyMatch(key -> headFiles.lines(key).filter(DiffLineResolver::isText).isEmpty());
  }

  /**
   * {@link #isPresenceUnknown(String, String, Side)} for a prior finding at {@code currentPath}, on
   * the side its quote was on in the round that raised it.
   */
  public boolean isPresenceUnknown(ReviewResponse.Finding finding, String currentPath) {
    var side = raisedAnchor(finding).map(RaisedAnchor::side).orElse(Side.RIGHT);
    return isPresenceUnknown(currentPath, finding.suggestionOld(), side);
  }

  /**
   * Whether the head may hold the code {@code anchor} quotes at {@code file}: it is found there, or
   * its presence is unknown.
   */
  public boolean mayHoldCode(String file, String anchor) {
    return isFindingPresent(file, anchor) || isPresenceUnknown(file, anchor, Side.RIGHT);
  }

  /** Whether {@code file} names a changed file GitHub lists without a patch. */
  public boolean isWithoutPatch(String file) {
    return namedWithoutPatch(file).findAny().isPresent();
  }

  /**
   * The files listed without a patch that {@code file} names, in path order: itself when it is one,
   * none when it is a file with a patch, else every one it is a variant of.
   */
  private Stream<String> namedWithoutPatch(String file) {
    if (file == null || byFile.containsKey(file)) {
      return Stream.empty();
    }
    return withoutPatch.contains(file)
        ? Stream.of(file)
        : withoutPatch.stream().filter(key -> FilePaths.same(file, key)).sorted();
  }

  /**
   * Whether {@code lines} are the text of a file. A file GitHub treats as binary is read as if it
   * were text: a character no text holds, or one that stands for bytes that are not UTF-8, says the
   * lines are not what the file shows.
   */
  private static boolean isText(List<String> lines) {
    return lines.stream().noneMatch(line -> line.indexOf('\0') >= 0 || line.indexOf('\uFFFD') >= 0);
  }

  /**
   * How {@code finding} was anchored in the round that raised it, as stored with it under its
   * marker key (#1319); empty when that is not known.
   */
  public Optional<RaisedAnchor> raisedAnchor(ReviewResponse.Finding finding) {
    return roundChanges.raisedAnchor(
        SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title()));
  }

  /**
   * Whether the prior finding's flagged code is still present on the right side (additions and
   * surviving context) of the current diff, or in the head file outside the patch: the predicate
   * the approve backstop relies on to tell a still-open finding from one whose code has been
   * changed away. The same as {@link #isFindingPresent(String, String, Side)} on the {@link
   * Side#RIGHT right side}.
   */
  public boolean isFindingPresent(String file, String anchor) {
    return isFindingPresent(file, anchor, Side.RIGHT);
  }

  /**
   * Whether the prior finding's flagged code is still present.
   *
   * <p>When the finding carries an {@code anchor} (its persisted {@code suggestion_old}, the
   * verbatim code it flagged), presence is judged by <em>content</em>: the anchor's non-blank lines
   * must appear, in order and adjacent, as a contiguous run of lines of <em>one hunk</em> (#1321).
   * This is immune to the two failure modes of a raw line-number test: a force-push/rebase that
   * drifts the still-open code no longer reads as "gone" (under-block), and code that was deleted
   * or replaced no longer reads as "present" just because a surviving context line sits near the
   * stale line number (over-block). Requiring a contiguous run, rather than mere set-membership of
   * each line, also stops a multi-line block whose lines happen to survive scattered in unrelated
   * places, or at the end of one hunk and the start of the next, from reading as still-present.
   *
   * <p>On the {@link Side#RIGHT right side} (code the head holds), a run of added or context lines
   * is present. A patch shows only three lines of context around a change, so an anchor that runs
   * past them (#1318: a quote starting one line before its hunk) is then looked for in the whole
   * head file, read through {@link HeadFiles} for a file the pull request changes, with up to
   * {@link CitedLocationResolver#MAX_BLANK_GAP} blank lines between two quoted lines. An unreadable
   * head file adds nothing, so presence is then what the patch shows. A file GitHub lists without a
   * patch has only the head file: the anchor there is present, and one not found in a file that
   * could not be read is {@linkplain #isPresenceUnknown unknown}, which this does not call present.
   *
   * <p>On the {@link Side#LEFT left side} (a finding about code the pull request removes), the
   * finding stands while its lines are still removed: a run of base-side lines of one hunk holding
   * at least one removed line, or, once the patch no longer shows the removal, a head file that
   * does not hold the anchor. A head file holding it again means the removal was undone.
   *
   * <p>One residual the content test cannot resolve: a single generic anchor line (e.g. {@code
   * return null;}) that was changed away at the finding's location but recurs verbatim elsewhere in
   * the same file still reads as present. The stale prior-revision line cannot disambiguate it
   * (that is the drift the check exists to tolerate), so this errs toward holding — a finding kept
   * open that a maintainer can clear by replying on its thread, never the under-block.
   *
   * <p>An anchor the security scan redacted ({@code [redacted: zKXq…, 40 chars]} where a quoted
   * credential stood) is compared in that redacted form ({@link RedactedAnchor}): the diff still
   * carries the literal, and comparing the stored text verbatim read every finding that quoted a
   * secret as gone on the very next round, even on an unchanged head (#932).
   *
   * <p>When the finding has no anchor (a suggestion-less finding, or one whose suggestion was
   * stripped), it falls back to checking whether the file has any changes in the diff. This leans
   * toward holding (returning true) for the backstop, avoiding the drift-fragile under-blocking
   * behavior of a raw line check. A file listed without a patch has changes the diff does not show,
   * so the finding is held there too.
   */
  public boolean isFindingPresent(String file, String anchor, Side side) {
    if (file == null) {
      return false;
    }
    var quote = Quote.of(anchor);
    if (quote.lines().isEmpty()) {
      return isWithoutPatch(file)
          || presentInFileOrVariant(file, FileSide::hasLines, patch -> true);
    }
    boolean found =
        side == Side.LEFT ? isRemovalPresent(file, quote) : isRightSidePresent(file, quote);
    return found || gaveUp(file, quote);
  }

  /**
   * A quote as the search reads it.
   *
   * @param lines its lines, ended at a line feed, as the lines of a patch are
   * @param atEveryBreak its lines, ended at a carriage return alone too; the same list when it
   *     holds none within a line
   */
  private record Quote(
      List<RedactedAnchor.LineMatcher> lines, List<RedactedAnchor.LineMatcher> atEveryBreak) {

    static Quote of(String anchor) {
      var lines = anchorMatchers(anchor);
      return new Quote(
          lines,
          anchor == null || anchor.indexOf('\r') < 0
              ? lines
              : anchorMatchers(anchor.replace('\r', '\n')));
    }

    /**
     * Whether {@code fileLines}, read at the head, hold the quote: with both ended at a line feed,
     * as the diff the quote was taken from may show it, or with both ended at a carriage return
     * alone too, as one written line by line needs in a file that ends its lines so.
     */
    boolean isIn(List<String> fileLines) {
      if (holdsRun(fileLines, List.copyOf(lines))) {
        return true;
      }
      var broken = atEveryLineBreak(fileLines);
      // With no such break in either, that was this search already.
      return (broken != fileLines || atEveryBreak != lines)
          && holdsRun(broken, List.copyOf(atEveryBreak));
    }

    /**
     * {@code fileLines} split again where a carriage return alone ends a line, or the same list
     * when none does. The reader counts line feeds alone, as the numbers of a diff do; looking for
     * a quote needs no number.
     */
    private static List<String> atEveryLineBreak(List<String> fileLines) {
      if (fileLines.stream()
          .noneMatch(
              line -> {
                var at = line.indexOf('\r');
                return at >= 0 && at < line.length() - 1;
              })) {
        return fileLines;
      }
      return fileLines.stream()
          .map(line -> line.endsWith("\r") ? line.substring(0, line.length() - 1) : line)
          .flatMap(
              line -> line.indexOf('\r') < 0 ? Stream.of(line) : Stream.of(line.split("\r", -1)))
          .toList();
    }

    /**
     * Whether {@code fileLines} hold the anchor as a run in order, stepping over at most {@link
     * CitedLocationResolver#MAX_BLANK_GAP} blank lines between two of its lines (its own blank
     * lines were dropped), the matching {@link CitedLocationResolver} reads a whole file with.
     */
    private static boolean holdsRun(List<String> fileLines, List<Predicate<String>> anchorLines) {
      for (int start = 0; start < fileLines.size(); start++) {
        if (runEndAt(fileLines, start, anchorLines) >= 0) {
          return true;
        }
      }
      return false;
    }

    boolean gaveUp() {
      return Stream.concat(lines.stream(), atEveryBreak.stream())
          .anyMatch(RedactedAnchor.LineMatcher::gaveUp);
    }
  }

  /**
   * Whether the search for a redacted anchor gave a line up before reading it to the end ({@link
   * RedactedAnchor.LineMatcher#gaveUp}). No line was found, but one of those may be the anchor's,
   * so the finding is not shown to be gone and reads as present: the holding direction.
   */
  private static boolean gaveUp(String file, Quote quote) {
    boolean gaveUp = quote.gaveUp();
    if (gaveUp) {
      Log.infof(
          "A finding's redacted anchor on %s could not be read against every line; it is held as"
              + " still present",
          LogSafe.oneLine(file));
    }
    return gaveUp;
  }

  private boolean isRightSidePresent(String file, Quote quote) {
    List<Predicate<String>> anchorLines = List.copyOf(quote.lines());
    if (presentInFileOrVariant(
        file, FileSide::hasRightText, patch -> !patch.rightRuns(anchorLines).isEmpty())) {
      return true;
    }
    boolean inHeadFile = headFileLines(file).anyMatch(quote::isIn);
    if (inHeadFile) {
      Log.infof(
          "A finding's anchor on %s is outside the patch's context but in the head file; it is"
              + " still present",
          LogSafe.oneLine(file));
    }
    return inHeadFile;
  }

  private boolean isRemovalPresent(String file, Quote quote) {
    List<Predicate<String>> anchorLines = List.copyOf(quote.lines());
    return presentInFileOrVariant(
            file, FileSide::hasLeftText, patch -> !patch.removedRuns(anchorLines).isEmpty())
        || headFileLines(file).anyMatch(lines -> !quote.isIn(lines));
  }

  /**
   * The lines at the head commit of each changed file {@code file} names, read lazily and only for
   * a file whose patch leaves it in place or that is listed without one; none for a removed file, a
   * path no patch resolves, or a file that cannot be read. An exact path names that file. A
   * shortened path names every changed file it is a variant of, in path order, as the patch check
   * scans every variant (#1361): a deletion-only patch is not a candidate, and when two files
   * match, the anchor may be in either.
   */
  private Stream<List<String>> headFileLines(String file) {
    return Stream.concat(namedWithPatch(file), namedWithoutPatch(file))
        .map(headFiles::lines)
        .flatMap(Optional::stream);
  }

  /** The files with a patch that {@code file} names and whose patch leaves them in place. */
  private Stream<String> namedWithPatch(String file) {
    if (withoutPatch.contains(file)) {
      return Stream.empty();
    }
    var exact = byFile.get(file);
    if (exact != null) {
      return exact.hasLines() ? Stream.of(file) : Stream.empty();
    }
    return byFile.entrySet().stream()
        .filter(entry -> entry.getValue().hasRightText() && FilePaths.same(file, entry.getKey()))
        .map(Map.Entry::getKey)
        .sorted();
  }

  /**
   * The index of the last line of the run of {@code anchorLines} that starts at {@code start} in
   * {@code fileLines}, matched as {@link Quote#holdsRun} matches; {@code -1} when none starts
   * there.
   */
  private static int runEndAt(
      List<String> fileLines, int start, List<Predicate<String>> anchorLines) {
    int at = start;
    for (int i = 0; i < anchorLines.size(); i++) {
      if (i > 0) {
        at = nextLineAfterBlanks(fileLines, at + 1);
      }
      if (at >= fileLines.size() || !anchorLines.get(i).test(fileLines.get(at).strip())) {
        return -1;
      }
    }
    return at;
  }

  /**
   * Whole-file searches for a quote ({@link #quotedOnceOn}), for tests that pin one search a file
   * and quote whatever the number of findings. Counted, never read, in production.
   */
  static final AtomicLong QUOTE_SEARCHES = new AtomicLong();

  /**
   * Whether {@code quote} (a finding's {@code suggestion_old}) stands exactly once in {@code
   * fileLines}, every line of a file in order, and that run holds line {@code line}, the lines
   * matched as {@link Quote#holdsRun} matches a head file (#1631). False for a blank quote, at a
   * second run, and when a line was given up ({@link RedactedAnchor.LineMatcher#gaveUp}): where
   * else the quote stands is then not known.
   */
  static boolean quotedOnceOn(String quote, List<String> fileLines, int line) {
    return onlyRun(quote, fileLines).filter(run -> run.holds(line)).isPresent();
  }

  /**
   * The one run of {@code fileLines} that {@code quote} stands on, as {@link #quotedOnceOn} reads
   * it; empty for a blank quote, at a second run, and when a line was given up.
   *
   * <p>Every line is tried as a start, each against up to every line of the quote, so a quote that
   * nearly matches at every start costs about the file's lines times the quote's lines. Nothing
   * here bounds either. The stand-in screen searches a file read whole, the patch's lines when they
   * are all of it, else the head file when it is at most {@link
   * CitedLocationResolver#MAX_FILE_BYTES} (a larger one is not read, and nothing is searched); only
   * within {@link StandInFile#JUDGED_CHARACTERS}, a sum of characters to which an empty line adds
   * nothing; and once per file view and quote ({@link StandInFile.View#onlyRunOf}).
   */
  static Optional<LineRange> onlyRun(String quote, List<String> fileLines) {
    QUOTE_SEARCHES.incrementAndGet();
    var matchers = anchorMatchers(quote);
    List<Predicate<String>> anchorLines = List.copyOf(matchers);
    LineRange only = null;
    for (int start = 0; start < fileLines.size() && !anchorLines.isEmpty(); start++) {
      int end = runEndAt(fileLines, start, anchorLines);
      if (end >= 0) {
        if (only != null) {
          return Optional.empty();
        }
        only = new LineRange(start + 1, end + 1);
      }
    }
    return placed(matchers, Optional.ofNullable(only));
  }

  private static int nextLineAfterBlanks(List<String> fileLines, int from) {
    int at = from;
    int skipped = 0;
    while (at < fileLines.size()
        && fileLines.get(at).isBlank()
        && skipped < CitedLocationResolver.MAX_BLANK_GAP) {
      at++;
      skipped++;
    }
    return at;
  }

  /**
   * Whether every one of {@code lines} (each already stripped) is an added line of {@code file}
   * within {@code margin} lines of where {@code quote} sits ({@link #locateQuote} for {@code
   * citedLine}) in the current diff (#1066). The same text added elsewhere in the file is not
   * evidence about this location. With the quote not located (absent, ambiguous, or the file in no
   * single diff entry) or no lines to look for, the answer is {@code false}, which keeps a finding
   * held rather than closing it on a guess.
   */
  public boolean addsEveryLineNear(
      String file, String quote, int citedLine, Collection<String> lines, int margin) {
    var at = locateQuote(file, quote, citedLine);
    if (at.isEmpty() || lines.isEmpty()) {
      return false;
    }
    var added = byFile.get(resolveKey(file, FileSide::hasRightText)).added();
    var from = at.get().startLine() - margin;
    var to = at.get().endLine() + margin;
    return lines.stream()
        .allMatch(
            line ->
                added.entrySet().stream()
                    .anyMatch(
                        e -> e.getKey() >= from && e.getKey() <= to && e.getValue().equals(line)));
  }

  /**
   * Whether {@code quote} sits in {@code file}'s diff ({@link #locateQuote} for {@code citedLine})
   * on lines the pull request left as they were: no line from its first to its last is an added
   * one. {@code false} when the quote is not located: nothing is known about it then.
   */
  public boolean quotesOnlyUnchangedLines(String file, String quote, int citedLine) {
    var at = locateQuote(file, quote, citedLine);
    if (at.isEmpty()) {
      return false;
    }
    var added = byFile.get(resolveKey(file, FileSide::hasRightText)).added();
    return IntStream.rangeClosed(at.get().startLine(), at.get().endLine())
        .noneMatch(added::containsKey);
  }

  /**
   * Whether {@code quote} sits in {@code file}'s diff ({@link #locateQuote} for {@code citedLine})
   * on lines that are as they were at the head the prior round at {@code round} (newest first)
   * reviewed: no line from its first to its last was added or rewritten since. {@code false} when
   * the quote is not located or the lines changed since that round are not known ({@link
   * RoundChanges#addedLinesSince}): nothing is known about it then.
   */
  public boolean quotesOnlyLinesUnchangedSince(
      int round, String file, String quote, int citedLine) {
    var at = locateQuote(file, quote, citedLine);
    if (at.isEmpty()) {
      return false;
    }
    return roundChanges
        .addedLinesSince(round, resolveKey(file, FileSide::hasRightText))
        .map(
            added ->
                IntStream.rangeClosed(at.get().startLine(), at.get().endLine())
                    .noneMatch(added::contains))
        .orElse(false);
  }

  /**
   * Whether every one of {@code lines} (each already stripped) is an added line of {@code file}
   * anywhere in the current diff (#1319). {@code false} with no lines to look for, or the file in
   * no single diff entry.
   */
  public boolean addsEveryLine(String file, Collection<String> lines) {
    var key = resolveKey(file, FileSide::hasRightText);
    if (key == null || lines.isEmpty()) {
      return false;
    }
    return byFile.get(key).added().values().containsAll(lines);
  }

  /**
   * Retrieves the right-side text of a specific line number, or {@code null} if not in the diff. A
   * model path variant resolves to the one diff file it names; on a suffix collision (two diff
   * files both matching) the answer is {@code null} rather than a guess.
   */
  public String getLineText(String file, int line) {
    if (file == null || line <= 0) {
      return null;
    }
    String key = resolveKey(file, FileSide::hasLines);
    return key == null ? null : byFile.get(key).lineText().get(line);
  }

  /**
   * Every right-side line of {@code file} the diff shows, added or context, by its number in the
   * new file, with its text as the diff holds it (#1631). The path resolves as in {@link
   * #getLineText}; empty when the file has no line in the diff or the path names two diff files.
   */
  NavigableMap<Integer, String> rightSideText(String file) {
    String key = file == null ? null : resolveKey(file, FileSide::hasLines);
    return key == null ? Collections.emptyNavigableMap() : linesOf(key);
  }

  /** The right-side lines of the diff file {@code key}, a key {@link #resolveKey} gave. */
  private NavigableMap<Integer, String> linesOf(String key) {
    return Collections.unmodifiableNavigableMap(new TreeMap<>(byFile.get(key).lineText()));
  }

  /**
   * {@code file} as the stand-in screen reads it (#1631), built on first use and kept for the
   * review, so every finding on the file shares one reading of it: the lines the diff shows, and
   * the file at the head commit, read only when a reading needs a line the diff does not show. The
   * path resolves as in {@link #getLineText}; one that names no single diff file holds no line.
   */
  StandInFile standInFile(String file) {
    String key = file == null ? null : resolveKey(file, FileSide::hasLines);
    return key == null ? StandInFile.NONE : standInFiles.computeIfAbsent(key, this::newStandInFile);
  }

  private StandInFile newStandInFile(String key) {
    return new StandInFile(
        key,
        linesOf(key),
        index.files().get(key).lastHunkReachesEndOfFile(),
        () -> screenHeadFiles.lines(key));
  }

  /**
   * Whether {@code file} is, exactly, a path this pull request changes: the only paths GitHub opens
   * a review thread on, on a line or on the file.
   */
  public boolean isChangedFile(String file) {
    return file != null && changedFiles.contains(file);
  }

  /** Every path this pull request changes, patched or not. */
  public Set<String> changedFiles() {
    return Collections.unmodifiableSet(changedFiles);
  }

  /**
   * The changed file {@code file} names, or {@code file} unchanged when it is a changed file
   * already or names none of them unambiguously (#1022, #945).
   *
   * <p>GitHub resolves a review thread's path exactly, so a finding citing a path the pull request
   * does not change is refused on its line and on its file alike, and keeps no thread. The model
   * gets the path wrong in three shapes, tried in this order, each only when exactly one changed
   * file fits:
   *
   * <ol>
   *   <li>letter case: {@code external/container} for {@code External/container};
   *   <li>a lost or invented leading directory, one path a suffix of the other: {@code
   *       csharp/docs/CONFIG-CSHARP.md} for {@code docs/CONFIG-CSHARP.md};
   *   <li>a wrong directory with the right file name: {@code
   *       kotlin/src/main/kotlin/dev/tbtest/rooms/RoomsTest.kt} for {@code
   *       kotlin/src/test/kotlin/dev/tbtest/rooms/RoomsTest.kt}.
   * </ol>
   *
   * <p>A shape that fits two or more changed files falls through to the next, and the path is
   * returned as is when none settles it: picking one of several candidates would put the finding on
   * a file it may not mean.
   */
  public String diffPathFor(String file) {
    if (file == null || changedFiles.contains(file)) {
      return file;
    }
    String fileName = fileName(file);
    List<Predicate<String>> shapes =
        List.of(
            candidate -> candidate.equalsIgnoreCase(file),
            candidate -> CitedLocationResolver.sharesPathSuffix(candidate, file),
            candidate -> fileName(candidate).equals(fileName));
    for (Predicate<String> shape : shapes) {
      String match = uniqueChangedFile(shape);
      if (match != null) {
        return match;
      }
    }
    return file;
  }

  /** The one changed file {@code shape} accepts, or {@code null} for none or several. */
  private String uniqueChangedFile(Predicate<String> shape) {
    String match = null;
    for (String candidate : changedFiles) {
      if (shape.test(candidate)) {
        if (match != null) {
          return null;
        }
        match = candidate;
      }
    }
    return match;
  }

  /** The last segment of a slash-separated path. */
  private static String fileName(String path) {
    return path.substring(path.lastIndexOf('/') + 1);
  }

  /**
   * {@code finding} moved onto {@link #diffPathFor the changed file its path names}, or the same
   * instance when the path needs no change. The change is logged at INFO, so a posted path that
   * differs from the model's can be traced to it.
   */
  public ReviewResponse.Finding withDiffPath(ReviewResponse.Finding finding) {
    String diffPath = diffPathFor(finding.file());
    if (Objects.equals(diffPath, finding.file())) {
      return finding;
    }
    Log.infof(
        "Finding '%s' cites %s, which this pull request does not change; the one changed file that"
            + " path names is %s, so the finding is posted there",
        LogSafe.oneLine(finding.title()),
        LogSafe.oneLine(finding.file()),
        LogSafe.oneLine(diffPath));
    return finding.with(
        finding.risk(),
        finding.confidence(),
        diffPath,
        finding.line(),
        finding.title(),
        finding.description(),
        finding.suggestionOld(),
        finding.suggestionNew());
  }

  /**
   * Whether {@code predicate} holds for {@code file}'s own diff entry or, failing that, for any
   * other diff file whose path is a {@link FilePaths#same} variant of it.
   *
   * <p>A <em>non-empty</em> exact entry is authoritative: the file is in the diff under exactly
   * that name, so the result is decided from it alone and no variant is consulted — a same-suffix
   * file that merely shares the path must never resurrect a finding whose code changed away in its
   * own file. The variant fallback runs only when the exact entry is absent <em>or empty</em>: a
   * deletion-only patch has an empty right side under its exact key, so the fallback must still
   * consult the variants that may hold the real data. {@code nonEmpty} says what empty means for
   * the question asked.
   *
   * <p>The fallback inspects <em>every</em> matching variant rather than the first the backing
   * {@link HashMap} happens to iterate, so an ambiguous shortened path — two changed files sharing
   * a suffix — yields the same answer regardless of map order (no more flaky wrong-file binding)
   * and leans toward "present in any candidate". That lean is the safe direction for the approve
   * backstop, which prefers a finding kept open (and clearable by a reply on its thread) over
   * silently approving over a still-open finding.
   *
   * <p>A path that is, exactly, a file listed without a patch has no entry here, and a file that
   * merely shares its suffix says nothing about it.
   */
  private boolean presentInFileOrVariant(
      String file, Predicate<FileSide> nonEmpty, Predicate<FileSide> predicate) {
    if (withoutPatch.contains(file)) {
      return false;
    }
    FileSide exact = byFile.get(file);
    if (exact != null && nonEmpty.test(exact)) {
      return predicate.test(exact);
    }
    for (var entry : byFile.entrySet()) {
      FileSide value = entry.getValue();
      if (!entry.getKey().equals(file)
          && nonEmpty.test(value)
          && FilePaths.same(file, entry.getKey())
          && predicate.test(value)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Resolves {@code file} to the diff key of its entry: the exact key when that entry is non-empty
   * by {@code nonEmpty}, else the unique non-empty {@link FilePaths#same} variant. Returns {@code
   * null} on absence, for a file listed without a patch, or on genuine ambiguity (two
   * suffix-colliding keys), so a comment, a range or a line text is never bound to the wrong file;
   * the caller treats {@code null} as "no resolvable line", the safe direction.
   */
  private String resolveKey(String file, Predicate<FileSide> nonEmpty) {
    FileSide exact = byFile.get(file);
    if (exact != null && nonEmpty.test(exact)) {
      return file;
    }
    return withoutPatch.contains(file) ? null : uniqueVariant(file, nonEmpty);
  }

  /** The one other diff key that is a {@link FilePaths#same} variant of {@code file}, or null. */
  private String uniqueVariant(String file, Predicate<FileSide> nonEmpty) {
    String resolved = null;
    for (var entry : byFile.entrySet()) {
      if (!entry.getKey().equals(file)
          && nonEmpty.test(entry.getValue())
          && FilePaths.same(file, entry.getKey())) {
        if (resolved != null) {
          return null;
        }
        resolved = entry.getKey();
      }
    }
    return resolved;
  }

  /**
   * {@code found}, unless the search gave a line up ({@link RedactedAnchor.LineMatcher#gaveUp}): a
   * line that could not be read to the end may hold the quote too, so the one place found is not
   * known to be the only one, and nothing is placed on it.
   */
  private static <T> Optional<T> placed(
      List<RedactedAnchor.LineMatcher> matchers, Optional<T> found) {
    return matchers.stream().anyMatch(RedactedAnchor.LineMatcher::gaveUp)
        ? Optional.empty()
        : found;
  }

  /**
   * Trimmed, non-blank lines of an anchor (a finding's {@code suggestion_old}), each as a matcher
   * for a trimmed diff line: plain equality, or — for a line the security scan redacted — the
   * redacted form ({@link RedactedAnchor}), so a finding that quoted a secret is still located
   * (#932). A search can ask each whether it gave a line up.
   */
  private static List<RedactedAnchor.LineMatcher> anchorMatchers(String anchor) {
    if (anchor == null || anchor.isBlank()) {
      return List.of();
    }
    var lines = new ArrayList<RedactedAnchor.LineMatcher>();
    for (String raw : anchor.split("\n", -1)) {
      String stripped = raw.strip();
      if (!stripped.isEmpty()) {
        lines.add(RedactedAnchor.lineMatcher(stripped));
      }
    }
    return lines;
  }

  /**
   * The requested line when the diff can take a comment on it, else the nearest commentable line no
   * more than {@link #NEAR_CITED_LINE} lines away (#1320). A line further from every hunk is empty
   * rather than moved into some other hunk: the caller files the finding on the file, where it
   * cannot read as a remark about code it never described.
   */
  public OptionalInt resolveRightSideLine(String file, int requestedLine) {
    if (file == null || requestedLine <= 0) {
      return OptionalInt.empty();
    }
    String key = resolveKey(file, FileSide::hasLines);
    if (key == null) {
      return OptionalInt.empty();
    }
    TreeSet<Integer> lines = byFile.get(key).lines();
    if (lines.contains(requestedLine)) {
      return OptionalInt.of(requestedLine);
    }
    var floor = lines.floor(requestedLine);
    var ceiling = lines.ceiling(requestedLine);
    int floorDistance = floor == null ? Integer.MAX_VALUE : requestedLine - floor;
    int ceilingDistance = ceiling == null ? Integer.MAX_VALUE : ceiling - requestedLine;
    int nearest = floorDistance <= ceilingDistance ? floorDistance : ceilingDistance;
    if (nearest > NEAR_CITED_LINE) {
      return OptionalInt.empty();
    }
    return OptionalInt.of(floorDistance <= ceilingDistance ? floor : ceiling);
  }

  /** An inclusive right-side line range whose endpoints are both lines that exist in the diff. */
  public record LineRange(int startLine, int endLine) {

    /** Whether the range holds {@code line}. */
    boolean holds(int line) {
      return startLine <= line && line <= endLine;
    }
  }

  /**
   * Where a quote of removed code sits (#1321): its first and last line on the base (left) side,
   * the lines a {@code side: LEFT} review comment is posted on, and the right-side lines the run
   * stands at, where the removal sits in the new file.
   */
  public record RemovedRange(int startLine, int endLine, int rightStartLine, int rightEndLine) {}

  /**
   * Resolves the right-side line range a finding's {@code suggestion_old} (the verbatim code it
   * replaces) occupies in the diff, so a multi-line replacement can be posted as a multi-line
   * GitHub suggestion that overwrites the whole range rather than a single anchor line.
   *
   * <p>The anchor's trimmed, non-blank lines must appear as a contiguous, in-order run of
   * right-side lines of one hunk (the same matching {@link #isFindingPresent} uses), so the range
   * never straddles two hunks, which GitHub rejects (422); the range spans the first to the last
   * matched line. Returns empty — so the caller falls back to a single-line comment — when the
   * anchor is blank or single-line, the file is not in the diff, the run cannot be located, or the
   * same run appears more than once (ambiguous, so guessing a range is unsafe).
   */
  public Optional<LineRange> resolveSuggestionRange(String file, String suggestionOld) {
    if (file == null) {
      return Optional.empty();
    }
    var matchers = anchorMatchers(suggestionOld);
    List<Predicate<String>> anchorLines = List.copyOf(matchers);
    String key = resolveKey(file, FileSide::hasRightText);
    if (anchorLines.size() < 2 || key == null) {
      return Optional.empty();
    }
    List<LineRange> runs = byFile.get(key).rightRuns(anchorLines);
    return placed(matchers, runs.size() == 1 ? Optional.of(runs.getFirst()) : Optional.empty());
  }

  /**
   * Where {@code quote} (a finding's {@code suggestion_old}) sits on the right side of {@code
   * file}'s diff, as the first to the last matched line, chosen for the line the finding cites
   * (#924).
   *
   * <p>The quote's trimmed, non-blank lines must appear as a contiguous, in-order run of right-side
   * lines of one hunk, as in {@link #isFindingPresent}. Of several such runs, the one holding
   * {@code citedLine} wins, then the one within {@link #NEAR_CITED_LINE} lines of it (the quote
   * validator's own tolerance), then the only one. Empty when the quote is blank, the file has no
   * right side, the quote is not there (a removed line is not: see {@link #locateRemovedQuote}), or
   * the runs leave the choice open: a suggestion posted on a guessed location replaces code it does
   * not quote.
   *
   * <p>Each call searches the right side of the file's patch again ({@link FileSide#rightRuns}): a
   * quote that nearly matches at every line costs about the patch's non-blank right-side lines
   * times the quote's lines, on every call for every finding.
   */
  public Optional<LineRange> locateQuote(String file, String quote, int citedLine) {
    if (file == null) {
      return Optional.empty();
    }
    var matchers = anchorMatchers(quote);
    List<Predicate<String>> quoteLines = List.copyOf(matchers);
    String key = resolveKey(file, FileSide::hasRightText);
    if (quoteLines.isEmpty() || key == null) {
      return Optional.empty();
    }
    List<LineRange> runs = byFile.get(key).rightRuns(quoteLines);
    List<LineRange> near = nearCitedLine(runs, LineRange::startLine, LineRange::endLine, citedLine);
    return placed(matchers, onlyOne(near.isEmpty() ? runs : near));
  }

  /**
   * Where {@code quote} sits among the lines {@code file}'s patch removes (#1321): a contiguous,
   * in-order run of base-side lines of one hunk, holding at least one removed line, whose
   * right-side position is {@code citedLine} or within {@link #NEAR_CITED_LINE} lines of it.
   *
   * <p>A quote that matches right-side code anywhere in the file is never placed here, even when
   * {@link #locateQuote} leaves its location open between several runs: the code it quotes is still
   * in the new file, so the finding is not about removed code.
   *
   * <p>Unlike {@link #locateQuote}, a run the cited line does not select is never taken just
   * because it is the only one: removed code is often restated nearby (a replaced line's old and
   * new form share most of their text), and a finding posted on removed lines it does not describe
   * reads as a remark about code it never meant.
   */
  public Optional<RemovedRange> locateRemovedQuote(String file, String quote, int citedLine) {
    if (file == null) {
      return Optional.empty();
    }
    var matchers = anchorMatchers(quote);
    List<Predicate<String>> quoteLines = List.copyOf(matchers);
    String key = resolveKey(file, FileSide::hasLeftText);
    if (quoteLines.isEmpty() || key == null) {
      return Optional.empty();
    }
    String right = resolveKey(file, FileSide::hasRightText);
    if (right != null && !byFile.get(right).rightRuns(quoteLines).isEmpty()) {
      return Optional.empty();
    }
    List<RemovedRange> runs = byFile.get(key).removedRuns(quoteLines);
    return placed(
        matchers,
        onlyOne(
            nearCitedLine(
                runs, RemovedRange::rightStartLine, RemovedRange::rightEndLine, citedLine)));
  }

  /**
   * Whether {@code quote} stands among the lines {@code file}'s patch removes and on no right-side
   * line of it (#1631): the code it quotes is gone from the new file wherever it sat, so a finding
   * quoting it was raised on removed lines, whatever line it cites.
   */
  public boolean quotedOnRemovedLinesOnly(String file, String quote) {
    List<Predicate<String>> quoteLines = List.copyOf(anchorMatchers(quote));
    String left = file == null ? null : resolveKey(file, FileSide::hasLeftText);
    if (quoteLines.isEmpty()
        || left == null
        || byFile.get(left).removedRuns(quoteLines).isEmpty()) {
      return false;
    }
    String right = resolveKey(file, FileSide::hasRightText);
    return right == null || byFile.get(right).rightRuns(quoteLines).isEmpty();
  }

  /**
   * The runs {@code citedLine} selects: those holding it, else those within {@link
   * #NEAR_CITED_LINE} lines of it, else none.
   */
  private static <R> List<R> nearCitedLine(
      List<R> runs, ToIntFunction<R> start, ToIntFunction<R> end, int citedLine) {
    for (int tolerance : new int[] {0, NEAR_CITED_LINE}) {
      List<R> near =
          runs.stream()
              .filter(
                  run ->
                      citedLine >= start.applyAsInt(run) - tolerance
                          && citedLine <= end.applyAsInt(run) + tolerance)
              .toList();
      if (!near.isEmpty()) {
        return near;
      }
    }
    return List.of();
  }

  /** The one run, or empty when there is none or the choice is open. */
  private static <R> Optional<R> onlyOne(List<R> runs) {
    return runs.size() == 1 ? Optional.of(runs.getFirst()) : Optional.empty();
  }

  /**
   * The non-blank right-side lines of {@code file} from {@code range}'s start to its end as the
   * diff holds them, indentation included (#1197): the lines a suggestion posted on that range
   * replaces. Empty when the file has no right side.
   */
  public List<String> rightSideLines(String file, LineRange range) {
    String key = file == null ? null : resolveKey(file, FileSide::hasRightText);
    if (key == null) {
      return List.of();
    }
    Map<Integer, String> lineText = byFile.get(key).lineText();
    var lines = new ArrayList<String>();
    for (int line = range.startLine(); line <= range.endLine(); line++) {
      String text = lineText.get(line);
      if (text != null && !text.isBlank()) {
        lines.add(text);
      }
    }
    return lines;
  }

  /**
   * One file's patch in the shapes the lookups read, taken from its {@link PatchIndex}.
   *
   * @param lines the right-side line numbers, the lines a comment can be posted on
   * @param lineText each right-side line's text by number, as the diff holds it
   * @param added each added line's stripped text by number
   * @param rightHunks each hunk's non-blank right-side lines; blank lines are dropped so a blank
   *     line inside a block never breaks an otherwise adjacent match, and a run never continues
   *     from one hunk into the next
   * @param leftHunks each hunk's non-blank left-side lines, the same way
   */
  private record FileSide(
      TreeSet<Integer> lines,
      Map<Integer, String> lineText,
      Map<Integer, String> added,
      List<List<PatchIndex.Line>> rightHunks,
      List<List<PatchIndex.Line>> leftHunks) {

    static FileSide of(PatchIndex patch) {
      var lines = new TreeSet<Integer>();
      var lineText = new HashMap<Integer, String>();
      var added = new HashMap<Integer, String>();
      for (PatchIndex.Line line : patch.rightSide()) {
        lines.add(line.rightLine());
        lineText.put(line.rightLine(), line.text());
        if (line.added()) {
          added.put(line.rightLine(), line.normalizedText());
        }
      }
      var rightHunks = new ArrayList<List<PatchIndex.Line>>();
      var leftHunks = new ArrayList<List<PatchIndex.Line>>();
      for (List<PatchIndex.Line> hunk : patch.hunks()) {
        rightHunks.add(nonBlank(hunk, PatchIndex.Line::onRight));
        leftHunks.add(nonBlank(hunk, PatchIndex.Line::onLeft));
      }
      return new FileSide(lines, lineText, added, rightHunks, leftHunks);
    }

    private static List<PatchIndex.Line> nonBlank(
        List<PatchIndex.Line> hunk, Predicate<PatchIndex.Line> side) {
      return hunk.stream().filter(side).filter(line -> !line.normalizedText().isEmpty()).toList();
    }

    boolean hasLines() {
      return !lines.isEmpty();
    }

    boolean hasRightText() {
      return rightHunks.stream().anyMatch(hunk -> !hunk.isEmpty());
    }

    boolean hasLeftText() {
      return leftHunks.stream().anyMatch(hunk -> !hunk.isEmpty());
    }

    /** Every right-side run of one hunk matching {@code needle}, as its line range. */
    List<LineRange> rightRuns(List<Predicate<String>> needle) {
      var runs = new ArrayList<LineRange>();
      for (List<PatchIndex.Line> hunk : rightHunks) {
        for (int start : runStarts(hunk, needle)) {
          runs.add(
              new LineRange(
                  hunk.get(start).rightLine(), hunk.get(start + needle.size() - 1).rightLine()));
        }
      }
      return runs;
    }

    /** Every left-side run of one hunk matching {@code needle} and holding a removed line. */
    List<RemovedRange> removedRuns(List<Predicate<String>> needle) {
      var runs = new ArrayList<RemovedRange>();
      for (List<PatchIndex.Line> hunk : leftHunks) {
        for (int start : runStarts(hunk, needle)) {
          List<PatchIndex.Line> run = hunk.subList(start, start + needle.size());
          if (run.stream().anyMatch(PatchIndex.Line::deleted)) {
            runs.add(
                new RemovedRange(
                    run.getFirst().leftLine(),
                    run.getLast().leftLine(),
                    newFilePosition(run.getFirst()),
                    newFilePosition(run.getLast())));
          }
        }
      }
      return runs;
    }

    /**
     * Where a base-side line stands in the new file. A file the pull request deletes has no new
     * file, and its removed lines are numbered 0 there; they are put at line 1, so a finding on
     * such a file is never moved to a line that does not exist.
     */
    private static int newFilePosition(PatchIndex.Line line) {
      return Math.max(1, line.rightLine());
    }

    /**
     * Every index of {@code hunk} at which {@code needle} matches line for line. Each start is
     * compared up to the needle's length, so a needle that matches every line but its last at every
     * start costs about the hunk's lines times the needle's lines. The patch GitHub sends for the
     * file bounds the hunk; nothing bounds the needle, and nothing is kept between searches.
     */
    private static List<Integer> runStarts(
        List<PatchIndex.Line> hunk, List<Predicate<String>> needle) {
      var starts = new ArrayList<Integer>();
      for (int i = 0; i + needle.size() <= hunk.size(); i++) {
        if (matchesAt(hunk, i, needle)) {
          starts.add(i);
        }
      }
      return starts;
    }

    private static boolean matchesAt(
        List<PatchIndex.Line> hunk, int offset, List<Predicate<String>> needle) {
      for (int j = 0; j < needle.size(); j++) {
        if (!needle.get(j).test(hunk.get(offset + j).normalizedText())) {
          return false;
        }
      }
      return true;
    }
  }
}
