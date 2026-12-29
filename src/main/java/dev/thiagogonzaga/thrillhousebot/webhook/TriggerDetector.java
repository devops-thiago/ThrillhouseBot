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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class TriggerDetector {

  private static final Pattern FENCED_CODE = Pattern.compile("(?s)```.*?```|~~~.*?~~~");
  private static final Pattern BLOCKQUOTE_LINE = Pattern.compile("(?m)^[ \\t]*>.*$");
  private static final Pattern INLINE_CODE = Pattern.compile("`[^`\\n]*`");

  private final BotIdentity botIdentity;

  /**
   * Matches an {@code @}-mention of any configured bot login with a word boundary, anywhere in the
   * comment. Built from {@link BotIdentity#mentionNames()} (each name {@link Pattern#quote}d, a
   * login is data, never regex) rather than a hardcoded slug, so a custom-login install's
   * maintainers can address their bot — including the {@code resolved} clear directive, whose
   * acknowledgement path this gate fronts (#679). Compiled once per detector, not per comment. The
   * leading anchor requires the {@code @} to open the comment or follow a non-word character, the
   * way a GitHub mention is written — an email address's local part ("foo@my-review-bot.example")
   * never mentions the bot.
   */
  private final Pattern mentionPattern;

  /**
   * Command word → its matching patterns, in detection precedence order. A comment carrying more
   * than one command resolves to the first entry that matches, so {@code review} comes before every
   * command but {@code remember}, whose argument is free text that may name another command. Each
   * command accepts both the {@code /word} slash form and the {@code @<bot> word} mention form,
   * where the mention alternative is built from {@link BotIdentity#mentionNames()} — not a
   * hardcoded slug — so mention-form commands work on custom-login installs exactly like the
   * conversational-mention gate (#679, #698). Compiled once per identity, not per comment.
   */
  private final Map<CommentCommand, List<Pattern>> commandPatterns;

  @Inject
  public TriggerDetector(ThrillhouseConfig config) {
    this(config.github().botLogins());
  }

  /** Default detector wired with the built-in bot logins (used in tests and as a fallback). */
  public TriggerDetector() {
    this((List<String>) null);
  }

  TriggerDetector(List<String> configuredBotLogins) {
    this.botIdentity = BotIdentity.from(configuredBotLogins);
    String mentions =
        botIdentity.mentionNames().stream().map(Pattern::quote).collect(Collectors.joining("|"));
    this.mentionPattern =
        Pattern.compile(
            ".*(?:^|[^\\w@])@(?:" + mentions + ")\\b.*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    this.commandPatterns = buildPatterns(mentions);
  }

  private static Map<CommentCommand, List<Pattern>> buildPatterns(String mentionAlternation) {
    var patterns = new LinkedHashMap<CommentCommand, List<Pattern>>();
    // /remember comes first: everything after it is free text the maintainer wants remembered
    // (#38), and a convention that names another command ("never /pause from a test") must be
    // stored, not executed.
    patterns.put(CommentCommand.REMEMBER, patternsFor("remember", mentionAlternation));
    patterns.put(CommentCommand.REVIEW, patternsFor("review", mentionAlternation));
    patterns.put(CommentCommand.HELP, patternsFor("help", mentionAlternation));
    patterns.put(CommentCommand.SUMMARY, patternsFor("summary", mentionAlternation));
    patterns.put(CommentCommand.DESCRIBE, patternsFor("describe", mentionAlternation));
    patterns.put(CommentCommand.CHANGELOG, patternsFor("changelog", mentionAlternation));
    patterns.put(CommentCommand.ADD_DOCS, patternsFor("add-docs", mentionAlternation));
    patterns.put(CommentCommand.IMPROVE, patternsFor("improve", mentionAlternation));
    patterns.put(CommentCommand.GENERATE_TESTS, patternsFor("generate-tests", mentionAlternation));
    patterns.put(CommentCommand.FIX, patternsFor("fix", mentionAlternation));
    patterns.put(CommentCommand.RESOLVE, patternsFor("resolve", mentionAlternation));
    patterns.put(CommentCommand.PAUSE, patternsFor("pause", mentionAlternation));
    patterns.put(CommentCommand.RESUME, patternsFor("resume", mentionAlternation));
    patterns.put(CommentCommand.LEARNINGS, patternsFor("learnings", mentionAlternation));
    patterns.put(CommentCommand.FORGET, patternsFor("forget", mentionAlternation));
    return patterns;
  }

  /**
   * Patterns for one command word: the {@code /word} slash form (unchanged) and the {@code @<bot>
   * word} mention form. The mention alternative anchors the {@code @} at the start of the comment
   * or after a non-word, non-{@code @} character, the way a GitHub mention is written — an email
   * address's local part ("foo@thrillhousebot.example") never triggers a command (#698).
   */
  private static List<Pattern> patternsFor(String word, String mentionAlternation) {
    return List.of(
        Pattern.compile(
            ".*(?:^|\\s)/" + word + "(?:\\s|$).*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL),
        Pattern.compile(
            ".*(?:^|[^\\w@])@(?:" + mentionAlternation + ")\\s+" + word + "\\b.*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL));
  }

  /**
   * Strips quoted context — fenced code blocks, blockquotes, and inline code — so a command that
   * only appears inside them (e.g. when quoting another comment or documenting the command list) is
   * not mistaken for an instruction.
   */
  static String stripQuotedContext(String body) {
    var withoutFenced = FENCED_CODE.matcher(body).replaceAll(" ");
    var withoutQuotes = BLOCKQUOTE_LINE.matcher(withoutFenced).replaceAll(" ");
    return INLINE_CODE.matcher(withoutQuotes).replaceAll(" ");
  }

  /**
   * {@code body} with the same quoted context {@link #stripQuotedContext} removes blanked to spaces
   * in place, line feeds kept, so an offset into the result is an offset into the body. A command
   * whose argument is read from the body ({@code /remember}) locates its word here and reads the
   * argument from the body itself, so a command quoted or documented in the comment never supplies
   * it.
   */
  static String maskQuotedContext(String body) {
    var masked = blank(FENCED_CODE, body);
    masked = blank(BLOCKQUOTE_LINE, masked);
    return blank(INLINE_CODE, masked);
  }

  private static String blank(Pattern pattern, String text) {
    var sb = new StringBuilder(text);
    var matcher = pattern.matcher(text);
    while (matcher.find()) {
      for (var i = matcher.start(); i < matcher.end(); i++) {
        if (sb.charAt(i) != '\n') {
          sb.setCharAt(i, ' ');
        }
      }
    }
    return sb.toString();
  }

  /**
   * Parses the first recognized command from a comment body. Each command matches either its slash
   * form ("/review") or its mention form ("@Thrillhousebot review"). Returns {@link
   * CommentCommand#NONE} when the comment carries no command.
   */
  public CommentCommand detectCommand(String commentBody) {
    if (commentBody == null || commentBody.isBlank()) {
      return CommentCommand.NONE;
    }
    var body = stripQuotedContext(commentBody);
    for (var entry : commandPatterns.entrySet()) {
      if (entry.getValue().stream().anyMatch(p -> p.matcher(body).matches())) {
        return entry.getKey();
      }
    }
    return CommentCommand.NONE;
  }

  /**
   * Whether a reply on a review thread runs {@code /fix}: the comment's first command is {@link
   * CommentCommand#FIX} and it is written in the slash form. On a thread, "@thrillhousebot fix the
   * typo too?" is a question to the bot, answered as a conversational reply, not a command that
   * pushes a branch.
   */
  public boolean isSlashFix(String commentBody) {
    return detectCommand(commentBody) == CommentCommand.FIX
        && commandPatterns
            .get(CommentCommand.FIX)
            .getFirst()
            .matcher(stripQuotedContext(commentBody))
            .matches();
  }

  /**
   * Checks whether a comment body contains a review trigger keyword. Triggers: "/review" or
   * "@Thrillhousebot review"
   */
  public boolean isReviewTrigger(String commentBody) {
    return detectCommand(commentBody) == CommentCommand.REVIEW;
  }

  /**
   * Checks whether a comment @-mentions the bot ({@code @thrillhousebot}). Used to detect a
   * maintainer addressing the bot for a conversational reply, distinct from the {@code review}
   * command which {@link #isReviewTrigger} already routes to a full review.
   */
  public boolean containsBotMention(String commentBody) {
    if (commentBody == null || commentBody.isBlank()) {
      return false;
    }
    return mentionPattern.matcher(stripQuotedContext(commentBody)).matches();
  }

  /** Checks whether the comment author is the bot itself. Prevents infinite review loops. */
  public boolean isBotComment(String authorLogin) {
    return botIdentity.matches(authorLogin);
  }
}
