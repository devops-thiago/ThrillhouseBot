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
package dev.thiagogonzaga.thrillhousebot.restart;

import static dev.thiagogonzaga.thrillhousebot.github.GitHubStub.json;

import dev.thiagogonzaga.thrillhousebot.config.JsonMappers;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub.Answer;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub.Received;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A loopback GitHub that keeps what the bot writes to its pull requests and gives it back, across
 * restarts of the bot. It holds one repository, {@code acme/app}, whose pull requests all change
 * one file.
 */
final class FakeGitHub implements AutoCloseable {

  static final String BOT = "thrillhousebot[bot]";
  static final String FILE = "src/App.java";

  private static final String SOURCE =
      """
      package app;

      final class App {
        Order parse(Request request) {
          var body = request.body().strip();
          return orders.read(body);
        }

        int count(String customer) {
          try {
            var connection = pool.take();
            var query = connection.prepare(COUNT_ORDERS);
            query.bind(1, customer);
            return query.run().single();
          } catch (QueryException e) {
            return 0;
          }
        }
      }
      """;

  private static final String PENDING = "PENDING";
  private static final String COMMENTED = "COMMENTED";
  private static final String REPO = "/repos/acme/app";
  private static final String REPOSITORY =
      """
      {"id":77,"name":"app","full_name":"acme/app","default_branch":"main",\
      "owner":{"login":"acme","id":5}}""";
  private static final Pattern PULL =
      Pattern.compile(REPO + "/pulls/(\\d+)(/files|/reviews|/comments)?");
  private static final Pattern ISSUE = Pattern.compile(REPO + "/issues/(\\d+)(/comments|/labels)?");
  private static final Pattern REVIEW =
      Pattern.compile(REPO + "/pulls/(\\d+)/reviews/(\\d+)(/events)?");
  private static final Pattern COMMENT = Pattern.compile(REPO + "/issues/comments/(\\d+)");
  private static final Pattern CHECK_RUN = Pattern.compile(REPO + "/check-runs/(\\d+)");
  private static final Pattern HEAD_CHECK_RUNS =
      Pattern.compile(REPO + "/commits/(\\w+)/check-runs");
  private static final Pattern HEAD_STATUS = Pattern.compile(REPO + "/commits/(\\w+)/status");
  private static final Pattern CONTENT = Pattern.compile(REPO + "/contents/(.+)");
  private static final Pattern TREE = Pattern.compile(REPO + "/git/trees/\\w+");

  private final ObjectMapper mapper = JsonMappers.create();
  private final GitHubStub stub;
  private final AtomicLong ids = new AtomicLong(1000);
  private final Map<Integer, Pull> pulls = new ConcurrentHashMap<>();
  private final List<Refusal> refusals = new CopyOnWriteArrayList<>();
  private final List<Hold> holds = new CopyOnWriteArrayList<>();

  /** One pull request and everything the bot left on it, as the JSON GitHub gives back. */
  static final class Pull {
    final int number;
    final String title;
    volatile String head;
    volatile String state = "open";
    final List<Map<String, Object>> comments = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> reviews = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> inline = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> checkRuns = new CopyOnWriteArrayList<>();

    /** The files the pull request changes, as GitHub lists them. */
    volatile List<Map<String, Object>> files = List.of(file());

    /** The text of each of those files at the head, by path, for a read of its content. */
    final Map<String, String> contents = new ConcurrentHashMap<>(Map.of(FILE, SOURCE));

    /** Makes the pull request add files of {@code texts}, by path, and nothing else. */
    void adds(Map<String, String> texts) {
      contents.clear();
      contents.putAll(texts);
      files = texts.entrySet().stream().map(e -> added(e.getKey(), e.getValue())).toList();
    }

    /** The threads of each review that is not submitted, which nobody but the bot sees. */
    final Map<Map<String, Object>, List<Map<String, Object>>> pending =
        Collections.synchronizedMap(new IdentityHashMap<>());

    Pull(int number, String title) {
      this.number = number;
      this.title = title;
      this.head = Integer.toString(number).repeat(40);
    }

