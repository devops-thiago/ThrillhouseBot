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

import dev.thiagogonzaga.thrillhousebot.config.BoundedCall;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubUrls;
import io.quarkiverse.githubapp.GitHubClientProvider;
import io.quarkus.logging.Log;
import io.smallrye.graphql.client.dynamic.api.DynamicGraphQLClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GHRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

/**
 * The GitHub Issues {@link IssueTrackerProvider} (#58): links a pull request to issues of its own
 * repository and reads their title and body.
 *
 * <p>Links are taken from three sources, in this precedence:
 *
 * <ol>
 *   <li>Closing keywords in the PR body ({@code Closes #57}, {@code fixes owner/repo#57}, {@code
 *       resolves https://github.com/owner/repo/issues/57}), in the order they appear. A URL counts
 *       only on the configured GitHub web address ({@code GITHUB_URL}). This is what the author
 *       wrote, it costs no request, and GitHub only records these links itself when the base is the
 *       default branch, so for a PR into a release branch it is the only source. Code spans, fenced
 *       blocks and HTML comments are skipped: a PR template's commented-out {@code Closes #}
 *       example is not a link.
 *   <li>GitHub's {@code closingIssuesReferences} (one GraphQL read), which adds issues linked from
 *       the Development panel. An error or a missing permission there is not fatal; the body's
 *       links stand on their own.
 *   <li>The head branch name ({@code issue-57}, {@code fix/57-short-name}), taken from the same
 *       GraphQL read, and only when the switch is on and the two sources above linked nothing: a
 *       branch name is a guess, so it never adds to an explicit link.
 * </ol>
 *
 * <p>Only issues of the pull request's own repository are read; a reference to another repository
 * is ignored, since its issue is not what this repository's reviewers maintain, and the app may not
 * be installed there. A number that names a pull request, the PR's own number, and an issue that
 * cannot be read (missing, deleted, private to the credential) are skipped. Nothing is written.
 */
@ApplicationScoped
public class GitHubIssuesProvider implements IssueTrackerProvider {

  /** Candidate numbers tried per review, so a body full of references cannot fan out requests. */
  static final int MAX_CANDIDATES = 10;

  static final String VIA_BODY = "a closing keyword in the PR body";
  static final String VIA_CLOSING_REFERENCE = "GitHub's closing references for this PR";
  static final String VIA_BRANCH = "the head branch name";

  // One page of closing references: ten is well above any issue cap the config accepts.
  static final String LINKS_QUERY =
      """
      query($owner: String!, $name: String!, $number: Int!) {
        repository(owner: $owner, name: $name) {
          pullRequest(number: $number) {
            headRefName
            closingIssuesReferences(first: 10) {
              totalCount
              nodes { number repository { nameWithOwner } }
            }
          }
        }
      }""";

  /**
   * GitHub's closing keywords ({@code close/fix/resolve} and inflections, optional colon), then the
   * reference that follows, which {@link #issueReference} reads.
   */
  private static final Pattern CLOSING_KEYWORD =
      Pattern.compile("(?i)\\b(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)\\b:?\\s+(\\S+)");

  /**
   * An issue number in the last segment of a branch name: {@code 57}, {@code 57-short-name}, or a
   * word before it ({@code issue-57}, {@code gh-57}) that must be one of {@link #BRANCH_PREFIXES}.
   */
  private static final Pattern BRANCH_ISSUE =
      Pattern.compile("^([A-Za-z]*)[-_]?#?(\\d{1,9})(?:[-_].*)?$");

  /** The words a branch name may put before its issue number. */
  private static final Set<String> BRANCH_PREFIXES =
      Set.of("", "issue", "issues", "gh", "bug", "fix", "feat", "feature", "task");

  private static final String NUMBER = "number";

  private final GitHubClientProvider clientProvider;
  private final Duration linksTimeout;

  @Inject
  public GitHubIssuesProvider(GitHubClientProvider clientProvider, ThrillhouseConfig config) {
    this.clientProvider = clientProvider;
    this.linksTimeout = config.httpRequestTimeout();
  }

