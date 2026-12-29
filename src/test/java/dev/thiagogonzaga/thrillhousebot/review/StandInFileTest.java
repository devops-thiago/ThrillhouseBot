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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** #1631: what the stand-in screen judges of one file, and when it stops. */
class StandInFileTest {

  @Test
  void pastTheBudgetALineIsNeitherParsedNorJudged() {
    var text = "ENV API_TOKEN=${API_TOKEN} NOTE=" + "a".repeat(900);
    int count = StandInFile.JUDGED_CHARACTERS / text.length() + 2;
    var lines = new TreeMap<Integer, String>();
    for (int line = 1; line <= count; line++) {
      lines.put(line, text);
    }
    lines.put(count + 1, "ENV A=1");
    var file = new StandInFile("Dockerfile", lines, true, Optional::empty);
    var view = file.diff();

    assertTrue(view.standsIn(1, 3.5));
    int parsed = 1;
    while (view.parse(parsed + 1)) {
      parsed++;
    }

    assertTrue(parsed < count, parsed + " lines parsed of " + count);
    assertTrue(file.budgetSpent());
    // Spent once, the budget affords nothing after, a short line neither.
    assertFalse(view.parse(count + 1));
    // A line not parsed is not judged, nor is one parsed but not judged yet: neither stands in.
    assertFalse(view.standsIn(count, 3.5));
    assertFalse(view.standsIn(2, 3.5));
    // A line judged before keeps its answer.
    assertTrue(view.standsIn(1, 3.5));
  }
}
