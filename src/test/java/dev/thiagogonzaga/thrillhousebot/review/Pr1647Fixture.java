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

import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * The finding #1647 raised about its own description (#1701), as its thread shows it: the text
 * before "Basis", on {@code pom.xml:20} under key {@code fe330283}, rated low with no suggested
 * code. The review that raised it read the description as edited at 14:19:01Z, which dated the
 * release 2026-12-04; the author fixed the description at 16:09:59Z and replied on the thread at
 * 16:16:41Z. The bodies are the pull request's {@code userContentEdits} at those times.
 */
final class Pr1647Fixture {

  private Pr1647Fixture() {}

  static final String PR_TITLE = "chore(release): prepare v0.10.0";

  /** The description the finding was raised on, dated 2026-12-04. */
  static final String STALE = "2026-12-08T14-19-01Z";

  /** The description after the author's fix, dated 2026-12-08. */
  static final String FIXED = "2026-12-08T16-09-59Z";

  static final String TITLE =
      "PR description states a different release date and output timestamp than the diff adds";

  static final String DESCRIPTION =
      "The PR description says the release is \"dated 2026-12-04\" and that"
          + " `project.build.outputTimestamp` goes \"from `2026-11-26T16:00:11Z` to"
          + " `2026-12-04T21:11:59Z`\". The diff itself adds a different value: pom.xml line 20"
          + " reads `<project.build.outputTimestamp>2026-12-08T16:09:40Z"
          + "</project.build.outputTimestamp>`, and the CHANGELOG heading the same PR adds reads"
          + " `## [0.10.0] - 2026-12-08` (CHANGELOG.md line 7). The changed files are internally"
          + " consistent on 2026-12-08 (CHANGELOG date and reproducible-build timestamp agree), so"
          + " the contradiction is confined to the release notes in the PR description: anyone"
          + " following the description's stated date or its quoted timestamp value gets a date"
          + " four days earlier and a value that exists nowhere in the diff. Confirm which is"
          + " intended — if 2026-12-08 is the real release date, the description's date and"
          + " timestamp sentence are stale; if 2026-12-04 was planned, the CHANGELOG heading and"
          + " the pom timestamp need updating before the tag is cut.";

  /** The line the finding sits on, which the pipeline writes into a missing anchor. */
  static final String LINE_20 =
      "        <project.build.outputTimestamp>2026-12-08T16:09:40Z</project.build.outputTimestamp>";

  static final ReviewResponse.Finding FINDING =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("high")
          .file("pom.xml")
          .line(20)
          .title(TITLE)
          .description(DESCRIPTION)
          .suggestionOld(LINE_20)
          .build();

  /** The key the finding's thread marker carries. */
  static final String KEY = "fe330283";

  /** The maintainer's reply on the finding's thread. */
  static final String REPLY =
      "Fixed in the description: it now says the release is dated 2026-12-08, and that"
          + " `project.build.outputTimestamp` goes from `2026-11-26T16:00:11Z` to"
          + " `2026-12-08T16:09:40Z`, matching `pom.xml` line 20 and the CHANGELOG heading. This"
          + " review read the description just before that edit.";

  /** The hunk of {@code pom.xml} that holds line 20. */
  static final String POM_PATCH =
      "@@ -17,4 +17,4 @@\n"
          + "         <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>\n"
          + "         <project.reporting.outputEncoding>UTF-8</project.reporting.outputEncoding>\n"
          + "         <!-- Fixed archive entry timestamps so the JVM build is reproducible -->\n"
          + "-        <project.build.outputTimestamp>2026-11-26T16:00:11Z"
          + "</project.build.outputTimestamp>\n"
          + "+"
          + LINE_20;

  /** The pull request's body as of {@code edit}, {@link #STALE} or {@link #FIXED}. */
  static String body(String edit) {
    try {
      return Files.readString(Path.of("src/test/resources/followup/pr1647/body-" + edit + ".md"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The PR text a review call is given, unfenced, with the body as of {@code edit}. */
  static String prText(String edit) {
    return PromptSections.prContext(PR_TITLE, body(edit));
  }

  /**
   * The diff of the review after the raising round: {@code pom.xml} and {@code CHANGELOG.md}, which
   * the finding names, changed in the pull request, each {@code change} since that round.
   */
  static DiffLineResolver diff(FileChange change) {
    return new DiffLineResolver(
        Map.of("pom.xml", POM_PATCH),
        List.of("pom.xml", "CHANGELOG.md"),
        DiffLineResolver.HeadFiles.NONE,
        (round, path) -> change);
  }
}