  @Override
  public String name() {
    return ThrillhouseConfig.TicketContextConfig.GITHUB_PROVIDER;
  }

  @Override
  public List<LinkedTicket> linkedTickets(TicketLookup lookup, int limit) {
    return links(lookup, limit).tickets();
  }

  /**
   * The issues read and the keys of every candidate, read or not (#1846). The candidates are the
   * whole linked set only when the closing references were read and no link was left out for a cap;
   * otherwise the set is reported as not complete.
   */
  @Override
  public Links links(TicketLookup lookup, int limit) {
    GHRepository repository = null;
    try {
      repository =
          clientProvider
              .getInstallationClient(lookup.installationId())
              .getRepository(lookup.owner() + "/" + lookup.repo());
    } catch (GHFileNotFoundException _) {
      Log.debugf("Repository %s/%s not found", lookup.owner(), lookup.repo());
    } catch (RuntimeException | IOException e) {
      Log.warnf(
          "Could not resolve repository %s/%s: %s", lookup.owner(), lookup.repo(), e.toString());
    }
    var candidates = candidates(lookup, limit);
    var tickets = new ArrayList<LinkedTicket>();
    for (var candidate : candidates.numbers().entrySet()) {
      if (tickets.size() >= limit) {
        break;
      }
      var ticket = read(lookup, candidate.getKey(), candidate.getValue(), repository);
      if (ticket != null) {
        tickets.add(ticket);
      }
    }
    return new Links(
        tickets,
        new LinkedSet(
            candidates.numbers().keySet().stream().map(number -> "#" + number).toList(),
            candidates.complete()));
  }

  /**
   * Candidate issue numbers, in precedence order, each with how it was linked, and whether they are
   * every issue the pull request links.
   */
  private record Candidates(Map<Integer, String> numbers, boolean complete) {}

  private Candidates candidates(TicketLookup lookup, int limit) {
    var candidates = new LinkedHashMap<Integer, String>();
    var complete = true;
    for (int number : bodyReferences(lookup.prBody(), lookup.owner(), lookup.repo())) {
      complete &= addCandidate(candidates, lookup, number, VIA_BODY);
    }
    // Read even when the body's links fill the cap: they come first among the issues read, but
    // only with the closing references is the whole linked set known (#1846).
    var links = readLinks(lookup);
    complete &= allClosingReferencesListed(links.path("closingIssuesReferences"));
    for (int number : closingReferences(links, lookup.owner(), lookup.repo())) {
      complete &= addCandidate(candidates, lookup, number, VIA_CLOSING_REFERENCE);
    }
    if (candidates.isEmpty() && lookup.fromBranch()) {
      var branchNumber = branchIssueNumber(links.path("headRefName").asString(""));
      if (branchNumber > 0) {
        addCandidate(candidates, lookup, branchNumber, VIA_BRANCH);
      }
    }
    return new Candidates(candidates, complete);
  }

  /**
   * Whether the query's answer lists every closing reference: the list is there, and the count
   * GitHub gives is no more than the one page holds.
   */
  private static boolean allClosingReferencesListed(JsonNode references) {
    var nodes = references.path("nodes");
    var total = references.path("totalCount");
    return nodes.isArray() && total.isInt() && total.asInt() <= nodes.size();
  }

  /** Adds a candidate; {@code false} only when a link was left out for {@link #MAX_CANDIDATES}. */
  private static boolean addCandidate(
      Map<Integer, String> candidates, TicketLookup lookup, int number, String via) {
    if (number <= 0 || number == lookup.prNumber() || candidates.containsKey(number)) {
      return true;
    }
    if (candidates.size() >= MAX_CANDIDATES) {
      return false;
    }
    candidates.put(number, via);
    return true;
  }