    /** The bot's summary comments. */
    List<Map<String, Object>> summaries() {
      return comments.stream()
          .filter(comment -> comment.get("body").toString().contains("thrillhousebot:summary"))
          .toList();
    }

    /** The states of the reviews that carry a verdict: not those that wrap one comment. */
    List<Object> verdicts() {
      return reviews.stream()
          .filter(review -> !PENDING.equals(review.get("state")))
          .filter(
              review ->
                  !COMMENTED.equals(review.get("state"))
                      || !review.get("body").toString().isBlank())
          .map(review -> review.get("state"))
          .toList();
    }

    /** The lines the inline comments are on, in order. */
    List<Object> threadLines() {
      return inline.stream().map(comment -> comment.get("line")).sorted().toList();
    }

    /** The conclusions of the check runs, oldest first; {@code in_progress} while one has none. */
    List<Object> conclusions() {
      return checkRuns.stream()
          .map(run -> run.get(run.containsKey("conclusion") ? "conclusion" : "status"))
          .toList();
    }
  }

  /** An answer given instead of the usual one to the next requests of one kind. */
  private record Refusal(String method, Pattern uri, Answer answer) {}

  /** A request of one kind that gets no answer, and tells when it came. */
  record Hold(String method, Pattern uri, int after, AtomicLong seen, CountDownLatch reached) {
    boolean takes(Received request) {
      return method.equals(request.method())
          && uri.matcher(request.uri()).find()
          && seen.incrementAndGet() > after;
    }
  }

  FakeGitHub(SSLContext tls) {
    stub = GitHubStub.start(tls);
    stub.otherwise(this::answer);
  }

  String url() {
    return stub.url();
  }

  Pull open(int number, String title) {
    var pull = new Pull(number, title);
    pulls.put(number, pull);
    return pull;
  }

  /** The next request of this kind is refused with {@code answer}. Refusals queue up. */
  void refuseNext(String method, String uri, Answer answer) {
    refusals.add(new Refusal(method, Pattern.compile(uri), answer));
  }

  boolean refusedAll() {
    return refusals.isEmpty();
  }

  /** Leaves every request of this kind unanswered from the one after the first {@code after}. */
  Hold hold(String method, String uri, int after) {
    var hold =
        new Hold(method, Pattern.compile(uri), after, new AtomicLong(), new CountDownLatch(1));
    holds.add(hold);
    return hold;
  }

  void release(Hold hold) {
    holds.remove(hold);
  }

  List<Received> received() {
    return stub.received();
  }

  /** The payload of a {@code pull_request} event for {@code pull}. */
  String event(String action, Pull pull) {
    return mapper.writeValueAsString(
        Map.of(
            "action", action,
            "number", pull.number,
            "pull_request", details(pull),
            "repository", mapper.readTree(REPOSITORY),
            "installation", Map.of("id", 9),
            "sender", Map.of("login", "dev", "id", 6)));
  }

  private Map<String, Object> details(Pull pull) {
    var details = new LinkedHashMap<String, Object>();
    details.put("id", 5000 + pull.number);
    details.put("number", pull.number);
    details.put("title", pull.title);
    details.put("body", "Changes the application.");
    details.put("state", pull.state);
    details.put("draft", false);
    details.put("user", Map.of("login", "dev", "id", 6));
    details.put("labels", List.of());
    details.put("changed_files", 1);
    details.put("additions", 3);
    details.put("deletions", 0);
    details.put("mergeable_state", "clean");
    details.put("head", ref(pull.head, "feature"));
    details.put("base", ref("b".repeat(40), "main"));
    return details;
  }

  private Map<String, Object> ref(String sha, String branch) {
    return Map.of("sha", sha, "ref", branch, "repo", mapper.readTree(REPOSITORY));
  }

