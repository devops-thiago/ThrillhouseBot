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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #932: a finding whose anchor the security scan redacted is still located — its redacted form is
 * matched against the diff line, and the literal is never needed to do it.
 */
class RedactedAnchorTest {

  private final FakeCredentials fake = new FakeCredentials(932);

  private static FileDiff added(String name, String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return new FileDiff(name, "added", lines.length, 0, lines.length, sb.toString());
  }

  /** The line as the scan's scrub stores it in a model finding's anchor. */
  private static String scrubbed(String line, FileDiff file) {
    var result = new SecurityScan(true, false, 3.5, List.of()).scan(List.of(file));
    return SecurityScan.Scrubber.of(result.redactions(), 3.5).scrub(line);
  }

  @Test
  void aLineWithNoMarkerMatchesOnlyItself() {
    var matcher = RedactedAnchor.lineMatcher("return total;");
    assertTrue(matcher.test("return total;"));
    assertFalse(matcher.test("return total + 1;"));
  }

  @Test
  void aScrubbedAssignmentMatchesTheLineItWasScrubbedFrom() {
    var value = fake.genericSecret(40);
    var line = "var apiToken string = \"" + value + "\"";
    var anchor = scrubbed(line, added("config.go", line));

    assertNotEquals(line, anchor);
    assertFalse(anchor.contains(value.substring(4)), "the stored anchor carries no literal");
    assertTrue(RedactedAnchor.lineMatcher(anchor).test(line));
  }

  @Test
  void aScrubbedKnownFormatMatchesTheLineItWasScrubbedFrom() {
    var token = fake.githubToken();
    var line = "GITHUB_TOKEN=" + token;
    var anchor = scrubbed(line, added("deploy/.env", line));

    assertEquals("GITHUB_TOKEN=[redacted: ghp_…, 40 chars]", anchor);
    assertTrue(RedactedAnchor.lineMatcher(anchor).test(line));
  }

  @Test
  void aMarkerForAValueLongerThanFourDigitsOfCharactersIsRecognized() {
    // A JWT has no length cap; a redaction of 12,000 characters must still read as a marker.
    var value = "eyJh" + "a".repeat(11_996);
    var line = "TOKEN=" + value;
    var anchor = "TOKEN=[redacted: eyJh…, 12000 chars]";

    assertTrue(RedactedAnchor.lineMatcher(anchor).test(line));
    assertFalse(RedactedAnchor.lineMatcher(anchor).test("TOKEN=other"));
  }

  @Test
  void everyRulesRedactedFormIsRecognized() {
    // The marker's prefix cap is SecretScanner's own, so no rule can show a prefix it misses.
    var value = fake.alnum(60);
    for (var rule : SecurityRule.values()) {
      if (rule.category() != SecurityRule.Category.SECRET || rule == SecurityRule.PRIVATE_KEY) {
        continue;
      }
      var marker =
          "[redacted: " + SecretScanner.redact(new SecretScanner.Hit(rule, value, null)) + "]";
      assertTrue(RedactedAnchor.lineMatcher("k = " + marker).test("k = " + value), rule.name());
    }
  }

  @Test
  void theMarkerStandsOnlyForAValueOfItsPrefixAndLength() {
    var matcher = RedactedAnchor.lineMatcher("key = \"[redacted: zKXq…, 10 chars]\";");

    assertTrue(matcher.test("key = \"zKXq123456\";"));
    assertFalse(matcher.test("key = \"zKXq1234567\";"), "one character too long");
    assertFalse(matcher.test("key = \"zKXq12345\";"), "one character too short");
    assertFalse(matcher.test("key = \"aKXq123456\";"), "a different prefix");
    assertFalse(matcher.test("key = \"zKXq12 456\";"), "a value never spans whitespace");
    assertFalse(matcher.test("other = \"zKXq123456\";"), "the text around it must match");
  }