  /**
   * Issue numbers of {@code owner/repo} named by closing keywords in {@code prBody}, in order,
   * deduplicated. A reference to another repository is dropped; the repository comparison ignores
   * case, as GitHub does.
   */
  static List<Integer> bodyReferences(String prBody, String owner, String repo) {
    return bodyReferences(prBody, owner, repo, GitHubUrls.webUrl());
  }

  /** {@link #bodyReferences(String, String, String)} on the GitHub web address {@code webUrl}. */
  static List<Integer> bodyReferences(String prBody, String owner, String repo, String webUrl) {
    if (prBody == null || prBody.isBlank()) {
      return List.of();
    }
    // GitHub keeps the CRLF a browser form submits; normalize so a blank line reads as one.
    var visible = withoutNonLinkRegions(prBody.replace("\r\n", "\n").replace('\r', '\n'));
    var numbers = new LinkedHashSet<Integer>();
    var issueReference = issueReference(webUrl);
    var keywords = CLOSING_KEYWORD.matcher(visible);
    while (keywords.find()) {
      // A reference wrapped in brackets, "fixes (#12)" or "fixes [#12]", still names the issue.
      var token = keywords.group(1);
      var opener = token.charAt(0) == '(' || token.charAt(0) == '[' ? 1 : 0;
      var reference = issueReference.matcher(token.substring(opener));
      if (reference.lookingAt()) {
        var named = reference.group(reference.group(1) != null ? 1 : 2);
        var number = Integer.parseInt(reference.group(3));
        if (named == null || sameRepository(named, owner, repo)) {
          numbers.add(number);
        }
      }
    }
    return List.copyOf(numbers);
  }

  /**
   * One issue reference at the start of a token: {@code #n}, {@code owner/repo#n} or an issue URL
   * on the host of {@code webUrl}, over http or https. Group 1 is the qualified repository, group 2
   * the URL's repository, group 3 the number.
   */
  private static Pattern issueReference(String webUrl) {
    return Pattern.compile(
        "(?i)(?:([\\w.-]+/[\\w.-]+)#|https?://"
            + Pattern.quote(GitHubUrls.withoutScheme(webUrl))
            + "/([\\w.-]+/[\\w.-]+)/issues/|#)(\\d{1,9})(?!\\d)");
  }

  /**
   * {@code body} with the Markdown regions GitHub does not read links from replaced by a space:
   * HTML comments (an unclosed one runs to the end, as in HTML), fenced blocks of three or more
   * backticks or tildes opened at the start of a line, after any indentation, blockquote marker or
   * list marker (an unclosed one runs to the end), and code spans of any backtick count, which may
   * wrap a line but not cross a blank one. A backtick run with no matching closer is literal text,
   * and so is a run of tildes or backticks in the middle of a line that opens no span (#1032).
   * Linear in the body's length for any input a PR body can hold.
   */
  static String withoutNonLinkRegions(String body) {
    return new NonLinkStripper(body).strip();
  }

  /**
   * One pass over a PR body for {@link #withoutNonLinkRegions}. It caches the next blank line, and
   * a closer search that fails leaves no run of that width in the paragraph to open another, so the
   * whole body is scanned a bounded number of times.
   */
  private static final class NonLinkStripper {
    private final String body;
    private int literalEnd; // end of a marker run that opened no region
    private int nextBlank =
        -2; // position of the next "\n\n" at or after the last query; -2 unknown

    NonLinkStripper(String body) {
      this.body = body;
    }

    String strip() {
      var out = new StringBuilder(body.length());
      var i = 0;
      while (i < body.length()) {
        var end = regionEnd(i);
        if (end > i) {
          out.append(' ');
          i = end;
        } else {
          // Not a region: copy the character, or the whole marker run that opened nothing, so a
          // run's tail is never read as a narrower marker of its own.
          var next = Math.max(i + 1, literalEnd);
          out.append(body, i, next);
          i = next;
        }
      }
      return out.toString();
    }

