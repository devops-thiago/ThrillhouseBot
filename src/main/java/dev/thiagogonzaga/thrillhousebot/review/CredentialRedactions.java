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

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Collects the credentials a file's patch holds, for the text the bot writes to leave out (#1958).
 *
 * <p>It reads more than the secret scan does, because it raises no finding: a false match here only
 * hides a few characters of a comment. Beside what {@link SecretScanner#scan} matches, it reads a
 * value assigned to a credential-named key without quotes ({@code DB_PASSWORD=…}, {@code
 * :_authToken=…}), the {@code password} entry of a {@code .netrc} line, and an npm token. Removed
 * and context lines are read too, since a finding can quote those as well.
 *
 * <p>A line kept out of the scan by {@link SecurityScan#ALLOW_SECRET_MARKER} is left alone here as
 * well: someone has said that it holds no secret.
 */
final class CredentialRedactions {

  /** The longest line read for an assignment; the token formats are read on any line. */
  private static final int MAX_LINE_LENGTH = 10_000;

  /**
   * The entropy a value without quotes needs. Lower than the scan's bar, which a password of eight
   * or nine characters cannot reach however random it is.
   */
  static final double UNQUOTED_ENTROPY_BAR = 2.5;

  /**
   * A credential-named key, an operator, then a value: quoted (group 1 or 2) or not (group 3),
   * which is also how a password that opens with a quote reads. The credential word ends where the
   * next lower-case letter does not carry it on, so {@code max_tokens} and {@code tokenizer} are no
   * such key. Every run is bounded and possessive, and the search starts only at a credential word,
   * so a line is read in linear time.
   */
  private static final Pattern ASSIGNMENT =
      Pattern.compile(
          "(?:(?i:"
              + SecretScanner.CREDENTIAL_WORD
              + "|passphrase|pwd|_auth)|(?<![A-Za-z])(?i:pass))(?![a-z])"
              + "[\\w.-]{0,40}+[\"']?\\s{0,4}+(?::=|=>|=|:)\\s{0,4}+"
              + "(?:\"([^\"\\s]{8,1000}+)\"|'([^'\\s]{8,1000}+)'|(\\S{8,1000}+))");

  /**
   * What may close a value without quotes in an inline map or a statement, and is not part of it.
   */
  private static final Pattern CLOSING = Pattern.compile("[,;\"'`)\\]}]{1,8}+$");

  /** The start of a call or an index expression: {@code project.property(…}, {@code data.x[0…}. */
  private static final Pattern EXPRESSION = Pattern.compile("[A-Za-z_][\\w.]{0,200}+[(\\[]");

  /** Configuration written in a language whose bare right-hand side is an expression. */
  private static final Set<String> EXPRESSION_EXTENSIONS =
      Set.of(
          "tf",
          "tfvars",
          "hcl",
          "nomad",
          "gradle",
          "sbt",
          "cue",
          "jsonnet",
          "libsonnet",
          "nix",
          "bzl",
          "bazel",
          "cmake");

  private static final Set<String> NETRC_NAMES = Set.of(".netrc", "_netrc", "netrc");

  /** The password entry of a {@code .netrc} line, which has no operator before its value. */
  private static final Pattern NETRC_PASSWORD =
      Pattern.compile("(?:^|\\s)password\\s{1,20}+(\\S{4,1000}+)");

  /** A line of {@code .netrc} syntax in a file of another name. */
  private static final Pattern NETRC_ENTRY =
      Pattern.compile("^\\s{0,20}+(?:machine\\s{1,20}+\\S|default\\s|login\\s{1,20}+\\S)");

  /** What parts a value into the runs {@link RedactedAnchor} can match: it reads no quote. */
  private static final Pattern QUOTE = Pattern.compile("[\"'`]");

  private CredentialRedactions() {}

  /** Adds to {@code redactions} every credential the lines of {@code patch} write out. */
  static void collect(
      String filename,
      PatchIndex patch,
      double entropyThreshold,
      List<SecurityScan.Redaction> redactions) {
    var lines = patch.lines();
    var kind = AssignmentStyle.of(filename);
    boolean inKey = false;
    for (int i = 0; i < lines.size(); i++) {
      var line = lines.get(i);
      if (waived(lines, i)) {
        inKey = false;
        continue;
      }
      var next = i + 1 < lines.size() && follows(line, lines.get(i + 1)) ? lines.get(i + 1) : null;
      boolean header = false;
      for (var hit :
          SecretScanner.scan(line.text(), next == null ? null : next.text(), entropyThreshold)) {
        if (hit.rule() == SecurityRule.PRIVATE_KEY) {
          header = true;
        } else {
          redactions.add(redaction(hit.rule(), hit.literal()));
        }
      }
      inKey =
          header
              || (inKey
                  && follows(lines.get(i - 1), line)
                  && SecretScanner.isPemBodyLine(line.text()));
      if (inKey) {
        SecurityScan.addPemMaterial(line.text(), redactions);
      } else if (line.text().length() <= MAX_LINE_LENGTH) {
        assignments(line.text(), kind, redactions);
      }
    }
  }

  /** Whether {@code next} is the line after {@code line} on one side of the same hunk. */
  private static boolean follows(PatchIndex.Line line, PatchIndex.Line next) {
    return line.hunk() == next.hunk() && line.kind() == next.kind();
  }

  private static boolean waived(List<PatchIndex.Line> lines, int index) {
    return lines.get(index).text().contains(SecurityScan.ALLOW_SECRET_MARKER)
        || (index > 0
            && lines.get(index - 1).hunk() == lines.get(index).hunk()
            && lines.get(index - 1).text().contains(SecurityScan.ALLOW_SECRET_MARKER));
  }

  private static void assignments(
      String line, AssignmentStyle style, List<SecurityScan.Redaction> redactions) {
    if (style == AssignmentStyle.NETRC || NETRC_ENTRY.matcher(line).find()) {
      Matcher password = NETRC_PASSWORD.matcher(line);
      while (password.find()) {
        if (!SecretScanner.isStandIn(password.group(1))) {
          redactions.add(redaction(SecurityRule.GENERIC_SECRET, password.group(1)));
        }
      }
    }
    if (style == AssignmentStyle.SOURCE) {
      return;
    }
    Matcher assigned = ASSIGNMENT.matcher(line);
    while (assigned.find()) {
      var value = valueOf(assigned, style);
      if (value.length() >= SecretScanner.MIN_GENERIC_LENGTH
          && SecretScanner.writesOutCredential(value, UNQUOTED_ENTROPY_BAR)) {
        redactions.add(redaction(SecurityRule.GENERIC_SECRET, value));
      }
    }
  }

  /** The value an assignment gives its key, empty when it is an expression rather than a value. */
  private static String valueOf(Matcher assigned, AssignmentStyle style) {
    if (assigned.group(3) == null) {
      return assigned.group(1) == null ? assigned.group(2) : assigned.group(1);
    }
    var bare = assigned.group(3);
    if (style == AssignmentStyle.EXPRESSION && EXPRESSION.matcher(bare).lookingAt()) {
      return "";
    }
    return CLOSING.matcher(bare).replaceFirst("");
  }

  /**
   * The redaction of {@code value}. A value that holds quotes is written as one marker for each run
   * between them, with the quotes in place, because {@link RedactedAnchor} matches a marker only to
   * characters that are no quote. Such a value shows no prefix.
   */
  static SecurityScan.Redaction redaction(SecurityRule rule, String value) {
    var quote = QUOTE.matcher(value);
    if (!quote.find()) {
      return new SecurityScan.Redaction(
          value, marker(SecretScanner.redact(new SecretScanner.Hit(rule, value, null))));
    }
    var replacement = new StringBuilder();
    int start = 0;
    do {
      replacement.append(hidden(value.substring(start, quote.start()))).append(quote.group());
      start = quote.end();
    } while (quote.find());
    return new SecurityScan.Redaction(
        value, replacement.append(hidden(value.substring(start))).toString());
  }

  private static String hidden(String run) {
    return run.isEmpty() ? "" : marker("…, " + run.codePointCount(0, run.length()) + " chars");
  }

  static String marker(String redacted) {
    return "[redacted: " + redacted + "]";
  }

  /** How a file writes an assignment, which says whether a value without quotes is a value. */
  private enum AssignmentStyle {
    /** A program: what stands after the operator without quotes is code. */
    SOURCE,
    /** Configuration as code: a bare value may be a call or an index expression. */
    EXPRESSION,
    NETRC,
    /** Any other file: {@code .env}, {@code .npmrc}, YAML, properties, a shell script, no name. */
    PLAIN;

    static AssignmentStyle of(String filename) {
      var name =
          filename
              .substring(filename.replace('\\', '/').lastIndexOf('/') + 1)
              .toLowerCase(Locale.ROOT);
      if (NETRC_NAMES.contains(name)) {
        return NETRC;
      }
      var extension = name.substring(name.lastIndexOf('.') + 1);
      if (ReviewDimensionRouter.SOURCE_EXTENSIONS.contains(extension) && name.indexOf('.') > 0) {
        return SOURCE;
      }
      return EXPRESSION_EXTENSIONS.contains(extension) ? EXPRESSION : PLAIN;
    }
  }
}