  @Test
  void aValueShownWithNoPrefixStillMatchesByLength() {
    var matcher = RedactedAnchor.lineMatcher("pw: '[redacted: …, 7 chars]'");
    assertTrue(matcher.test("pw: 'a1b2c3d'"));
    assertFalse(matcher.test("pw: 'a1b2c3'"));
  }

  @Test
  void privateKeyMaterialMatchesABase64Run() {
    var body = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7";
    var matcher = RedactedAnchor.lineMatcher("\"" + SecurityScan.PEM_MATERIAL_REDACTION + "\\n\"");
    assertTrue(matcher.test("\"" + body + "\\n\""));
    assertFalse(matcher.test("\"short\\n\""));
  }

  @Test
  void aMalformedMarkerIsLiteralText() {
    var anchor = "x = \"[redacted: abcd…, 2 chars]\"";
    var matcher = RedactedAnchor.lineMatcher(anchor);
    assertTrue(matcher.test(anchor));
    assertFalse(matcher.test("x = \"ab\""));
  }

  @Test
  void aRedactedAnchorLocatesItsFindingAndItsSuggestionRange() {
    var value = fake.genericSecret(40);
    var line = "static const char API_TOKEN[] = \"" + value + "\";";
    var file = added("src/client.c", "#include \"client.h\"", line, "int main(void);");
    var resolver = new DiffLineResolver(Map.of(file.filename(), file.patch()));
    var anchor = scrubbed(line, file);

    assertTrue(resolver.isFindingPresent("src/client.c", anchor));
    var range = resolver.resolveSuggestionRange("src/client.c", "#include \"client.h\"\n" + anchor);
    assertTrue(range.isPresent());
    assertEquals(1, range.get().startLine());
    assertEquals(2, range.get().endLine());

    // Once the line is gone from the diff, the redacted anchor no longer reads as present.
    var fixed = added("src/client.c", "#include \"client.h\"", "int main(void);");
    assertFalse(
        new DiffLineResolver(Map.of(fixed.filename(), fixed.patch()))
            .isFindingPresent("src/client.c", anchor));
  }

  private static final String KEY = SecurityScan.PEM_MATERIAL_REDACTION;

  @Test
  void keyMaterialMarkersSideBySideStandForOneRunOfBothLengths() {
    var matcher = RedactedAnchor.lineMatcher("k: " + KEY + KEY + ";");

    assertTrue(matcher.test("k: " + "A".repeat(80) + ";"));
    assertTrue(matcher.test("k: " + "A".repeat(200) + ";"));
    assertFalse(matcher.test("k: " + "A".repeat(79) + ";"), "each marker is 40 characters or more");
  }

  @Test
  void keyMaterialIsLettersDigitsAndTheThreeBase64SignsOnly() {
    var matcher = RedactedAnchor.lineMatcher("k: " + KEY + ";");
    var run = "AZaz09+/=".repeat(5);

    assertTrue(matcher.test("k: " + run + ";"));
    // One character from each side of every range, and the signs next to the three that count.
    for (var other : "@[`{/:.,-*<>_~ \u00E9".replace("/", "").toCharArray()) {
      var broken = run.substring(0, 20) + other + run.substring(21);
      assertFalse(matcher.test("k: " + broken + ";"), "key material holding " + other);
    }
  }

  @Test
  void textEndingOnHalfAPairIsNotTheFirstHalfOfAPairInTheLine() {
    var matcher = RedactedAnchor.lineMatcher("\uD83D[redacted: \u2026, 1 chars]");

    assertTrue(matcher.test("\uD83Dx"), "half a pair, then one character");
    assertTrue(matcher.test("\uD83D\uD83D"), "half a pair twice is two characters");
    assertFalse(matcher.test("\uD83D\uDE00"), "a whole pair is one character, not text and one");
    assertFalse(matcher.test("\uD83D"), "the text alone leaves the value nothing");
  }

