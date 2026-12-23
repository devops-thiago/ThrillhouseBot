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
package dev.thiagogonzaga.thrillhousebot.webhook;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.review.BrandChrome;
import dev.thiagogonzaga.thrillhousebot.review.OutdatedOutputHider;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Pins the command notices to what {@link OutdatedOutputHider} recognizes (#1441). */
class OutdatedNoticeTest {

  /**
   * Under a shipped login, a custom one and one whose name the notices escape, each notice is
   * recognized and the help text is not.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"thrillhousebot[bot]", "acme-reviewer[bot]", "acme<x[bot]", "_acme_[bot]"})
  void recognizesTheCommandNoticesButNotTheHelpText(String login) {
    var identity = BotIdentity.of(login);
    var name = BrandChrome.proseName(identity);
    for (var notice :
        List.of(
            CommentCommandService.pausedNotice(name),
            CommentCommandService.CLOSED_NOTICE,
            CommentCommandService.summaryAlreadyPresent(name),
            CommentCommandService.RESOLVE_NOT_PERMITTED_NOTICE,
            CommentCommandService.RESOLVE_LISTING_FAILED_NOTICE)) {
      assertTrue(OutdatedOutputHider.isNotice(notice, identity), notice);
    }
    assertFalse(
        OutdatedOutputHider.isNotice(
            CommentCommandService.helpText(BrandChrome.DEFAULT, identity), identity));
    assertFalse(
        OutdatedOutputHider.isNotice(
            CommentCommandService.helpText(BrandChrome.PLAIN, identity), identity));
  }
}
