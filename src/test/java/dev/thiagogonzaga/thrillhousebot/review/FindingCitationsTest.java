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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.thiagogonzaga.thrillhousebot.review.FindingCitations.Cited;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Whether a text cites a finding's file, and its line. */
class FindingCitationsTest {

  private static Finding at(String file, int line) {
    return new Finding(RiskLevel.HIGH, file, line, "title", "description", null, null);
  }

  private static final Finding WAITLIST_34 = at("python/toollib/waitlist.py", 34);

  @ParameterizedTest
  @ValueSource(
      strings = {
        "position() returns the index (python/toollib/waitlist.py:34 return idx)",
        "toollib/waitlist.py:34 returns idx",
        "waitlist.py:34.",
        "see waitlist.py line 34",
        "join() in waitlist.py lines 30-36 counts nothing",
        "python/toollib/waitlist.py:34-34",
        "waitlist.py:30 – 40",
        "waitlist.py:12 is fine, waitlist.py:34 is not"
      })
  void aLineOrARangeHoldingTheFindingsLineAfterItsFileCitesTheLine(String text) {
    assertEquals(Cited.LINE, FindingCitations.of(text, WAITLIST_34));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "waitlist.py returns the 0-based index",
        "The check lives in python/toollib/waitlist.py.",
        "join() (python/toollib/waitlist.py:22-27) counts none",
        "waitlist.py:35",
        "waitlist.py line 3",
        "waitlist.py: 34 entries are read"
      })
  void theFileWithNoLineOrWithOtherLinesCitesTheFileOnly(String text) {
    assertEquals(Cited.FILE, FindingCitations.of(text, WAITLIST_34));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "position() returns the enumerate index starting at 0",
        "python/vendor/waitlist.py:34 is a stale copy",
        "old_waitlist.py:34",
        "waitlist.pyc:34",
        "waitlist.py/extra:34",
        "the queue is read at line 34",
        "py:34",
        "... - .:34"
      })
  void anotherFileOrNoFileCitesNothing(String text) {
    assertEquals(Cited.NOWHERE, FindingCitations.of(text, WAITLIST_34));
  }

  @Test
  void aFindingWithNoFileOrNoTextIsCitedNowhere() {
    assertEquals(Cited.NOWHERE, FindingCitations.of(null, WAITLIST_34));
    assertEquals(Cited.NOWHERE, FindingCitations.of("waitlist.py:34", at(null, 34)));
    assertEquals(Cited.NOWHERE, FindingCitations.of("waitlist.py:34", at(" ", 34)));
  }

  @Test
  void aFileWithoutAFolderOrAnExtensionIsCitedByItsName() {
    assertEquals(Cited.LINE, FindingCitations.of("Dockerfile:10 runs it", at("Dockerfile", 10)));
    assertEquals(Cited.FILE, FindingCitations.of("the Dockerfile runs it", at("go/Dockerfile", 2)));
  }

  /** A long run of name characters, of slashes or of digits is read once. */
  @Test
  void aLongCraftedTextIsReadOnce() {
    for (var text :
        new String[] {
          "a/".repeat(200_000),
          "a.".repeat(200_000) + ":",
          "waitlist.py:" + "9".repeat(400_000),
          "x ".repeat(200_000) + "waitlist.py:34",
          "waitlist.py line ".repeat(50_000)
        }) {
      assertTimeoutPreemptively(
          Duration.ofSeconds(5), () -> FindingCitations.of(text, WAITLIST_34));
    }
  }
}
