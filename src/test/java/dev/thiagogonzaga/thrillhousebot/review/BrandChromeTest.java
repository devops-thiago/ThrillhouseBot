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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class BrandChromeTest {

  @Test
  void fromConfigFallsBackToDefaultWhenNullOrPartial() {
    assertEquals(BrandChrome.DEFAULT, BrandChrome.from((ThrillhouseConfig.BrandingConfig) null));
    assertEquals(BrandChrome.DEFAULT, BrandChrome.from((ThrillhouseConfig) null));

    var rootWithoutReview = mock(ThrillhouseConfig.class);
    assertEquals(BrandChrome.DEFAULT, BrandChrome.from(rootWithoutReview));

    var rootWithoutBranding = mock(ThrillhouseConfig.class);
    var reviewWithoutBranding = mock(ThrillhouseConfig.ReviewConfig.class);
    when(rootWithoutBranding.review()).thenReturn(reviewWithoutBranding);
    assertEquals(BrandChrome.DEFAULT, BrandChrome.from(rootWithoutBranding));
  }

  @Test
  void fromConfigReadsBothFlags() {
    var root = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var branding = mock(ThrillhouseConfig.BrandingConfig.class);
    when(root.review()).thenReturn(review);
    when(review.branding()).thenReturn(branding);
    when(branding.iconEnabled()).thenReturn(false);
    when(branding.siteLinksEnabled()).thenReturn(true);

    var chrome = BrandChrome.from(root);
    assertFalse(chrome.iconEnabled());
    assertTrue(chrome.siteLinksEnabled());
  }

  @Test
  void headingRendersMascotHtmlWhenIconEnabled() {
    assertEquals(
        "<h1><img src=\""
            + BrandChrome.ICON_URL
            + "\" width=\"24\" height=\"24\" align=\"absmiddle\" alt=\"\" /> Title</h1>",
        BrandChrome.DEFAULT.heading(1, "Title"));
    assertEquals(
        "<h2><img src=\""
            + BrandChrome.ICON_URL
            + "\" width=\"24\" height=\"24\" align=\"absmiddle\" alt=\"\" /> ThrillhouseBot PR Summary</h2>",
        BrandChrome.DEFAULT.heading(2, "ThrillhouseBot PR Summary"));
    assertEquals(
        "<h3><img src=\""
            + BrandChrome.ICON_URL
            + "\" width=\"20\" height=\"20\" align=\"absmiddle\" alt=\"\" /> Sub</h3>",
        BrandChrome.DEFAULT.heading(3, "Sub"));
    assertEquals(
        "<h6><img src=\""
            + BrandChrome.ICON_URL
            + "\" width=\"20\" height=\"20\" align=\"absmiddle\" alt=\"\" /></h6>",
        BrandChrome.DEFAULT.heading(6, "   "));
  }

  @Test
  void headingFallsBackToMarkdownEmojiWhenIconDisabled() {
    assertEquals(
        "## 🤖 ThrillhouseBot PR Summary",
        BrandChrome.PLAIN.heading(2, "ThrillhouseBot PR Summary"));
    assertEquals("### 🤖", BrandChrome.PLAIN.heading(3, null));
  }

  @Test
  void headingSanitizesUntrustedTitleAndValidatesLevel() {
    var rendered = BrandChrome.DEFAULT.heading(2, "Bad <script>\nline");
    assertTrue(rendered.contains("&lt;script> line"));
    assertFalse(rendered.contains("\n"));

    assertThrows(IllegalArgumentException.class, () -> BrandChrome.DEFAULT.heading(0, "x"));
    assertThrows(IllegalArgumentException.class, () -> BrandChrome.DEFAULT.heading(7, "x"));
  }

  @Test
  void summaryHeadingUsesBotIdentityOrFallback() {
    assertEquals(
        "## 🤖 ThrillhouseBot PR Summary",
        BrandChrome.PLAIN.summaryHeading(BotIdentity.of("thrillhousebot[bot]")));
    assertEquals(
        "## 🤖 ThrillhouseBot PR Summary",
        BrandChrome.PLAIN.summaryHeading(BotIdentity.of("thrillhouse-bot[bot]")));
    assertEquals(
        "## 🤖 Acme-bot PR Summary",
        BrandChrome.PLAIN.summaryHeading(BotIdentity.of("acme-bot[bot]")));
    assertEquals(
        "## 🤖 ThrillhouseBot PR Summary", BrandChrome.PLAIN.summaryHeading((BotIdentity) null));
    assertEquals("## 🤖 ThrillhouseBot PR Summary", BrandChrome.PLAIN.summaryHeading("  "));
    assertEquals(
        "## 🤖 ThrillhouseBot PR Summary", BrandChrome.PLAIN.summaryHeading((String) null));
  }

  @Test
  void botHeadingAndDisplayNameHandleDefaultCustomAndBlankSuffixes() {
    assertEquals("ThrillhouseBot", BrandChrome.displayName(null));
    assertEquals("ThrillhouseBot", BrandChrome.displayName(BotIdentity.of("thrillhousebot[bot]")));
    assertEquals("ThrillhouseBot", BrandChrome.displayName(BotIdentity.of("thrillhouse-bot[bot]")));
    assertEquals("Acme-bot", BrandChrome.displayName(BotIdentity.of("acme-bot[bot]")));

    assertEquals(
        "<h2><img src=\""
            + BrandChrome.ICON_URL
            + "\" width=\"24\" height=\"24\" align=\"absmiddle\" alt=\"\" /> Acme-bot commands</h2>",
        BrandChrome.DEFAULT.botHeading(2, BotIdentity.of("acme-bot[bot]"), "  commands  "));
    assertEquals(
        "## 🤖 ThrillhouseBot",
        BrandChrome.PLAIN.botHeading(2, BotIdentity.of("thrillhousebot[bot]"), null));
    assertEquals(
        "## 🤖 ThrillhouseBot",
        BrandChrome.PLAIN.botHeading(2, BotIdentity.of("thrillhousebot[bot]"), "   "));
  }

  @Test
  void alertCardPrefixesEveryLineAndSupportsAllKinds() {
    assertEquals("> [!TIP]", BrandChrome.alertCard(BrandChrome.AlertKind.TIP, null));
    assertEquals("> [!NOTE]", BrandChrome.alertCard(BrandChrome.AlertKind.NOTE, List.of()));
    assertEquals(
        "> [!IMPORTANT]\n> First line\n>\n> Second line\n> Third\n> Fourth",
        BrandChrome.alertCard(
            BrandChrome.AlertKind.IMPORTANT,
            Arrays.asList("First line", null, "", "Second line\r\nThird\rFourth")));
    assertEquals(
        "> [!WARNING]\n> Partial review",
        BrandChrome.alertCard(BrandChrome.AlertKind.WARNING, List.of("Partial review")));
    assertEquals(
        "> [!CAUTION]\n> Blocking issue",
        BrandChrome.alertCard(BrandChrome.AlertKind.CAUTION, List.of("Blocking issue")));
    assertEquals(
        "> [!TIP]\n> **Approve** · `0 open`\n> Safe &lt;img src=\"x\"> @&#8203;octocat",
        BrandChrome.alertCard(
            BrandChrome.AlertKind.TIP,
            List.of("**Approve** · `0 open`", "Safe <img src=\"x\"> @octocat")));
    var lines = List.of("x");
    assertThrows(NullPointerException.class, () -> BrandChrome.alertCard(null, lines));
  }

  @Test
  void pillAndSeverityPillFormatSafely() {
    assertEquals("", BrandChrome.pill(null));
    assertEquals("", BrandChrome.pill("   "));
    assertEquals("`Tests touched`", BrandChrome.pill("Tests touched"));
    assertEquals("`no backticks`", BrandChrome.pill("no `backticks`"));
    // A name holding a pipe is a code element, which a table cell does not end at the pipe.
    assertEquals("<code>a&#124;b</code>", BrandChrome.pill("a|b"));

    assertEquals("`🔴 CRITICAL`", BrandChrome.severityPill(RiskLevel.CRITICAL));
    assertEquals("`🟠 HIGH`", BrandChrome.severityPill(RiskLevel.HIGH));
    assertEquals("`🟡 MEDIUM`", BrandChrome.severityPill(RiskLevel.MEDIUM));
    assertEquals("`🔵 LOW`", BrandChrome.severityPill(RiskLevel.LOW));
    assertThrows(NullPointerException.class, () -> BrandChrome.severityPill(null));
  }

  @Test
  void summaryFooterRespectsBrandingFlagsAndExtraSegments() {
    var full =
        BrandChrome.DEFAULT.summaryFooter(
            BotIdentity.of("thrillhousebot[bot]"),
            Arrays.asList(
                "Reply <code>/review</code> to re-run", null, "  ", "<i>Self-hosted</i>"));
    assertEquals(
        "<sub><a href=\""
            + BrandChrome.SITE_URL
            + "\"><img src=\""
            + BrandChrome.ICON_URL
            + "\" width=\"14\" height=\"14\" align=\"absmiddle\" alt=\"\" />"
            + " <b>ThrillhouseBot</b></a> · <a href=\""
            + BrandChrome.COMMANDS_URL
            + "\">Commands</a> · Reply <code>/review</code> to re-run · <i>Self-hosted</i></sub>",
        full);

    var iconOnly =
        new BrandChrome(true, false)
            .summaryFooter("MyBot", List.of("Reply <code>/review</code> to re-run"));
    assertEquals(
        "<sub><img src=\""
            + BrandChrome.ICON_URL
            + "\" width=\"14\" height=\"14\" align=\"absmiddle\" alt=\"\" />"
            + " <b>MyBot</b> · Reply <code>/review</code> to re-run</sub>",
        iconOnly);

    var linksOnly = new BrandChrome(false, true).summaryFooter("ThrillhouseBot", null);
    assertEquals(
        "<sub><a href=\""
            + BrandChrome.SITE_URL
            + "\"><b>ThrillhouseBot</b></a> · <a href=\""
            + BrandChrome.COMMANDS_URL
            + "\">Commands</a></sub>",
        linksOnly);

    var plain = BrandChrome.PLAIN.summaryFooter("Custom <Bot>", List.of());
    assertEquals("<sub><b>Custom &lt;Bot></b></sub>", plain);
  }

  /**
   * A footer and a plain heading are read as markdown, so the name's underscores are escaped there.
   * A heading with the icon is an HTML block, where a backslash would show, so it keeps the name as
   * written. Only the name is escaped, never the rest of the title.
   */
  @Test
  void theFooterAndThePlainHeadingEscapeTheUnderscoresOfTheNameAndTheIconHeadingDoesNot() {
    var underscores = BotIdentity.of("_acme_[bot]");

    assertEquals(
        "<sub><b>\\_acme\\_</b></sub>", BrandChrome.PLAIN.summaryFooter(underscores, List.of()));
    assertTrue(
        BrandChrome.DEFAULT.summaryFooter(underscores, List.of()).contains("<b>\\_acme\\_</b>"));
    assertEquals(
        "## 🤖 \\_acme\\_ commands", BrandChrome.PLAIN.botHeading(2, underscores, "commands"));
    assertEquals("## 🤖 \\_acme\\_ PR Summary", BrandChrome.PLAIN.summaryHeading(underscores));
    assertTrue(
        BrandChrome.DEFAULT
            .botHeading(2, underscores, "commands")
            .endsWith(" _acme_ commands</h2>"));
    assertTrue(BrandChrome.DEFAULT.summaryHeading(underscores).endsWith(" _acme_ PR Summary</h2>"));
    assertEquals(
        "## 🤖 ThrillhouseBot a_b",
        BrandChrome.PLAIN.botHeading(2, BotIdentity.of("thrillhousebot[bot]"), "a_b"));
  }

  /**
   * A sentence names the bot as its display name, escaped as the headings and footers escape it.
   */
  @Test
  void proseNameIsTheDisplayNameEscapedForProse() {
    assertEquals("ThrillhouseBot", BrandChrome.proseName(BotIdentity.of("thrillhouse-bot[bot]")));
    assertEquals("Acme-reviewer", BrandChrome.proseName(BotIdentity.of("acme-reviewer[bot]")));
    assertEquals("Acme&lt;x&#96;y", BrandChrome.proseName(BotIdentity.of("acme<x`y[bot]")));
  }

  /**
   * An underscore at an end of a name would pair with another as emphasis, so prose takes each one
   * escaped: GitHub shows {@code Acme\_} as {@code Acme_}.
   */
  @Test
  void proseNameEscapesEachUnderscoreOfTheName() {
    assertEquals("Acme\\_", BrandChrome.proseName(BotIdentity.of("acme_[bot]")));
    assertEquals("\\_acme\\_", BrandChrome.proseName(BotIdentity.of("_acme_[bot]")));
    assertEquals("Acme\\_x", BrandChrome.proseName(BotIdentity.of("acme_x[bot]")));
  }

  /** The article before a name goes by its first letter, upper case or lower. */
  @Test
  void theArticleBeforeANameGoesByItsFirstLetter() {
    assertEquals("a ThrillhouseBot", BrandChrome.withArticle("ThrillhouseBot"));
    assertEquals("an Acme-reviewer", BrandChrome.withArticle("Acme-reviewer"));
    assertEquals("an ursa", BrandChrome.withArticle("ursa"));
    assertEquals("a _bot", BrandChrome.withArticle("_bot"));
    assertEquals("a ", BrandChrome.withArticle(""));
    assertEquals("A ThrillhouseBot", BrandChrome.withOpeningArticle("ThrillhouseBot"));
    assertEquals("An Acme-reviewer", BrandChrome.withOpeningArticle("Acme-reviewer"));
  }
}
