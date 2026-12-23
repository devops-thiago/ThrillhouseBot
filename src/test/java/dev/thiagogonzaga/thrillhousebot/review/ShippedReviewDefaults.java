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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import io.smallrye.config.WithDefault;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Stubs the review presentation flags a mocked {@link ThrillhouseConfig.ReviewConfig} leaves unset
 * from the values the bot ships (#1656). {@code application.properties} wins, and a key it does not
 * set falls back to {@link WithDefault} on the config mapping, so a change to either source reaches
 * every scenario that calls {@link #apply} without a second copy of the defaults.
 */
final class ShippedReviewDefaults {

  private static final Path PROPERTIES = Path.of("src/main/resources/application.properties");

  private static final String BATCHED = "thrillhousebot.review.batched-inline-review-enabled";
  private static final String EVIDENCE = "thrillhousebot.review.show-evidence";
  private static final String AGENT_PROMPT = "thrillhousebot.review.agent-prompt-enabled";
  private static final String HIDE_OUTDATED = "thrillhousebot.review.hide-outdated.enabled";

  /** The spellings SmallRye's {@code BooleanConverter} accepts as true. */
  private static final Set<String> CONFIG_TRUE =
      Set.of("true", "1", "yes", "y", "on", "ja", "j", "si", "sim", "oui");

  private ShippedReviewDefaults() {}

  /** Batched inline review, the Basis block, the agent prompt and hide-outdated, as shipped. */
  static void apply(ThrillhouseConfig.ReviewConfig review) {
    present(
        review,
        flag(BATCHED, ThrillhouseConfig.ReviewConfig.class, "batchedInlineReviewEnabled"),
        flag(EVIDENCE, ThrillhouseConfig.ReviewConfig.class, "showEvidence"),
        flag(AGENT_PROMPT, ThrillhouseConfig.ReviewConfig.class, "agentPromptEnabled"),
        flag(HIDE_OUTDATED, ThrillhouseConfig.HideOutdatedConfig.class, "enabled"));
  }

  private static void present(
      ThrillhouseConfig.ReviewConfig review,
      boolean batched,
      boolean evidence,
      boolean agentPrompt,
      boolean hideOutdated) {
    when(review.batchedInlineReviewEnabled()).thenReturn(batched);
    when(review.showEvidence()).thenReturn(evidence);
    when(review.agentPromptEnabled()).thenReturn(agentPrompt);
    var hide = mock(ThrillhouseConfig.HideOutdatedConfig.class);
    when(hide.enabled()).thenReturn(hideOutdated);
    when(review.hideOutdated()).thenReturn(hide);
  }

  /** The shipped boolean for {@code key}, or {@code @WithDefault} on {@code method} when unset. */
  private static boolean flag(String key, Class<?> type, String method) {
    var fromProperties = propertyDefault(key);
    if (fromProperties != null) {
      return configBoolean(fromProperties);
    }
    return configBoolean(withDefault(type, method));
  }

  /**
   * {@code value} as SmallRye's boolean converter reads it. {@code true}, {@code 1}, {@code yes},
   * {@code y}, {@code on}, {@code ja}, {@code j}, {@code si}, {@code sim} and {@code oui} are true,
   * ignoring case. Every other spelling is false, including the empty string a placeholder with no
   * default leaves. {@link Boolean#parseBoolean} accepts only {@code true}.
   */
  static boolean configBoolean(String value) {
    return value != null && CONFIG_TRUE.contains(value.strip().toLowerCase(Locale.ROOT));
  }

  private static String withDefault(Class<?> type, String method) {
    try {
      var annotation = type.getMethod(method).getAnnotation(WithDefault.class);
      if (annotation == null) {
        throw new IllegalStateException(
            "no @WithDefault on " + type.getSimpleName() + "." + method);
      }
      return annotation.value();
    } catch (NoSuchMethodException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The unsubstituted default of {@code key} in {@code application.properties}, or null. */
  private static String propertyDefault(String key) {
    for (String line : properties()) {
      var trimmed = line.strip();
      if (trimmed.startsWith("#") || trimmed.isEmpty()) {
        continue;
      }
      var separator = trimmed.indexOf('=');
      if (separator < 0 || !trimmed.substring(0, separator).strip().equals(key)) {
        continue;
      }
      return unsubstituted(trimmed.substring(separator + 1));
    }
    return null;
  }

  /**
   * {@code ${ENV:default}} read as {@code default}. A placeholder with no default reads as empty.
   * Any other value is returned as written.
   */
  private static String unsubstituted(String value) {
    var trimmed = value.strip();
    if (trimmed.startsWith("${") && trimmed.endsWith("}")) {
      var body = trimmed.substring(2, trimmed.length() - 1);
      var colon = body.indexOf(':');
      return colon < 0 ? "" : body.substring(colon + 1).strip();
    }
    return trimmed;
  }

  private static List<String> properties() {
    try {
      return Files.readAllLines(PROPERTIES);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