  @Test
  void keyMaterialMayBeFollowedByTextOrAValueOfItsOwnCharacters() {
    var beforeText = RedactedAnchor.lineMatcher(KEY + "AB" + KEY + "AB");
    assertTrue(beforeText.test("A".repeat(40) + "AB" + "A".repeat(40) + "AB"));
    assertTrue(beforeText.test("A".repeat(60) + "B" + "A".repeat(50) + "AB"));
    assertFalse(beforeText.test("A".repeat(41) + "B" + "A".repeat(39) + "AB"));

    var beforeValue = RedactedAnchor.lineMatcher(KEY + "[redacted: AB…, 5 chars]-" + KEY);
    assertTrue(beforeValue.test("A".repeat(40) + "ABxyz-" + "A".repeat(40)));
    assertTrue(beforeValue.test("A".repeat(50) + "ABA-z-" + "A".repeat(40)));
    assertFalse(beforeValue.test("A".repeat(40) + "ABxy-" + "A".repeat(40)));
  }

  @Test
  void aValueIsCountedInCodePointsAndHoldsNoAsciiWhitespaceOrQuote() {
    var matcher = RedactedAnchor.lineMatcher("[redacted: …, 3 chars]");

    assertTrue(matcher.test("a😀b"), "a pair is one character");
    assertTrue(matcher.test("a b"), "a no-break space is not the scrub's whitespace");
    assertFalse(matcher.test("a\tb"));
    assertFalse(matcher.test("a`b"));
    assertFalse(matcher.test("ab"));
    assertFalse(RedactedAnchor.lineMatcher("x[redacted: …, 999999999 chars]").test("xabc"));
  }