  private Answer answer(Received request) {
    for (var refusal : refusals) {
      if (refusal.method().equals(request.method())
          && refusal.uri().matcher(request.uri()).find()
          && refusals.remove(refusal)) {
        return refusal.answer();
      }
    }
    for (var hold : holds) {
      if (hold.takes(request)) {
        hold.reached().countDown();
        return stub.silent();
      }
    }
    return usual(request);
  }

  private Answer usual(Received request) {
    var path = request.uri().replaceFirst("\\?.*", "");
    var route = request.method() + " " + path;
    switch (route) {
      case "GET /app" -> {
        return json(200, "{\"id\":12345}");
      }
      case "GET /app/installations/9" -> {
        return json(200, "{\"id\":9}");
      }
      case "POST /app/installations/9/access_tokens" -> {
        return json(
            201,
            "{\"token\":\"ghs_restart\",\"expires_at\":\""
                + Instant.now().plus(1, ChronoUnit.HOURS)
                + "\"}");
      }
      case "GET " + REPO -> {
        return json(200, REPOSITORY);
      }
      case "GET " + REPO + "/labels" -> {
        return json(200, "[]");
      }
      case "POST /graphql" -> {
        return graphQl(mapper.readTree(request.body()));
      }
      case "POST " + REPO + "/check-runs" -> {
        return createCheckRun(mapper.readTree(request.body()));
      }
      default -> {
        return onPullRequest(request, path);
      }
    }
  }

  private Answer onPullRequest(Received request, String path) {
    var write = request.body().isBlank() ? null : mapper.readTree(request.body());
    var pullPath = PULL.matcher(path);
    if (pullPath.matches() && pulls.containsKey(Integer.parseInt(pullPath.group(1)))) {
      var pull = pulls.get(Integer.parseInt(pullPath.group(1)));
      return switch (request.method() + " " + pullPath.group(2)) {
        case "GET null" -> ok(details(pull));
        case "GET /files" -> ok(pull.files);
        case "GET /reviews" -> ok(pull.reviews);
        case "GET /comments" -> ok(pull.inline);
        case "POST /reviews" -> createReview(pull, write);
        case "POST /comments" -> createInline(pull, write);
        default -> notFound();
      };
    }
    var issuePath = ISSUE.matcher(path);
    if (issuePath.matches() && pulls.containsKey(Integer.parseInt(issuePath.group(1)))) {
      var pull = pulls.get(Integer.parseInt(issuePath.group(1)));
      return switch (request.method() + " " + issuePath.group(2)) {
        case "GET null" -> ok(details(pull));
        case "GET /comments" -> ok(pull.comments);
        case "GET /labels" -> ok(List.of());
        case "POST /comments" -> createComment(pull, write);
        default -> notFound();
      };
    }
    var reviewPath = REVIEW.matcher(path);
    if (reviewPath.matches()) {
      var pull = pulls.get(Integer.parseInt(reviewPath.group(1)));
      return onReview(request, pull, byId(pull.reviews, reviewPath.group(2)), write);
    }
    return onOther(request, path, write);
  }

  /** Submits or deletes a pending review, with the threads it holds. */
  private Answer onReview(Received request, Pull pull, Map<String, Object> review, JsonNode write) {
    var threads = pull.pending.remove(review);
    if ("DELETE".equals(request.method())) {
      pull.reviews.remove(review);
      return ok(review);
    }
    pull.inline.addAll(threads);
    review.put("body", write.path("body").asString(""));
    review.put("state", stateAfter(write));
    review.put("submitted_at", now());
    return ok(review);
  }

