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
package dev.thiagogonzaga.thrillhousebot.github;

import static dev.thiagogonzaga.thrillhousebot.github.GitHubStub.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub.Answer;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1849: a multi-page listing that fails part way goes on from the page that failed. Each request
 * is counted by the page it asks for, against a loopback GitHub. The waits are recorded, except in
 * the one test that serves one.
 */
class GitHubListingResumeTest {

  private static final String DEAD = "Bearer expired-token";
  private static final String FRESH = "Bearer minted-token";
  private static final String SECOND = "Bearer second-minted-token";
  private static final String REPOSITORY_PATH = "/api/v3/repos/o/r";
  private static final int LABEL_CAP = 10;
  private static final Pattern PAGE = Pattern.compile("[?&]page=(\\d+)");

  /** The two listings that are repeated, each with what tells it apart from the other. */
  private enum Listing {
    REPOSITORIES("/api/v3/installation/repositories", "{\"total_count\":9,\"repositories\":[%s]}") {
      @Override
      List<String> read(GitHubTokenReads reads) {
        return reads.installationRepositories(DEAD).stream()
            .map(GitHubTokenReads.InstallationRepository::fullName)
            .toList();
      }
    },
    LABELS(REPOSITORY_PATH + "/labels", "[%s]") {
      @Override
      List<String> read(GitHubTokenReads reads) {
        return labels(reads, LABEL_CAP);
      }
    };

    private final String path;
    private final String body;

    Listing(String path, String body) {
      this.path = path;
      this.body = body;
    }

    abstract List<String> read(GitHubTokenReads reads);

    private String page(List<String> names) {
      return body.formatted(
          names.stream()
              .map("{\"id\":1,\"name\":\"%1$s\",\"full_name\":\"%1$s\"}"::formatted)
              .collect(Collectors.joining(",")));
    }
  }

  private final Map<Integer, Queue<Answer>> failures = new ConcurrentHashMap<>();
  private final AtomicInteger minted = new AtomicInteger();
  private final List<Duration> slept = new CopyOnWriteArrayList<>();
  private final GitHubTokenRefresh refresh =
      new GitHubTokenRefresh(slept::add, Instant::now, _ -> 0L);
  private ThrillhouseConfig config;
  private GitHubStub stub;
  private GitHubTokenReads reads;

