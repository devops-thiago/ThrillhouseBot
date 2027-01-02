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

import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.kohsuke.github.connector.GitHubConnectorRequest;

/**
 * The 200 answers to GitHub GET requests that carried an {@code ETag}, kept so that a repeat read
 * can send {@code If-None-Match} and, on {@code 304 Not Modified}, reuse the body it already holds
 * (#68). GitHub does not count a 304 against the rate limit, so a read whose answer did not change
 * costs none of the budget.
 *
 * <p>An answer is keyed by the credential that read it as well as by the media type and the
 * address, so one installation's answer is never replayed to another's request. GitHub authorizes a
 * request before it answers 304, so a revoked or narrowed token is refused rather than served from
 * here. A body over {@value #MAX_BODY_BYTES} bytes is not kept, and the cache is emptied once it
 * holds {@value #MAX_ENTRIES} answers, the same bound {@link GitHubTokenReads} puts on its
 * repository cache.
 */
final class ConditionalReadCache {

  static final int MAX_ENTRIES = 128;

  static final int MAX_BODY_BYTES = 256 * 1024;

  /** Who asked for what: the credential, the media type and the address. */
  record Key(String credential, String accept, String url) {}

  /** A kept 200 answer, with the validator GitHub gave it and the headers it came with. */
  record Answer(String etag, Map<String, List<String>> headers, byte[] body) {

    Answer {
      body = body.clone();
    }

    @Override
    public byte[] body() {
      return body.clone();
    }
  }

  private final Map<Key, Answer> answers = new ConcurrentHashMap<>();

  Optional<Answer> get(Key key) {
    return Optional.ofNullable(answers.get(key));
  }

  void remember(Key key, Answer answer) {
    if (answer.body().length > MAX_BODY_BYTES) {
      return;
    }
    if (answers.size() >= MAX_ENTRIES) {
      answers.clear();
    }
    answers.put(key, answer);
  }

  /**
   * The key of a conditional GET, or empty for any other method or a request with no credential.
   */
  static Optional<Key> keyFor(GitHubConnectorRequest request, URI target) {
    var credential = request.header("Authorization");
    if (!"GET".equals(request.method()) || credential == null) {
      return Optional.empty();
    }
    return Optional.of(new Key(credential, request.header("Accept"), target.toString()));
  }

  /** The answer to keep: a 200 that carries an {@code ETag}, or empty for anything else. */
  static Optional<Answer> answerOf(HttpResponse<byte[]> response) {
    if (response.statusCode() != 200) {
      return Optional.empty();
    }
    return response
        .headers()
        .firstValue("ETag")
        .map(etag -> new Answer(etag, response.headers().map(), response.body()));
  }

  /**
   * The headers of a replayed answer: the kept ones, with the 304's own replacing any they share.
   * That keeps the rate-limit headers current, since a replay would otherwise report the budget
   * left when the body was first read.
   */
  static Map<String, List<String>> replayHeaders(Answer kept, HttpHeaders notModified) {
    var merged = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
    merged.putAll(kept.headers());
    merged.putAll(notModified.map());
    return merged;
  }
}