  private Answer onOther(Received request, String path, JsonNode write) {
    var comment = COMMENT.matcher(path);
    if (comment.matches() && "PATCH".equals(request.method())) {
      return change(byId(all(pull -> pull.comments), comment.group(1)), write);
    }
    var checkRun = CHECK_RUN.matcher(path);
    if (checkRun.matches() && "PATCH".equals(request.method())) {
      return change(byId(all(pull -> pull.checkRuns), checkRun.group(1)), write);
    }
    var checkRuns = HEAD_CHECK_RUNS.matcher(path);
    if (checkRuns.matches()) {
      var onHead =
          pulls.values().stream()
              .flatMap(pull -> pull.checkRuns.stream())
              .filter(run -> checkRuns.group(1).equals(run.get("head_sha")))
              .toList();
      // GitHub gives only the newest run of a name unless every one is asked for.
      var skipped = request.uri().contains("filter=all") ? 0 : Math.max(0, onHead.size() - 1);
      var given = onHead.subList(skipped, onHead.size());
      return ok(Map.of("total_count", given.size(), "check_runs", given));
    }
    if (HEAD_STATUS.matcher(path).matches()) {
      return ok(Map.of("state", "success", "total_count", 0, "statuses", List.of()));
    }
    var content = CONTENT.matcher(path);
    if (content.matches() && "GET".equals(request.method())) {
      return content(URLDecoder.decode(content.group(1), StandardCharsets.UTF_8));
    }
    if (TREE.matcher(path).matches()) {
      return tree();
    }
    return notFound();
  }

  /** A file some pull request holds at its head, as the contents API gives it. */
  private Answer content(String path) {
    return pulls.values().stream()
        .map(pull -> pull.contents.get(path))
        .filter(Objects::nonNull)
        .findFirst()
        .map(
            text ->
                ok(
                    Map.of(
                        "type", "file",
                        "name", path.substring(path.lastIndexOf('/') + 1),
                        "path", path,
                        "sha", "c".repeat(40),
                        "size", text.length(),
                        "encoding", "base64",
                        "content",
                            Base64.getEncoder()
                                .encodeToString(text.getBytes(StandardCharsets.UTF_8)))))
        .orElseGet(this::notFound);
  }

  /** Every file the pull requests hold, as one recursive tree listing. */
  private Answer tree() {
    var entries =
        pulls.values().stream()
            .flatMap(pull -> pull.contents.entrySet().stream())
            .map(
                entry ->
                    Map.of(
                        "path", entry.getKey(),
                        "type", "blob",
                        "mode", "100644",
                        "size", entry.getValue().length(),
                        "sha", "c".repeat(40)))
            .distinct()
            .toList();
    return ok(Map.of("sha", "d".repeat(40), "tree", entries, "truncated", false));
  }

  private List<Map<String, Object>> all(Function<Pull, List<Map<String, Object>>> of) {
    return pulls.values().stream().flatMap(pull -> of.apply(pull).stream()).toList();
  }

  private static Map<String, Object> byId(List<Map<String, Object>> entries, String id) {
    return entries.stream()
        .filter(entry -> id.equals(entry.get("id").toString()))
        .findFirst()
        .orElseThrow();
  }

  private Answer notFound() {
    return json(404, "{\"message\":\"Not Found\"}");
  }

  private Answer ok(Object body) {
    return json(200, mapper.writeValueAsString(body));
  }

  private Answer created(List<Map<String, Object>> where, Map<String, Object> entry) {
    return json(201, mapper.writeValueAsString(add(where, entry)));
  }

  private Map<String, Object> add(List<Map<String, Object>> where, Map<String, Object> entry) {
    var synced = new ConcurrentHashMap<>(entry);
    synced.put("id", ids.incrementAndGet());
    where.add(synced);
    return synced;
  }

  private Answer change(Map<String, Object> entry, JsonNode change) {
    change
        .properties()
        .forEach(
            field -> {
              if (field.getValue().isString()) {
                entry.put(field.getKey(), field.getValue().asString());
              }
            });
    if (entry.containsKey("conclusion")) {
      entry.put("status", "completed");
    }
    return ok(entry);
  }

  private static Map<String, Object> byBot(String body) {
    var entry = new LinkedHashMap<String, Object>();
    entry.put("user", Map.of("login", BOT, "id", 8, "type", "Bot"));
    entry.put("body", body);
    entry.put("author_association", "NONE");
    entry.put("created_at", now());
    return entry;
  }

  private Answer createComment(Pull pull, JsonNode write) {
    return created(pull.comments, byBot(write.path("body").asString("")));
  }

