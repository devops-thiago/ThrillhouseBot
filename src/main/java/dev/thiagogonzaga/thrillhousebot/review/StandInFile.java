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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * One changed file as the stand-in screen reads it (#1631), built once per review by {@link
 * DiffLineResolver#standInFile} and shared by every finding on the file: the lines the diff shows,
 * the file at the head commit, read only when a reading needs a line the diff does not show, and
 * what the screen derives from each line, worked out once per line.
 */
final class StandInFile {

  /** Files built, for tests that pin one build per file per review. Counted, never read. */
  static final AtomicInteger BUILDS = new AtomicInteger();

  /**
   * Characters the screen judges of one file in a review, across every reading of it (#1631):
   * parsing a line for its assignments, and judging whether it stands in, each spend the line's
   * length, up to the longest line the scanner reads, once, when first worked out. The parse the
   * copied-variable check makes of the whole file ({@link View#assignmentsByKey}) spends none of
   * it; {@link #WHOLE_FILE_CHARACTERS} bounds that check instead. Past it, a reading that needs
   * another line is incomplete and its finding is kept, so a file a pull request brings in at any
   * size costs a bounded reading; the files a review meets judge far less.
   */
  static final int JUDGED_CHARACTERS = 128 * 1024;

  /**
   * Characters past which the copied-variable check does not read a file whole ({@link
   * View#assignmentsByKey}): the check cannot complete, and the finding is kept.
   */
  static final int WHOLE_FILE_CHARACTERS = 512 * 1024;

  /**
   * Characters of the lines parsed or judged, for tests that pin the budget. Counted, never read.
   */
  static final AtomicLong CHARACTERS_JUDGED = new AtomicLong();

  /** A path no diff file resolves: no line is held. */
  static final StandInFile NONE =
      new StandInFile("", Collections.emptyNavigableMap(), false, Optional::empty);

  private final String path;
  private final boolean dockerfile;
  private final boolean yaml;
  private final boolean workflow;

  /** What the screen may still judge of the file, shared by the diff's lines and the head's. */
  private final Budget budget = new Budget(JUDGED_CHARACTERS);

  private final View diff;
  private final Supplier<Optional<List<String>>> headLines;
  private boolean headRead;
  private View head;

  /**
   * @param path the diff file's path, which tells a Dockerfile and YAML apart
   * @param diffLines the right-side lines the diff shows, by number
   * @param reachesEnd whether the last of {@code diffLines} is the file's last line
   * @param headLines reads the file at the head commit; empty when it cannot be read
   */
  StandInFile(
      String path,
      NavigableMap<Integer, String> diffLines,
      boolean reachesEnd,
      Supplier<Optional<List<String>>> headLines) {
    BUILDS.incrementAndGet();
    this.path = path;
    this.dockerfile = IacScanner.isDockerfile(path);
    this.yaml = IacScanner.isYaml(path);
    this.workflow = yaml && path.startsWith(".github/workflows/");
    var lines = new TreeMap<Integer, String>();
    diffLines.forEach((number, text) -> lines.put(number, withoutCarriageReturn(text)));
    this.diff = new View(lines, reachesEnd, dockerfile, budget);
    this.headLines = headLines;
  }

  /** The diff file's path. */
  String path() {
    return path;
  }

  /**
   * {@code text} without the carriage return a file with CRLF line ends leaves at the end of each
   * line, so every pattern the screen reads a line with sees it as it would on an LF file.
   */
  private static String withoutCarriageReturn(String text) {
    return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
  }

  boolean dockerfile() {
    return dockerfile;
  }

  boolean yaml() {
    return yaml;
  }

  /** Whether the file is a GitHub Actions workflow: a YAML file under {@code .github/workflows}. */
  boolean workflow() {
    return workflow;
  }

  /** The lines the diff shows. */
  View diff() {
    return diff;
  }

  /**
   * Whether the screen has spent what it may judge of the file ({@link #JUDGED_CHARACTERS}): a
   * reading that needs another line of it, of the diff or of the head, cannot get it.
   */
  boolean budgetSpent() {
    return budget.spent;
  }

  /** The file at the head commit, read on first need and once; empty when it cannot be read. */
  synchronized Optional<View> head() {
    if (!headRead) {
      headRead = true;
      head =
          headLines
              .get()
              .map(
                  lines -> {
                    var numbered = new TreeMap<Integer, String>();
                    for (int i = 0; i < lines.size(); i++) {
                      numbered.put(i + 1, withoutCarriageReturn(lines.get(i)));
                    }
                    return new View(numbered, true, dockerfile, budget);
                  })
              .orElse(null);
    }
    return Optional.ofNullable(head);
  }

  /**
   * Every line of the file: the diff's when it shows them all, else the head file's when it can be
   * read, else, failing both, the lines the diff shows.
   */
  View whole() {
    return diff.whole() ? diff : head().orElse(diff);
  }

  /**
   * Lines of the file by number, and what the screen derives from each, worked out on first use.
   * One review's thread reads it.
   */
  static final class View {

    /** What separates identifiers in a text: anything but a letter, digit or underscore. */
    private static final Pattern NON_IDENTIFIER = Pattern.compile("\\W+");

    private final NavigableMap<Integer, String> lines;
    private final boolean reachesEnd;
    private final boolean dockerfile;
    private final Budget budget;

    /** The characters of the lines held, each up to the longest line the scanner reads. */
    private final long characters;

    private final Map<Integer, Set<String>> identifiers = new ConcurrentHashMap<>();
    private final Map<Integer, Map<String, List<String>>> identifiersByName =
        new ConcurrentHashMap<>();
    private final Map<Integer, Parsed> parsed = new ConcurrentHashMap<>();
    private final Map<LineAtBar, Boolean> standsIn = new ConcurrentHashMap<>();
    private DockerInstructions instructions;
    private Map<String, List<SecretScanner.Assignment>> assignmentsByKey;
    private Boolean untrustedTrigger;
    private StandInDeclarations declarations;
    private final Map<String, Optional<DiffLineResolver.LineRange>> onlyRuns =
        new ConcurrentHashMap<>();

    private View(
        NavigableMap<Integer, String> lines,
        boolean reachesEnd,
        boolean dockerfile,
        Budget budget) {
      this.lines = lines;
      this.reachesEnd = reachesEnd;
      this.dockerfile = dockerfile;
      this.budget = budget;
      this.characters = lines.values().stream().mapToLong(View::judged).sum();
    }

    /**
     * What judging {@code text} spends: its length, up to the longest line the scanner reads, since
     * it reads no further into a longer one.
     */
    private static int judged(String text) {
      return Math.min(text.length(), SecretScanner.MAX_GENERIC_LINE_LENGTH);
    }

    /** One line's assignments, worked out together, once ({@link #parse}). */
    private record Parsed(
        List<SecretScanner.Assignment> assignments,
        List<SecretScanner.Assignment> spaced,
        List<String> credentialKeys) {}

    /** The lines held, by number. */
    NavigableMap<Integer, String> lines() {
      return Collections.unmodifiableNavigableMap(lines);
    }

    boolean has(int line) {
      return lines.containsKey(line);
    }

    String text(int line) {
      return lines.get(line);
    }

    /** Whether the last line held is the file's last. */
    boolean reachesEnd() {
      return reachesEnd;
    }

    /**
     * Whether every line of the file is held: from the first, with none missing, to the last. A
     * view that reaches the file's end holds at least that line.
     */
    boolean whole() {
      return reachesEnd && lines.firstKey() == 1 && lines.lastKey() == lines.size();
    }

    /** The identifiers of a line, as written. */
    Set<String> identifiers(int line) {
      return identifiers.computeIfAbsent(
          line, n -> Set.copyOf(Arrays.asList(NON_IDENTIFIER.split(text(n)))));
    }

    /** The identifiers of a line, lower-cased. */
    Set<String> names(int line) {
      return identifiersByName(line).keySet();
    }

    /**
     * The identifiers of a line by their lower-cased form, each with the forms the line writes it
     * in, so a name is looked up in any case without lower-casing the line again.
     */
    Map<String, List<String>> identifiersByName(int line) {
      return identifiersByName.computeIfAbsent(
          line,
          n -> {
            var byName = new HashMap<String, List<String>>();
            for (var identifier : identifiers(n)) {
              byName
                  .computeIfAbsent(identifier.toLowerCase(Locale.ROOT), name -> new ArrayList<>(1))
                  .add(identifier);
            }
            return Collections.unmodifiableMap(byName);
          });
    }

    /**
     * Whether {@code line} is parsed for its assignments, parsing it now when the file's budget
     * affords it: false past the budget, and the reading that asks is then incomplete.
     */
    boolean parse(int line) {
      if (!parsed.containsKey(line) && !budget.spend(judged(text(line)))) {
        return false;
      }
      parsed(line);
      return true;
    }

    /** {@code line} parsed, once; the copied-variable check also parses lines it reads whole. */
    private Parsed parsed(int line) {
      return parsed.computeIfAbsent(
          line,
          n -> {
            var text = text(n);
            CHARACTERS_JUDGED.addAndGet(judged(text));
            var assignments = SecretScanner.assignments(text);
            return new Parsed(
                assignments,
                SecretScanner.spacedAssignments(text, dockerfile),
                SecretScanner.credentialKeys(assignments));
          });
    }

    /** The credential-named keys a line assigns ({@link SecretScanner#credentialKeys}). */
    List<String> credentialKeys(int line) {
      return parsed(line).credentialKeys();
    }

    /** Every assignment a line makes ({@link SecretScanner#assignments}). */
    List<SecretScanner.Assignment> assignments(int line) {
      return parsed(line).assignments();
    }

    /** The assignments with a blank in their value ({@link SecretScanner#spacedAssignments}). */
    List<SecretScanner.Assignment> spacedAssignments(int line) {
      return parsed(line).spaced();
    }

    /**
     * Whether a line writes out no value at {@code bar}: it is short enough to read, holds no value
     * that reads as a credential under any key or none ({@link
     * SecretScanner#holdsWrittenOutValue}), gives no credential-named key a value with a blank in
     * it, and every credential-named key it assigns gets a stand-in, or it assigns none and no scan
     * rule matches. Past the file's budget no line is judged, and none stands in, so the finding is
     * kept.
     */
    boolean standsIn(int line, double bar) {
      var key = new LineAtBar(line, bar);
      if (!standsIn.containsKey(key) && !(parse(line) && budget.spend(judged(text(line))))) {
        return false;
      }
      return standsIn.computeIfAbsent(key, judging -> judge(line, bar));
    }

    /** {@link #standsIn}, worked out. */
    private boolean judge(int line, double bar) {
      var text = text(line);
      CHARACTERS_JUDGED.addAndGet(judged(text));
      if (text.length() > SecretScanner.MAX_GENERIC_LINE_LENGTH
          || SecretScanner.holdsWrittenOutValue(text, bar)
          || spacedAssignments(line).stream()
              .anyMatch(assignment -> assignment.credential() && assignment.writtenOut())) {
        return false;
      }
      return credentialKeys(line).isEmpty()
          ? SecretScanner.scan(text, null, bar).isEmpty()
          : SecretScanner.assignsOnlyStandIns(text, assignments(line), bar);
    }

    /**
     * Whether the lines name an event that runs a workflow with the repository's secrets on code a
     * pull request brings ({@link UntrustedTriggers}), worked out on first use.
     */
    boolean namesUntrustedTrigger() {
      if (untrustedTrigger == null) {
        untrustedTrigger = UntrustedTriggers.named(lines.values());
      }
      return untrustedTrigger;
    }

    /** The Dockerfile instructions the lines hold, worked out on first use. */
    DockerInstructions instructions() {
      if (instructions == null) {
        instructions = DockerInstructions.of(lines, reachesEnd);
      }
      return instructions;
    }

    /**
     * Every assignment the lines make, by key, lower-cased, those with a blank in their value
     * included, worked out on first use; empty when the lines run past {@link
     * #WHOLE_FILE_CHARACTERS}, more than a check may read whole. A line the screen parsed already
     * is not parsed again.
     */
    Optional<Map<String, List<SecretScanner.Assignment>>> assignmentsByKey() {
      if (assignmentsByKey == null && characters <= WHOLE_FILE_CHARACTERS) {
        assignmentsByKey =
            lines.keySet().stream()
                .flatMap(
                    line ->
                        Stream.concat(assignments(line).stream(), spacedAssignments(line).stream()))
                .collect(Collectors.groupingBy(SecretScanner.Assignment::key));
      }
      return Optional.ofNullable(assignmentsByKey);
    }

    /**
     * Whether the lines held fit in what the screen judges of one file ({@link
     * #JUDGED_CHARACTERS}): what a check that needs every line of them, as the rails a carried
     * finding is held to do (#1631), may read.
     */
    boolean withinJudgingBudget() {
      return characters <= JUDGED_CHARACTERS;
    }

    /**
     * The one run of the lines that {@code quote} stands on ({@link DiffLineResolver#onlyRun}),
     * searched for once for each quote, so findings that quote the same lines share the search.
     */
    Optional<DiffLineResolver.LineRange> onlyRunOf(String quote) {
      return onlyRuns.computeIfAbsent(
          Objects.requireNonNullElse(quote, ""),
          q -> DiffLineResolver.onlyRun(q, List.copyOf(lines.values())));
    }

    /**
     * What the declaration rail a carried finding is held to reads of the lines ({@link
     * StandInDeclarations}, #1631), worked out on first use.
     */
    StandInDeclarations declarations() {
      if (declarations == null) {
        declarations = StandInDeclarations.of(this, dockerfile);
      }
      return declarations;
    }
  }

  /** A line and the bar it was judged at. */
  private record LineAtBar(int line, double bar) {}

  /** What the screen may still judge of one file, in characters ({@link #JUDGED_CHARACTERS}). */
  private static final class Budget {

    private long left;
    private boolean spent;

    private Budget(long characters) {
      left = characters;
    }

    /** Spends {@code characters} when they fit, and nothing from the first that do not. */
    private boolean spend(int characters) {
      spent |= characters > left;
      if (!spent) {
        left -= characters;
      }
      return !spent;
    }
  }
}