  /**
   * Lines of one base64 character against anchors of many key material markers. The pattern these
   * were once compiled to tried every way the markers could share the run.
   */
  @ParameterizedTest
  @MethodSource("anchorsOfManyMarkers")
  void aLongLineIsReadOncePerMarker(String unit, String closing) {
    var matcher = RedactedAnchor.lineMatcher(unit.repeat(12) + closing);
    var run = "A".repeat(20_000);

    assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(10), () -> matcher.test(run + "?")));
    assertEquals(
        closing.isEmpty() || closing.equals("A"),
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> matcher.test(run)));
  }

  /**
   * Long stretches of text between markers, against a line that is one run of the text's own
   * character: after a marker the text can start almost anywhere in the line, and it was once
   * compared whole at each of those places.
   */
  @Test
  void aLongTextBetweenMarkersIsLookedForInOnePassOfTheLine() {
    var text = "A".repeat(100_000);
    var matcher = RedactedAnchor.lineMatcher((KEY + text).repeat(6));
    var run = "A".repeat(1_000_000);

    assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(10), () -> matcher.test(run)));
    assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(10), () -> matcher.test(run + "?")));
    assertFalse(
        assertTimeoutPreemptively(
            Duration.ofSeconds(10), () -> matcher.test("A".repeat(6 * 100_040 - 1))));
    // Text that overlaps itself is found at every place it starts, not only after the last find.
    var overlapping = RedactedAnchor.lineMatcher(KEY + "ABAB" + KEY);
    assertTrue(overlapping.test("A".repeat(40) + "BABAB" + "A".repeat(40)));
    assertTrue(overlapping.test("A".repeat(38) + "ABABAB" + "A".repeat(40)));
    assertFalse(overlapping.test("A".repeat(40) + "BABA" + "A".repeat(40)));
  }

  /**
   * An anchor of more pieces than 64 was once read as text, so it matched only a line that was the
   * anchor itself and never the line it was scrubbed from. It is read by its markers like any
   * other, and a line that repeats the anchor's own text is not what a marker stands for.
   */
  @Test
  void anAnchorOfMoreThan64PiecesIsReadByItsMarkersLikeAShorterOne() {
    var unit = "x[redacted: \u2026, 1 chars]";

    for (int units : new int[] {32, 33, 500}) {
      var anchor = unit.repeat(units);
      assertTrue(RedactedAnchor.lineMatcher(anchor).test("xa".repeat(units)), units + " markers");
      assertFalse(RedactedAnchor.lineMatcher(anchor).test("xa".repeat(units - 1)));
      assertFalse(RedactedAnchor.lineMatcher(anchor).test("xa".repeat(units + 1)));
      assertFalse(RedactedAnchor.lineMatcher(anchor).test(anchor), "the anchor's own text");
    }
  }

  private static int markersIn(String anchor) {
    return anchor.split("\\[redacted", -1).length - 1;
  }

  /**
   * #932 for a line of many secrets: the scrub writes one marker for each, and the line is still
   * the one its anchor names. A one-line list of tokens is such a line.
   */
  @Test
  void aLineOfManyRedactedValuesIsLocatedFromItsScrubbedAnchor() {
    var tokens = Stream.generate(fake::githubToken).limit(30).toList();
    var line = "TOKENS = [\"" + String.join("\", \"", tokens) + "\"]";
    var file = added("deploy/tokens.py", "import os", line, "print(TOKENS)");
    var anchor = scrubbed(line, file);

    assertEquals(30, markersIn(anchor), anchor);
    tokens.forEach(token -> assertFalse(anchor.contains(token.substring(4)), anchor));
    assertTrue(RedactedAnchor.lineMatcher(anchor).test(line));
    var resolver = new DiffLineResolver(Map.of(file.filename(), file.patch()));
    assertTrue(resolver.isFindingPresent(file.filename(), anchor));
    var range = resolver.resolveSuggestionRange(file.filename(), "import os\n" + anchor);
    assertEquals(2, range.orElseThrow().endLine());
    // The line gone, or one of its values replaced by a shorter one, is not the line any more.
    var shorter = line.replace(tokens.get(17), tokens.get(17).substring(0, 39));
    assertFalse(RedactedAnchor.lineMatcher(anchor).test(shorter));
    var fixed = added("deploy/tokens.py", "import os", shorter, "print(TOKENS)");
    assertFalse(
        new DiffLineResolver(Map.of(fixed.filename(), fixed.patch()))
            .isFindingPresent(file.filename(), anchor));
  }

  /** Every marker of a long anchor still stands only for a value of its prefix and length. */
  @Test
  void anAnchorOfManyMarkersStillHoldsEachOneToItsPrefixLengthAndSurroundingText() {
    var anchor = new StringBuilder("keys:");
    var line = new StringBuilder("keys:");
    for (int i = 0; i < 40; i++) {
      anchor
          .append(" k")
          .append(i)
          .append("=[redacted: ab")
          .append(i % 10)
          .append("\u2026, 9 chars]");
      line.append(" k").append(i).append("=ab").append(i % 10).append("zzzzzz");
    }
    var matcher = RedactedAnchor.lineMatcher(anchor.toString());
    var good = line.toString();

    assertTrue(matcher.test(good));
    for (int i : new int[] {0, 21, 22, 39}) {
      var value = " k" + i + "=ab" + (i % 10) + "zzzzzz";
      assertTrue(good.contains(value));
      assertFalse(matcher.test(good.replace(value, value + "z")), "value " + i + " too long");
      assertFalse(
          matcher.test(good.replace(value, value.substring(0, value.length() - 1))),
          "value " + i + " too short");
      assertFalse(
          matcher.test(good.replace(value, " k" + i + "=xb" + (i % 10) + "zzzzzz")),
          "value " + i + " with another prefix");
      assertFalse(
          matcher.test(good.replace(value, " k" + i + "=ab" + (i % 10) + "zz zzz")),
          "value " + i + " holding a blank");
      assertFalse(
          matcher.test(good.replace(value, " K" + i + "=ab" + (i % 10) + "zzzzzz")),
          "other text before value " + i);
    }
    assertFalse(matcher.test(good + ";"), "text after the last value");
    assertFalse(matcher.test(good.substring(1)), "text missing before the first");
  }

  /**
   * A private key written on one line, as a JSON key file holds it: every base64 run of its body is
   * a marker, and a 4096-bit key has about fifty of them.
   */
  @Test
  void aPrivateKeyOnOneLineIsLocatedFromItsScrubbedAnchor() {
    var body = Stream.generate(fake::pemBodyLine).limit(52).toList();
    var line =
        "\"private_key\": \""
            + FakeCredentials.pemHeader("")
            + "\\n"
            + String.join("\\n", body)
            + "\\n-----END\",";
    var file = added("deploy/key.json", "{", line, "}");
    var anchor = scrubbed(line, file);

    assertEquals(52, markersIn(anchor), anchor);
    assertTrue(RedactedAnchor.lineMatcher(anchor).test(line));
    assertTrue(
        new DiffLineResolver(Map.of(file.filename(), file.patch()))
            .isFindingPresent(file.filename(), anchor));
    assertFalse(
        RedactedAnchor.lineMatcher(anchor)
            .test(line.replace(body.get(30), "tooShortForKeyMaterial")));
    assertFalse(RedactedAnchor.lineMatcher(anchor).test(line.replace(body.get(30) + "\\n", "")));
  }

  /**
   * Anchors of up to 150 value markers and the text between them read as the former pattern read
   * them. A few hold key material: the former pattern tried every way two such markers could share
   * a run, so it is not asked about many.
   */
  @Test
  void randomAnchorsOfManyMarkersMatchTheLinesTheirFormerPatternMatched() {
    var random = new Random(1561);
    String[] values = {
      "[redacted: \u2026, 2 chars]",
      "[redacted: A\u2026, 3 chars]",
      "[redacted: -\uD83D\uDE00\u2026, 4 chars]",
      "[redacted: AB\u2026, 2 chars]",
      "[redacted: \u2026, 0 chars]",
      "A",
      "-",
      "\"",
      " ",
      "\uD83D\uDE00",
      "\uD83D"
    };
    int matched = 0;
    int manyMarkers = 0;
    for (int round = 0; round < 4_000; round++) {
      var anchor = new StringBuilder();
      int pieces = 40 + random.nextInt(260);
      for (int piece = 0; piece < pieces; piece++) {
        anchor.append(values[random.nextInt(values.length)]);
      }
      if (round % 4 == 0) {
        anchor.insert(0, KEY + "-").append(KEY);
      }
      manyMarkers += markersIn(anchor.toString()) > 64 ? 1 : 0;
      var line = lineOfManyValuesFor(anchor.toString(), random);
      boolean expected = formerPattern(anchor.toString()).matcher(line).matches();
      matched += expected ? 1 : 0;

      assertEquals(
          expected,
          RedactedAnchor.lineMatcher(anchor.toString()).test(line),
          () -> "anchor <" + escaped(anchor) + "> line <" + escaped(line) + ">");
    }
    assertTrue(matched > 1_000, "the lines include many that match: " + matched);
    assertTrue(manyMarkers > 1_000, "many anchors hold more than 64 markers: " + manyMarkers);
  }

  private static final String[] VALUE_PIECES = {"A", "B", "-", "\uD83D\uDE00"};

  /**
   * The line a long anchor was scrubbed from, each value of the length its marker states, and in
   * half the rounds one character of it dropped, doubled or made a blank.
   */
  private static String lineOfManyValuesFor(String anchor, Random random) {
    var line = new StringBuilder();
    var marker = Pattern.compile("\\[redacted: (.*?)\u2026, (\\d) chars]|" + Pattern.quote(KEY));
    var found = marker.matcher(anchor);
    int last = 0;
    while (found.find()) {
      line.append(anchor, last, found.start());
      if (found.group(2) == null) {
        line.append("A".repeat(40 + random.nextInt(4)));
      } else {
        line.append(found.group(1));
        int rest = Integer.parseInt(found.group(2)) - found.group(1).length();
        for (int i = 0; i < rest; i++) {
          line.append(VALUE_PIECES[random.nextInt(VALUE_PIECES.length)]);
        }
      }
      last = found.end();
    }
    line.append(anchor, last, anchor.length());
    int at = random.nextInt(line.length());
    switch (random.nextInt(6)) {
      case 0 -> line.deleteCharAt(at);
      case 1 -> line.insert(at, line.charAt(at));
      case 2 -> line.setCharAt(at, ' ');
      default -> {
        // The line as it was scrubbed.
      }
    }
    return line.toString();
  }

  /** The shortest of several runs, in milliseconds: the run the machine disturbed least. */
  private static double millis(BooleanSupplier work) {
    long best = Long.MAX_VALUE;
    int answers = 0;
    for (int run = 0; run < 9; run++) {
      long start = System.nanoTime();
      answers += work.getAsBoolean() ? 1 : 0;
      best = Math.min(best, System.nanoTime() - start);
    }
    assertTrue(answers == 0 || answers == 9, "the same answer every run");
    return best / 1e6;
  }

  /**
   * What reading a diff line costs grows with the line and not with the line times the anchor's
   * markers: four times the markers on four times the line takes about four times as long, where
   * one pass of the line per marker would take sixteen.
   */
  @Test
  void aLineOfFourTimesTheValuesTakesAboutFourTimesAsLongToRead() {
    var unit = "k=[redacted: ab\u2026, 12 chars];";
    var value = "k=abzzzzzzzzzz;";
    int small = 5_000;
    var few = RedactedAnchor.lineMatcher(unit.repeat(small));
    var many = RedactedAnchor.lineMatcher(unit.repeat(4 * small));
    var shortLine = value.repeat(small);
    var longLine = value.repeat(4 * small);
    // The last value is one character short, so every piece before it is read first.
    var shortMiss = shortLine.substring(0, shortLine.length() - 2) + ";";
    var longMiss = longLine.substring(0, longLine.length() - 2) + ";";

    assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(20), () -> few.test(shortLine)));
    assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(20), () -> many.test(longLine)));
    assertFalse(few.test(shortMiss));
    assertFalse(many.test(longMiss));
    double base = millis(() -> few.test(shortLine) ^ few.test(shortMiss));
    double grown = millis(() -> many.test(longLine) ^ many.test(longMiss));
    assertTrue(grown < 10 * Math.max(base, 0.05), base + " ms grew to " + grown + " ms");
  }

  /**
   * The costliest anchor there is: key material markers with one of its own characters between
   * them, against one run of that character, where every marker can end almost anywhere. The line
   * is read a set number of times and then given up as another line, so the cost again grows with
   * the line alone.
   */
  @Test
  void anAnchorWhoseMarkersCanEndAnywhereIsGivenUpAfterASetNumberOfReadings() {
    int small = 1_000;
    var few = RedactedAnchor.lineMatcher((KEY + "A").repeat(small));
    var many = RedactedAnchor.lineMatcher((KEY + "A").repeat(4 * small));
    var shortRun = "A".repeat(41 * small + 7);
    var longRun = "A".repeat(4 * (41 * small + 7));

    assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(20), () -> few.test(shortRun)));
    assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(20), () -> many.test(longRun)));
    assertFalse(few.test(shortRun + "?"));
    double base = millis(() -> few.test(shortRun));
    double grown = millis(() -> many.test(longRun));
    assertTrue(grown < 10 * Math.max(base, 0.05), base + " ms grew to " + grown + " ms");
  }

  /**
   * Where giving up starts. An anchor of 64 pieces or fewer is always read to the end, as it was
   * when 64 pieces was the most an anchor could hold. Past that, markers that can each end in one
   * place cost nothing extra, and only the ones that can end anywhere use the readings up.
   */
  @Test
  void anAnchorIsGivenUpOnlyWhenItsMarkersUseUpTheReadingsOfTheLine() {
    var run = "A".repeat(100_000);

    assertTrue(RedactedAnchor.lineMatcher((KEY + "A").repeat(32)).test(run), "64 pieces");
    assertFalse(RedactedAnchor.lineMatcher((KEY + "A").repeat(32)).test(run + "?"));
    assertFalse(
        RedactedAnchor.lineMatcher((KEY + "A").repeat(80)).test(run),
        "160 pieces that can each end anywhere in the run: not read to the end");
    // A piece costs one reading of a character even when it reads none.
    var none = "[redacted: \u2026, 0 chars]";
    assertTrue(RedactedAnchor.lineMatcher("x" + none.repeat(100) + "y").test("xy"));
    assertFalse(RedactedAnchor.lineMatcher("x" + none.repeat(1_000) + "y").test("xy"));
    // More markers still, each ending where its run does.
    var separated = RedactedAnchor.lineMatcher((KEY + "-").repeat(400));
    assertTrue(separated.test(("A".repeat(250) + "-").repeat(400)));
    assertFalse(separated.test(("A".repeat(250) + "-").repeat(399) + "A".repeat(39) + "-"));
  }

  private static Stream<Arguments> anchorsOfManyMarkers() {
    return Stream.of(
        Arguments.of(KEY, ""),
        Arguments.of(KEY, "!"),
        Arguments.of(KEY + "A", ""),
        Arguments.of(KEY + "[redacted: A…, 3 chars]", "A"),
        Arguments.of(KEY + "[redacted: …, 0 chars]", "!"));
  }

  /** The pattern an anchor line was compiled to before it was matched piece by piece. */
  private static Pattern formerPattern(String anchorLine) {
    var marker =
        Pattern.compile(
                "\\[redacted: (.{0,"
                    + SecretScanner.REDACTED_PREFIX
                    + "}?)…, (\\d{1,9}) chars]|"
                    + Pattern.quote(KEY))
            .matcher(anchorLine);
    var regex = new StringBuilder();
    int last = 0;
    while (marker.find()) {
      String shape = "[A-Za-z0-9+/=]{40,}";
      if (marker.group(2) != null) {
        int rest = Integer.parseInt(marker.group(2)) - marker.group(1).length();
        shape = rest < 0 ? null : Pattern.quote(marker.group(1)) + "[^\\s\"'`]{" + rest + "}";
      }
      if (shape != null) {
        regex.append(Pattern.quote(anchorLine.substring(last, marker.start()))).append(shape);
        last = marker.end();
      }
    }
    return Pattern.compile(regex.append(Pattern.quote(anchorLine.substring(last))).toString());
  }

  private static final String[] ANCHOR_PIECES = {
    KEY,
    KEY,
    "[redacted: …, 2 chars]",
    "[redacted: A…, 3 chars]",
    "[redacted: -😀…, 4 chars]",
    "[redacted: AB…, 1 chars]",
    "[redacted: …, 0 chars]",
    "[redacted: \uDE00…, 2 chars]",
    "A",
    "AA",
    "-",
    "\"",
    " ",
    " ",
    "😀",
    "\uD83D",
    "\uDE00"
  };

  private static final String[] LINE_PIECES = {
    "A", "A", "AA", "-", "\"", " ", " ", "😀", "\uD83D", "\uDE00", "B", "\t"
  };

  /** A line the anchor could have been scrubbed from, or one close to it. */
  private static String lineFor(String anchor, Random random) {
    var line = new StringBuilder();
    var marker = Pattern.compile("\\[redacted: (.*?)…, (\\d) chars]|" + Pattern.quote(KEY));
    var found = marker.matcher(anchor);
    int last = 0;
    while (found.find()) {
      line.append(anchor, last, found.start());
      if (found.group(2) == null) {
        line.append("A".repeat(38 + random.nextInt(6)));
      } else {
        line.append(found.group(1));
        int rest = Integer.parseInt(found.group(2)) - found.group(1).length();
        for (int i = 0; i < rest + random.nextInt(3) - 1; i++) {
          line.append(LINE_PIECES[random.nextInt(LINE_PIECES.length)]);
        }
      }
      last = found.end();
    }
    line.append(anchor, last, anchor.length());
    if (random.nextInt(4) == 0 && !line.isEmpty()) {
      line.setCharAt(random.nextInt(line.length()), 'A');
    }
    return line.toString();
  }

  /**
   * Every anchor of up to three pieces that are half a pair, a whole pair, a letter or a value
   * marker, against every line of up to four halves, letters and blanks: each reads as the former
   * pattern read it. That pattern compared code points, so half a pair in the anchor was never the
   * first half of a whole pair in the line, and a value's count was a count of code points.
   */
  @Test
  void halfPairsAndPairsAreReadAsTheFormerPatternReadThem() {
    var high = "\uD83D";
    var whole = "\uD83D\uDE00";
    var anchorWithHalfBeforeAValue = high + "[redacted: \u2026, 1 chars]";
    assertFalse(formerPattern(anchorWithHalfBeforeAValue).matcher(whole).matches());
    assertTrue(formerPattern(anchorWithHalfBeforeAValue).matcher(high + whole).matches());
    assertTrue(formerPattern("[redacted: \u2026, 2 chars]").matcher("a" + whole).matches());
    assertFalse(formerPattern("[redacted: \u2026, 3 chars]").matcher("a" + whole).matches());

    String[] pieces = {
      high,
      "\uDE00",
      whole,
      "x",
      "[redacted: \u2026, 1 chars]",
      "[redacted: \u2026, 2 chars]",
      "[redacted: " + high + "\u2026, 2 chars]",
      "[redacted: x" + high + "\u2026, 3 chars]"
    };
    char[] alphabet = {'\uD83D', '\uDE00', 'x', ' '};
    var lines = new ArrayList<String>();
    for (int length = 0; length <= 4; length++) {
      for (int code = 0; code < 1 << (2 * length); code++) {
        var chars = new char[length];
        for (int at = 0; at < length; at++) {
          chars[at] = alphabet[(code >> (2 * at)) & 3];
        }
        lines.add(new String(chars));
      }
    }
    int matched = 0;
    for (int code = 0; code < pieces.length * pieces.length * pieces.length; code++) {
      // Anchors of one, two and three pieces; a code past the count's range is another count's.
      for (int count = 1; count <= 3; count++) {
        var anchor = new StringBuilder();
        int rest = code;
        for (int piece = 0; piece < count; piece++) {
          anchor.append(pieces[rest % pieces.length]);
          rest /= pieces.length;
        }
        if (rest != 0) {
          continue;
        }
        var former = formerPattern(anchor.toString());
        var matcher = RedactedAnchor.lineMatcher(anchor.toString());
        for (var line : lines) {
          boolean expected = former.matcher(line).matches();
          matched += expected ? 1 : 0;
          assertEquals(
              expected,
              matcher.test(line),
              () -> "anchor <" + escaped(anchor) + "> line <" + escaped(line) + ">");
        }
      }
    }
    assertTrue(matched > 500, "the lines include many that match: " + matched);
  }

  /** {@code text} with what a report could not show (half a pair, a tab) written as its code. */
  private static String escaped(CharSequence text) {
    return text.chars()
        .mapToObj(c -> c > ' ' && c < 127 ? String.valueOf((char) c) : "\\u%04X".formatted(c))
        .collect(Collectors.joining());
  }

  @Test
  void randomAnchorsMatchTheLinesTheirFormerPatternMatched() {
    var random = new Random(932);
    int matched = 0;
    for (int round = 0; round < 40_000; round++) {
      var anchor = new StringBuilder();
      int pieces = 1 + random.nextInt(6);
      for (int piece = 0; piece < pieces; piece++) {
        anchor.append(ANCHOR_PIECES[random.nextInt(ANCHOR_PIECES.length)]);
      }
      var line = lineFor(anchor.toString(), random);
      boolean expected = formerPattern(anchor.toString()).matcher(line).matches();
      matched += expected ? 1 : 0;

      assertEquals(
          expected,
          RedactedAnchor.lineMatcher(anchor.toString()).test(line),
          () -> "anchor <" + escaped(anchor) + "> line <" + escaped(line) + ">");
    }
    assertTrue(matched > 4_000, "the lines include many that match: " + matched);
  }
}