  private Answer createInline(Pull pull, JsonNode write) {
    var wrapper = byBot("");
    wrapper.put("state", COMMENTED);
    wrapper.put("commit_id", write.path("commit_id").asString(""));
    wrapper.put("submitted_at", now());
    add(pull.reviews, wrapper);
    return created(pull.inline, inline(write, write.path("commit_id").asString("")));
  }

  private static Map<String, Object> inline(JsonNode write, String commit) {
    var comment = byBot(write.path("body").asString(""));
    comment.put("path", write.path("path").asString(""));
    comment.put("line", write.path("line").asInt(1));
    comment.put("original_line", write.path("line").asInt(1));
    comment.put("original_commit_id", commit);
    return comment;
  }

  private Answer createReview(Pull pull, JsonNode write) {
    var review = byBot(write.path("body").asString(""));
    review.put("commit_id", write.path("commit_id").asString(pull.head));
    if (write.path("event").isString()) {
      review.put("state", stateAfter(write));
      review.put("submitted_at", now());
      return created(pull.reviews, review);
    }
    review.put("state", PENDING);
    review.put("node_id", "pending-" + pull.number);
    var pending = add(pull.reviews, review);
    pull.pending.put(pending, new CopyOnWriteArrayList<>());
    return ok(pending);
  }

  private static String stateAfter(JsonNode write) {
    return switch (write.path("event").asString("")) {
      case "APPROVE" -> "APPROVED";
      case "REQUEST_CHANGES" -> "CHANGES_REQUESTED";
      default -> COMMENTED;
    };
  }

  private Answer createCheckRun(JsonNode write) {
    var run = new LinkedHashMap<String, Object>();
    run.put("name", write.path("name").asString(""));
    run.put("head_sha", write.path("head_sha").asString(""));
    run.put("status", "in_progress");
    run.put("details_url", write.path("details_url").asString(""));
    run.put("started_at", now());
    run.put("app", Map.of("id", 12345, "slug", "thrillhousebot"));
    var pull =
        pulls.values().stream()
            .filter(candidate -> candidate.head.equals(run.get("head_sha")))
            .findFirst()
            .orElseThrow();
    return created(pull.checkRuns, run);
  }

  private static String now() {
    return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
  }

  /** Adds a thread to a pending review. A listing is empty, which hides and resolves nothing. */
  private Answer graphQl(JsonNode request) {
    var variables = request.path("variables");
    if (request.path("query").asString("").contains("addPullRequestReviewThread")) {
      var reviewId = variables.path("reviewId").asString("");
      var pull = pulls.get(Integer.parseInt(reviewId.substring(reviewId.indexOf('-') + 1)));
      pull.pending.values().iterator().next().add(numbered(inline(variables, pull.head)));
      return json(200, "{\"data\":{\"addPullRequestReviewThread\":{\"thread\":{\"id\":\"T\"}}}}");
    }
    var none =
        Map.of(
            "nodes", List.of(), "pageInfo", Map.of("hasNextPage", false, "hasPreviousPage", false));
    return ok(
        Map.of(
            "data",
            Map.of(
                "repository",
                Map.of(
                    "pullRequest",
                    Map.of("reviewThreads", none, "comments", none, "reviews", none)))));
  }

  private Map<String, Object> numbered(Map<String, Object> entry) {
    return add(new ArrayList<>(), entry);
  }

  private static Map<String, Object> file() {
    return added(FILE, SOURCE);
  }

  /** A file of {@code text} as GitHub lists it for a pull request that adds it. */
  private static Map<String, Object> added(String path, String text) {
    var added = text.lines().map("+"::concat).collect(Collectors.joining("\n"));
    var lines = text.lines().count();
    return Map.of(
        "sha",
        "f".repeat(40),
        "filename",
        path,
        "status",
        "added",
        "additions",
        lines,
        "deletions",
        0,
        "changes",
        lines,
        "patch",
        "@@ -0,0 +1," + lines + " @@\n" + added);
  }

  @Override
  public void close() {
    stub.close();
  }
}
