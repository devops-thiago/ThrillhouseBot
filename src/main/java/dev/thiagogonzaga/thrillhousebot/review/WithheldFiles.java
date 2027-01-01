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
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The files whose content is never sent to the model (#1959): {@code
 * thrillhousebot.review.withheld-files}, plus the patterns a repository adds under {@code
 * review.withheld-files}. A repository can add patterns and never remove the deployment's.
 *
 * <p>Everything that builds model input works from a list of changed files, so the content is taken
 * out there, once, by {@link Globs#screen}: each such file is replaced by a copy marked {@link
 * GitHubPullRequestClient.FileDiff#withheld()} whose patch keeps the hunks and the side of each
 * line and none of the text. What reads that list afterwards cannot send what it does not hold. The
 * line structure is kept so that the bot's own finding on such a file still has a line to stand on
 * and still reads as present on a later round. The files as GitHub gave them are kept apart ({@link
 * Screened#originals}) for the bot's own checks, which post or send nothing of them: the security
 * scan, the scrub and the rule that reports such a file ({@link SecurityScan}).
 *
 * <p>A reader of file content at a commit asks {@link Globs#withholds(String)} before it reads, so
 * a file on the list is not read into a prompt when the pull request does not change it either.
 *
 * <p>{@link ReviewDiffFormatter.IgnoreGlobs} refuses negated patterns, so the example files a
 * {@code .env.*} pattern would take are an exception by name ({@link #REVIEWED_EXAMPLES}): they
 * hold placeholders and are reviewed as any other file.
 *
 * <p>Held by {@link ReviewDiffFormatter}, which every loader of changed files already has, so a
 * loader needs nothing more to apply it ({@link ReviewDiffFormatter#withheld}).
 */
public final class WithheldFiles {

  /** File names that are never withheld, whatever pattern matches them. */
  static final Set<String> REVIEWED_EXAMPLES =
      Set.of(".env.example", ".env.sample", ".env.template");

  /**
   * What a file's section says in place of its patch. It tells the model that the file has content,
   * so that the file is not reported as empty or missing.
   */
  static final String SECTION_NOTE =
      "(the content of this file is not included in this review: the configuration keeps the"
          + " content of files such as this one out. The file is not empty and not missing, so do"
          + " not report it as either.)";

  /** A key file by its name: a private key or a key store, whatever it holds. */
  private static final Pattern KEY_FILE =
      Pattern.compile(
          "id_(?:rsa|dsa|ecdsa|ed25519)|.*\\.(?:key|p12|pfx|jks)", Pattern.CASE_INSENSITIVE);

  /** The key a settings line assigns, with the {@code export} a shell file may put before it. */
  private static final Pattern ASSIGNED_KEY =
      Pattern.compile("\\s{0,20}+(?:export\\s{1,20}+)?([A-Za-z_][\\w.-]{0,200}+)\\s{0,20}+[=:]");

  private final ReviewDiffFormatter.IgnoreGlobs deployment;

  /**
   * @param patterns the deployment's list, {@code thrillhousebot.review.withheld-files}
   */
  WithheldFiles(List<String> patterns) {
    this.deployment = compiled(patterns);
  }

  /**
   * The patterns in lower case, which {@link Globs#withholds(String)} matches a path in lower case
   * against: a credential file is one under any spelling of its name, on a file system that tells
   * {@code .ENV} from {@code .env} too.
   */
  private static ReviewDiffFormatter.IgnoreGlobs compiled(List<String> patterns) {
    var lowered =
        patterns == null
            ? List.<String>of()
            : patterns.stream()
                .filter(Objects::nonNull)
                .map(pattern -> pattern.toLowerCase(Locale.ROOT))
                .toList();
    return ReviewDiffFormatter.IgnoreGlobs.compile(
        lowered, ReviewDiffFormatter.IgnoreGlobs.Declared.WITHHELD);
  }

  /** The deployment's list with the patterns {@code settings} adds. */
  public Globs forRepository(RepoSettings settings) {
    if (settings == null || settings.withheldFiles().isEmpty()) {
      return new Globs(deployment);
    }
    return new Globs(deployment.union(compiled(settings.withheldFiles())));
  }

  /** Whether {@code path} is a private key or a key store by its name. */
  static boolean isKeyFile(String path) {
    return path != null && KEY_FILE.matcher(baseName(path)).matches();
  }

  private static String baseName(String path) {
    return path.substring(path.lastIndexOf('/') + 1);
  }

  /** The withheld list in force for one repository. */
  public static final class Globs {

    /** Withholds nothing. */
    public static final Globs NONE = new Globs(ReviewDiffFormatter.IgnoreGlobs.NONE);

    private final ReviewDiffFormatter.IgnoreGlobs globs;

    private Globs(ReviewDiffFormatter.IgnoreGlobs globs) {
      this.globs = globs;
    }

    /** Whether the content of the file at {@code path} is never sent. */
    public boolean withholds(String path) {
      if (path == null) {
        return false;
      }
      var lowered = path.toLowerCase(Locale.ROOT);
      return !REVIEWED_EXAMPLES.contains(baseName(lowered)) && globs.matches(lowered);
    }

    /** Whether no pattern is in force, so that no file is withheld. */
    public boolean isEmpty() {
      return globs.matchers().isEmpty();
    }

    /** Whether {@code file} is withheld: under the name it has, or the one it was renamed from. */
    boolean withholds(GitHubPullRequestClient.FileDiff file) {
      return file != null && (withholds(file.filename()) || withholds(file.previousFilename()));
    }

    /**
     * {@code files} with the content of every withheld file taken out, and those files as they
     * were. The same list when none is withheld.
     */
    public Screened screen(List<GitHubPullRequestClient.FileDiff> files) {
      if (files == null || files.stream().noneMatch(this::withholds)) {
        return new Screened(files == null ? List.of() : files, List.of(), this);
      }
      var screened = new ArrayList<GitHubPullRequestClient.FileDiff>(files.size());
      var originals = new ArrayList<GitHubPullRequestClient.FileDiff>();
      for (var file : files) {
        if (withholds(file)) {
          // Marked as well, so that nothing renders its patch if it is ever handed to a formatter.
          originals.add(file.toBuilder().withheld(true).build());
          screened.add(withoutContent(file));
        } else {
          screened.add(file);
        }
      }
      Log.infof("The content of %d changed file(s) is withheld from the model", originals.size());
      return new Screened(screened, originals, this);
    }

    /**
     * The instructions a repository's file gives, or none when that file is on the list: its text
     * would be sent as it is.
     */
    public InstructionsResolver.ResolvedInstructions instructions(
        InstructionsResolver.ResolvedInstructions resolved) {
      if (resolved == null || !resolved.isPresent() || !withholds(resolved.source())) {
        return resolved;
      }
      Log.infof(
          "Not using the instructions file %s: it is on the withheld list",
          LogSafe.oneLine(resolved.source()));
      return InstructionsResolver.ResolvedInstructions.EMPTY;
    }

    /**
     * The project stack read from the repository's build manifests, or none when one of the
     * manifests it may have been read from is on the list. The stack is one text that does not say
     * which manifest a line came from, so it is left out whole.
     */
    public String projectStack(String stack) {
      if (stack == null
          || stack.isEmpty()
          || ProjectStackResolver.manifestPaths().stream().noneMatch(this::withholds)) {
        return stack;
      }
      Log.info("Not using the project stack: a build manifest is on the withheld list");
      return "";
    }
  }

  /**
   * A list of changed files after {@link Globs#screen}.
   *
   * @param files every file, the withheld ones without their content
   * @param originals the withheld files as GitHub gave them, for the bot's own checks only
   * @param globs the list that was applied
   * @param scanFiles what the security scan reads, once the reviewable files are known ({@link
   *     #scanning}); empty until then
   */
  public record Screened(
      List<GitHubPullRequestClient.FileDiff> files,
      List<GitHubPullRequestClient.FileDiff> originals,
      Globs globs,
      List<GitHubPullRequestClient.FileDiff> scanFiles) {

    /** Nothing changed and nothing withheld. */
    public static final Screened NONE = new Screened(List.of(), List.of(), Globs.NONE);

    public Screened {
      files = List.copyOf(files);
      originals = List.copyOf(originals);
      scanFiles = List.copyOf(scanFiles);
    }

    Screened(
        List<GitHubPullRequestClient.FileDiff> files,
        List<GitHubPullRequestClient.FileDiff> originals,
        Globs globs) {
      this(files, originals, globs, List.of());
    }

    /**
     * Whether the content of the file at {@code path} is never read for a prompt: a path on the
     * list, or either name of a changed file that was withheld. A file renamed off the list is
     * withheld by its old name, and its new name alone would not say so.
     */
    public boolean refuses(String path) {
      return globs.withholds(path) || namesOf(originals).contains(path);
    }

    /**
     * This list with {@link #scanFiles} set: {@code reviewable} with each withheld file as GitHub
     * gave it. A withheld file that is not in {@code reviewable}, an ignored one, stays out. Built
     * once, so the scan's result is found again under the same list.
     */
    public Screened scanning(List<GitHubPullRequestClient.FileDiff> reviewable) {
      return new Screened(files, originals, globs, replaced(reviewable, originals));
    }

    /**
     * {@code reviewable} with each withheld file reduced to the names of the keys its added lines
     * assign, for the configuration keys a pull request names (#108). No value is kept.
     */
    List<GitHubPullRequestClient.FileDiff> withKeyNames(
        List<GitHubPullRequestClient.FileDiff> reviewable) {
      return replaced(reviewable, originals.stream().map(WithheldFiles::keyNamesOnly).toList());
    }

    /** The names of the withheld files among {@code reviewable}, in its order. */
    List<String> namesAmong(List<GitHubPullRequestClient.FileDiff> reviewable) {
      return reviewable.stream()
          .filter(GitHubPullRequestClient.FileDiff::withheld)
          .map(GitHubPullRequestClient.FileDiff::filename)
          .toList();
    }

    private static List<GitHubPullRequestClient.FileDiff> replaced(
        List<GitHubPullRequestClient.FileDiff> reviewable,
        List<GitHubPullRequestClient.FileDiff> replacements) {
      if (replacements.isEmpty()) {
        return reviewable;
      }
      var byName = new HashMap<String, GitHubPullRequestClient.FileDiff>();
      replacements.forEach(file -> byName.put(file.filename(), file));
      return reviewable.stream()
          .map(file -> file.withheld() ? byName.getOrDefault(file.filename(), file) : file)
          .toList();
    }
  }

  /** What stands for the title of a finding on a withheld file that no fixed rule raised. */
  static final String UNNAMED_FINDING =
      "(a finding on a file whose content is not included in this review)";

  /**
   * {@code finding} as a prompt may hold it when its file is in {@code withheld}: its place, its
   * grade and {@link #titleForPrompt its title}, without the description, the anchor and the
   * suggestion. A round stored before the file was on the list, or before the upgrade, can quote
   * the file's lines in any of those. A finding on any other file, or on none, is returned as it
   * is.
   */
  static ReviewResponse.Finding forPrompt(
      ReviewResponse.Finding finding, Predicate<String> withheld) {
    if (finding.file() == null || !withheld.test(finding.file())) {
      return finding;
    }
    return finding.toBuilder()
        .title(titleForPrompt(finding.title()))
        .description(null)
        .suggestionOld(null)
        .suggestionNew(null)
        .build();
  }

  /**
   * The title of a finding on a withheld file as a prompt may hold it: the title a fixed rule or
   * the scan gives, which says nothing of the file, and for a secret rule without the first
   * characters, the length and the key name an earlier version wrote into it. Any other title is a
   * model's own words about lines it was shown then, so {@link #UNNAMED_FINDING} stands for it.
   */
  static String titleForPrompt(String title) {
    var rule = SecurityRule.fromTitle(title);
    if (rule == null) {
      return UNNAMED_FINDING;
    }
    return rule.category() == SecurityRule.Category.SECRET ? rule.secretTitleHead() : title;
  }

  /** The emphasis marks a posted title ends with. */
  private static final Pattern TRAILING_MARKS = Pattern.compile("[*_`\\s]{0,8}+$");

  /**
   * A comment the bot posted on a withheld file as a prompt may hold it: the title of the finding a
   * fixed rule or the scan raised there, as {@link #titleForPrompt} gives it, and {@link
   * #UNNAMED_FINDING} for any other comment.
   */
  static String commentForPrompt(String body) {
    int at = body == null ? -1 : body.indexOf(SecurityRule.TITLE_PREFIX);
    if (at < 0) {
      return UNNAMED_FINDING;
    }
    int end = body.indexOf('\n', at);
    var line = end < 0 ? body.substring(at) : body.substring(at, end);
    return titleForPrompt(TRAILING_MARKS.matcher(line).replaceFirst(""));
  }

  /** Every name the withheld files among {@code files} have or were renamed from. */
  static Set<String> namesOf(List<GitHubPullRequestClient.FileDiff> files) {
    var names = new HashSet<String>();
    for (var file : files) {
      if (file.withheld()) {
        names.add(file.filename());
        if (file.previousFilename() != null) {
          names.add(file.previousFilename());
        }
      }
    }
    return names;
  }

  /** Names the scope note gives before it counts the rest. */
  static final int NAMES_CAP = 30;

  /**
   * The scope notes naming the changed files whose content was not sent, one line for each class of
   * {@code coverage} that has a file: those the fixed rules checked, those nothing could read, and
   * those the scan's skip list keeps the rules off. Empty when no file is withheld.
   */
  static String formatScopeNote(SecurityScan.WithheldCoverage coverage) {
    return scopeNote(
            coverage.checked(),
            " checked by fixed rules only: the content is withheld from AI review by"
                + " configuration")
        + scopeNote(
            coverage.unread(),
            " withheld from AI review by configuration and not checked: GitHub provided no diff"
                + " content for "
                + (coverage.unread().size() == 1 ? "it" : "them"))
        + scopeNote(
            coverage.skipped(),
            " withheld from AI review by configuration and not checked:"
                + " `REVIEW_SECURITY_SCAN_SKIPPED_FILES` lists "
                + (coverage.skipped().size() == 1 ? "it" : "them"));
  }

  /**
   * The scope note of a review that could not read all of the repository's own list and knew none
   * from an earlier read: a file only the part not read names was sent. The wording holds whether
   * no name of the config was read or a later one was. Empty when the list was read.
   */
  static String formatUnreadList(RepoSettings settings) {
    return settings.withheldFilesUnread()
        ? "This repository's own list of files to withhold from AI review could not be fully"
            + " read, so a file only it names may have been sent\n"
        : "";
  }

  private static String scopeNote(List<String> names, String what) {
    if (names.isEmpty()) {
      return "";
    }
    var named = names.subList(0, Math.min(NAMES_CAP, names.size()));
    int more = names.size() - named.size();
    return names.size()
        + (names.size() == 1 ? " file" : " files")
        + what
        + " ("
        + String.join(", ", named.stream().map(MarkdownSafe::inline).toList())
        + (more > 0 ? ", and " + more + " more" : "")
        + ")\n";
  }

  /** {@code file} marked as withheld, its patch reduced to {@link #skeleton}. */
  static GitHubPullRequestClient.FileDiff withoutContent(GitHubPullRequestClient.FileDiff file) {
    return file.toBuilder().patch(skeleton(file.patch())).withheld(true).build();
  }

  /**
   * A patch with the text of every line taken out: each hunk header up to its closing {@code @@},
   * without the line of the file Git may write after it, and for every other line only the
   * character that says which side it is on. The line numbers stay as they were.
   */
  static String skeleton(String patch) {
    if (patch == null || patch.isBlank()) {
      return patch;
    }
    var lines = patch.split("\n", -1);
    var kept = new StringBuilder(lines.length * 2);
    for (int i = 0; i < lines.length; i++) {
      kept.append(i == 0 ? "" : "\n").append(withoutText(lines[i]));
    }
    return kept.toString();
  }

  private static String withoutText(String line) {
    if (line.startsWith("@@")) {
      int close = line.indexOf("@@", 2);
      return close < 0 ? "@@" : line.substring(0, close + 2);
    }
    if (line.isEmpty()) {
      return line;
    }
    char side = line.charAt(0);
    if (side == '\\') {
      return "\\ No newline at end of file";
    }
    return side == '+' || side == '-' || side == ' ' ? String.valueOf(side) : "";
  }

  /**
   * {@code file} with each added line cut down to the key it assigns, and every other line to
   * nothing.
   */
  private static GitHubPullRequestClient.FileDiff keyNamesOnly(
      GitHubPullRequestClient.FileDiff file) {
    if (file.patch() == null) {
      return withoutContent(file);
    }
    var lines = file.patch().split("\n", -1);
    var kept = new StringBuilder();
    for (int i = 0; i < lines.length; i++) {
      kept.append(i == 0 ? "" : "\n").append(withoutText(lines[i])).append(assignedKey(lines[i]));
    }
    return file.toBuilder().patch(kept.toString()).withheld(true).build();
  }

  private static String assignedKey(String line) {
    if (!line.startsWith("+")) {
      return "";
    }
    var key = ASSIGNED_KEY.matcher(line).region(1, line.length());
    return key.lookingAt() ? key.group(1) : "";
  }
}