    /**
     * The end of the non-link region starting at {@code i}, or {@code i} when none starts there.
     */
    private int regionEnd(int i) {
      if (body.startsWith("<!--", i)) {
        var close = body.indexOf("-->", i + 4);
        return close < 0 ? body.length() : close + 3;
      }
      var c = body.charAt(i);
      if (c != '`' && c != '~') {
        return i;
      }
      var run = i;
      while (run < body.length() && body.charAt(run) == c) {
        run++;
      }
      var width = run - i;
      if (width >= 3 && opensFence(c, i, run)) {
        return fenceEnd(c, width, run);
      }
      // Tildes that open no fence are text; backticks that open no fence follow the code-span
      // rule at any width, so an unmatched run in the middle of a line stays literal (#1032).
      var close = c == '~' ? -1 : closingRun(run, width);
      if (close < 0) {
        literalEnd = run;
        return i;
      }
      return close + width;
    }

    /**
     * Whether the run of three or more {@code c} from {@code start} to {@code run} opens a fenced
     * block: only indentation, blockquote markers and a list marker stand before it on its line,
     * and a backtick fence's info string holds no backtick (GFM). A run anywhere else is not a
     * fence (#1032).
     */
    private boolean opensFence(char c, int start, int run) {
      if (!atLineStart(start)) {
        return false;
      }
      if (c == '~') {
        return true;
      }
      for (var k = run; k < body.length() && body.charAt(k) != '\n'; k++) {
        if (body.charAt(k) == '`') {
          return false;
        }
      }
      return true;
    }

    /**
     * Whether only blanks, blockquote markers ({@code >}) and at most one list marker ({@code -},
     * {@code *}, {@code +}, {@code 1.}, {@code 1)}) followed by a blank precede {@code i} on its
     * line, with at most three columns of indentation right before {@code i} on a plain line and
     * four after a marker: more makes the line an indented code block, where a run is literal.
     */
    private boolean atLineStart(int i) {
      var k = skipContainerBack(i);
      if (k == 0 || body.charAt(k - 1) == '\n') {
        // Only blanks and blockquote markers lie between k and i, so a marker there quotes the
        // line.
        var quoted = body.substring(k, i).indexOf('>') >= 0;
        return indentBefore(i) <= (quoted ? 4 : 3);
      }
      if (k == i) {
        return false; // a list marker needs a blank before the fence
      }
      var marker = listMarkerStart(k - 1);
      if (marker < 0) {
        return false;
      }
      var before = skipContainerBack(marker);
      // Establish a container-only prefix before scanning its columns, so an inline run never
      // rereads the whole line just to measure the blanks directly before it.
      return (before == 0 || body.charAt(before - 1) == '\n') && indentBefore(i) <= 4;
    }

    /**
     * Where the list marker whose last character sits at {@code last} starts — a bullet ({@code -},
     * {@code *}, {@code +}) or an ordered marker of one to nine ASCII digits and {@code .} or
     * {@code )} — or {@code -1} when no marker ends there.
     */
    private int listMarkerStart(int last) {
      var m = body.charAt(last);
      if (m == '-' || m == '*' || m == '+') {
        return last;
      }
      if (m != '.' && m != ')') {
        return -1;
      }
      var digits = last;
      while (digits > 0 && last - digits < 9 && isAsciiDigit(body.charAt(digits - 1))) {
        digits--;
      }
      return digits == last ? -1 : digits;
    }

    /** The width of the blanks right before {@code i}, at absolute four-column tab stops. */
    private int indentBefore(int i) {
      var columns = 0;
      var indent = 0;
      for (var k = body.lastIndexOf('\n', i - 1) + 1; k < i; k++) {
        var c = body.charAt(k);
        var next = columnAfter(columns, c);
        indent = c == ' ' || c == '\t' ? indent + next - columns : 0;
        columns = next;
      }
      return indent;
    }

    private static int columnAfter(int columns, char c) {
      return columns + (c == '\t' ? 4 - columns % 4 : 1);
    }

    private static boolean isAsciiDigit(char c) {
      return c >= '0' && c <= '9';
    }

