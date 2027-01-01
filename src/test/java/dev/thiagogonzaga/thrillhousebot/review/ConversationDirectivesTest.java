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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import org.junit.jupiter.api.Test;

class ConversationDirectivesTest {

  private static final BotIdentity BOT = BotIdentity.of("thrillhousebot[bot]");

  /**
   * A {@code declined} directive written with a finding's place and other words than its title
   * names the place and declines nothing.
   */
  @Test
  void aDeclinedDirectiveNamesThePlaceItIsWrittenWithWhateverItSaysOfTheFinding() {
    var declined =
        ConversationDirectives.of(
            "@thrillhousebot declined `src/D.java:20` — not the title\nIntentional.", BOT);

    assertTrue(declined.namesPathAndLine(Locator.of("src/D.java", 20), "Declined one"));
    assertFalse(declined.namesPathAndLine(Locator.of("src/D.java", 21), "Declined one"));
    assertFalse(declined.declines("src/D.java", 20, "Declined one"));
  }
}
