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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic visual chrome shared across the bot's GitHub comments (#1582).
 *
 * <p>Centralizes structured headings, native GitHub Alert cards, monospace severity/status pills,
 * and compact branded footers so every surface stays visually consistent without external
 * third-party badge CDNs. Operators running in air-gapped GitHub Enterprise Server or white-label
 * installations can disable the mascot icon ({@code REVIEW_BRANDING_ICON_ENABLED=false}) or the
 * documentation site links ({@code REVIEW_BRANDING_SITE_LINKS_ENABLED=false}) independently.
 *
 * @param iconEnabled whether structured headings and footers render the mascot image ({@link
 *     #ICON_URL}); {@code false} falls back to plain text/emoji with zero external image tags
 * @param siteLinksEnabled whether footers link to {@link #SITE_URL} and {@link #COMMANDS_URL};
 *     {@code false} renders the bot display name without external links
 */
public record BrandChrome(boolean iconEnabled, boolean siteLinksEnabled) {

  /** Canonical URL of the ThrillhouseBot documentation site. */
  public static final String SITE_URL = "https://devops-thiago.github.io/ThrillhouseBot/";

  /** Canonical URL of the ThrillhouseBot commands reference. */
  public static final String COMMANDS_URL =
      "https://devops-thiago.github.io/ThrillhouseBot/commands/";

  /** Canonical URL of the ThrillhouseBot mascot icon hosted on the documentation site. */
  public static final String ICON_URL = "https://devops-thiago.github.io/ThrillhouseBot/icon.png";

  /** Shipped default: mascot icon and documentation links both enabled. */
  public static final BrandChrome DEFAULT = new BrandChrome(true, true);

  /** Plain Markdown fallback with no external icon tags or documentation links. */
  public static final BrandChrome PLAIN = new BrandChrome(false, false);

  private static final int HEADING_ICON_PX = 24;
  private static final int SUBHEADING_ICON_PX = 20;
  private static final int FOOTER_ICON_PX = 14;

  /**
   * Native GitHub Alert callout types rendered by GitHub Flavored Markdown.
   *
   * <p>Alerts provide native dark/light theming and a color-coded left border without relying on
   * external badge images.
   */
  public enum AlertKind {
    TIP("TIP"),
    IMPORTANT("IMPORTANT"),
    WARNING("WARNING"),
    CAUTION("CAUTION"),
    NOTE("NOTE");

    private final String label;

    AlertKind(String label) {
      this.label = label;
    }

    /** Opening GitHub Alert marker token, e.g. {@code "[!IMPORTANT]"}. */
    public String tag() {
      return "[!" + label + "]";
    }
  }

  /** Builds a {@link BrandChrome} from the branding config, defaulting to {@link #DEFAULT}. */
  public static BrandChrome from(ThrillhouseConfig.BrandingConfig config) {
    if (config == null) {
      return DEFAULT;
    }
    return new BrandChrome(config.iconEnabled(), config.siteLinksEnabled());
  }

  /**
   * Builds a {@link BrandChrome} from the root application config. Partial config mocks in unit
   * tests that leave {@code review()} or {@code branding()} unset fall back to {@link #DEFAULT}.
   */
  public static BrandChrome from(ThrillhouseConfig config) {
    if (config == null || config.review() == null) {
      return DEFAULT;
    }
    return from(config.review().branding());
  }

  /**
   * Renders a structured comment heading at Markdown/HTML heading {@code level} (1–6).
   *
   * <p>When {@link #iconEnabled} is {@code true}, renders an HTML heading carrying the mascot icon
   * aligned with the title text; otherwise falls back to a standard Markdown heading prefixed with
   * {@code 🤖}. The title is routed through {@link MarkdownSafe#inline} so untrusted input cannot
   * inject tags or line breaks.
   */
  public String heading(int level, String title) {
    if (level < 1 || level > 6) {
      throw new IllegalArgumentException("Heading level must be between 1 and 6, got: " + level);
    }
    var safeTitle = MarkdownSafe.inline(title);
    if (!iconEnabled) {
      return "#".repeat(level) + " 🤖" + (safeTitle.isEmpty() ? "" : " " + safeTitle);
    }
    int size = level <= 2 ? HEADING_ICON_PX : SUBHEADING_ICON_PX;
    var suffix = safeTitle.isEmpty() ? "" : " " + safeTitle;
    return "<h" + level + ">" + iconTag(size) + suffix + "</h" + level + ">";
  }

  /**
   * Renders the PR summary heading for {@code botIdentity} (e.g. {@code ThrillhouseBot PR Summary}
   * or a custom App slug's display name).
   */
  public String summaryHeading(BotIdentity botIdentity) {
    return summaryHeading(displayName(botIdentity));
  }

  /**
   * Renders a structured heading at {@code level} for {@code botIdentity} followed by {@code
   * suffix} (e.g. {@code "commands"} or {@code "— suggested title & description"}).
   */
  public String botHeading(int level, BotIdentity botIdentity, String suffix) {
    var name = headingName(displayName(botIdentity));
    var title = suffix == null || suffix.isBlank() ? name : name + " " + suffix.strip();
    return heading(level, title);
  }

  /**
   * Renders the PR summary heading for {@code displayName}, falling back to {@value
   * BotIdentity#DEFAULT_DISPLAY_NAME} when null or blank.
   */
  public String summaryHeading(String displayName) {
    return heading(2, headingName(normalizeDisplayName(displayName)) + " PR Summary");
  }

  /**
   * {@code name} as a heading writes it: as it is in the heading with the icon, an HTML block that
   * markdown does not read, where a backslash would show; with its underscores escaped in the plain
   * heading, which markdown reads.
   */
  private String headingName(String name) {
    return iconEnabled ? name : underscoresEscaped(name);
  }

  /**
   * Renders a native GitHub Alert callout ({@code > [!TIP]}, {@code > [!IMPORTANT]}, etc.).
   *
   * <p>Every line in {@code lines} — including embedded line breaks — is routed through {@link
   * MarkdownSafe#proseLine} and prefixed with {@code > } (or {@code >} for blank lines), so inline
   * Markdown (bold, code spans, links) renders normally while raw HTML, {@code @mentions}, and
   * embedded line breaks cannot escape or abuse the callout block. {@code null} elements are
   * skipped.
   */
  public static String alertCard(AlertKind kind, List<String> lines) {
    Objects.requireNonNull(kind, "kind");
    var sb = new StringBuilder("> ").append(kind.tag());
    if (lines != null) {
      for (var entry : lines) {
        if (entry == null) {
          continue;
        }
        // Split preserving empty entries so blank separator lines stay inside the blockquote.
        var normalized = entry.replace("\r\n", "\n").replace('\r', '\n');
        var split = normalized.split("\n", -1);
        for (var line : split) {
          var safeLine = MarkdownSafe.proseLine(line);
          sb.append('\n').append(safeLine.isEmpty() ? ">" : "> " + safeLine);
        }
      }
    }
    return sb.toString();
  }

  /**
   * Renders {@code text} as a safe monospace pill (code span), returning {@code ""} when null or
   * blank. Routes through {@link MarkdownSafe#codeSpan} so backticks, pipes, mentions, and line
   * breaks are neutralized.
   */
  public static String pill(String text) {
    if (text == null || text.isBlank()) {
      return "";
    }
    return MarkdownSafe.codeSpan(text);
  }

  /** Renders a finding's severity as a uniform monospace pill, e.g. {@code `🟠 HIGH`}. */
  public static String severityPill(RiskLevel risk) {
    Objects.requireNonNull(risk, "risk");
    return pill(risk.toEmoji() + " " + risk.name());
  }

  /**
   * Renders a compact {@code <sub>} footer for {@code botIdentity}, combining the optional mascot
   * icon, project documentation links, and caller-supplied trailing segments separated by {@code
   * ·}.
   */
  public String summaryFooter(BotIdentity botIdentity, List<String> extraSegments) {
    return summaryFooter(displayName(botIdentity), extraSegments);
  }

  /**
   * Renders a compact {@code <sub>} footer for {@code displayName}.
   *
   * <p>The {@code displayName} is escaped through {@link MarkdownSafe#inline}, its underscores too,
   * since the footer is a line of markdown; {@code extraSegments} are caller-authored trusted
   * HTML/Markdown fragments (such as {@code Reply <code>/review</code> to re-run} or a dashboard
   * session link) whose blank/null entries are omitted.
   */
  public String summaryFooter(String displayName, List<String> extraSegments) {
    var safeName = underscoresEscaped(MarkdownSafe.inline(normalizeDisplayName(displayName)));
    var segments = new ArrayList<String>();
    var brandLabel = (iconEnabled ? iconTag(FOOTER_ICON_PX) + " " : "") + "<b>" + safeName + "</b>";
    if (siteLinksEnabled) {
      segments.add("<a href=\"" + SITE_URL + "\">" + brandLabel + "</a>");
      segments.add("<a href=\"" + COMMANDS_URL + "\">Commands</a>");
    } else {
      segments.add(brandLabel);
    }
    if (extraSegments != null) {
      for (var segment : extraSegments) {
        if (segment != null && !segment.isBlank()) {
          segments.add(MarkdownSafe.oneLine(segment));
        }
      }
    }
    return "<sub>" + String.join(" · ", segments) + "</sub>";
  }

  private static String iconTag(int sizePx) {
    return "<img src=\""
        + ICON_URL
        + "\" width=\""
        + sizePx
        + "\" height=\""
        + sizePx
        + "\" align=\"absmiddle\" alt=\"\" />";
  }

  /**
   * {@code botIdentity}'s {@linkplain BotIdentity#displayName() display name}, the one producer of
   * the bot's name, or {@value BotIdentity#DEFAULT_DISPLAY_NAME} when {@code null}.
   */
  public static String displayName(BotIdentity botIdentity) {
    return botIdentity == null ? BotIdentity.DEFAULT_DISPLAY_NAME : botIdentity.displayName();
  }

  /**
   * {@code botIdentity}'s {@linkplain BotIdentity#displayName() display name} as a sentence of
   * markdown prose writes it: escaped by {@link MarkdownSafe#inline}, as the headings and footers
   * escape it, and with each underscore escaped too. A login may hold underscores, and one at an
   * end of the name would pair with another underscore of the sentence as emphasis.
   */
  public static String proseName(BotIdentity botIdentity) {
    return underscoresEscaped(MarkdownSafe.inline(botIdentity.displayName()));
  }

  /** {@code text} with each underscore escaped, so markdown shows it and pairs none as emphasis. */
  private static String underscoresEscaped(String text) {
    return text.replace("_", "\\_");
  }

  /**
   * {@code name} after the article a sentence gives it: "an" when its first character is a vowel
   * letter, "a" otherwise, as in "a ThrillhouseBot" and "an Acme-reviewer". The letter decides, not
   * the sound, so a name such as "Uber-bot" also takes "an".
   */
  public static String withArticle(String name) {
    return (opensWithVowel(name) ? "an " : "a ") + name;
  }

  /**
   * {@code name} after the article that opens a sentence: "A ThrillhouseBot", "An Acme-reviewer".
   */
  public static String withOpeningArticle(String name) {
    return (opensWithVowel(name) ? "An " : "A ") + name;
  }

  private static boolean opensWithVowel(String name) {
    return !name.isEmpty() && "AEIOUaeiou".indexOf(name.charAt(0)) >= 0;
  }

  private static String normalizeDisplayName(String displayName) {
    return displayName == null || displayName.isBlank()
        ? BotIdentity.DEFAULT_DISPLAY_NAME
        : displayName.strip();
  }
}