    /** The start of the run of blanks and blockquote markers that ends at {@code i}. */
    private int skipContainerBack(int i) {
      var k = i;
      while (k > 0 && " \t>".indexOf(body.charAt(k - 1)) >= 0) {
        k--;
      }
      return k;
    }

    /**
     * The end of the fenced block whose opening run of {@code width} {@code c} ends at {@code
     * from}: the end of the first later line that holds, within three indentation columns of its
     * list or blockquote container, a run of at least {@code width} {@code c} and nothing else, or
     * the end of the body when no line closes it.
     */
    private int fenceEnd(char c, int width, int from) {
      var containerIndent = fenceContainerIndent(from - width);
      var newline = body.indexOf('\n', from);
      while (newline >= 0) {
        var j = newline + 1;
        while (j < body.length() && " \t>".indexOf(body.charAt(j)) >= 0) {
          j++;
        }
        var run = j;
        while (run < body.length() && body.charAt(run) == c) {
          run++;
        }
        var trail = run;
        while (trail < body.length() && (body.charAt(trail) == ' ' || body.charAt(trail) == '\t')) {
          trail++;
        }
        var lineEnd = trail == body.length() || body.charAt(trail) == '\n';
        if (run - j >= width && lineEnd && closingIndentFits(newline + 1, j, containerIndent)) {
          return trail;
        }
        newline = body.indexOf('\n', trail);
      }
      return body.length();
    }

    /** Indentation consumed by the list marker and its surrounding blanks on the opener. */
    private int fenceContainerIndent(int opener) {
      var markerEnd = skipContainerBack(opener);
      var markerStart = markerEnd > 0 ? listMarkerStart(markerEnd - 1) : -1;
      return markerStart < 0
          ? 0
          : markerEnd - markerStart + indentBefore(opener) + indentBefore(markerStart);
    }

    /** A closer has at most three indented columns inside its list or blockquote container. */
    private boolean closingIndentFits(int lineStart, int marker, int containerIndent) {
      var columns = 0;
      var contentStart = 0;
      var quoted = false;
      for (var i = lineStart; i < marker; i++) {
        var c = body.charAt(i);
        if (c == '>') {
          if (columns - contentStart > 3 + containerIndent + (quoted ? 1 : 0)) {
            return false;
          }
          // A quote resets relative indentation, but a later tab still uses the original line's
          // column. One optional blank following the quote remains part of its delimiter.
          contentStart = columns + 1;
          quoted = true;
        }
        columns = columnAfter(columns, c);
      }
      return columns - contentStart <= 3 + containerIndent + (quoted ? 1 : 0);
    }

    /**
     * Where the run of exactly {@code width} backticks closing a code span starts, from {@code
     * from}, or {@code -1} when a blank line or the end of the body comes first.
     */
    private int closingRun(int from, int width) {
      var limit = paragraphEnd(from);
      var j = from;
      while (j < limit) {
        var start = body.indexOf('`', j);
        if (start < 0 || start >= limit) {
          break;
        }
        j = start;
        while (j < body.length() && body.charAt(j) == '`') {
          j++;
        }
        if (j - start == width) {
          return start;
        }
      }
      return -1;
    }

    private int paragraphEnd(int from) {
      if (nextBlank == -2 || (nextBlank >= 0 && nextBlank < from)) {
        nextBlank = body.indexOf("\n\n", from);
      }
      return nextBlank < 0 ? body.length() : nextBlank;
    }
  }

