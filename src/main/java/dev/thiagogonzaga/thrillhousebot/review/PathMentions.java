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

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks the file paths the model names in its prose against the files that exist (#1076).
 *
 * <p>Round 17 summaries and findings named files that do not exist: "moves the repository README to
 * docs/REACT-VIV.md" for {@code docs/REACT-V17.md} (react ThrillhouseBot-test#249), and a finding
 * citing {@code angular/src/docs/CONFIG-ANGULAR.md} for {@code angular/docs/CONFIG-ANGULAR.md}
 * (angular #251). A path-shaped token — one holding a {@code /}, or a file name with a known source
 * or documentation extension — is resolved in this order:
 *
 * <ol>
 *   <li>a file the pull request changes (its current or, for a rename, its earlier path), or a
 *       directory holding one; a bare file name by the name of one;
 *   <li>the one changed file whose path ends with it, which replaces it: {@code docs/CONFIG-C.md}
 *       for {@code c/docs/CONFIG-C.md}, even where a patch quotes the shorter form (#1094);
 *   <li>text the review was given verbatim: a patch, the PR title and description, the linked
 *       issues. A path that is missing on purpose ("the description promises docs/FOO.md, which no
 *       file adds", a {@code COPY} source the build cannot find) is quoted from there. A quoted
 *       path that one changed file ends with is not missing, so the step above completes it first,
 *       unless the patch of the finding's own file writes it as it stands: a root Dockerfile's
 *       {@code COPY conf/site.conf} names conf/site.conf, not web/conf/site.conf (#1180), or a code
 *       span quotes a changed line that holds it as it stands ({@code "browser": "src/main.ts"}
 *       from angular.json);
 *   <li>the one changed file {@link DiffLineResolver#diffPathFor} maps it onto, which replaces it;
 *   <li>a repository file at the head, from one recursive listing read only when a token reaches
 *       this step.
 * </ol>
 *
 * <p>A token none of these resolves is invented: its sentence leaves the summary text, and the
 * mention (with a parenthetical holding only it) leaves a finding's description, unless the model
 * put it in a code span: a name quoted that way is usually missing on purpose ("no {@code
 * package-lock.json} is added"), and cutting it left the sentence without it (#1095). A finding is
 * never dropped, and its title and file are never touched. When the repository could not be listed,
 * or the listing was truncated, a token the earlier steps do not resolve is left as written: it may
 * exist.
 *
 * <p>Two more checks on findings (#1094). A code span in a finding's description that quotes a line
 * of the finding's file with an absolute path the line does not hold ({@code COPY --from=build
 * /src/zig-out/bin/app /usr/local/bin/ap}) gets the path the line holds, when exactly one fits. A
 * suggestion that introduces a repository file nothing resolves, or a glob over an absolute
 * directory ({@code /app/lib/*}) that no patch, the PR text or the replaced lines name, is dropped;
 * the finding stays; so is one relying on an absolute file nothing names in a directory the change
 * populates ({@code /app/missing.jar} beside {@code COPY … /app/app.jar}). A path the suggestion
 * itself writes (a {@code COPY} destination, a {@code cp} or {@code mkdir} target) is not held to
 * that.
 *
 * <p>Not paths: URLs, a route ({@code /scan}, {@code /triage/run}), a package name ({@code
 * com.example.x}), a scoped package ({@code @angular/core}), an image reference ({@code
 * node:24-alpine}, {@code ghcr.io/org/app:1.2}), a domain-led reference ({@code github.com/org}), a
 * glob ({@code src/**}{@code /*.ts}), one-slash prose ({@code and/or}, {@code CI/CD}), technology
 * names ({@code Node.js}), and a list of words joined by slashes ({@code
 * isFull/buildBoard/boardMessage}) that ends with no file name and whose first word is no top-level
 * directory of a changed or repository file (#1204). Fenced code blocks are left as written.
 *
 * <p>A glob over one file stem ({@code c/src/dock.*}, {@code c/src/dock.{c,h}}) is judged as the
 * files it covers (#1626): a changed file, a file the PR text or a patch names, or a repository
 * file it covers resolves it, and with none it is invented like any path.
 */
final class PathMentions {

  /** A review with nothing to check against: every mention is left as written. */
  static final PathMentions NONE = new PathMentions(List.of(), "", Optional::empty);

  /**
   * A path-shaped candidate: segments of word characters, dots, plus and minus signs joined by
   * slashes, an optional trailing slash, and an optional {@code :line} or {@code :start-end}. Never
   * right after a character that would make it the tail of something longer: a slash (a route or a
   * URL), an {@code @} (a scoped package). A star before or after it makes it part of a glob unless
   * it is markdown emphasis ({@link #partOfSomethingElse}).
   */
  private static final Pattern TOKEN =
      Pattern.compile(
          "(?<![\\w./@~:\\\\+-])([\\w+-][\\w.+-]*+(?:/[\\w.+-]++)*+/?)(:\\d++(?:-\\d++)?+)?");

  /** What a URL scheme holds after its first letter, besides letters and digits. */
  private static final String SCHEME_PUNCTUATION = "+.-";

  /** What follows a URL's scheme. */
  private static final String SCHEME_CLOSE = "://";

  /** What opens a URL written without a scheme, in any case. */
  private static final String WWW = "www.";

  /** What ends a URL, besides whitespace. */
  private static final String URL_END = "<>()[]`\"'";

  /** The extensions that make a bare name a file name. */
  private static final Set<String> EXTENSIONS =
      Set.of(
          "java",
          "kt",
          "kts",
          "groovy",
          "scala",
          "sbt",
          "gradle",
          "xml",
          "properties",
          "yml",
          "yaml",
          "json",
          "toml",
          "ini",
          "cfg",
          "conf",
          "env",
          "lock",
          "mod",
          "sum",
          "js",
          "jsx",
          "mjs",
          "cjs",
          "ts",
          "tsx",
          "vue",
          "svelte",
          "css",
          "scss",
          "less",
          "html",
          "htm",
          "md",
          "mdx",
          "rst",
          "adoc",
          "txt",
          "py",
          "rb",
          "go",
          "rs",
          "cs",
          "csproj",
          "sln",
          "fs",
          "c",
          "h",
          "cc",
          "cpp",
          "hpp",
          "m",
          "swift",
          "php",
          "pl",
          "lua",
          "ex",
          "exs",
          "erl",
          "hs",
          "clj",
          "dart",
          "zig",
          "zon",
          "sql",
          "sh",
          "bash",
          "ps1",
          "bat",
          "tf",
          "hcl",
          "proto",
          "graphql",
          "cmake",
          "dockerfile");

  /** Names that end in ".js" without being files: the frameworks and runtimes called that way. */
  private static final Set<String> TECHNOLOGY_NAMES =
      Set.of(
          "node",
          "react",
          "preact",
          "angular",
          "svelte",
          "vue",
          "next",
          "nuxt",
          "express",
          "d3",
          "three",
          "chart",
          "ember",
          "backbone",
          "alpine",
          "solid",
          "p5",
          "moment",
          "handlebars",
          "knockout",
          "deno",
          "nest",
          "socket");

  /** Bare file names that carry no extension. */
  private static final Set<String> DOTLESS_FILE_NAMES =
      Set.of(
          "dockerfile",
          "containerfile",
          "makefile",
          "jenkinsfile",
          "procfile",
          "gemfile",
          "rakefile",
          "vagrantfile",
          "brewfile",
          "justfile");

  /**
   * An absolute path of two segments or more ({@code /usr/local/bin/app}), never the tail of a
   * longer token; a route-like single segment is not one.
   */
  private static final Pattern ABSOLUTE_PATH =
      Pattern.compile("(?<![\\w.~/\\\\+-])/[\\w.+-]++(?:/[\\w.+-]++)++");

  /**
   * A glob over the files of an absolute directory ({@code /app/lib/*}, {@code
   * /app/lib/serv*.jar}), up to its first star; the directory is what precedes its last slash. A
   * name follows the first slash, so the {@code //} of a URL never opens one.
   */
  private static final Pattern ABSOLUTE_GLOB =
      Pattern.compile("(?<![\\w.~/\\\\+-])/[\\w.+-][\\w.+/-]*+\\*");

  /** A Dockerfile instruction that copies into the image. */
  private static final Pattern COPY_INSTRUCTION =
      Pattern.compile("\\s*+(?:COPY|ADD)\\s", Pattern.CASE_INSENSITIVE);

  /** What may follow a line's last argument: the close of an exec-form array, and blanks. */
  private static final Pattern LINE_END = Pattern.compile("[\"\\]\\s]*+");

  /**
   * Where a shell command starts on a line: at its start or after a separator or a pipe, past a
   * Dockerfile {@code RUN}.
   */
  private static final Pattern COMMAND_START =
      Pattern.compile("(?:^|&&|\\|\\||[;|(])\\s*+(?:RUN\\s++)?", Pattern.CASE_INSENSITIVE);

  /**
   * A shell command whose last argument is a path it writes, anywhere in the command before the
   * token: also inside a wrapper such as {@code bash -c 'mkdir -p /app/lib'}.
   */
  private static final Pattern WRITING_COMMAND =
      Pattern.compile("(?<![\\w./-])(?:cp|mv|install|ln|touch|mkdir|tee)\\s");

  /**
   * What may follow a command's last argument: the next command, a continuation, a shell comment,
   * or the end.
   */
  private static final Pattern COMMAND_END =
      Pattern.compile("[\"']?\\s*+(?:&&|\\|\\||[;|)\\\\#]|$)");

  /** A line that ends with a continuation backslash, read at the end of the text before it. */
  private static final Pattern CONTINUED = Pattern.compile("\\\\[ \\t]*+$");

  /** A continuation backslash and the line break after it. */
  private static final Pattern CONTINUATION = Pattern.compile("\\\\[ \\t]*+\\n");

  /** A redirection right before a token: {@code > out.log}, {@code >>conf/app.conf}. */
  private static final Pattern REDIRECTED = Pattern.compile(">\\s*+[\"']?$");

  /** A file name with an extension: {@code app.jar}, {@code nginx.conf}. */
  private static final Pattern FILE_NAME = Pattern.compile("[\\w+-][\\w.+-]*\\.[A-Za-z0-9]{1,10}");

  /**
   * An inline code span, which may wrap onto the next line of a paragraph but not across a blank
   * line.
   */
  private static final Pattern CODE_SPAN = Pattern.compile("`((?:[^`\\n]|\\n(?!\\n))++)`");

  /**
   * A line break inside a wrapped code span, with the blanks before it and the indentation after
   * it. The blanks before it are read from the first of their run only, so a long run is not read
   * again from each of its blanks. A break that follows straight on the last match has its blanks
   * in that match already, and is taken where that match ended.
   */
  private static final Pattern WRAP = Pattern.compile("(?:(?<![ \\t])[ \\t]*+|\\G)\\n[ \\t]*+");

  /** A code span's text that is a path and nothing else ({@link #quotesMoreThanAPath}). */
  private static final Pattern BARE_PATH = Pattern.compile("[\\w./-]+");

  private static final Pattern BLANK_RUN = Pattern.compile(" {2,}");

  /**
   * A brace list of extensions after a stem's dot: {@code {c,h}}, with blanks around an entry
   * allowed ({@code {c, h}}).
   */
  private static final Pattern BRACE_LIST =
      Pattern.compile("\\{[ \\t]*+[\\w+-]++(?:[ \\t]*+,[ \\t]*+[\\w+-]++)*+[ \\t]*+}");

  private static final Pattern BLANK_BEFORE_PUNCTUATION = Pattern.compile(" ([.,;:!?])");

  private final PathIndex changed;
  private final Set<String> currentFiles;

  /** Each changed file's patch lines, without their diff markers, for the quote check. */
  private final Map<String, List<String>> patchLines;

  private final DiffLineResolver resolver;
  private final String verbatim;
  private final Supplier<Optional<PathIndex>> repository;

  /**
   * Each token's resolution, judged once per review: every summary field, gap, file summary and
   * finding description, and each sentence a cut re-reads, ask about the same tokens.
   */
  private final Map<String, Optional<String>> resolutions = new ConcurrentHashMap<>();

  /**
   * Whether a patch line holds a code span's text as it stands, per text, so each quote is looked
   * for in the patches once per review however many texts repeat it ({@link #quotedCode}).
   */
  private final Map<String, Boolean> quotedInPatches = new ConcurrentHashMap<>();

  /** The paths each finding's file writes in its patch lines ({@link #pathsWrittenBy}). */
  private final Map<String, Set<String>> writtenByFile = new ConcurrentHashMap<>();

  /**
   * Paths indexed once, in lower case: whole, by file name, by every directory holding one, and by
   * every stem a glob such as {@code c/src/dock.*} covers them by (the path up to each dot of its
   * file name), so a token is judged by lookups rather than a walk over a repository-sized listing.
   */
  private record PathIndex(
      Set<String> paths, Set<String> names, Set<String> directories, Set<String> stems) {

    static PathIndex of(Collection<String> paths) {
      var all = new HashSet<String>();
      var names = new HashSet<String>();
      var directories = new HashSet<String>();
      var stems = new HashSet<String>();
      for (String path : paths) {
        String lower = path.toLowerCase(Locale.ROOT);
        all.add(lower);
        names.add(fileName(lower));
        for (int slash = lower.indexOf('/'); slash > 0; slash = lower.indexOf('/', slash + 1)) {
          directories.add(lower.substring(0, slash + 1));
        }
        int nameStart = lower.lastIndexOf('/') + 1;
        for (int dot = lower.indexOf('.', nameStart + 1);
            dot > 0;
            dot = lower.indexOf('.', dot + 1)) {
          stems.add(lower.substring(0, dot));
        }
      }
      return new PathIndex(
          Set.copyOf(all), Set.copyOf(names), Set.copyOf(directories), Set.copyOf(stems));
    }

    /**
     * Whether a glob over {@code stem} ({@code stem.*}, {@code stem.{c,h}}) covers one of the
     * paths, in any letter case: c/src/dock.c is covered by c/src/dock.
     */
    boolean coversStem(String stem) {
      return stems.contains(stem.toLowerCase(Locale.ROOT));
    }

    /**
     * Whether {@code token} is one of the paths, a directory holding one, or a file's name, in any
     * letter case: "readme.md" names {@code README.md}, so it is not invented.
     */
    boolean names(String token) {
      String wanted = token.toLowerCase(Locale.ROOT);
      if (wanted.indexOf('/') < 0) {
        return names.contains(wanted);
      }
      return paths.contains(wanted)
          || directories.contains(wanted.endsWith("/") ? wanted : wanted + "/");
    }

    /** Whether {@code token}'s first segment is a top-level directory of one of the paths. */
    boolean opensWithDirectory(String token) {
      int slash = token.indexOf('/');
      return slash > 0
          && directories.contains(token.substring(0, slash + 1).toLowerCase(Locale.ROOT));
    }
  }

  private PathMentions(
      List<GitHubPullRequestClient.FileDiff> files,
      String known,
      Supplier<Optional<CitedLocationResolver.RepositoryPaths>> repository) {
    var paths = new HashSet<String>();
    var current = new HashSet<String>();
    var text = new StringBuilder(known == null ? "" : known);
    var lines = new HashMap<String, List<String>>();
    for (var file : files) {
      paths.add(file.filename());
      current.add(file.filename());
      if (file.previousFilename() != null) {
        paths.add(file.previousFilename());
      }
      if (file.patch() != null) {
        text.append('\n').append(file.patch());
        var code = codeLines(file.patch());
        lines.put(file.filename(), code);
        if (file.previousFilename() != null) {
          // A finding may name a renamed file by its earlier path, which diffPathFor can leave.
          lines.putIfAbsent(file.previousFilename(), code);
        }
      }
    }
    this.changed = PathIndex.of(paths);
    this.currentFiles = Set.copyOf(current);
    this.patchLines = Map.copyOf(lines);
    this.resolver = new DiffLineResolver(Map.of(), current);
    this.verbatim = text.toString();
    // A truncated listing may lack a path that exists, so it judges nothing, like no listing.
    this.repository =
        ReviewContextLoader.memoize(
            () ->
                repository
                    .get()
                    .filter(listing -> !listing.truncated())
                    .map(listing -> PathIndex.of(listing.paths())));
  }

  /**
   * The mentions of one review.
   *
   * @param files the pull request's changed files, with their patches
   * @param known the text the review was given that may quote a path: the PR title and description
   *     and the linked issues
   * @param repository the repository's paths at the head, read on first use; empty when unknown
   */
  static PathMentions of(
      List<GitHubPullRequestClient.FileDiff> files,
      String known,
      Supplier<Optional<CitedLocationResolver.RepositoryPaths>> repository) {
    return new PathMentions(files, known, repository);
  }

  /**
   * {@code response} with each finding's description rid of the paths nothing resolves and its
   * mistyped paths mapped; the same instance when nothing changed. No finding is dropped.
   */
  ReviewResponse screen(ReviewResponse response) {
    var changedAny = false;
    var findings = new ArrayList<ReviewResponse.Finding>(response.findings().size());
    for (var finding : response.findings()) {
      var description =
          withQuotedPathsCorrected(
              withoutUnresolvedMentions(finding.description(), finding.file()), finding.file());
      var suggestionNew = finding.suggestionNew();
      var unresolved = unresolvedInSuggestion(finding);
      if (unresolved != null) {
        Log.infof(
            "Finding '%s' (%s:%d) suggests %s, which nothing resolves; dropping its suggestion and"
                + " keeping the finding",
            LogSafe.oneLine(finding.title()),
            LogSafe.oneLine(finding.file()),
            finding.line(),
            LogSafe.oneLine(unresolved));
        suggestionNew = null;
      }
      if (Objects.equals(description, finding.description())
          && Objects.equals(suggestionNew, finding.suggestionNew())) {
        findings.add(finding);
      } else {
        changedAny = true;
        findings.add(
            finding.with(
                finding.risk(),
                finding.confidence(),
                finding.file(),
                finding.line(),
                finding.title(),
                description,
                finding.suggestionOld(),
                suggestionNew));
      }
    }
    return changedAny
        ? new ReviewResponse(findings, response.previousFindingsStatus(), response.summary())
        : response;
  }

  /**
   * {@code summary} with every sentence naming a path nothing resolves cut from its assessment,
   * purpose, description gaps and file summaries, and its mistyped paths mapped; a gap left empty
   * goes. The same instance when nothing changed; {@code null} stays {@code null}. Each purpose
   * sentence it cuts is recorded on {@code cuts}, and logged by its place when {@code cuts} logs
   * (#1626).
   */
  ReviewResponse.Summary screen(ReviewResponse.Summary summary, PurposeCuts cuts) {
    if (summary == null) {
      return null;
    }
    var assessment = withoutUnresolvedSentences(summary.overallAssessment());
    var purpose =
        withoutUnresolvedSentences(
            summary.prPurpose(),
            (at, of) -> {
              if (cuts.cut(at)) {
                Log.infof("Path screen cut purpose sentence %d of %d: PathMentions", at + 1, of);
              }
            });
    var gaps =
        summary.descriptionGaps().stream()
            .map(this::withoutUnresolvedSentences)
            .filter(gap -> !gap.isBlank())
            .toList();
    var diagram = withoutUnresolvedPaths(summary.walkthroughDiagram());
    var fileSummaries =
        summary.fileSummaries().stream()
            .map(
                entry -> {
                  var text = withoutUnresolvedSentences(entry.summary());
                  return Objects.equals(text, entry.summary())
                      ? entry
                      : new ReviewResponse.FileSummary(entry.path(), text);
                })
            .toList();
    if (Objects.equals(assessment, summary.overallAssessment())
        && Objects.equals(purpose, summary.prPurpose())
        && gaps.equals(summary.descriptionGaps())
        && fileSummaries.equals(summary.fileSummaries())
        && Objects.equals(diagram, summary.walkthroughDiagram())) {
      return summary;
    }
    return new ReviewResponse.Summary(
        summary.totalFindings(),
        summary.critical(),
        summary.high(),
        summary.medium(),
        summary.low(),
        assessment,
        purpose,
        gaps,
        summary.suggestedLabels(),
        fileSummaries,
        diagram,
        summary.addressedGaps());
  }

  /**
   * {@code text} with its mapped paths replaced and the paths nothing resolves removed, and nothing
   * else touched: the walkthrough diagram, whose syntax a sentence cut or a tidy would break.
   */
  String withoutUnresolvedPaths(String text) {
    if (text == null || text.isBlank()) {
      return text;
    }
    var rewritten = rewrite(text);
    var sb = new StringBuilder(rewritten.text());
    var spans = rewritten.unresolved();
    for (int i = spans.size() - 1; i >= 0; i--) {
      sb.delete(spans.get(i)[0], spans.get(i)[1]);
    }
    String result = sb.toString();
    // Taking a path out from between two runs of combining marks joins them.
    return result.equals(text) ? text : CombiningMarks.bounded(result);
  }

  /**
   * Whether a one-slash token without an extension ({@code react/src}) opens with a top-level
   * directory of a changed file, which makes it a directory rather than prose such as "and/or".
   */
  private boolean underAChangedDirectory(String token) {
    return changed.opensWithDirectory(token);
  }

  /** {@code text} without its sentences naming a path nothing resolves, mapped paths replaced. */
  String withoutUnresolvedSentences(String text) {
    return withoutUnresolvedSentences(text, PurposeCuts.Sink.NONE);
  }

  /**
   * {@link #withoutUnresolvedSentences(String)}, telling {@code onCut} the place of each sentence
   * it cuts. A text holding a fence loses mentions, not sentences, so it reports none.
   */
  String withoutUnresolvedSentences(String text, PurposeCuts.Sink onCut) {
    if (text == null || text.isBlank()) {
      return text;
    }
    var whole = rewrite(text);
    if (whole.unresolved().isEmpty()) {
      return whole.text();
    }
    if (!fences(text).isEmpty()) {
      // Sentences would split a fenced block and lose which side of a fence a path is on, so a
      // text holding one loses the mentions instead, which are read over the whole text.
      return withoutUnresolvedMentions(text);
    }
    var kept = new ArrayList<String>();
    var sentences = OverviewScreen.sentences(text);
    for (int at = 0; at < sentences.size(); at++) {
      var rewritten = rewrite(sentences.get(at));
      if (rewritten.unresolved().isEmpty()) {
        kept.add(rewritten.text());
      } else {
        onCut.cut(at, sentences.size());
      }
    }
    return String.join(" ", kept);
  }

  /**
   * {@code text} without its mentions of paths nothing resolves, mapped paths replaced: a mention
   * goes with the parenthetical when that holds only the mention. A mention inside a code span
   * stays unless the span fills such a parenthetical (#1095). Text that would be left blank is
   * returned as it was.
   */
  String withoutUnresolvedMentions(String text) {
    return withoutUnresolvedMentions(text, null);
  }

  /**
   * {@link #withoutUnresolvedMentions(String)} for a finding's description on {@code file}, whose
   * patch lines keep a path they write as it stands ({@link #rewrite(String, Set)}).
   */
  String withoutUnresolvedMentions(String text, String file) {
    if (text == null || text.isBlank()) {
      return text;
    }
    var rewritten = rewrite(text, pathsWrittenBy(file));
    if (rewritten.unresolved().isEmpty()) {
      return rewritten.text();
    }
    var sb = new StringBuilder(rewritten.text());
    var spans = rewritten.unresolved();
    var code = codeSpans(rewritten.text());
    for (int i = spans.size() - 1; i >= 0; i--) {
      int start = spans.get(i)[0];
      int end = spans.get(i)[1];
      if (inCodeSpan(code, start) && !spanFillsParenthetical(sb, start, end)) {
        // #1095: a name the model put in a code span is quoted on purpose ("no
        // `package-lock.json` is added"); cutting it left "no is added". Only a span that fills a
        // parenthetical goes, with the parenthetical.
        continue;
      }
      int[] bounds = mentionBounds(sb, start, end);
      int[] cut = withOpeningSeparator(sb, bounds);
      sb.delete(cut[0], cut[1]);
      if (cut[1] != bounds[1]) {
        if (cut[0] > 0 && cut[0] < sb.length() && !Character.isWhitespace(sb.charAt(cut[0]))) {
          // "It is new. docs/x.md,then …": the cut took the blank before the mention and no blank
          // followed the separator, so one goes back between the two clauses.
          sb.insert(cut[0], ' ');
        }
        // The clause the mention opened now opens with the word after its separator.
        capitalizeSentenceStart(sb, cut[0]);
      }
    }
    var tidy = tidyOutsideFences(sb.toString());
    return tidy.isBlank() ? text : tidy;
  }

  /** {@code text} with doubled blanks and blanks before punctuation removed outside its fences. */
  private static String tidyOutsideFences(String text) {
    var out = new StringBuilder(text.length());
    int at = 0;
    for (int[] fence : fences(text)) {
      out.append(tidy(text.substring(at, fence[0]))).append(text, fence[0], fence[1]);
      at = fence[1];
    }
    return out.append(tidy(text.substring(at))).toString().strip();
  }

  private static String tidy(String prose) {
    return BLANK_BEFORE_PUNCTUATION
        .matcher(BLANK_RUN.matcher(prose).replaceAll(" "))
        .replaceAll("$1");
  }

  /**
   * What goes with the mention at {@code start}..{@code end}: its emphasis, the code span or
   * parenthetical it fills, and the blank before it; or, when it opens a span or parenthetical that
   * goes on, the blank after it.
   */
  private static int[] mentionBounds(CharSequence s, int start, int end) {
    int from = start;
    int to = end;
    while (wraps(s, from, to, '*', '*')) {
      from--;
      to++;
    }
    if (wraps(s, from, to, '`', '`')) {
      from--;
      to++;
    }
    if (wraps(s, from, to, '(', ')')) {
      from--;
      to++;
    }
    if (from > 0 && "(`".indexOf(s.charAt(from - 1)) >= 0) {
      return new int[] {from, to < s.length() && s.charAt(to) == ' ' ? to + 1 : to};
    }
    while (from > 0 && s.charAt(from - 1) == ' ') {
      from--;
    }
    return new int[] {from, to};
  }

  /**
   * Whether the mention at {@code start}..{@code end} is the whole of a code span that is the whole
   * of a parenthetical: {@code (`docs/x.md:4`)}, which goes without leaving a gap in the sentence.
   */
  private static boolean spanFillsParenthetical(CharSequence s, int start, int end) {
    return wraps(s, start, end, '`', '`') && wraps(s, start - 1, end + 1, '(', ')');
  }

  /**
   * The inline code spans of {@code text}, outside its fences: runs between backticks, which may
   * wrap onto the next line ({@link #CODE_SPAN}).
   */
  private static List<int[]> codeSpans(String text) {
    var fenced = new SpanCursor(fences(text));
    var spans = new ArrayList<int[]>();
    var matcher = CODE_SPAN.matcher(text);
    while (matcher.find()) {
      if (!fenced.covers(matcher.start())) {
        spans.add(new int[] {matcher.start(), matcher.end()});
      }
    }
    return spans;
  }

  /** Whether {@code at} is inside one of {@code spans}, which are in text order and disjoint. */
  private static boolean inCodeSpan(List<int[]> spans, int at) {
    int low = 0;
    int high = spans.size() - 1;
    while (low <= high) {
      int mid = (low + high) >>> 1;
      int[] span = spans.get(mid);
      if (at <= span[0]) {
        high = mid - 1;
      } else if (at >= span[1]) {
        low = mid + 1;
      } else {
        return true;
      }
    }
    return false;
  }

  /**
   * {@code cut} widened over the comma or semicolon after it, with its blank, when the cut opens a
   * clause: the text start, a sentence end or a colon before it ("docs/x.md, then …" would leave ",
   * then …"). Any other cut keeps the separator, which then belongs to the words before it.
   */
  private static int[] withOpeningSeparator(CharSequence s, int[] cut) {
    int to = cut[1];
    if (to >= s.length() || ",;".indexOf(s.charAt(to)) < 0 || !opensClause(s, cut[0])) {
      return cut;
    }
    // At the text start the blank after the separator goes too; elsewhere the cut took the blank
    // before the mention, and the one after the separator stays between the two clauses.
    to++;
    if (cut[0] == 0 && to < s.length() && s.charAt(to) == ' ') {
      to++;
    }
    return new int[] {cut[0], to};
  }

  /**
   * Whether {@code at} is where a clause opens: the text start, or right after {@code .!?:} (a cut
   * takes the blanks before the mention). The period of an abbreviation ("e.g.", "Dr.", "U.S.",
   * {@link OverviewScreen#abbreviation}) opens nothing: "Back off, e.g. docs/x.md, and retry" goes
   * on after it.
   */
  private static boolean opensClause(CharSequence s, int at) {
    if (at == 0) {
      return true;
    }
    char before = s.charAt(at - 1);
    return before == '.' ? !endsAbbreviation(s, at - 1) : "!?:".indexOf(before) >= 0;
  }

  /**
   * Whether the period at {@code period} ends an abbreviation: the word it closes, without the
   * brackets or quotes that open it, is one {@link OverviewScreen#abbreviation} knows.
   */
  private static boolean endsAbbreviation(CharSequence s, int period) {
    int from = period;
    while (from > 0 && (Character.isLetter(s.charAt(from - 1)) || s.charAt(from - 1) == '.')) {
      from--;
    }
    return OverviewScreen.abbreviation(
        s.subSequence(from, period + 1).toString().toLowerCase(Locale.ROOT));
  }

  /**
   * The lower-case letter at {@code at}, or after the one blank there, capitalized when it now
   * opens a sentence: at the text start or after {@code .!?}. After a colon it stays as written.
   */
  private static void capitalizeSentenceStart(StringBuilder s, int at) {
    int i = at < s.length() && s.charAt(at) == ' ' ? at + 1 : at;
    if (i < s.length()
        && Character.isLowerCase(s.charAt(i))
        && (at == 0 || ".!?".indexOf(s.charAt(at - 1)) >= 0)) {
      s.setCharAt(i, Character.toUpperCase(s.charAt(i)));
    }
  }

  private static boolean wraps(CharSequence s, int start, int end, char open, char close) {
    return start > 0 && end < s.length() && s.charAt(start - 1) == open && s.charAt(end) == close;
  }

  /** A text with its mapped paths replaced, and the spans of the paths nothing resolves in it. */
  private record Rewrite(String text, List<int[]> unresolved) {}

  private Rewrite rewrite(String text) {
    return rewrite(text, Set.of());
  }

  /**
   * {@code text} rewritten, with a token in {@code written} kept as it stands (#1180): those are
   * the paths the patch lines of the finding's file write, and such a path is what its line names
   * however few changed files end with it. Completing a root Dockerfile's missing {@code COPY}
   * source conf/site.conf to web/conf/site.conf made a finding that it is missing claim that an
   * existing file is. A shortened path quoted only by another file's patch, as the c #277 README
   * quotes docs/CONFIG-C.md, is still completed.
   */
  private Rewrite rewrite(String text, Set<String> written) {
    var out = new StringBuilder(text.length());
    var unresolved = new ArrayList<int[]>();
    var urls = new SpanCursor(urlSpans(text));
    var fences = new SpanCursor(fences(text));
    var quotes = new SpanCursor(quotedCode(text));
    var matcher = TOKEN.matcher(text);
    int at = 0;
    while (matcher.find()) {
      var mention = Mention.of(text, matcher);
      int start = mention.start();
      if (start < at
          || urls.covers(start)
          || fences.covers(start)
          || !(pathShaped(mention.token()) || underAChangedDirectory(mention.token()))
          || mention.partOfSomethingElse(text)) {
        continue;
      }
      var resolution = resolution(text, mention, written, quotes);
      out.append(text, at, start);
      if (resolution == null) {
        unresolved.add(new int[] {out.length(), out.length() + (mention.fullEnd() - start)});
        out.append(text, start, mention.fullEnd());
      } else {
        out.append(resolution);
      }
      at = mention.fullEnd();
    }
    out.append(text, at, text.length());
    String rewritten = out.toString();
    return new Rewrite(rewritten.equals(text) ? text : rewritten, unresolved);
  }

  /**
   * A path-shaped candidate as matched: its token without trailing dots, where the token starts and
   * ends, where the whole mention ends (past a {@code :line} or a glob), and whether it is a glob
   * over a file stem ({@code c/src/dock.*}, #1626).
   */
  private record Mention(String token, int start, int end, int fullEnd, boolean glob) {

    static Mention of(String text, Matcher matcher) {
      String raw = matcher.group(1);
      String token = stripTrailingDots(raw);
      int start = matcher.start(1);
      int end = start + token.length();
      if (matcher.group(2) != null) {
        return new Mention(token, start, end, matcher.end(2), false);
      }
      // #1626: read before the trailing dot goes, or c/src/dock.* is judged as c/src/dock.
      int globEnd = stemGlobEnd(text, start, raw, token);
      return new Mention(token, start, end, Math.max(globEnd, end), globEnd >= 0);
    }

    /** Whether what surrounds the mention in {@code text} makes it part of something else. */
    boolean partOfSomethingElse(String text) {
      return glob
          ? startsWithStar(text, start)
          : PathMentions.partOfSomethingElse(text, start, fullEnd);
    }

    /**
     * Where the glob over the stem {@code token} that starts at {@code start} ends, or -1 when
     * there is none: {@code raw}, the token as matched, ends in one dot that a star ({@code
     * c/src/dock.*}) or a brace list of names ({@code c/src/dock.{c,h}}) follows. A token that
     * already ends in a file name is no stem, and stars closing emphasis around it ({@code
     * **c/src/dock.**}) are no glob.
     */
    private static int stemGlobEnd(String text, int start, String raw, String token) {
      int rawEnd = start + raw.length();
      if (raw.length() != token.length() + 1
          || rawEnd >= text.length()
          || endsWithFileName(token)
          || emphasized(text, start, rawEnd)) {
        return -1;
      }
      if (text.charAt(rawEnd) == '*') {
        int end = rawEnd;
        while (end < text.length() && text.charAt(end) == '*') {
          end++;
        }
        return end;
      }
      var braces = BRACE_LIST.matcher(text).region(rawEnd, text.length());
      return braces.lookingAt() ? braces.end() : -1;
    }

    /** Whether a glob star stands right before {@code start}: the token is the tail of a glob. */
    private static boolean startsWithStar(String text, int start) {
      return start > 0 && text.charAt(start - 1) == '*';
    }
  }

  /**
   * What {@code mention} is written as when something resolves it: a glob as it stands, or the
   * token resolved with what followed it; {@code null} when nothing does. A token {@code written}
   * holds, or a code span quoting a changed line ({@code quotes}) holds, stands as it is.
   */
  private String resolution(String text, Mention mention, Set<String> written, SpanCursor quotes) {
    if (mention.glob()) {
      // A glob a quoted changed line holds is in the patch text, which resolves it.
      var glob = text.substring(mention.start(), mention.fullEnd());
      return coversGlob(mention.token(), glob) ? glob : null;
    }
    var token = mention.token();
    var resolved =
        written.contains(token) || quotes.covers(mention.start()) ? token : resolve(token);
    return resolved == null ? null : resolved + text.substring(mention.end(), mention.fullEnd());
  }

  /**
   * The code spans of {@code text} that quote changed code: more than a bare path, held as they
   * stand by a patch line. A path in one is what that line writes, so it is not completed: angular
   * ThrillhouseBot-test#301 quoted angular.json's {@code "browser": "src/main.ts"}, and completion
   * made the quote read {@code "angular/src/main.ts"}, which the file does not hold.
   */
  private List<int[]> quotedCode(String text) {
    var quoted = new ArrayList<int[]>();
    var matcher = CODE_SPAN.matcher(text);
    while (matcher.find()) {
      var content = matcher.group(1).strip();
      if (quotesMoreThanAPath(content)
          && Boolean.TRUE.equals(
              quotedInPatches.computeIfAbsent(content, this::anyPatchLineHolds))) {
        quoted.add(new int[] {matcher.start(), matcher.end()});
      }
    }
    return quoted;
  }

  private boolean anyPatchLineHolds(String content) {
    return patchLines.values().stream()
        .anyMatch(lines -> lines.stream().anyMatch(line -> line.contains(content)));
  }

  /** Whether a code span holds more than one path: anything besides a path's characters. */
  private static boolean quotesMoreThanAPath(String content) {
    return !BARE_PATH.matcher(content).matches();
  }

  /**
   * What {@code token} resolves to: itself when it names a changed or repository file or is quoted
   * from the review's own text (or cannot be judged), the changed file it is a near miss of, or
   * {@code null} when nothing resolves it.
   */
  private String resolve(String token) {
    return resolutions.computeIfAbsent(token, t -> Optional.ofNullable(judge(t))).orElse(null);
  }

  /** {@link #resolve} for a token not judged before in this review. */
  private String judge(String token) {
    if (changed.names(token)) {
      return token;
    }
    String completed = changedFileEndingWith(token);
    if (completed != null) {
      return completed;
    }
    if (verbatim.contains(token) || listsWords(token)) {
      return token;
    }
    if (token.contains("/") && !token.endsWith("/")) {
      String mapped = resolver.diffPathFor(token);
      // diffPathFor returns the token itself or the one changed file it is a near miss of.
      if (!mapped.equals(token)) {
        return mapped;
      }
    }
    var index = repository.get();
    return index.isEmpty() || index.get().names(token) ? token : null;
  }

  /**
   * Whether {@code glob}, written over {@code stem}, names files that exist (#1626). A star ({@code
   * stem.*}) is judged by its stem: a changed file it covers, the PR text or a patch naming a file
   * it covers, or a repository file it covers. A brace list ({@code stem.{c,h}}) names its files,
   * so one of them must be a changed file, be named by the PR text or a patch, or be a repository
   * file, in #1076's order. With no listing a glob is left as written, as any path is, and it is
   * never mapped onto a near miss.
   */
  private boolean coversGlob(String stem, String glob) {
    var braces = glob.endsWith("}");
    return resolutions
        .computeIfAbsent(
            braces ? glob : stem + ".*",
            key ->
                Optional.of(key)
                    .filter(k -> braces ? anyExists(listedFiles(stem, glob)) : stemExists(stem)))
        .isPresent();
  }

  /** Whether a changed file, the PR or patch text, or a repository file is under {@code stem}. */
  private boolean stemExists(String stem) {
    if (changed.coversStem(stem) || verbatim.contains(stem + ".")) {
      return true;
    }
    var index = repository.get();
    return index.isEmpty() || index.get().coversStem(stem);
  }

  /** Whether one of {@code files} is a changed file, named by the PR or patch text, or listed. */
  private boolean anyExists(List<String> files) {
    if (files.stream().anyMatch(f -> changed.names(f) || verbatim.contains(f))) {
      return true;
    }
    var index = repository.get();
    return index.isEmpty() || files.stream().anyMatch(index.get()::names);
  }

  /** The files a brace list over {@code stem} names: {@code stem.c} and {@code stem.h}. */
  private static List<String> listedFiles(String stem, String glob) {
    var list = glob.substring(glob.lastIndexOf('{') + 1, glob.length() - 1);
    return Arrays.stream(list.split(",")).map(extension -> stem + "." + extension.strip()).toList();
  }

  /**
   * Whether {@code token} is a slash-joined list of words rather than a path (#1204): it ends with
   * no file name or slash, and its first segment is no top-level directory of a changed or
   * repository file. Corpus round 19 cut whole summary sentences over {@code
   * OK/OUT_OF_RANGE/OFFLINE} and {@code API/config/slot/notes/notification}; read before the near
   * miss, start/stop/run is not mapped onto a changed scripts/bin/run. The repository is listed
   * only for a token shaped so; with no listing it is left as written, as any token is.
   */
  private boolean listsWords(String token) {
    if (token.endsWith("/") || endsWithFileName(token) || underAChangedDirectory(token)) {
      return false;
    }
    var index = repository.get();
    return index.isEmpty() || !index.get().opensWithDirectory(token);
  }

  /**
   * The one changed file whose path ends with {@code token} after a slash, or {@code null} for a
   * bare name, a directory, or none or several: {@code c/docs/CONFIG-C.md} for {@code
   * docs/CONFIG-C.md} (#1094).
   */
  private String changedFileEndingWith(String token) {
    if (token.indexOf('/') < 0 || token.endsWith("/")) {
      return null;
    }
    String tail = "/" + token;
    String match = null;
    for (String file : currentFiles) {
      if (file.endsWith(tail)) {
        if (match != null) {
          return null;
        }
        match = file;
      }
    }
    return match;
  }

  /**
   * {@code description} with each code span that quotes a line of {@code file}'s patch, but with an
   * absolute path the line does not hold, given the path the line holds (#1094). A span is a quote
   * when the text around the path in it surrounds exactly one other absolute path in the patch's
   * lines; anything else is left as written.
   */
  String withQuotedPathsCorrected(String description, String file) {
    if (description == null || file == null || description.indexOf('`') < 0) {
      return description;
    }
    var lines = linesOf(file);
    if (lines == null) {
      return description;
    }
    var fenced = new SpanCursor(fences(description));
    var out = new StringBuilder(description.length());
    var spans = CODE_SPAN.matcher(description);
    int at = 0;
    while (spans.find()) {
      if (!fenced.covers(spans.start())) {
        out.append(description, at, spans.start(1)).append(correctedQuote(spans.group(1), lines));
        at = spans.end(1);
      }
    }
    out.append(description, at, description.length());
    String result = out.toString();
    return result.equals(description) ? description : result;
  }

  /** The patch lines of the changed file {@code file} names, or {@code null} for none. */
  private List<String> linesOf(String file) {
    return file == null ? null : patchLines.get(resolver.diffPathFor(file));
  }

  /**
   * The path-shaped tokens {@code file}'s patch lines hold whole, never the tail of a longer path;
   * read once per file.
   */
  private Set<String> pathsWrittenBy(String file) {
    var lines = linesOf(file);
    return lines == null ? Set.of() : writtenByFile.computeIfAbsent(file, f -> pathsWritten(lines));
  }

  private static Set<String> pathsWritten(List<String> lines) {
    var paths = new HashSet<String>();
    for (String line : lines) {
      var matcher = TOKEN.matcher(line);
      while (matcher.find()) {
        paths.add(stripTrailingDots(matcher.group(1)));
      }
    }
    return paths;
  }

  /** {@code span} with each line break, and the blanks around it, read as one blank. */
  static String onOneLine(String span) {
    return WRAP.matcher(span).replaceAll(" ");
  }

  /**
   * {@code written} with an absolute path the patch lines do not hold replaced, where one fits, and
   * then on one line; {@code written} itself when nothing is replaced.
   */
  private static String correctedQuote(String written, List<String> lines) {
    // A span the description wrapped quotes one line: its break reads as the blank it replaced.
    String quote = onOneLine(written);
    if (lines.stream().anyMatch(line -> line.contains(quote))) {
      return written;
    }
    var paths = ABSOLUTE_PATH.matcher(quote);
    while (paths.find()) {
      String path = paths.group();
      String before = quote.substring(0, paths.start());
      String after = quote.substring(paths.end());
      if ((before.isBlank() && after.isBlank())
          || lines.stream().anyMatch(line -> line.contains(path))) {
        continue;
      }
      var fits = pathsBetween(before, after, lines);
      if (fits.size() == 1) {
        return before + fits.getFirst() + after;
      }
    }
    return written;
  }

  /** The absolute paths of {@code lines} that {@code before} and {@code after} surround. */
  private static List<String> pathsBetween(String before, String after, List<String> lines) {
    var fits = new LinkedHashSet<String>();
    for (String line : lines) {
      var candidates = ABSOLUTE_PATH.matcher(line);
      while (candidates.find()) {
        if (line.contains(before + candidates.group() + after)) {
          fits.add(candidates.group());
        }
      }
    }
    return List.copyOf(fits);
  }

  /**
   * The first path {@code finding}'s suggestion introduces that nothing resolves, or {@code null}
   * (#1094): a file named in the new lines and not in the replaced ones that no step of {@link
   * #resolve} settles, unless the suggestion writes it ({@link #createdBySuggestion}), or a glob
   * over an absolute directory that no patch, PR text or the replaced lines name, unless the
   * suggestion's own new lines make the directory ({@link #createsDirectory}), or an absolute file
   * in a directory the change populates that nothing names ({@link #absentProjectFile}).
   */
  private String unresolvedInSuggestion(ReviewResponse.Finding finding) {
    String suggested = finding.suggestionNew();
    if (suggested == null || suggested.isBlank()) {
      return null;
    }
    String replaced = finding.suggestionOld() == null ? "" : finding.suggestionOld();
    var globs = ABSOLUTE_GLOB.matcher(suggested);
    while (globs.find()) {
      int slash = globs.group().lastIndexOf('/');
      if (slash <= 0) {
        // A top-level glob ("/app*") names no directory to look for.
        continue;
      }
      var directory = pathPattern(globs.group().substring(0, slash));
      if (!directory.matcher(replaced).find()
          && !directory.matcher(verbatim).find()
          && !createsDirectory(suggested, directory)) {
        return globs.group();
      }
    }
    String absent = absentProjectFile(suggested, replaced);
    if (absent != null) {
      return absent;
    }
    var urls = new SpanCursor(urlSpans(suggested));
    var tokens = TOKEN.matcher(suggested);
    while (tokens.find()) {
      String token = stripTrailingDots(tokens.group(1));
      int start = tokens.start(1);
      if (!urls.covers(start)
          && namesAFile(token)
          && !replaced.contains(token)
          && !partOfSomethingElse(suggested, start, start + token.length())
          && !createdBySuggestion(suggested, start, start + token.length())
          && resolve(token) == null) {
        return token;
      }
    }
    return null;
  }

  /**
   * Whether the token at {@code start}..{@code end} is a path the suggestion creates rather than
   * one it relies on: the destination of a Dockerfile {@code COPY} or {@code ADD} (the last
   * argument on a line those open), the last argument of a shell command that writes it ({@code
   * cp}, {@code mv}, {@code install}, {@code ln}, {@code touch}, {@code mkdir}, {@code tee}), or
   * the target of a {@code >} redirection.
   */
  private static boolean createdBySuggestion(String text, int start, int end) {
    int lineStart = text.lastIndexOf('\n', start) + 1;
    // A Dockerfile or shell line that ends with a backslash continues on the next one, so the
    // instruction a token belongs to may open lines above it.
    while (lineStart > 1 && CONTINUED.matcher(text.substring(0, lineStart - 1)).find()) {
      lineStart = text.lastIndexOf('\n', lineStart - 2) + 1;
    }
    int lineEnd = text.indexOf('\n', end);
    if (lineEnd < 0) {
      lineEnd = text.length();
    }
    String before = CONTINUATION.matcher(text.substring(lineStart, start)).replaceAll(" ");
    String line = before + text.substring(start, lineEnd);
    String after = text.substring(end, lineEnd);
    if (COPY_INSTRUCTION.matcher(line).lookingAt() && LINE_END.matcher(after).matches()) {
      return true;
    }
    if (REDIRECTED.matcher(before).find()) {
      return true;
    }
    var command = COMMAND_START.matcher(before);
    int from = 0;
    while (command.find()) {
      from = command.end();
    }
    return WRITING_COMMAND.matcher(before.substring(from)).find()
        && COMMAND_END.matcher(after).lookingAt();
  }

  /**
   * The first absolute file the suggestion relies on that nothing provides, or {@code null}: a path
   * whose last segment is a file name with an extension, that the replaced lines, the patches and
   * the PR text do not name and the suggestion does not write, in a directory the patches or the PR
   * text name ({@code /app/missing.jar} beside {@code COPY … /app/app.jar}). A file in a directory
   * nothing names, such as the base image's {@code /etc/nginx/nginx.conf}, cannot be judged from
   * the review and is left alone.
   */
  private String absentProjectFile(String suggested, String replaced) {
    var paths = ABSOLUTE_PATH.matcher(suggested);
    while (paths.find()) {
      String path = paths.group();
      int slash = path.lastIndexOf('/');
      if (!FILE_NAME.matcher(path.substring(slash + 1)).matches() || replaced.contains(path)) {
        continue;
      }
      if (!pathPattern(path).matcher(verbatim).find()
          && pathPattern(path.substring(0, slash)).matcher(verbatim).find()
          && !createdBySuggestion(suggested, paths.start(), paths.end())) {
        return path;
      }
    }
    return null;
  }

  /** {@code path} as a whole path: not the tail or the head of a longer name. */
  private static Pattern pathPattern(String path) {
    return Pattern.compile("(?<![\\w.~/\\\\+-])" + Pattern.quote(path) + "(?![\\w.+-])");
  }

  /**
   * Whether {@code suggested} makes the directory {@code directory} matches: a mention of it, with
   * or without a closing slash, that {@link #createdBySuggestion} reads as written ({@code RUN
   * mkdir -p /app/lib}, {@code COPY lib/ /app/lib/}). A glob over it or a command reading it does
   * not count.
   */
  private static boolean createsDirectory(String suggested, Pattern directory) {
    var mentions = directory.matcher(suggested);
    while (mentions.find()) {
      int end = mentions.end();
      boolean slash = end < suggested.length() && suggested.charAt(end) == '/';
      if (createdBySuggestion(suggested, mentions.start(), slash ? end + 1 : end)) {
        return true;
      }
    }
    return false;
  }

  /** Whether a path-shaped token ends in a file name: an extension or a dotless file name. */
  private static boolean namesAFile(String token) {
    return pathShaped(token) && !token.endsWith("/") && endsWithFileName(token);
  }

  /** Whether {@code token}'s last segment has a known extension or is a dotless file name. */
  private static boolean endsWithFileName(String token) {
    String last = fileName(token);
    return (last.lastIndexOf('.') > 0 && EXTENSIONS.contains(extension(last)))
        || DOTLESS_FILE_NAMES.contains(last.toLowerCase(Locale.ROOT));
  }

  /** A patch's code lines: hunk headers and "no newline" notes left out, diff markers removed. */
  private static List<String> codeLines(String patch) {
    return patch
        .lines()
        .filter(line -> !line.isEmpty() && !line.startsWith("@@") && !line.startsWith("\\"))
        .map(line -> line.substring(1))
        .toList();
  }

  /**
   * Whether {@code token}'s shape makes it a file path rather than prose, a package or a domain.
   */
  static boolean pathShaped(String token) {
    int slash = token.indexOf('/');
    if (slash < 0) {
      if (DOTLESS_FILE_NAMES.contains(token.toLowerCase(Locale.ROOT))) {
        return true;
      }
      int dot = token.lastIndexOf('.');
      if (dot <= 0 || !EXTENSIONS.contains(extension(token))) {
        return false;
      }
      String stem = token.substring(0, dot).toLowerCase(Locale.ROOT);
      return stem.chars().anyMatch(Character::isLetter)
          && !("js".equals(extension(token)) && TECHNOLOGY_NAMES.contains(stem));
    }
    String first = token.substring(0, slash);
    if (first.substring(1).contains(".")) {
      // A first segment dotted after its first character is a domain or a version (github.com/org),
      // not a directory; .github is one.
      return false;
    }
    if (token.endsWith("/")) {
      return true;
    }
    return endsWithFileName(token) || token.chars().filter(c -> c == '/').count() >= 2;
  }

  private static String extension(String name) {
    return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
  }

  private static String fileName(String path) {
    return path.substring(path.lastIndexOf('/') + 1);
  }

  private static String stripTrailingDots(String token) {
    int end = token.length();
    // The token opens with a word character, so the loop stops before index 0.
    while (token.charAt(end - 1) == '.') {
      end--;
    }
    return token.substring(0, end);
  }

  /**
   * Whether what surrounds a candidate makes it part of something else: a glob star before or after
   * it, unless the stars are markdown emphasis, or what {@link #continuesAsSomethingElse} reads.
   */
  private static boolean partOfSomethingElse(String text, int start, int end) {
    if (emphasized(text, start, end)) {
      return false;
    }
    return (start > 0 && text.charAt(start - 1) == '*') || continuesAsSomethingElse(text, end);
  }

  /**
   * Whether the candidate at {@code start}..{@code end} is wrapped in markdown emphasis ({@code
   * *docs/x.md*}, {@code **docs/x.md**}): the same run of stars on each side, with no word or slash
   * beyond either, which a glob ({@code src/*.ts}, {@code *config.yml}) never has.
   */
  private static boolean emphasized(String text, int start, int end) {
    int before = 0;
    while (start - before > 0 && text.charAt(start - before - 1) == '*') {
      before++;
    }
    int after = 0;
    while (end + after < text.length() && text.charAt(end + after) == '*') {
      after++;
    }
    return before > 0
        && before == after
        && !globNeighbour(text, start - before - 1)
        && !globNeighbour(text, end + after);
  }

  private static boolean globNeighbour(String text, int at) {
    if (at < 0 || at >= text.length()) {
      return false;
    }
    char c = text.charAt(at);
    return Character.isLetterOrDigit(c) || c == '/';
  }

  /**
   * Whether what follows a candidate makes it part of something else: a glob ({@code src/*}, {@code
   * src/{a,b}}) or an image tag ({@code app:latest}); a colon that ends a clause does not.
   */
  private static boolean continuesAsSomethingElse(String text, int at) {
    if (at >= text.length()) {
      return false;
    }
    char next = text.charAt(at);
    return next == '*'
        || next == '{'
        || (next == ':' && at + 1 < text.length() && !Character.isWhitespace(text.charAt(at + 1)));
  }

  /**
   * Where the URLs of {@code text} start and end. A URL holds path-shaped segments that are not
   * repository paths: a scheme and {@code ://}, or {@code www.}, starting at a letter that does not
   * carry on a word ({@link #followsAWord}), and then everything up to whitespace, a bracket, a
   * backtick or a quote. A scheme is a letter and then letters, digits, plus signs, full stops and
   * hyphens.
   *
   * <p>A run of scheme characters is read once: where it ends is the same for every letter in it,
   * so a run nothing follows with {@code ://} is not read again from each of its letters.
   */
  static List<int[]> urlSpans(String text) {
    var spans = new ArrayList<int[]>();
    int schemeEnd = 0;
    int at = 0;
    while (at < text.length()) {
      int end = -1;
      if (isAsciiLetter(text.charAt(at)) && !followsAWord(text, at)) {
        if (schemeEnd <= at) {
          schemeEnd = schemeEnd(text, at);
        }
        end = urlEnd(text, at, schemeEnd);
      }
      if (end < 0) {
        at++;
      } else {
        spans.add(new int[] {at, end});
        at = end;
      }
    }
    return spans;
  }

  /**
   * Whether the character at {@code at} carries on a word, as a word boundary in a regular
   * expression reads it: an ASCII letter, digit or underscore stands right before it, or combining
   * marks do, on a letter or digit of any script.
   */
  private static boolean followsAWord(String text, int at) {
    int before = at - 1;
    while (before >= 0 && Character.getType(text.charAt(before)) == Character.NON_SPACING_MARK) {
      before--;
    }
    if (before < 0) {
      return false;
    }
    char base = text.charAt(before);
    return before == at - 1 ? CallSites.isWord(base) : Character.isLetterOrDigit(base);
  }

  /** Where the run of scheme characters holding the letter at {@code from} ends. */
  private static int schemeEnd(String text, int from) {
    int at = from + 1;
    while (at < text.length() && isSchemeCharacter(text.charAt(at))) {
      at++;
    }
    return at;
  }

  /**
   * Where the URL starting at {@code at} ends, {@code schemeEnd} being where the scheme characters
   * from there end; -1 when none starts there.
   */
  private static int urlEnd(String text, int at, int schemeEnd) {
    if (text.startsWith(SCHEME_CLOSE, schemeEnd)) {
      int body = schemeEnd + SCHEME_CLOSE.length();
      int end = urlBodyEnd(text, body);
      if (end > body) {
        return end;
      }
    }
    if (text.regionMatches(true, at, WWW, 0, WWW.length())) {
      int body = at + WWW.length();
      int end = urlBodyEnd(text, body);
      if (end > body) {
        return end;
      }
    }
    return -1;
  }

  private static int urlBodyEnd(String text, int from) {
    int at = from;
    while (at < text.length()
        && !CallSites.isSpace(text.charAt(at))
        && URL_END.indexOf(text.charAt(at)) < 0) {
      at++;
    }
    return at;
  }

  private static boolean isAsciiLetter(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  private static boolean isSchemeCharacter(char c) {
    return isAsciiLetter(c) || CallSites.isDigit(c) || SCHEME_PUNCTUATION.indexOf(c) >= 0;
  }

  /** The fenced code blocks of {@code text}, an unclosed one running to the end. */
  private static List<int[]> fences(String text) {
    return MarkdownFences.spans(text);
  }

  /**
   * Whether positions, asked in increasing order, fall inside one of {@code spans} (in text order,
   * not overlapping): a cursor that only moves forward, so a text's tokens are checked in one pass.
   */
  private static final class SpanCursor {
    private final List<int[]> spans;
    private int next;

    SpanCursor(List<int[]> spans) {
      this.spans = spans;
    }

    boolean covers(int at) {
      while (next < spans.size() && spans.get(next)[1] <= at) {
        next++;
      }
      return next < spans.size() && spans.get(next)[0] <= at;
    }
  }
}
