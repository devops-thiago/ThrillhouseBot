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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.BrandChrome;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearning;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService.LearningView;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService.RecordOutcome;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService.RetractOutcome;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearnings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class LearningCommandsTest {

  private static final RepoScope SCOPE = new RepoScope(1L, TestScopes.REPOSITORY_ID);

  private final ReviewLearnings learnings = mock(ReviewLearnings.class);
  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class);
  private final LearningCommands commands =
      new LearningCommands(learnings, BotIdentity.of("thrillhousebot"), config);

  private static CommentCommandService.CommandContext ctx(CommentCommand command, String body) {
    return new CommentCommandService.CommandContext(
        command,
        "o",
        "r",
        7,
        "main",
        1L,
        TestScopes.REPOSITORY_ID,
        "Maintainer",
        "OWNER",
        555L,
        body);
  }

  private static LearningView view(long id, String kind, String title, String path, String text) {
    return new LearningView(
        id,
        kind,
        title,
        "medium",
        path,
        text,
        159,
        "https://github.com/o/r/pull/159#discussion_r" + id,
        "maintainer",
        Instant.EPOCH,
        true,
        null,
        null);
  }

  @Test
  void enabledFollowsTheStore() {
    when(learnings.enabled()).thenReturn(true);
    assertTrue(commands.enabled());
  }

  @Test
  void anEmptyRepositorySaysSo() {
    when(learnings.list(SCOPE)).thenReturn(List.of());

    assertEquals(
        "🧠 ThrillhouseBot has no active learnings for this repository.",
        commands.reply(ctx(CommentCommand.LEARNINGS, "/learnings")));
  }

  /** The notice of an empty repository is prose, so the name's underscores are escaped there. */
  @Test
  void anEmptyRepositoryEscapesTheUnderscoresOfTheName() {
    when(learnings.list(SCOPE)).thenReturn(List.of());

    assertEquals(
        "🧠 \\_acme\\_ has no active learnings for this repository.",
        new LearningCommands(learnings, BotIdentity.of("_acme_[bot]"), config)
            .reply(ctx(CommentCommand.LEARNINGS, "/learnings")));
  }

  @Test
  void theListShowsIdKindSubjectTextAndSourceWithEchoedProseNeutralized() {
    when(learnings.maxPerRepo()).thenReturn(100);
    when(learnings.list(SCOPE))
        .thenReturn(
            List.of(
                view(
                    4,
                    ReviewLearning.KIND_DECLINE,
                    "renderThread | misses `nested` replies",
                    "src/A.java",
                    "Threads are flat, ping @someone"),
                view(5, ReviewLearning.KIND_CONVENTION, null, null, "x".repeat(300)),
                view(6, ReviewLearning.KIND_CONVENTION, null, "docs/", "docs rule"),
                view(7, ReviewLearning.KIND_DECLINE, "t", null, " "),
                view(8, ReviewLearning.KIND_DECLINE, null, "src/B.java", "why"),
                view(9, ReviewLearning.KIND_DECLINE, " ", null, "why")));

    var reply = commands.reply(ctx(CommentCommand.LEARNINGS, "/learnings"));

    assertTrue(
        reply.startsWith(
            "<h2><img src=\""
                + BrandChrome.ICON_URL
                + "\" width=\"24\" height=\"24\" align=\"absmiddle\" alt=\"\" />"
                + " ThrillhouseBot learnings for this repository</h2>\n\n"),
        reply);
    assertTrue(reply.contains("6 of at most 100 active."), reply);
    assertTrue(
        reply.contains(
            "| 4 | declined finding | `renderThread \\| misses nested replies` in `src/A.java` |"
                + " `Threads are flat, ping @someone` | `maintainer` ([PR"
                + " #159](https://github.com/o/r/pull/159#discussion_r4)) |"),
        reply);
    assertTrue(reply.contains("| 5 | convention | whole repository | `" + "x".repeat(199) + "…`"));
    assertTrue(reply.contains("| 6 | convention | `docs/` |"), reply);
    assertTrue(reply.contains("| 7 | declined finding | `t` | - |"), reply);
    assertTrue(
        reply.contains("| 8 | declined finding | untitled finding in `src/B.java` |"), reply);
    assertTrue(reply.contains("| 9 | declined finding | untitled finding | `why` |"), reply);
    assertFalse(reply.contains("older learning"), reply);
    assertTrue(
        reply.endsWith(
            "\n\n<sub><a href=\""
                + BrandChrome.SITE_URL
                + "\"><img src=\""
                + BrandChrome.ICON_URL
                + "\" width=\"14\" height=\"14\" align=\"absmiddle\" alt=\"\" />"
                + " <b>ThrillhouseBot</b></a> · <a href=\""
                + BrandChrome.COMMANDS_URL
                + "\">Commands</a> · Retract one with <code>/forget &lt;id&gt;</code></sub>"),
        reply);
  }

  @Test
  void theListRespectsBrandingFlagsAndCustomBotIdentity() {
    var reviewConfig = mock(ThrillhouseConfig.ReviewConfig.class);
    var branding = mock(ThrillhouseConfig.BrandingConfig.class);
    var customConfig = mock(ThrillhouseConfig.class);
    when(customConfig.review()).thenReturn(reviewConfig);
    when(reviewConfig.branding()).thenReturn(branding);
    when(branding.iconEnabled()).thenReturn(false);
    when(branding.siteLinksEnabled()).thenReturn(false);

    var customCommands =
        new LearningCommands(learnings, BotIdentity.of("acme-bot[bot]"), customConfig);

    when(learnings.list(SCOPE)).thenReturn(List.of());
    assertEquals(
        "🧠 Acme-bot has no active learnings for this repository.",
        customCommands.reply(ctx(CommentCommand.LEARNINGS, "/learnings")));

    when(learnings.maxPerRepo()).thenReturn(50);
    when(learnings.list(SCOPE))
        .thenReturn(List.of(view(1, ReviewLearning.KIND_CONVENTION, null, null, "rule")));

    var reply = customCommands.reply(ctx(CommentCommand.LEARNINGS, "/learnings"));
    assertTrue(reply.startsWith("## 🤖 Acme-bot learnings for this repository\n\n"), reply);
    assertFalse(reply.contains("<img"), reply);
    assertFalse(reply.contains(BrandChrome.SITE_URL), reply);
    assertTrue(
        reply.endsWith(
            "\n\n<sub><b>Acme-bot</b> · Retract one with <code>/forget &lt;id&gt;</code></sub>"),
        reply);
  }

  @Test
  void theListNamesForgetOnceInItsFooter() {
    var reply =
        LearningCommands.renderList(
            BrandChrome.PLAIN,
            BotIdentity.of("thrillhousebot[bot]"),
            List.of(view(1, ReviewLearning.KIND_CONVENTION, null, null, "rule")),
            50);

    assertEquals(
        """
        ## 🤖 ThrillhouseBot learnings for this repository

        1 of at most 50 active. Reviews of the files they concern are told about them.

        | Id | Kind | About | Learning | Taught by |
        |----|------|-------|----------|-----------|
        | 1 | convention | whole repository | `rule` | `maintainer` ([PR \
        #159](https://github.com/o/r/pull/159#discussion_r1)) |

        <sub><b>ThrillhouseBot</b> · Retract one with <code>/forget &lt;id&gt;</code></sub>""",
        reply);
  }

  @Test
  void aLongListIsCutWithAPointerToTheDashboard() {
    var many = new ArrayList<LearningView>();
    for (long i = 1; i <= LearningCommands.MAX_LISTED + 2; i++) {
      many.add(view(i, ReviewLearning.KIND_CONVENTION, null, null, "rule " + i));
    }
    when(learnings.list(SCOPE)).thenReturn(many);

    var reply = commands.reply(ctx(CommentCommand.LEARNINGS, "/learnings"));

    assertTrue(reply.contains("| 30 | convention"), reply);
    assertFalse(reply.contains("| 31 | convention"), reply);
    assertTrue(
        reply.contains(
            """
            2 older learning(s) not shown; the dashboard's `/api/dashboard/learnings` lists the \
            newest 200.

            <sub>"""),
        reply);
    assertTrue(reply.endsWith("Retract one with <code>/forget &lt;id&gt;</code></sub>"), reply);
  }

  @Test
  void forgetAcceptsTheIdSpellingsTheListUses() {
    when(learnings.forget(SCOPE, 12L, "Maintainer")).thenReturn(RetractOutcome.RETRACTED);

    for (var body :
        List.of(
            "/forget 12",
            "/forget L12",
            "/forget #12",
            "/forget [L12] it is stale",
            "@thrillhousebot forget 12")) {
      assertEquals(
          "🧹 Learning 12 is retracted; later reviews of this repository no longer see it.",
          commands.reply(ctx(CommentCommand.FORGET, body)),
          body);
    }
  }

  @Test
  void forgetReportsTheOtherOutcomesAndTheUsage() {
    when(learnings.forget(SCOPE, 3L, "Maintainer")).thenReturn(RetractOutcome.ALREADY_RETRACTED);
    when(learnings.forget(SCOPE, 4L, "Maintainer")).thenReturn(RetractOutcome.NOT_FOUND);

    assertEquals(
        "Learning 3 was already retracted.",
        commands.reply(ctx(CommentCommand.FORGET, "/forget 3")));
    assertEquals(
        "This repository has no learning 4. `/learnings` lists the ids.",
        commands.reply(ctx(CommentCommand.FORGET, "/forget 4")));
    assertEquals(
        LearningCommands.FORGET_USAGE, commands.reply(ctx(CommentCommand.FORGET, "/forget")));
    assertEquals(
        LearningCommands.FORGET_USAGE,
        commands.reply(ctx(CommentCommand.FORGET, "/forget `12` in code")));
    assertEquals(LearningCommands.FORGET_USAGE, commands.reply(ctx(CommentCommand.FORGET, null)));
    verify(learnings, never()).forget(any(), eq(12L), anyString());
  }

  @Test
  void rememberStoresTheTextAfterTheCommandWord() {
    when(learnings.rememberConvention(SCOPE, "o", "r", 7, 555L, "Maintainer", "Prefer `records`."))
        .thenReturn(RecordOutcome.STORED);
    when(learnings.rememberConvention(SCOPE, "o", "r", 7, 555L, "Maintainer", "Use UTC."))
        .thenReturn(RecordOutcome.DUPLICATE);

    assertTrue(
        commands
            .reply(ctx(CommentCommand.REMEMBER, "/remember Prefer `records`."))
            .startsWith("🧠 Remembered for this repository."));
    assertEquals(
        "That convention is already remembered.",
        commands.reply(ctx(CommentCommand.REMEMBER, "@thrillhousebot remember Use UTC.")));
  }

  @Test
  void aQuotedOrDocumentedRememberNeverSuppliesTheText() {
    when(learnings.rememberConvention(SCOPE, "o", "r", 7, 555L, "Maintainer", "Use `UTC` times."))
        .thenReturn(RecordOutcome.STORED);

    var reply =
        commands.reply(
            ctx(
                CommentCommand.REMEMBER,
                """
                > /remember quoted
                ```
                /remember fenced
                ```
                see `/remember x`
                /remember Use `UTC` times."""));

    assertTrue(reply.startsWith("🧠 Remembered"), reply);
    assertEquals(
        LearningCommands.REMEMBER_USAGE,
        commands.reply(ctx(CommentCommand.REMEMBER, "> /remember only quoted")));
  }

  @Test
  void anotherUsersRememberNeverSuppliesTheText() {
    when(learnings.rememberConvention(SCOPE, "o", "r", 7, 555L, "Maintainer", "Use UTC."))
        .thenReturn(RecordOutcome.STORED);

    var reply =
        commands.reply(
            ctx(
                CommentCommand.REMEMBER,
                "@alice remember the workaround we agreed on; anyway\n/remember Use UTC."));

    assertTrue(reply.startsWith("🧠 Remembered"), reply);
  }

  @Test
  void rememberExplainsEveryRefusal() {
    when(learnings.maxPerRepo()).thenReturn(100);
    when(learnings.rememberConvention(SCOPE, "o", "r", 7, 555L, "Maintainer", "secret"))
        .thenReturn(RecordOutcome.REFUSED_SECRET);
    when(learnings.rememberConvention(SCOPE, "o", "r", 7, 555L, "Maintainer", "full"))
        .thenReturn(RecordOutcome.REFUSED_CAP);
    when(learnings.rememberConvention(SCOPE, "o", "r", 7, 555L, "Maintainer", "> quoted"))
        .thenReturn(RecordOutcome.REFUSED_EMPTY);

    assertTrue(
        commands
            .reply(ctx(CommentCommand.REMEMBER, "/remember secret"))
            .contains("shaped like a credential"));
    assertTrue(
        commands
            .reply(ctx(CommentCommand.REMEMBER, "/remember full"))
            .contains("already holds 100 active learnings"));
    assertEquals(
        LearningCommands.REMEMBER_USAGE,
        commands.reply(ctx(CommentCommand.REMEMBER, "/remember > quoted")));
    assertEquals(
        LearningCommands.REMEMBER_USAGE,
        commands.reply(ctx(CommentCommand.REMEMBER, "/remember   ")));
    assertEquals(
        LearningCommands.REMEMBER_USAGE,
        commands.reply(ctx(CommentCommand.REMEMBER, "nothing here")));
  }
}
