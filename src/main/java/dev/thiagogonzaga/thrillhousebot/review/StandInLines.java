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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The lines a model secret finding stands on, as the stand-in screen reads them ({@link
 * SecurityScan#reportsStandInSecret}, #926, #1631).
 *
 * <p>A finding sits on one line, but what it reports often spans more: a range from {@code ARG
 * API_TOKEN} to the {@code ENV} line that copies it, or a workflow's {@code env:} line with the
 * entries below it. The lines read are:
 *
 * <ul>
 *   <li>the finding's own line, which must be in the diff;
 *   <li>the lines its {@code suggestion_old} quotes, when the quote is located on a run of lines
 *       that holds the finding's line ({@link DiffLineResolver#locateQuote});
 *   <li>in a Dockerfile, the whole instruction each line read belongs to, with its continuations
 *       and heredoc bodies ({@link DockerInstructions}), and, for each line read that declares a
 *       build argument with no value ({@code ARG X}), every later instruction of its stage that
 *       names {@code X} or a key an {@code ENV} or {@code ARG} instruction copies it into, and of a
 *       later stage built on that one or that declares {@code X} again;
 *   <li>in YAML, the lines indented below each line read that is an {@code env:} key with no value,
 *       and the value of each {@code run:} key read, block lines included.
 * </ul>
 *
 * <p>A walk that reaches a line the diff does not show reads the file at the head commit instead:
 * the YAML walk at a line before its block ends, the stage walk at any line after the argument's up
 * to the end of the file, since a later stage may declare it again. When the file cannot be read,
 * the reading is incomplete and the finding is kept. Comment lines are not taken in by a walk.
 *
 * <p>The lines are judged together ({@link #assignOnlyStandIns}), and three rails keep a finding
 * the stand-ins alone would let go: a line read that uses a key the lines assign or a variable they
 * copy, such as a {@code RUN} or {@code run:} command naming it, a line of the file that assigns a
 * copied variable a written-out value, and, in a Dockerfile, a key the stage walk takes in whose
 * value builds on a build argument rather than copying it ({@code ENV AUTH="Bearer $API_TOKEN"}).
 */
final class StandInLines {

  /** A Dockerfile build argument declared with no value; group 1 is its name. */
  static final Pattern BARE_ARG = Pattern.compile("\\s*+[Aa][Rr][Gg]\\s++([A-Za-z_]\\w*+)\\s*+");

  /** A build argument's name, as an {@code ARG} word with no default gives it. */
  private static final Pattern ARGUMENT_NAME = Pattern.compile("[A-Za-z_]\\w*+");

  /** The Dockerfile instructions that assign: a build argument and an environment variable. */
  private static final Set<String> ASSIGNING_INSTRUCTIONS = Set.of("ARG", "ENV");

  /** A YAML {@code env:} key with no value; group 1 is what stands before the key. */
  private static final Pattern VALUELESS_ENV =
      Pattern.compile("(\\s*+(?:-\\s++)?)env:\\s*+(?:#.*+)?");

  /** A YAML {@code run:} key; group 1 is what stands before the key, group 2 its value. */
  private static final Pattern RUN_KEY = Pattern.compile("(\\s*+(?:-\\s++)?)run:(?:\\s++(.*+))?");

  /** A YAML {@code uses:} key, the action a step runs. */
  private static final Pattern USES_KEY = Pattern.compile("\\s*+(?:-\\s++)?uses:\\s++\\S.*+");

  /** The dash that opens a YAML list item, with the blanks before and after it. */
  private static final Pattern LIST_ITEM = Pattern.compile("\\s*+-\\s++");

  /** A YAML block scalar indicator: {@code |} or {@code >}, with its chomping and indentation. */
  private static final String BLOCK_INDICATOR = "[|>](?:[-+][1-9]?|[1-9][-+]?)?";

  /** A YAML value whose lines follow its key: a block scalar indicator, or nothing. */
  private static final Pattern BLOCK_VALUE =
      Pattern.compile("(?:" + BLOCK_INDICATOR + ")?\\s*+(?:#.*+)?");

  /** What separates identifiers in a text: anything but a letter, digit or underscore. */
  private static final Pattern NON_IDENTIFIER = Pattern.compile("\\W+");

  /**
   * The GitHub expression contexts whose variables no file declares: a secret and a configuration
   * variable the repository or the organization holds ({@code ${{ secrets.X }}}, {@code ${{ vars.X
   * }}}). A {@code vars} value already copies nothing ({@link SecretScanner.Assignment#copied()});
   * it is listed so that the declaration rail does not rest on that.
   */
  private static final Set<SecretScanner.Context> UNDECLARED_CONTEXTS =
      EnumSet.of(SecretScanner.Context.SECRETS, SecretScanner.Context.VARS);

  /**
   * Names the use check has weighed, for tests that pin how it scales with the lines read. Counted,
   * never read, in production.
   */
  static final AtomicLong NAMES_WEIGHED = new AtomicLong();

  /**
   * Lines the stage walks have stepped over, for tests that pin that a walk is one pass whatever
   * the number of arguments. Counted, never read, in production.
   */
  static final AtomicLong STAGE_LINES_VISITED = new AtomicLong();

  /**
   * Lines the YAML walks have stepped over, for tests that pin that a walk reads each line a few
   * times at most. Counted, never read, in production.
   */
  static final AtomicLong YAML_LINES_VISITED = new AtomicLong();

  /**
   * Identifiers the stage walk has weighed to follow copies of a build argument, for tests that pin
   * that each copy costs about one lookup. Counted, never read, in production.
   */
  static final AtomicLong COPIES_WEIGHED = new AtomicLong();

  /**
   * Names the stage walk has held in the sets of the stages it passed, counted where each set is
   * built, and looked up through the stages a stage builds on, for tests that pin that a chain of
   * stages costs about its length. Counted, never read, in production.
   */
  static final AtomicLong STAGE_NAMES_HELD = new AtomicLong();

  private final StandInFile file;
  private final Reading reading;

  /** The credential-named keys the finding's own line assigns, lower-cased. */
  private final Set<String> ownKeys = new HashSet<>();

  /** The credential-named keys the lines read assign, lower-cased. */
  private final Set<String> keys = new HashSet<>();

  /** The variables the lines read copy into a credential-named key, lower-cased. */
  private final Set<String> copied = new HashSet<>();

  /**
   * The variables the lines read copy into a credential-named key inside a quoted value with a
   * blank ({@link StandInFile.View#spacedAssignments}), lower-cased: the copy check follows them
   * too ({@link #copiedVariableWrittenOut}), and nothing else reads them.
   */
  private final Set<String> copiedWithBlanks = new HashSet<>();

  /**
   * Whether a line read beyond the finding's own gives a credential-named key a value from a source
   * the screen does not follow ({@link SecretScanner.Assignment#unfollowed}). The finding's own
   * line stands in on such a value, as it did before the screen read other lines.
   */
  private boolean unfollowedBeyondOwnLine;

  /**
   * Whether any line read, the finding's own included, gives a credential-named key a value from a
   * source the screen does not follow ({@link SecretScanner.Assignment#unfollowed}): what holds a
   * carried finding ({@link #readsUnfollowedSource}).
   */
  private boolean unfollowedRead;

  private StandInLines(StandInFile file, Reading reading, int own) {
    this.file = file;
    this.reading = reading;
    var view = reading.view;
    for (int line : reading.read) {
      if (!view.parse(line)) {
        // Past what the screen judges of the file: the finding is kept.
        reading.incomplete = true;
        return;
      }
      keys.addAll(view.credentialKeys(line));
      view.assignments(line).stream()
          .filter(SecretScanner.Assignment::credential)
          .map(SecretScanner.Assignment::copied)
          .filter(Objects::nonNull)
          .forEach(copied::add);
      view.spacedAssignments(line).stream()
          .filter(SecretScanner.Assignment::credential)
          .map(SecretScanner.Assignment::copied)
          .filter(Objects::nonNull)
          .forEach(copiedWithBlanks::add);
      boolean unfollowed =
          Stream.concat(view.assignments(line).stream(), view.spacedAssignments(line).stream())
              .anyMatch(assignment -> assignment.credential() && assignment.unfollowed());
      unfollowedBeyondOwnLine |= unfollowed && line != own;
      unfollowedRead |= unfollowed;
    }
    if (reading.read.contains(own)) {
      ownKeys.addAll(view.credentialKeys(own));
    }
  }

  /**
   * The lines {@code finding} stands on in {@code resolver}'s diff; none when its line is not, or
   * when its path is not itself a diff file with lines: a finding is read on its own file only.
   */
  static StandInLines of(ReviewResponse.Finding finding, DiffLineResolver resolver) {
    var file = resolver.standInFile(finding.file());
    if (!file.path().equals(finding.file()) || raisedOnRemovedLines(finding, resolver)) {
      // A path the pull request removes, or one that names no diff file, resolves to another
      // file, and a finding raised on removed lines is about code the new file no longer holds:
      // the lines are not the ones the finding is about, so none is read.
      file = StandInFile.NONE;
    }
    int own = finding.line();
    var quoted =
        file.diff().has(own)
            ? resolver
                .locateQuote(finding.file(), finding.suggestionOld(), own)
                .filter(range -> range.startLine() <= own && own <= range.endLine())
                .orElse(null)
            : null;
    var reading = Reading.of(file, file.diff(), own, quoted);
    // Past what the screen judges of the file, the head's lines would be judged on the same budget.
    if (reading.incomplete && !file.budgetSpent()) {
      var head = file.head();
      if (head.isPresent()) {
        reading = Reading.of(file, head.get(), own, quoted);
      }
    }
    return new StandInLines(file, reading, own);
  }

  /**
   * Whether {@code finding} was raised on the lines the pull request removes: the side stored with
   * it says so ({@link DiffLineResolver#raisedAnchor}), or its quote stands on removed lines and on
   * no line of the new file ({@link DiffLineResolver#quotedOnRemovedLinesOnly}).
   */
  private static boolean raisedOnRemovedLines(
      ReviewResponse.Finding finding, DiffLineResolver resolver) {
    return resolver
            .raisedAnchor(finding)
            .filter(anchor -> anchor.side() == DiffLineResolver.Side.LEFT)
            .isPresent()
        || resolver.quotedOnRemovedLinesOnly(finding.file(), finding.suggestionOld());
  }

  /**
   * A {@code FROM} instruction on one line: group 1 is the image or the earlier stage it builds on,
   * group 2 the name it gives its own stage. One that runs on to another line does not match.
   */
  private static final Pattern FROM_STAGE =
      Pattern.compile("(?i)\\s*+FROM(?:\\s++--\\S++)*+\\s++(\\S++)(?:\\s++AS\\s++(\\S++))?\\s*+");

  /** What a stage name can be: an image reference holds a mark ({@code :}, {@code /}) none does. */
  private static final Pattern STAGE_NAME = Pattern.compile("[a-z][a-z0-9_.-]*+");

  /**
   * The most stages, each setting names of its own, one stage's inheritance runs through before the
   * walk stops reading it and keeps the finding, so a lookup costs a bounded number of steps.
   */
  private static final int MAX_CARRYING_STAGES = 64;

  /**
   * The names a stage carries on: those its own {@code ENV} instructions set from an active name,
   * over those of the stage it builds on, which are shared rather than copied (#1631). {@code
   * depth} counts the stages in the chain.
   */
  private record Carried(Set<String> own, Carried base, int depth) {

    /** Counts the names this stage's set holds, so a set copied per stage shows in the count. */
    Carried {
      STAGE_NAMES_HELD.addAndGet(own.size());
    }

    static Carried over(Set<String> own, Carried base) {
      return new Carried(own, base, base == null ? 1 : base.depth + 1);
    }
  }

  /**
   * The names a stage walk follows, and what the stages it has passed carry on: the names their
   * {@code ENV} instructions set from an active name, which a stage built on one of them inherits
   * (#1631). An inherited name is looked up in what the stage built on carries, not copied in.
   */
  private static final class StageWalk {

    /** The names the current stage makes active itself, by the line that did. */
    private final Map<String, Integer> active = new HashMap<>();

    /** The build arguments the walk follows, which a later stage may declare again. */
    private final Set<String> arguments;

    /** By stage name, lower-cased, what the stage carries on; a stage carrying none is absent. */
    private final Map<String, Carried> carriedByStage = new HashMap<>();

    /** What the stage the current one builds on carries on, active from {@link #fromLine}. */
    private Carried inherited;

    /** The line of the current stage's {@code FROM}. */
    private int fromLine;

    /** The names the current stage's own {@code ENV} instructions carry on. */
    private Set<String> carries = new HashSet<>();

    /**
     * The current stage's name, lower-cased: empty for a stage with none, {@code null} when the
     * lines held do not show its {@code FROM}.
     */
    private String stage;

    /**
     * Whether an ENV instruction the walk passed carries a name on to later stages: one in a stage
     * with a name, or whose name the lines held do not show. A stage with none cannot be built on.
     */
    private boolean carriedOn;

    /**
     * Whether a stage whose {@code FROM} the lines held do not show carried a name on: a later
     * {@code FROM} naming any stage may build on it.
     */
    private boolean unnamedCarried;

    private StageWalk(String stage, Collection<String> arguments) {
      this.stage = stage;
      this.arguments = Set.copyOf(arguments);
    }

    /**
     * The build arguments the walk follows that an {@code ARG} instruction whose words are {@code
     * words} ({@link #argumentWords}) declares again, each word read as a name with or without a
     * default ({@code name[=default]}), as BuildKit reads it: a stage that declares one receives
     * the value passed, which replaces the default.
     */
    List<String> declaredAgain(List<String> words) {
      return words.stream().map(StageWalk::argumentName).filter(arguments::contains).toList();
    }

    /** The name an {@code ARG} word declares: what stands before its {@code =}, if it has one. */
    private static String argumentName(String word) {
      int equals = word.indexOf('=');
      return equals < 0 ? word : word.substring(0, equals);
    }

    /**
     * Whether {@code name} is active for an instruction starting on {@code start}: made so on a
     * line before it in this stage, or carried on by the stage this one builds on.
     */
    boolean isActive(String name, int start) {
      if (active.getOrDefault(name, start) < start) {
        return true;
      }
      var carrier = fromLine < start ? inherited : null;
      while (carrier != null) {
        STAGE_NAMES_HELD.incrementAndGet();
        if (carrier.own().contains(name)) {
          return true;
        }
        carrier = carrier.base();
      }
      return false;
    }

    /** Makes {@code name} active from {@code start}, carried on to later stages by an ENV. */
    void carry(String name, int start, boolean env) {
      active.putIfAbsent(name, start);
      if (env) {
        carries.add(name);
        carriedOn |= stage == null || !stage.isEmpty();
        unnamedCarried |= stage == null;
      }
    }

    /**
     * Whether lines past those held may still matter: names are active, the stage inherits some, or
     * a stage passed carries one on, which a later stage built on it would inherit.
     */
    boolean live() {
      return !active.isEmpty() || inherited != null || carriedOn;
    }

    /**
     * Moves the walk into the stage the {@code FROM} instruction {@code text} on {@code line}
     * starts: what a stage it builds on carries on stays active, the rest ends. Answers whether the
     * walk cannot tell what that stage inherits while it is {@linkplain #live live}: when the
     * {@code FROM} runs on to another line, names its base through a variable, or may name a stage
     * whose {@code FROM} the lines held do not show.
     */
    boolean enter(String text, int line) {
      var carried = carried();
      if (stage != null && !stage.isEmpty() && carried != null) {
        carriedByStage.put(stage, carried);
      }
      var from = FROM_STAGE.matcher(text);
      boolean read = from.matches();
      var base = read ? from.group(1).toLowerCase(Locale.ROOT) : "";
      boolean unsure =
          live()
              && (!read
                  || base.indexOf('$') >= 0
                  || (stage == null || unnamedCarried) && STAGE_NAME.matcher(base).matches());
      inherited = carriedByStage.get(base);
      // Past so many stages that each set names, the walk stops: the finding is kept.
      unsure |= inherited != null && inherited.depth() > MAX_CARRYING_STAGES;
      fromLine = line;
      active.clear();
      carries = new HashSet<>();
      stage = read ? stageName(from) : null;
      return unsure;
    }

    /** What the current stage carries on: its base's, shared as it is when it adds none. */
    private Carried carried() {
      return carries.isEmpty() ? inherited : Carried.over(carries, inherited);
    }
  }

  /** The name the {@code FROM} the matcher {@code from} has read gives its stage, lower-cased. */
  private static String stageName(Matcher from) {
    return Objects.toString(from.group(2), "").toLowerCase(Locale.ROOT);
  }

  /** A YAML mapping a walk is inside: the column of its keys, and what they hold. */
  private static final class Mapping {

    private final int column;

    /** Whether one of its keys is {@code uses:}: the mapping is a step that runs an action. */
    private boolean runsAction;

    /** Whether one of its keys is an {@code env:} key the reading holds. */
    private boolean holdsEnvRead;

    private Mapping(int column) {
      this.column = column;
    }
  }

  /**
   * The lines read in one view of the file, the lines among them that are a {@code run:} key's
   * value, and whether the reading lacks a line it needs.
   */
  private static final class Reading {

    private final StandInFile.View view;
    private final SortedSet<Integer> read = new TreeSet<>();
    private final Set<Integer> runValues = new HashSet<>();

    /** The instructions taken in whole, by the line each starts on. */
    private final Set<Integer> taken = new HashSet<>();

    /**
     * The keys, lower-cased, that an {@code ENV} or {@code ARG} instruction the stage walk took in
     * copies a build argument into: each carries the argument's value, so a command naming one uses
     * it.
     */
    private final Set<String> carried = new HashSet<>();

    /**
     * The build arguments, lower-cased, that the {@code ARG} instructions among the lines read
     * declare with no value, the ones the stage walk starts from: a command naming one uses it,
     * whether or not an {@code ENV} copies it into a key.
     */
    private final Set<String> arguments = new HashSet<>();

    /**
     * The lines of the YAML mappings a walk stepped over, but for their {@code run:} values: a line
     * among them that names a key or a copied variable, such as an action's {@code with:} input,
     * uses it whatever key it sets. An entry of an {@code env:} block read ({@link #envEntries}) is
     * left to {@link #uses} instead, which takes it for a use only when it copies a key under one
     * naming no credential.
     */
    private final Set<Integer> mappingLines = new HashSet<>();

    /**
     * The entries of the {@code env:} blocks read: they assign the keys. One that copies a key
     * under a key naming no credential ({@code VERSION: ${API_TOKEN}}) still uses it ({@link
     * #uses}): the YAML reading follows no copy, so a {@code run:} value naming the copy would go
     * unseen.
     */
    private final Set<Integer> envEntries = new HashSet<>();

    /**
     * The YAML mappings walked so far, by first line, each with its last. A mapping holding an
     * {@code env:} key read inside one is walked already, and a walk of a mapping that holds one
     * steps over its lines.
     */
    private final TreeMap<Integer, Integer> walked = new TreeMap<>();

    /**
     * Whether the reading lacks a line it needs: one the view does not hold, one a walk cannot
     * place, or one past what the screen judges of the file ({@link
     * StandInFile#JUDGED_CHARACTERS}). The finding is then kept.
     */
    private boolean incomplete;

    /** Whether an {@code env:} block read sits on a step that runs an action ({@code uses:}). */
    private boolean passedToAction;

    /**
     * Whether an {@code ENV} or {@code ARG} instruction the stage walk took in gives a key a value
     * that names a build argument, or a key carrying one, but is no stand-in copy of it ({@code ENV
     * AUTH="Bearer $API_TOKEN"}): the walk does not follow such a key, and the finding is kept.
     */
    private boolean embedsArgument;

    private Reading(StandInFile.View view) {
      this.view = view;
    }

    /**
     * The lines {@code view} holds of a finding on line {@code own} whose quote is located on
     * {@code quoted} ({@code null} for none); none when the view does not hold its line.
     */
    static Reading of(
        StandInFile file, StandInFile.View view, int own, DiffLineResolver.LineRange quoted) {
      var reading = new Reading(view);
      if (view.has(own)) {
        reading.read.add(own);
        if (quoted != null) {
          reading.read.addAll(
              view.lines().subMap(quoted.startLine(), true, quoted.endLine(), true).keySet());
        }
        if (file.dockerfile()) {
          reading.wholeInstructions();
          reading.walkStages();
        } else if (file.yaml()) {
          reading.walkBlocks();
        }
      }
      return reading;
    }

    /** Takes in the whole instruction each line read belongs to. */
    private void wholeInstructions() {
      var instructions = view.instructions();
      for (int line : List.copyOf(read)) {
        take(instructions, instructions.startOf(line));
      }
    }

    private void take(DockerInstructions instructions, int start) {
      if (start != DockerInstructions.NONE && taken.add(start)) {
        read.addAll(view.lines().subMap(start, true, instructions.end(start), true).keySet());
        incomplete |= instructions.open(start);
      }
    }

    /**
     * Takes in, for each build argument a line read declares with no value, every later instruction
     * of its stage that names it or a key it is copied into, in one pass over the stages from the
     * first such line, so the cost does not grow with the number of arguments.
     */
    private void walkStages() {
      var declared = declaredArguments();
      if (declared.isEmpty()) {
        return;
      }
      var instructions = view.instructions();
      var names = declared.values().stream().flatMap(List::stream).toList();
      names.forEach(name -> arguments.add(name.toLowerCase(Locale.ROOT)));
      var walk = new StageWalk(stageAbove(instructions, declared.firstKey()), names);
      int expected = declared.firstKey();
      for (int line : view.lines().tailMap(declared.firstKey(), true).keySet()) {
        STAGE_LINES_VISITED.incrementAndGet();
        if (line != expected) {
          // The walk runs on into lines the view does not hold, where a later stage may build on
          // a stage passed or declare the argument again.
          incomplete = true;
          return;
        }
        expected = line + 1;
        visit(instructions, line, walk);
        if (incomplete) {
          // A FROM the walk cannot place, or past the stages it follows: the finding is kept.
          return;
        }
      }
      incomplete |= !view.reachesEnd();
    }

    /**
     * The name of the stage line {@code from} is in, lower-cased, from the {@code FROM} above it:
     * empty for a stage with no name or for lines above every {@code FROM}, {@code null} when the
     * view does not hold the lines up to it or the {@code FROM} runs on to another line.
     */
    private String stageAbove(DockerInstructions instructions, int from) {
      for (int line = from - 1; line >= 1; line--) {
        STAGE_LINES_VISITED.incrementAndGet();
        if (!view.has(line)) {
          return null;
        }
        if (instructions.startOf(line) == line && "FROM".equals(instructions.keyword(line))) {
          var stage = FROM_STAGE.matcher(view.text(line));
          return stage.matches() ? stageName(stage) : null;
        }
      }
      return "";
    }

    /**
     * The build arguments the {@code ARG} instructions the lines read start declare with no value,
     * by the line each instruction starts on: every word after the keyword that is a name with no
     * {@code =}, the instruction's lines joined as Docker joins them ({@link #joined}), as BuildKit
     * reads an {@code ARG} that declares several names ({@code ARG API_TOKEN BUILD_ID}).
     */
    private TreeMap<Integer, List<String>> declaredArguments() {
      var instructions = view.instructions();
      var declared = new TreeMap<Integer, List<String>>();
      for (int line : read) {
        if (instructions.startOf(line) == line && "ARG".equals(instructions.keyword(line))) {
          var words = argumentWords(joined(instructions, line));
          // An ARG whose quoting is not read simply may declare any name: the finding is kept.
          incomplete |= words.isEmpty();
          var names =
              words.orElse(List.of()).stream()
                  .filter(word -> ARGUMENT_NAME.matcher(word).matches())
                  .toList();
          if (!names.isEmpty()) {
            declared.put(line, names);
          }
        }
      }
      return declared;
    }

    /**
     * Steps the stage walk over {@code line}: a {@code FROM} ends the arguments' stage, keeping
     * what an earlier stage it builds on carries on ({@link StageWalk#enter}), an {@code ARG} that
     * declares an argument the walk follows, first or again, with or without a default, makes it
     * active ({@link StageWalk#declaredAgain}), an instruction naming one is taken in, and a key
     * such an instruction copies one into joins them too.
     */
    private void visit(DockerInstructions instructions, int line, StageWalk walk) {
      int start = instructions.startOf(line);
      if (start == line && "FROM".equals(instructions.keyword(line))) {
        incomplete |= walk.enter(view.text(line), line);
      }
      if (start == line && "ARG".equals(instructions.keyword(start))) {
        var words = argumentWords(joined(instructions, start));
        if (words.isEmpty()) {
          // An ARG whose quoting is not read simply may declare an argument again.
          incomplete = true;
          return;
        }
        walk.declaredAgain(words.get()).forEach(again -> walk.active.putIfAbsent(again, start));
      }
      if (start != DockerInstructions.NONE && namesActive(line, start, walk)) {
        take(instructions, start);
        followCopies(instructions, line, start, walk);
      }
    }

    /**
     * The words of {@code instruction}, an {@code ARG} instruction with its lines joined, after its
     * keyword, as BuildKit parts them: at blanks outside quotes, a quoted default read whole with
     * its quotes ({@code MSG="deploy now"}). Empty when the quoting is not read simply: a quote
     * left open, a quote in a name, or an escape character inside quotes or before a blank.
     */
    static Optional<List<String>> argumentWords(String instruction) {
      var words = new ArrayList<String>();
      var word = new StringBuilder();
      char quote = 0;
      char previous = ' ';
      for (char c : instruction.strip().toCharArray()) {
        if (unreadable(c, previous, quote, word)) {
          return Optional.empty();
        }
        if (quote == 0 && Character.isWhitespace(c)) {
          addWord(words, word);
        } else {
          if (quote == 0 && isQuote(c)) {
            quote = c;
          } else if (c == quote) {
            quote = 0;
          }
          word.append(c);
        }
        previous = c;
      }
      if (quote != 0) {
        return Optional.empty();
      }
      addWord(words, word);
      return Optional.of(words.stream().skip(1).toList());
    }

    /**
     * Whether {@code c}, after {@code previous}, with {@code quote} open (0 when none) and {@code
     * word} read so far, makes an ARG's quoting more than {@link #argumentWords} reads.
     */
    private static boolean unreadable(char c, char previous, char quote, CharSequence word) {
      if (quote != 0) {
        return isEscape(c);
      }
      return isEscape(previous) && Character.isWhitespace(c)
          || isQuote(c) && word.toString().indexOf('=') < 0;
    }

    private static void addWord(List<String> words, StringBuilder word) {
      if (!word.isEmpty()) {
        words.add(word.toString());
        word.setLength(0);
      }
    }

    private static boolean isQuote(char c) {
      return c == '"' || c == '\'';
    }

    /** Whether {@code c} is an escape character: {@code \}, or the backtick a directive names. */
    private static boolean isEscape(char c) {
      return c == '\\' || c == '`';
    }

    /**
     * The instruction starting on {@code start} with the lines held of it joined as Docker joins
     * them: each without the escape character that continues it, the next as written, a comment or
     * blank line inside it left out.
     */
    private String joined(DockerInstructions instructions, int start) {
      var joined = new StringBuilder();
      for (var entry : view.lines().subMap(start, true, instructions.end(start), true).entrySet()) {
        if (entry.getKey() == start || !blankOrComment(entry.getValue())) {
          joined.append(instructions.withoutContinuation(entry.getValue()));
        }
      }
      return joined.toString();
    }

    /**
     * Makes active each key that {@code line}, part of the {@code ENV} or {@code ARG} instruction
     * starting on {@code start}, copies an active name into ({@code ENV APP_TOKEN=${API_TOKEN}},
     * {@code ENV AUTH=${API_TOKEN}}), whatever it names: the key carries the argument's value to
     * the later instructions of the stage. A {@code RUN} that sets a variable does not, since its
     * shell ends with it. A key whose value names an active name otherwise, anywhere in it and
     * whatever else it holds ({@code ENV AUTH="Bearer $API_TOKEN"}, {@link
     * SecretScanner.Assignment#references}), is not followed: it keeps the finding ({@link
     * #embedsArgument}).
     */
    private void followCopies(
        DockerInstructions instructions, int line, int start, StageWalk walk) {
      var keyword = instructions.keyword(start);
      boolean env = "ENV".equals(keyword);
      if (!env && !"ARG".equals(keyword)) {
        return;
      }
      if (!view.parse(line)) {
        // Past what the screen judges of the file: the finding is kept.
        incomplete = true;
        return;
      }
      var byName = view.identifiersByName(line);
      Stream.concat(view.assignments(line).stream(), view.spacedAssignments(line).stream())
          .forEach(
              assignment -> {
                if (copiesActive(written(byName, assignment.copied()), start, walk)) {
                  carried.add(assignment.key());
                  for (var identifier : written(byName, assignment.key())) {
                    COPIES_WEIGHED.incrementAndGet();
                    walk.carry(identifier, start, env);
                  }
                } else {
                  embedsArgument |= referencesActive(assignment.references(), byName, start, walk);
                }
              });
    }

    /**
     * Whether one of {@code names}, lower-cased, is a name a line writes, in a form its {@code
     * byName} holds, that is declared on a line before {@code start} ({@link #copiesActive}).
     */
    private static boolean referencesActive(
        List<String> names, Map<String, List<String>> byName, int start, StageWalk walk) {
      return names.stream().anyMatch(name -> copiesActive(written(byName, name), start, walk));
    }

    /**
     * The forms a line writes {@code name} in, lower-cased or {@code null}, by the line's {@code
     * byName}; none for {@code null}.
     */
    private static List<String> written(Map<String, List<String>> byName, String name) {
      return name == null ? List.of() : byName.getOrDefault(name, List.of());
    }

    /**
     * Whether one of {@code forms}, the forms a line writes a copied variable in, is a name
     * declared on a line before {@code start}. A name the instruction itself makes active is not:
     * Docker reads a variable an instruction uses as it stood before that instruction.
     */
    private static boolean copiesActive(List<String> forms, int start, StageWalk walk) {
      for (var identifier : forms) {
        COPIES_WEIGHED.incrementAndGet();
        if (walk.isActive(identifier, start)) {
          return true;
        }
      }
      return false;
    }

    /**
     * Whether {@code line}, part of the instruction starting on {@code start}, names, in its own
     * case, an argument declared on a line before that instruction.
     */
    private boolean namesActive(int line, int start, StageWalk walk) {
      for (var identifier : view.identifiers(line)) {
        if (walk.isActive(identifier, start)) {
          return true;
        }
      }
      return false;
    }

    /**
     * Takes in the lines below each line read that is an {@code env:} key with no value, with the
     * {@code run:} values of the mapping holding that key ({@link #walkScope}), and the value lines
     * of each {@code run:} key read. A line inside a block an earlier walk took in is not walked
     * from again.
     */
    private void walkBlocks() {
      int covered = 0;
      for (int line : List.copyOf(read)) {
        if (line <= covered) {
          continue;
        }
        var text = view.text(line);
        var env = VALUELESS_ENV.matcher(text);
        var run = RUN_KEY.matcher(text);
        if (env.matches()) {
          var before = env.group(1);
          covered = Math.max(covered, block(line, before.length(), false));
          walkScope(line, before.length(), before.indexOf('-') >= 0);
        } else if (run.matches()) {
          covered = Math.max(covered, runValue(line, run));
        }
      }
    }

    /**
     * Takes in the {@code run:} key on {@code line} as a command, with the lines of its value when
     * they follow the key, and returns the last line taken in.
     */
    private int runValue(int line, Matcher run) {
      read.add(line);
      runValues.add(line);
      return BLOCK_VALUE.matcher(Objects.toString(run.group(2), "")).matches()
          ? block(line, run.group(1).length(), true)
          : line;
    }

    /**
     * Takes in the {@code run:} values of the mapping that holds the {@code env:} key on {@code
     * line}, whose keys stand at {@code column}: a step's own {@code run:}, the steps of a job, the
     * jobs of a workflow, which are what the entries are set for. The mapping runs up to the list
     * item that opens it ({@code opensItem} when that is the key's own line) or to the line below
     * its parent key, and down to the first line indented less than its keys. A mapping inside one
     * walked already is not walked again: that walk read it, mapping by mapping, and any {@code
     * env:} key read in a mapping that also has a {@code uses:} key passes the entries to that
     * step's action ({@link #enter}).
     */
    private void walkScope(int line, int column, boolean opensItem) {
      if (walkedMapping(line) != null) {
        return;
      }
      int first = opensItem ? line : scopeStart(line, column);
      int last = scopeEnd(line, column);
      var lines = view.lines();
      var mappings = new ArrayDeque<Mapping>();
      var at = lines.ceilingKey(first);
      while (at != null && at <= last) {
        YAML_LINES_VISITED.incrementAndGet();
        // A mapping walked already: its run: values, its lines and its action steps are read.
        var walkedOne = walkedMapping(at);
        int next = walkedOne != null ? walkedOne.getValue() : step(mappings, at, lines.get(at));
        at = lines.higherKey(next);
      }
      mappings.forEach(this::leave);
      walked.subMap(first, true, last, true).clear();
      walked.put(first, last);
    }

    /** The mapping walked already, first and last line, that holds {@code line}; none if none. */
    private Map.Entry<Integer, Integer> walkedMapping(int line) {
      var mapping = walked.floorEntry(line);
      return mapping != null && line <= mapping.getValue() ? mapping : null;
    }

    /**
     * Steps a walk over line {@code at}, which holds {@code text}, inside the {@code mappings} it
     * is in, and returns the last line it took in: a {@code run:} value's last line, else {@code
     * at}.
     */
    private int step(Deque<Mapping> mappings, int at, String text) {
      if (blankOrComment(text)) {
        return at;
      }
      var mapping = enter(mappings, text);
      var run = RUN_KEY.matcher(text);
      if (run.matches()) {
        // What looks like a run: key inside the value taken in is part of that value.
        return runValue(at, run);
      }
      mappingLines.add(at);
      if (USES_KEY.matcher(text).matches()) {
        mapping.runsAction = true;
      } else if (VALUELESS_ENV.matcher(text).matches() && read.contains(at)) {
        mapping.holdsEnvRead = true;
      }
      return at;
    }

    /**
     * The mapping whose key {@code text}, the next line of a walk, is, after leaving the mappings
     * it is indented less than: a line whose key stands where the innermost mapping's keys do is
     * one of them, and any other opens a mapping of its own.
     */
    private Mapping enter(Deque<Mapping> mappings, String text) {
      int indent = indent(text);
      while (!mappings.isEmpty() && mappings.peek().column > indent) {
        leave(mappings.pop());
      }
      int column = keyColumn(text);
      if (mappings.isEmpty() || mappings.peek().column != column) {
        mappings.push(new Mapping(column));
      }
      return mappings.peek();
    }

    /** Ends {@code mapping}: a step that runs an action passes it the env: entries read on it. */
    private void leave(Mapping mapping) {
      passedToAction |= mapping.runsAction && mapping.holdsEnvRead;
    }

    /**
     * The first line of the mapping whose keys stand at {@code column} and that holds line {@code
     * from}: the list item opening it, or the first line below its parent key. A line the view does
     * not hold on the way makes the reading incomplete.
     */
    private int scopeStart(int from, int column) {
      int first = from;
      int line = from - 1;
      while (line >= 1) {
        YAML_LINES_VISITED.incrementAndGet();
        var inside = walkedMapping(line);
        if (inside != null && inside.getKey() < line) {
          // A mapping walked already: each of its lines but its first is indented past these keys.
          first = inside.getKey() + 1;
          line = inside.getKey();
        } else if (!view.has(line)) {
          incomplete = true;
          return first;
        } else if (blankOrComment(view.text(line))) {
          line--;
        } else if (indent(view.text(line)) < column) {
          return keyColumn(view.text(line)) == column ? line : first;
        } else {
          first = line;
          line--;
        }
      }
      return first;
    }

    private static boolean blankOrComment(String text) {
      return text.isBlank() || isComment(text);
    }

    /**
     * The last line of the mapping whose keys stand at {@code column} and that holds line {@code
     * from}: the line before the first one indented less than its keys. A line the view does not
     * hold on the way makes the reading incomplete.
     */
    private int scopeEnd(int from, int column) {
      int last = from;
      int expected = from + 1;
      for (var entry : view.lines().tailMap(from, false).entrySet()) {
        YAML_LINES_VISITED.incrementAndGet();
        int line = entry.getKey();
        var text = entry.getValue();
        if (line != expected) {
          incomplete = true;
          return last;
        }
        expected++;
        if (blankOrComment(text)) {
          continue;
        }
        if (indent(text) < column) {
          return last;
        }
        last = line;
      }
      incomplete |= !view.reachesEnd();
      return last;
    }

    /**
     * Takes in the lines below {@code from} indented deeper than {@code column}, blank and comment
     * lines left out but not ending the block, and returns the last one taken in. A line the view
     * does not hold before the block ends makes the reading incomplete.
     */
    private int block(int from, int column, boolean runValue) {
      int last = from;
      int expected = from + 1;
      for (var entry : view.lines().tailMap(from, false).entrySet()) {
        YAML_LINES_VISITED.incrementAndGet();
        int line = entry.getKey();
        var text = entry.getValue();
        if (line != expected) {
          incomplete = true;
          return last;
        }
        expected++;
        if (blankOrComment(text)) {
          continue;
        }
        if (indent(text) <= column) {
          return last;
        }
        read.add(line);
        if (runValue) {
          runValues.add(line);
        } else {
          envEntries.add(line);
        }
        last = line;
      }
      incomplete |= !view.reachesEnd();
      return last;
    }

    /** How far {@code text} is indented. */
    private static int indent(String text) {
      return text.length() - text.stripLeading().length();
    }

    /** The column the first key of the YAML line {@code text} stands at. */
    private static int keyColumn(String text) {
      var item = LIST_ITEM.matcher(text);
      return item.lookingAt() ? item.end() : indent(text);
    }
  }

  private static boolean isComment(String text) {
    return text.strip().startsWith("#");
  }

  /** The identifiers of {@code text}, lower-cased. */
  private static Set<String> names(String text) {
    return Set.copyOf(
        Arrays.asList(NON_IDENTIFIER.split(Objects.toString(text, "").toLowerCase(Locale.ROOT))));
  }

  /**
   * Whether the lines read assign at least one credential-named key, every one of them a stand-in,
   * with every walk complete, no {@code env:} block read on a step that runs an action, no key the
   * stage walk took in given a value that names a build argument but is no stand-in copy of it
   * ({@link Reading#embedsArgument}), no line read writing out a value ({@link
   * StandInFile.View#standsIn}), no line among them using a key or a copied variable ({@link
   * #uses}), no other line of a YAML mapping walked naming one ({@link #namesKey}), no line of the
   * file giving a copied variable a written-out value ({@link #copiedVariableWrittenOut}), and the
   * file no workflow that can run untrusted code with secrets ({@link #untrustedWorkflow}).
   */
  boolean assignOnlyStandIns(double entropyThreshold) {
    return !reading.incomplete
        && !reading.passedToAction
        && !reading.embedsArgument
        && !unfollowedBeyondOwnLine
        && !keys.isEmpty()
        && reading.read.stream()
            .allMatch(line -> reading.view.standsIn(line, entropyThreshold) && !uses(line))
        && reading.mappingLines.stream()
            .filter(line -> !reading.envEntries.contains(line))
            .noneMatch(this::namesKey)
        && !copiedVariableWrittenOut()
        && !untrustedWorkflow();
  }

  /**
   * Whether the file is a workflow an event can run, with the repository's secrets, on code a pull
   * request brings ({@link UntrustedTriggers}): the screen keeps every finding on it (#1631). The
   * file is read whole for the events, from the diff or the head commit; when neither shows it
   * whole, whether it is one is not known, and the finding is kept. Read last, so a finding the
   * other rails keep costs no head read for it.
   */
  private boolean untrustedWorkflow() {
    if (!file.workflow()) {
      return false;
    }
    var diff = file.diff();
    if (diff.namesUntrustedTrigger()) {
      return true;
    }
    if (diff.whole()) {
      return false;
    }
    var whole = file.whole();
    if (!whole.whole()) {
      // Neither the diff nor the head shows the whole file.
      return true;
    }
    return whole.namesUntrustedTrigger();
  }

  /**
   * Whether the line read at {@code line} uses a key the lines read assign, a variable they copy,
   * or a key the stage walk followed a build argument into: it names one and is no comment, and it
   * is part of a Dockerfile instruction other than {@code ARG} and {@code ENV}, or of a workflow
   * {@code run:} value, whatever it assigns, or, elsewhere, it assigns no credential-named key and
   * declares no bare build argument.
   */
  private boolean uses(int line) {
    var view = reading.view;
    var text = view.text(line);
    if (isComment(text) || !namesKey(line)) {
      return false;
    }
    if (file.dockerfile()) {
      var instructions = view.instructions();
      // A line that names a key and is no comment is part of an instruction.
      return !ASSIGNING_INSTRUCTIONS.contains(instructions.keyword(instructions.startOf(line)));
    }
    return reading.runValues.contains(line)
        || (view.credentialKeys(line).isEmpty() && !BARE_ARG.matcher(text).matches());
  }

  /**
   * Whether {@code line} names, in any case, a key the lines read assign, a variable they copy, or
   * a key the stage walk followed a build argument into.
   */
  private boolean namesKey(int line) {
    return reading.view.names(line).stream()
        .anyMatch(
            name -> {
              NAMES_WEIGHED.incrementAndGet();
              return keys.contains(name)
                  || copied.contains(name)
                  || reading.carried.contains(name)
                  || reading.arguments.contains(name);
            });
  }

  /**
   * Whether a line of the file assigns a variable the lines read copy a written-out value, directly
   * or through a variable that copy copies in turn, a copy inside a quoted value with a blank
   * included ({@link #copiedWithBlanks}). The file is read whole: from the diff when it shows every
   * line, else from the head commit when it can be read, else from the lines the diff shows. A file
   * past {@link StandInFile#WHOLE_FILE_CHARACTERS} is not read whole, and the check, which cannot
   * complete, keeps the finding.
   */
  private boolean copiedVariableWrittenOut() {
    var reached = new HashSet<>(copied);
    reached.addAll(copiedWithBlanks);
    if (reached.isEmpty()) {
      return false;
    }
    var whole = file.whole().assignmentsByKey();
    if (whole.isEmpty()) {
      return true;
    }
    var byKey = whole.get();
    var pending = new ArrayDeque<>(reached);
    while (!pending.isEmpty()) {
      for (var assignment : byKey.getOrDefault(pending.pop(), List.of())) {
        if (assignment.writtenOut() || assignment.unfollowed()) {
          return true;
        }
        var next = assignment.copied();
        if (next != null && reached.add(next)) {
          pending.push(next);
        }
      }
    }
    return false;
  }

  /**
   * Whether a line read, the finding's own included, gives a credential-named key a value from a
   * source the screen does not follow, a command or an expression other than a secret, a variable
   * or an environment value (#1631). A new finding on its own line stands in on such a value; a
   * carried one is held, since the line does not show what the value is. A variable the copy check
   * follows to such a value keeps the finding already ({@link #assignOnlyStandIns}); another key's
   * such value, a run number beside the credential, holds nothing.
   */
  boolean readsUnfollowedSource() {
    return unfollowedRead;
  }

  /**
   * Whether the line {@code finding}, carried from the prior round at {@code round} (newest first),
   * cites is still the line it was raised on (#1631). Never when it was raised on the lines the
   * pull request removes ({@link #raisedOnRemovedLines}): the line it cites holds what replaced
   * them. Otherwise when its file is unchanged since that round ({@link
   * DiffLineResolver#fileChangeSince}), or when its {@code suggestion_old} stands exactly once in
   * the file, read whole as the copy check reads it ({@link StandInFile#whole}), on a run that
   * holds the line ({@link DiffLineResolver#quotedOnceOn}). On a file that changed, or whose change
   * is not known, the line may now hold other code: a quote that stands elsewhere says the
   * finding's code moved off it, and one that stands twice, or a file not read whole or past what
   * the screen judges of one ({@link StandInFile.View#withinJudgingBudget}), leaves that open.
   */
  boolean citedAsRaised(ReviewResponse.Finding finding, int round, DiffLineResolver resolver) {
    if (raisedOnRemovedLines(finding, resolver)) {
      return false;
    }
    if (resolver.fileChangeSince(round, finding.file()) == DiffLineResolver.FileChange.UNCHANGED) {
      return true;
    }
    var shown = file.whole();
    return shown.whole()
        && shown.withinJudgingBudget()
        && shown
            .onlyRunOf(finding.suggestionOld())
            .filter(run -> run.holds(finding.line()))
            .isPresent();
  }

  /**
   * Whether the lines read are judged on every line a written-out value for a variable they copy
   * could stand on, in the file as the copy check reads it ({@link StandInFile#whole}: the diff
   * when it shows every line, else the file at the head commit, else the lines the diff shows), and
   * whether every variable a line read copies into a credential-named key is declared above it
   * there.
   *
   * <p>In a Dockerfile an {@code ARG} or {@code ENV} comes before the instructions that use it, so
   * every line from the first down to each copy is all that must be read. In any other file a value
   * the copy check follows a copied variable to can stand below the copy and still be the one used:
   * YAML keys come in any order, so a workflow's {@code env:} can follow its {@code jobs:}, and a
   * job's its {@code steps:}; a later definition wins in a properties file; a shell function's body
   * runs after the lines below it. Once the lines read copy any variable, a secret's name included
   * ({@link SecretScanner.Assignment#copied()}), such a file must be read whole ({@link
   * #copiesFollowedPastTheView}).
   *
   * <p>A declaration is, in a Dockerfile, a bare {@code ARG X}, and anywhere a line the copy check
   * reads an assignment to the variable on ({@code ARG X=…}, {@code ENV X=…}, {@code ENV X …},
   * {@code export X=…}), so the two read one set of declarations. A variable nothing above declares
   * comes from where the file does not show, and a declaration below the copy, which YAML allows,
   * holds the finding too. A value read from a secret or a configuration variable no file declares
   * ({@code ${{ secrets.X }}}, {@code ${{ vars.X }}}) needs none ({@link #copiedBy}), and one read
   * from {@code ${{ env.X }}} copies {@code X}. It reads a line only through the file's budget, as
   * the screen does, whichever check runs first: never when the reading could not parse every line
   * it holds, and the declarations stop at the first line the budget cannot parse, so a file past
   * the budget holds the finding. Where the lines run unbroken from the first and where each
   * variable is first declared are worked out once for each view of the file ({@link
   * StandInFile.View#declarations}), so each copy costs a lookup whatever the number of copies or
   * findings. Held only for a finding carried from an earlier round ({@link
   * SecurityScan#reportsCarriedStandInSecret}).
   */
  boolean copiedVariablesDeclaredInView() {
    if (reading.incomplete || copiesFollowedPastTheView()) {
      return false;
    }
    for (int line : reading.read) {
      var copiedThere = copiedBy(line);
      if (!copiedThere.isEmpty()) {
        var declarations = file.whole().declarations();
        if (!declarations.holdsDownTo(line)
            || !copiedThere.stream()
                .allMatch(variable -> declarations.declaredAbove(variable, line))) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * Whether the lines read copy a variable, a secret's name included, in a file other than a
   * Dockerfile that is not read whole, where a written-out value can stand below the copy, past the
   * lines read, and still be the one used: a copy the copy check follows, or one in a value with a
   * blank in it ({@link StandInFile.View#spacedAssignments}).
   */
  private boolean copiesFollowedPastTheView() {
    return !file.dockerfile()
        && (!copied.isEmpty() || copiesInASpacedValue())
        && !file.whole().whole();
  }

  /** Whether a line read copies a variable into a credential-named key in a spaced value. */
  private boolean copiesInASpacedValue() {
    return reading.read.stream()
        .flatMap(line -> reading.view.spacedAssignments(line).stream())
        .anyMatch(assignment -> assignment.credential() && assignment.copied() != null);
  }

  /**
   * The variables the line read at {@code line} copies into a credential-named key, lower-cased, in
   * its assignments and in those with a blank in their value ({@link
   * StandInFile.View#spacedAssignments}), less those an assignment reads from a secret or a
   * configuration variable no file declares ({@link #UNDECLARED_CONTEXTS}, by {@link
   * SecretScanner.Assignment#context()}): a {@code ${{ env.X }}} copies {@code X} as {@code ${X}}
   * does.
   */
  private Set<String> copiedBy(int line) {
    return Stream.concat(
            reading.view.assignments(line).stream(), reading.view.spacedAssignments(line).stream())
        .filter(SecretScanner.Assignment::credential)
        .filter(assignment -> !UNDECLARED_CONTEXTS.contains(assignment.context()))
        .map(SecretScanner.Assignment::copied)
        .filter(Objects::nonNull)
        .collect(Collectors.toSet());
  }

  /**
   * Whether the finding's own line assigns a credential-named key, so a drop rests on it as it did
   * before the screen read other lines.
   */
  boolean ownLineAssigns() {
    return !ownKeys.isEmpty();
  }

  /**
   * Whether {@code title} names, as a whole identifier in any case, a credential-named key the
   * finding's own line assigns: {@code BOOKING_API_TOKEN} for {@code ENV
   * BOOKING_API_TOKEN=${BOOKING_API_TOKEN}} (#952).
   */
  boolean namedByOwnLine(String title) {
    return names(title).stream().anyMatch(ownKeys::contains);
  }

  /**
   * Whether {@code title} names, as a whole identifier in any case, a key the lines read assign or
   * a variable they copy into one: {@code API_TOKEN} for {@code ENV
   * VET_BOARD_API_TOKEN=${API_TOKEN}}.
   */
  boolean namedBy(String title) {
    var named = names(title);
    return Stream.concat(keys.stream(), copied.stream()).anyMatch(named::contains);
  }
}
