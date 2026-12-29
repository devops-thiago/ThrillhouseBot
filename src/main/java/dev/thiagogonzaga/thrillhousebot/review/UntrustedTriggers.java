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

import java.util.regex.Pattern;

/**
 * Reads a GitHub Actions workflow for the events that run it, with the repository's secrets, on
 * code a pull request brings (#1631): {@code pull_request_target} and {@code workflow_run}. A
 * workflow one of them can start may hand a secret to untrusted code, so the stand-in screen keeps
 * every finding on it.
 */
final class UntrustedTriggers {

  /** An event that runs a workflow with the repository's secrets on code it does not trust. */
  private static final Pattern EVENT =
      Pattern.compile("(?<!\\w)(?:pull_request_target|workflow_run)(?!\\w)");

  private UntrustedTriggers() {}

  /**
   * Whether {@code lines}, a workflow's in order, name such an event on a line that is not a
   * comment alone: in an {@code on:} form or a list, an {@code if:} condition, a script's text, or
   * after a {@code #} that a quoted scalar may hold, so the word counts wherever a comment reader
   * could err. A line led by {@code #} counts too after one that leaves a quote open, which it may
   * continue, and a line holding a backslash inside double quotes counts whatever it spells, since
   * an escape can spell the word. Reading this way can only keep a finding the comments would let
   * go.
   */
  static boolean named(Iterable<String> lines) {
    boolean quoteOpen = false;
    for (var text : lines) {
      boolean commentAlone = !quoteOpen && text.stripLeading().startsWith("#");
      if (!commentAlone && (EVENT.matcher(text).find() || escapes(text))) {
        return true;
      }
      quoteOpen = !commentAlone && (count(text, '"') % 2 == 1 || count(text, '\'') % 2 == 1);
    }
    return false;
  }

  /**
   * Whether {@code text} holds a backslash inside double quotes: an escape that may spell a word.
   */
  private static boolean escapes(String text) {
    boolean quoted = false;
    for (int at = 0; at < text.length(); at++) {
      char c = text.charAt(at);
      if (c == '\\' && quoted) {
        return true;
      }
      quoted ^= c == '"';
    }
    return false;
  }

  private static long count(String text, char mark) {
    return text.chars().filter(c -> c == mark).count();
  }
}
