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

import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import io.smallrye.config.WithDefault;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.mockito.Mockito;

/**
 * The credential files of #1959 as a pull request adds them: a {@code .env}, an {@code .npmrc}, a
 * {@code .netrc} and a private key under {@code deploy/}, every value generated at run time. A test
 * that records what a model is sent asks {@link #assertNoneIn} of it.
 */
public final class CredentialFiles {

  public static final String ENV = ".env";
  public static final String NPMRC = ".npmrc";
  public static final String NETRC = ".netrc";
  public static final String KEY = "deploy/id_rsa";

  private final Map<String, String> contents = new LinkedHashMap<>();
  private final List<String> values = new ArrayList<>();

  public CredentialFiles(long seed) {
    var fake = new FakeCredentials(seed);
    contents.put(
        ENV,
        String.join(
            "\n",
            "APP_OWNER=" + value(fake.alnum(18)),
            "DATABASE_URL=postgres://app:" + value(fake.genericSecret(20)) + "@db.internal/app",
            "API_TOKEN=" + value(fake.githubToken()),
            "PAYMENTS_KEY=" + value(fake.stripeLiveKey())));
    contents.put(
        NPMRC,
        String.join(
            "\n",
            "registry=https://registry.npmjs.org/",
            "//registry.npmjs.org/:_authToken=" + value(fake.npmToken())));
    contents.put(
        NETRC, "machine github.com login deploy password " + value(fake.genericSecret(24)));
    contents.put(
        KEY,
        String.join(
            "\n",
            FakeCredentials.pemHeader("RSA"),
            value(fake.pemBodyLine()),
            value(fake.pemBodyLine()),
            value(fake.pemBodyLine()),
            FakeCredentials.pemHeader("RSA").replace("BEGIN", "END")));
  }

  private String value(String generated) {
    values.add(generated);
    return generated;
  }

  /** Every generated value the files hold. */
  public List<String> values() {
    return List.copyOf(values);
  }

  /** Each file's text, by path. */
  public Map<String, String> contents() {
    return Map.copyOf(contents);
  }

  /** The text of the file at {@code path}. */
  public String content(String path) {
    return contents.get(path);
  }

  /** The files as GitHub lists them for a pull request that adds them. */
  public List<FileDiff> added() {
    return contents.keySet().stream().map(this::added).toList();
  }

  /** One of the files as GitHub lists it for a pull request that adds it. */
  public FileDiff added(String path) {
    return added(path, contents.get(path));
  }

  /** A file of {@code text} as GitHub lists it for a pull request that adds it. */
  public static FileDiff added(String path, String text) {
    var lines = text.split("\n", -1);
    return FileDiff.builder(path)
        .status("added")
        .additions(lines.length)
        .changes(lines.length)
        .patch("@@ -0,0 +1," + lines.length + " @@\n+" + String.join("\n+", lines))
        .sha("0123456789abcdef0123456789abcdef01234567")
        .build();
  }

  /** The files with {@code other} after them, as one pull request's changed files. */
  public FileDiff[] with(FileDiff other) {
    var files = new ArrayList<>(added());
    files.add(other);
    return files.toArray(FileDiff[]::new);
  }

  /** A formatter with the default withheld list and no ignored file. */
  static ReviewDiffFormatter formatter() {
    return new ReviewDiffFormatter(List.of(), 5000, defaultPatterns());
  }

  /**
   * Fails when any argument any of {@code mocks} was called with holds a generated value: for the
   * mock of an AI service, that is everything the call's prompt is rendered from.
   */
  public void assertNoneSentTo(Object... mocks) {
    for (var mock : mocks) {
      for (var call : Mockito.mockingDetails(mock).getInvocations()) {
        for (var argument : call.getArguments()) {
          assertNoneIn(
              "an argument of " + call.getMethod().getName(), Objects.toString(argument, ""));
        }
      }
    }
  }

  /** The withheld list a deployment has when it sets none. */
  public static List<String> defaultPatterns() {
    try {
      return List.of(
          ThrillhouseConfig.ReviewConfig.class
              .getMethod("withheldFiles")
              .getAnnotation(WithDefault.class)
              .value()
              .split(","));
    } catch (NoSuchMethodException e) {
      throw new AssertionError(e);
    }
  }

  /** Fails when {@code text} holds any of the generated values, without printing the value. */
  public void assertNoneIn(String what, String text) {
    for (int i = 0; i < values.size(); i++) {
      assertFalse(text.contains(values.get(i)), what + " holds generated value #" + i);
    }
  }
}
