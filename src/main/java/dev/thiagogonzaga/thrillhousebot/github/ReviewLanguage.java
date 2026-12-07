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
package dev.thiagogonzaga.thrillhousebot.github;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Supported review output languages and BCP 47 tag normalization for {@code review.language} in
 * {@code .github/thrillhousebot.yml}.
 *
 * <p>English ({@code ""}) is the default and leaves prompts unchanged. A non-English tag is
 * accepted only when it is listed in {@link #SUPPORTED_TAGS}; anything else is rejected so callers
 * can fall back to English with a single warning.
 *
 * <p>The setting reaches only the review and summary calls, through {@code
 * PrReviewPrompts.reviewLanguageSection}: their prose follows it, while the bot's fixed text, the
 * verifier, the summary check, the repair call, the generators and maintainer replies stay English.
 */
public final class ReviewLanguage {

  /** Canonical tag for default English output (unset / empty). */
  public static final String ENGLISH = "";

  /** Canonical tag for Brazilian Portuguese. */
  public static final String PT_BR = "pt-BR";

  /** The non-default language tags the review and summary calls can be asked to write in. */
  public static final Set<String> SUPPORTED_TAGS = Set.of(PT_BR);

  private ReviewLanguage() {}

  /**
   * Whether {@code tag}, a canonical tag {@link #normalize} returned, asks for Brazilian
   * Portuguese: the review's deterministic checks then read Portuguese prose too (#1653).
   */
  public static boolean isPortuguese(String tag) {
    return PT_BR.equals(tag);
  }

  /**
   * Normalizes {@code raw} with {@link Locale#forLanguageTag(String)} and maps it to a canonical
   * supported tag.
   *
   * <ul>
   *   <li>{@code null} or blank -> {@link #ENGLISH} ({@code ""})
   *   <li>{@code en} or {@code en-*} -> {@link #ENGLISH} ({@code ""})
   *   <li>{@code pt} or {@code pt-BR} (any casing) -> {@link #PT_BR} ({@code "pt-BR"})
   *   <li>anything unknown or malformed -> {@link Optional#empty()}
   * </ul>
   */
  public static Optional<String> normalize(String raw) {
    if (raw == null || raw.isBlank()) {
      return Optional.of(ENGLISH);
    }
    var trimmed = raw.trim();
    var locale = Locale.forLanguageTag(trimmed);
    var tag = locale.toLanguageTag();
    if (!tag.equalsIgnoreCase(trimmed)) {
      return Optional.empty();
    }
    if ("en".equals(locale.getLanguage())) {
      return Optional.of(ENGLISH);
    }
    if ("pt".equals(tag) || PT_BR.equals(tag)) {
      return Optional.of(PT_BR);
    }
    return Optional.empty();
  }
}
