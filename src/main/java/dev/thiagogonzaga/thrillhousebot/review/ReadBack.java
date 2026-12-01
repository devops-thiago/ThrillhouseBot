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

/**
 * The form a text has once it is read back from GitHub.
 *
 * <p>Every comment, review body and description is cut where it comes in: a run of combining marks
 * longer than {@link CombiningMarks#MAX_RUN} loses its tail ({@link CombiningMarks#bounded}). A
 * value the bot holds is not always cut: a file's path is kept as written, since it names the file
 * to GitHub. So a text the bot posted with a path in it, or a comment in which a person copied that
 * path, no longer holds the path as the bot holds it.
 *
 * <p>Whatever is looked for in a text read back goes through {@link #of} first, as the last step
 * after any rendering of it, so that both sides have one form. A reader that needs the text as
 * GitHub holds it instead, to edit the bot's own comment in place, takes {@code
 * GitHubCommentClient.IssueComment.rawBody}.
 */
final class ReadBack {

  private ReadBack() {}

  /** {@code written} as a text read back from GitHub holds it; {@code null} stays {@code null}. */
  static String of(String written) {
    return CombiningMarks.bounded(written);
  }
}