  /**
   * The pull request node of the links query, or a missing node when it could not be read.
   *
   * <p>The extension's GraphQL client has no time limit, neither on the query nor on the check it
   * makes when it hands the client out, so both run inside one {@code HTTP_REQUEST_TIMEOUT} here. A
   * client that was handed out is closed, which gives up the connection of a query that was never
   * answered. When the stall is in the extension's own check, no client was handed out yet: the
   * wait ends at the limit all the same, but the client the extension was building cannot be
   * reached from here, and its connection stays open until GitHub or the network closes it.
   */
  private JsonNode readLinks(TicketLookup lookup) {
    try {
      return BoundedCall.within(
          linksTimeout,
          () -> {
            try (var client =
                clientProvider.getInstallationGraphQLClient(lookup.installationId())) {
              return queryLinks(client, lookup);
            }
          });
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      Log.debugf(
          e,
          "Interrupted reading the closing references of %s/%s#%d; using the PR body's links only",
          lookup.owner(),
          lookup.repo(),
          lookup.prNumber());
      return MissingNode.getInstance();
    } catch (Exception e) {
      Log.debugf(
          e,
          "Could not read the closing references of %s/%s#%d; using the PR body's links only",
          lookup.owner(),
          lookup.repo(),
          lookup.prNumber());
      return MissingNode.getInstance();
    }
  }

  private static JsonNode queryLinks(DynamicGraphQLClient client, TicketLookup lookup)
      throws ExecutionException, InterruptedException {
    var variables = new LinkedHashMap<String, Object>();
    variables.put("owner", lookup.owner());
    variables.put("name", lookup.repo());
    variables.put(NUMBER, lookup.prNumber());
    var response = client.executeSync(LINKS_QUERY, variables);
    if (response == null || !response.hasData()) {
      return MissingNode.getInstance();
    }
    if (response.hasError()) {
      // Partial data is still usable: a field the app may not read comes back null with an error.
      Log.debugf(
          "Closing references of %s/%s#%d came back with %d error(s)",
          lookup.owner(), lookup.repo(), lookup.prNumber(), response.getErrors().size());
    }
    var data = response.getData();
    if (data == null) {
      return MissingNode.getInstance();
    }
    return data.path("repository").path("pullRequest");
  }

  /** Issue numbers of {@code owner/repo} among the query's closing references. */
  static List<Integer> closingReferences(JsonNode pullRequest, String owner, String repo) {
    var numbers = new ArrayList<Integer>();
    for (var node : pullRequest.path("closingIssuesReferences").path("nodes")) {
      var nameWithOwner = node.path("repository").path("nameWithOwner").asString("");
      if (node.path(NUMBER).isInt() && sameRepository(nameWithOwner, owner, repo)) {
        numbers.add(node.path(NUMBER).asInt());
      }
    }
    return numbers;
  }

  /** The issue number a branch name carries in its last segment, or {@code 0} when none. */
  static int branchIssueNumber(String branch) {
    if (branch == null || branch.isBlank()) {
      return 0;
    }
    var lastSegment = branch.substring(branch.lastIndexOf('/') + 1);
    var matcher = BRANCH_ISSUE.matcher(lastSegment);
    if (!matcher.matches()
        || !BRANCH_PREFIXES.contains(matcher.group(1).toLowerCase(Locale.ROOT))) {
      return 0;
    }
    return Integer.parseInt(matcher.group(2));
  }

  private static boolean sameRepository(String nameWithOwner, String owner, String repo) {
    return nameWithOwner
        .toLowerCase(Locale.ROOT)
        .equals((owner + "/" + repo).toLowerCase(Locale.ROOT));
  }

  /** The issue, or {@code null} when it is a pull request or could not be read. */
  private LinkedTicket read(TicketLookup lookup, int number, String via, GHRepository repository) {
    try {
      if (repository == null) {
        return null;
      }
      var issue = repository.getIssue(number);
      if (issue == null || issue.isPullRequest()) {
        Log.debugf(
            "%s/%s#%d is not an issue; not used as linked-issue context",
            lookup.owner(), lookup.repo(), number);
        return null;
      }
      return new LinkedTicket("#" + number, via, issue.getTitle(), issue.getBody());
    } catch (Exception e) {
      // A 404 (never existed, or private to this credential), a 410 (deleted) or an outage: the
      // review goes on without this issue.
      Log.infof(
          "Linked issue %s/%s#%d could not be read (%s); the review continues without it",
          lookup.owner(), lookup.repo(), number, e.getClass().getSimpleName());
      return null;
    }
  }
}
