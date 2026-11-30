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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The words a prompt must not use for what the model is given, for what it is not given, or for the
 * steps of the review. A model that explains itself copies the wording of its instructions into the
 * comment it writes, so each of these is a phrase a pull request's author would not know what to
 * make of. Text the code puts into a prompt is held to the same list through {@link #violations}.
 */
public final class PromptVocabulary {

  private static final Pattern BLANKS = Pattern.compile("\\s+");

  /** Each banned wording by the name a failure reports it under. */
  private static final Map<String, Pattern> BANNED = banned();

  private PromptVocabulary() {}

  private static Map<String, Pattern> banned() {
    var terms = new LinkedHashMap<String, String>();
    terms.put("material", "\\bmaterials?\\b");
    terms.put("withheld", "\\bwithh(?:e|o)ld\\w*");
    terms.put(
        "computed findings",
        "\\bcomputed findings\\b|\\bfindings already computed\\b|\\bbeen computed\\b"
            + "|\\bcomputed from the diff\\b");
    terms.put("changed-file list", "\\bchanged-files? list\\b");
    terms.put("scope totals", "\\bscope totals\\b");
    terms.put(
        "provided diff or context",
        "\\bprovided (?:diff|context|CI context|finding)\\b|\\bcontext provided\\b");
    terms.put("in context", "\\bin context\\b");
    terms.put("context section", "\\bcontext sections?\\b");
    terms.put("disclosure", "\\bdisclosures?\\b");
    terms.put("stage names", "\\b(?:audit|review|earlier) pass(?:es)?\\b|\\bper-batch\\b");
    var patterns = new LinkedHashMap<String, Pattern>();
    terms.forEach(
        (name, regex) -> patterns.put(name, Pattern.compile(regex, Pattern.CASE_INSENSITIVE)));
    return patterns;
  }

  /** {@code text} on one line, every run of blanks one space: a prompt wraps its sentences. */
  public static String oneLine(String text) {
    return BLANKS.matcher(text).replaceAll(" ");
  }

  /** One entry per banned wording {@code text} holds, naming {@code source} and quoting the hit. */
  public static List<String> violations(String source, String text) {
    var line = oneLine(text);
    var found = new ArrayList<String>();
    BANNED.forEach(
        (name, pattern) -> {
          var matcher = pattern.matcher(line);
          while (matcher.find()) {
            var from = Math.max(0, matcher.start() - 40);
            var to = Math.min(line.length(), matcher.end() + 40);
            found.add(source + " [" + name + "]: …" + line.substring(from, to) + "…");
          }
        });
    return found;
  }
}