  @BeforeEach
  void start() {
    stub = GitHubStub.start();
    config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.github().apiUrl()).thenReturn(stub.url() + "/api/v3");
    when(config.httpRequestTimeout()).thenReturn(Duration.ofSeconds(10));
    reads =
        new GitHubTokenReads(
            HttpClient.newHttpClient(),
            config,
            refresh,
            new GitHubIdempotentRetry(slept::add, refresh, Instant::now, _ -> 0L));
    refresh.bind(_ -> Optional.of(minted.incrementAndGet() == 1 ? FRESH : SECOND));
    stub.on(
        "GET " + REPOSITORY_PATH,
        json(200, "{\"id\":1,\"name\":\"r\",\"full_name\":\"o/r\",\"owner\":{\"login\":\"o\"}}"));
  }

  @AfterEach
  void stop() {
    stub.close();
  }

  private static List<String> labels(GitHubTokenReads reads, int maxPages) {
    return reads.repositoryLabels(DEAD, "o", "r", maxPages).stream()
        .map(GitHubLabelClient.Label::name)
        .toList();
  }

  private static Answer throttled() {
    return json(
        403, "{\"message\":\"You have exceeded a secondary rate limit.\"}", "Retry-After", "1");
  }

  private static Answer rejected() {
    return json(401, "{\"message\":\"Bad credentials\"}");
  }

  /** The first {@code answers.length} requests for {@code page} are answered with these. */
  private void failing(int page, Answer... answers) {
    failures.put(page, new ArrayDeque<>(List.of(answers)));
  }

  /** Each page links to the next, up to the last; the second one is short. */
  private void serving(Listing listing, int lastPage) {
    stub.on(
        "GET " + listing.path,
        exchange -> {
          var page = page(exchange.getRequestURI().toString());
          var failure = failures.getOrDefault(page, new ArrayDeque<>()).poll();
          if (failure == null) {
            answer(listing, page, lastPage, exchange);
          } else {
            failure.to(exchange);
          }
        });
  }

  private void answer(Listing listing, int page, int lastPage, HttpExchange exchange)
      throws IOException {
    var next = "<" + stub.url() + listing.path + "?per_page=100&page=" + (page + 1) + ">";
    var headers =
        page < lastPage ? new String[] {"Link", next + "; rel=\"next\""} : new String[] {};
    json(200, listing.page(itemsOf(page).toList()), headers).to(exchange);
  }

  private static Stream<String> itemsOf(int page) {
    return page == 2 ? Stream.of("o/p2-a") : Stream.of("o/p" + page + "-a", "o/p" + page + "-b");
  }

  private static List<String> everyItemUpTo(int lastPage) {
    return IntStream.rangeClosed(1, lastPage)
        .boxed()
        .flatMap(GitHubListingResumeTest::itemsOf)
        .toList();
  }

  private static int page(String uri) {
    var matcher = PAGE.matcher(uri);
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : 1;
  }

  private Stream<GitHubStub.Received> requests(Listing listing) {
    return stub.received().stream().filter(r -> r.uri().startsWith(listing.path + "?"));
  }

  private List<Integer> pagesAsked(Listing listing) {
    return requests(listing).map(r -> page(r.uri())).toList();
  }

  private List<String> credentialsSent(Listing listing) {
    return requests(listing).map(GitHubStub.Received::authorization).toList();
  }

  @ParameterizedTest
  @EnumSource
  void onlyTheThrottledPageIsAskedForAgain(Listing listing) {
    serving(listing, 4);
    failing(3, throttled(), throttled());

    assertEquals(everyItemUpTo(4), listing.read(reads));

    assertEquals(List.of(1, 2, 3, 3, 3, 4), pagesAsked(listing));
    assertEquals(List.of(Duration.ofSeconds(1), Duration.ofSeconds(1)), slept);
  }

  /** Four attempts are three repeats for the listing, wherever its throttles fall. */
  @ParameterizedTest
  @EnumSource
  void theRepeatsAreCountedOverTheWholeListing(Listing listing) {
    serving(listing, 4);
    failing(1, throttled());
    failing(2, throttled());
    failing(3, throttled());
    failing(4, throttled());

    var failure = assertThrows(WebApplicationException.class, () -> listing.read(reads));

    assertEquals(403, failure.getResponse().getStatus());
    assertEquals(List.of(1, 1, 2, 2, 3, 3, 4), pagesAsked(listing));
  }

  @ParameterizedTest
  @EnumSource
  void thePagesAfterARejectedCredentialAreReadWithTheFreshOne(Listing listing) {
    serving(listing, 3);
    failing(2, rejected());

    assertEquals(everyItemUpTo(3), listing.read(reads));

    assertEquals(List.of(1, 2, 2, 3), pagesAsked(listing));
    assertEquals(List.of(DEAD, DEAD, FRESH, FRESH), credentialsSent(listing));
    assertEquals(1, minted.get());
  }

  @ParameterizedTest
  @EnumSource
  void aSecondRejectedCredentialEndsTheListing(Listing listing) {
    serving(listing, 4);
    failing(2, rejected());
    failing(3, rejected());

    var failure = assertThrows(WebApplicationException.class, () -> listing.read(reads));

    assertEquals(401, failure.getResponse().getStatus());
    assertEquals(List.of(1, 2, 2, 3), pagesAsked(listing));
    assertEquals(1, minted.get());
  }

  /** The first wait spends the review's budget, so the next throttle is not waited out. */
  @ParameterizedTest
  @EnumSource
  void theWaitsOfEveryPageAreChargedToTheReview(Listing listing) {
    serving(listing, 4);
    failing(2, throttled());
    failing(3, throttled());

    var budget = Duration.ofSeconds(1);
    assertThrows(
        WebApplicationException.class,
        () -> GitHubWriteBudget.within("o/r#1", budget, () -> listing.read(reads)));

    assertEquals(List.of(1, 2, 2, 3), pagesAsked(listing));
  }

  @Test
  void aLabelPageAGatewayFailsIsTheOnlyOneAskedForAgain() {
    serving(Listing.LABELS, 3);
    failing(2, json(502, "", "Retry-After", "0"));

    assertEquals(everyItemUpTo(3), Listing.LABELS.read(reads));

    assertEquals(List.of(1, 2, 2, 3), pagesAsked(Listing.LABELS));
  }

  @Test
  void aRepeatedPageCountsOnceTowardsTheLabelCap() {
    serving(Listing.LABELS, 5);
    failing(2, throttled());

    assertEquals(everyItemUpTo(3), labels(reads, 3));

    assertEquals(List.of(1, 2, 2, 3), pagesAsked(Listing.LABELS));
  }

  @Test
  void aRepeatedPageCountsOnceTowardsTheRepositoryCap() {
    var cap = GitHubTokenReads.MAX_REPOSITORY_PAGES;
    serving(Listing.REPOSITORIES, cap + 5);
    failing(cap + 1, throttled());

    var failure = assertThrows(IllegalStateException.class, () -> Listing.REPOSITORIES.read(reads));

    assertEquals("GitHub listing exceeded 100 pages", failure.getMessage());
    assertEquals(cap + 2, pagesAsked(Listing.REPOSITORIES).size());
  }

  /** What the label listing did to its client is seen by the next read with the same header. */
  @Test
  void aReadAfterAHealedLabelListingStillWorksWithTheCallersHeader() {
    serving(Listing.LABELS, 2);
    failing(2, rejected());
    Listing.LABELS.read(reads);

    assertEquals(everyItemUpTo(2), Listing.LABELS.read(reads));

    assertEquals(List.of(1, 2, 2, 1, 2), pagesAsked(Listing.LABELS));
    assertEquals(1, minted.get());
  }

  @Test
  void aThrottleIsWaitedOutByTheRetryProductionUses() {
    serving(Listing.LABELS, 3);
    failing(2, throttled());
    var production = new GitHubTokenReads(HttpClient.newHttpClient(), config);
    var started = System.nanoTime();

    assertEquals(everyItemUpTo(3), Listing.LABELS.read(production));

    assertTrue(System.nanoTime() - started >= Duration.ofMillis(900).toNanos());
    assertEquals(List.of(1, 2, 2, 3), pagesAsked(Listing.LABELS));
    assertEquals(List.of(), slept);
  }

  /**
   * A server error starts the credential handling over with the caller's header. The listing goes
   * on with the replacement it already has, and that one can be replaced in its turn.
   */
  @Test
  void aServerErrorAfterASwapDoesNotPutTheRejectedCredentialBack() {
    serving(Listing.LABELS, 3);
    failing(2, rejected());
    failing(3, json(502, ""), rejected());

    assertEquals(everyItemUpTo(3), Listing.LABELS.read(reads));

    assertEquals(List.of(1, 2, 2, 3, 3, 3), pagesAsked(Listing.LABELS));
    assertEquals(List.of(DEAD, DEAD, FRESH, FRESH, FRESH, SECOND), credentialsSent(Listing.LABELS));
  }

  /**
   * Two listings of one repository share its client. The other one fails on page 2 while it still
   * holds the caller's header; this one swaps the credential; then the other one repeats its page,
   * before this one asks for page 3. Throttled, the other one has no replacement to give; rejected,
   * it has one minted for the header this one has already replaced. Either way page 3 goes out with
   * the credential that works. Requests are numbered as they arrive, and an answer is held until
   * the request that has to come first is there, so the order never depends on timing.
   */
  @ParameterizedTest
  @ValueSource(ints = {403, 401})
  void anotherListingsRepeatLeavesTheCredentialThisOneSwappedIn(int othersFailure)
      throws InterruptedException {
    var heldUntil = Map.of(2, 5, 5, 6, 6, 7);
    var arrivals = new AtomicInteger();
    var arrived = Stream.generate(() -> new CountDownLatch(1)).limit(20).toList();
    stub.on(
        "GET " + Listing.LABELS.path,
        exchange -> {
          var number = arrivals.incrementAndGet();
          arrived.get(number).countDown();
          if (heldUntil.containsKey(number)) {
            await(arrived.get(heldUntil.get(number)));
          }
          var usable =
              number < 4 || FRESH.equals(exchange.getRequestHeaders().getFirst("Authorization"));
          if (number == 2 && othersFailure == 403) {
            throttled().to(exchange);
          } else if (number == 2 || !usable) {
            rejected().to(exchange);
          } else {
            answer(Listing.LABELS, page(exchange.getRequestURI().toString()), 3, exchange);
          }
        });

    var other = CompletableFuture.supplyAsync(() -> Listing.LABELS.read(reads));
    assertTrue(arrived.get(2).await(10, TimeUnit.SECONDS));

    assertEquals(everyItemUpTo(3), Listing.LABELS.read(reads));
    assertEquals(everyItemUpTo(3), other.join());

    assertEquals(
        List.of(DEAD, DEAD, DEAD, DEAD, FRESH, FRESH, FRESH, FRESH),
        credentialsSent(Listing.LABELS));
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
