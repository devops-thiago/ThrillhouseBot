package dev.thiagogonzaga.thrillhousebot.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.kohsuke.github.connector.GitHubConnectorRequest;

/**
 * Covers {@link ConditionalReadCache} (#68): what a key is made of, which answers are kept, how big
 * the cache may grow, and which headers a replayed answer carries.
 */
class ConditionalReadCacheTest {

  private static final URI TARGET = URI.create("https://api.github.com/repos/o/r/pulls/7");
  private static final String JSON = "application/vnd.github+json";

  private static ConditionalReadCache.Key key(String credential) {
    return new ConditionalReadCache.Key(credential, JSON, TARGET.toString());
  }

  private static ConditionalReadCache.Answer answer(String etag, byte[] body) {
    return new ConditionalReadCache.Answer(etag, Map.of("Link", List.of("<x>")), body);
  }

  private static GitHubConnectorRequest request(String method, String credential) {
    var request = mock(GitHubConnectorRequest.class);
    when(request.method()).thenReturn(method);
    when(request.header("Authorization")).thenReturn(credential);
    when(request.header("Accept")).thenReturn(JSON);
    return request;
  }

  private static HttpResponse<byte[]> response(int status, byte[] body, String... headers) {
    var response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(status);
    when(response.body()).thenReturn(body);
    var map = new HashMap<String, List<String>>();
    for (var i = 0; i < headers.length; i += 2) {
      map.put(headers[i], List.of(headers[i + 1]));
    }
    when(response.headers()).thenReturn(HttpHeaders.of(map, (a, b) -> true));
    return response;
  }

  @Test
  void aKeptAnswerIsFoundAgainOnlyByTheSameCredentialMediaTypeAndAddress() {
    var cache = new ConditionalReadCache();
    cache.remember(key("Bearer a"), answer("\"v1\"", new byte[] {1}));

    assertEquals("\"v1\"", cache.get(key("Bearer a")).orElseThrow().etag());
    assertFalse(cache.get(key("Bearer b")).isPresent());
    assertFalse(
        cache
            .get(new ConditionalReadCache.Key("Bearer a", "text/plain", TARGET.toString()))
            .isPresent());
    assertFalse(
        cache
            .get(
                new ConditionalReadCache.Key("Bearer a", JSON, TARGET.resolve("/other").toString()))
            .isPresent());
  }

  @Test
  void aBodyOverTheCapIsNotKept() {
    var cache = new ConditionalReadCache();

    cache.remember(
        key("Bearer a"), answer("\"big\"", new byte[ConditionalReadCache.MAX_BODY_BYTES + 1]));

    assertFalse(cache.get(key("Bearer a")).isPresent());
  }

  @Test
  void aBodyAtTheCapIsKept() {
    var cache = new ConditionalReadCache();

    cache.remember(
        key("Bearer a"), answer("\"edge\"", new byte[ConditionalReadCache.MAX_BODY_BYTES]));

    assertTrue(cache.get(key("Bearer a")).isPresent());
  }

  @Test
  void theCacheIsEmptiedOnceItHoldsItsMaximumOfAnswers() {
    var cache = new ConditionalReadCache();
    for (var i = 0; i < ConditionalReadCache.MAX_ENTRIES; i++) {
      cache.remember(key("Bearer " + i), answer("\"" + i + "\"", new byte[1]));
    }
    assertTrue(cache.get(key("Bearer 0")).isPresent());

    cache.remember(key("Bearer new"), answer("\"new\"", new byte[1]));

    assertFalse(cache.get(key("Bearer 0")).isPresent());
    assertTrue(cache.get(key("Bearer new")).isPresent());
  }

  @Test
  void onlyAGetWithACredentialHasAKey() {
    assertEquals(
        Optional.of(key("Bearer a")),
        ConditionalReadCache.keyFor(request("GET", "Bearer a"), TARGET));
    assertFalse(ConditionalReadCache.keyFor(request("POST", "Bearer a"), TARGET).isPresent());
    assertFalse(ConditionalReadCache.keyFor(request("GET", null), TARGET).isPresent());
  }

  @Test
  void aTwoHundredWithAnEtagIsKeptAndAnythingElseIsNot() {
    var kept =
        ConditionalReadCache.answerOf(
            response(200, new byte[] {7}, "ETag", "\"v2\"", "Link", "<next>"));

    assertEquals("\"v2\"", kept.orElseThrow().etag());
    assertEquals(List.of("<next>"), kept.orElseThrow().headers().get("Link"));
    assertFalse(ConditionalReadCache.answerOf(response(200, new byte[0])).isPresent());
    assertFalse(
        ConditionalReadCache.answerOf(response(304, new byte[0], "ETag", "\"v2\"")).isPresent());
  }

  @Test
  void aReplayTakesTheRateLimitFromTheNotModifiedAnswerAndTheRestFromTheKeptOne() {
    var kept =
        new ConditionalReadCache.Answer(
            "\"v1\"",
            Map.of("Link", List.of("<next>"), "X-RateLimit-Remaining", List.of("10")),
            new byte[0]);
    var notModified =
        HttpHeaders.of(
            Map.of("x-ratelimit-remaining", List.of("9"), "ETag", List.of("\"v1\"")),
            (a, b) -> true);

    var replayed = ConditionalReadCache.replayHeaders(kept, notModified);

    assertEquals(List.of("<next>"), replayed.get("link"));
    assertEquals(List.of("9"), replayed.get("X-RateLimit-Remaining"));
    assertEquals(List.of("\"v1\""), replayed.get("ETag"));
  }
}
