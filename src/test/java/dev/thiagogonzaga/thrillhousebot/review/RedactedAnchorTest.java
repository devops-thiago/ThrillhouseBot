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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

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
    return FileDiff.builder(name)
        .status("added")
        .additions(lines.length)
        .changes(lines.length)
        .patch(sb.toString())
        .build();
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

  /** The line a generic value stands on, and the anchor the scrub stores for it. */
  private static void assertLocated(String value) {
    var line = "apiToken = \"" + value + "\"";
    var anchor = SecretScanner.redactAssignedLiterals(line, 3.5);

    assertNotEquals(line, anchor, "the value is redacted");
    assertTrue(RedactedAnchor.lineMatcher(anchor).test(line), anchor);
    assertFalse(RedactedAnchor.lineMatcher(anchor).test("apiToken = \"" + value + "x\""), anchor);
  }

  @Test
  void aValueWithASupplementaryCharacterInItsPrefixIsLocated() {
    // #1563: cut in UTF-16 chars, the prefix ended on the first half of the emoji's pair.
    var value = "zK9\uD83D\uDD11" + fake.genericSecret(31);
    assertLocated(value);

    var redacted =
        SecretScanner.redact(new SecretScanner.Hit(SecurityRule.GENERIC_SECRET, value, "k"));
    assertTrue(redacted.startsWith("zK9\uD83D\uDD11…, 35 chars"), redacted);
  }

  @Test
  void aValueWithASupplementaryCharacterAfterItsPrefixIsLocated() {
    // #1563: stated in UTF-16 chars, the length was one more than the code points matched.
    assertLocated(fake.genericSecret(20) + "\uD83D\uDD11" + fake.genericSecret(14));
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
   * were once compiled to tried every way the markers could share the run; each piece now reads the
   * line once at most, so the line costs no more readings than the anchor has pieces.
   */
  @ParameterizedTest
  @MethodSource("anchorsOfManyMarkers")
  void aLongLineIsReadOncePerMarker(String unit, String closing) {
    var matcher = RedactedAnchor.lineMatcher(unit.repeat(12) + closing);
    var run = "A".repeat(20_000);
    // Three pieces at most for each of the twelve units, and the closing text.
    long onceEach = 37L * (run.length() + 2);

    var other = matcher.read(run + "?");
    assertFalse(other.matched());
    assertFalse(other.gaveUp());
    assertTrue(other.spent() <= onceEach, other.spent() + " for 37 pieces at most");
    var read = matcher.read(run);
    assertEquals(closing.isEmpty() || closing.equals("A"), read.matched());
    assertFalse(read.gaveUp());
    assertTrue(read.spent() <= onceEach, read.spent() + " for 37 pieces at most");
  }

  /**
   * Long stretches of text between markers, against a line that is one run of the text's own
   * character: after a marker the text can start almost anywhere in the line, and it was once
   * compared whole at each of those places, the line's length times the text's. It is looked for in
   * one pass, so each of the twelve pieces costs one reading of the line at most.
   */
  @Test
  void aLongTextBetweenMarkersIsLookedForInOnePassOfTheLine() {
    var text = "A".repeat(100_000);
    var matcher = RedactedAnchor.lineMatcher((KEY + text).repeat(6));
    var run = "A".repeat(1_000_000);
    long onceEach = 12L * (run.length() + 2);

    var read = matcher.read(run);
    assertTrue(read.matched());
    assertTrue(read.spent() <= onceEach, read.spent() + " for 12 pieces at most");
    assertEquals(new RedactedAnchor.Read(false, 0, false), matcher.read(run + "?"));
    var tooShort = matcher.read("A".repeat(6 * 100_040 - 1));
    assertFalse(tooShort.matched());
    assertTrue(tooShort.spent() <= onceEach, tooShort.spent() + " for 12 pieces at most");
    // Text that overlaps itself is found at every place it starts, not only after the last find.
    var overlapping = RedactedAnchor.lineMatcher(KEY + "ABAB" + KEY);
    assertTrue(overlapping.test("A".repeat(40) + "BABAB" + "A".repeat(40)));
    assertTrue(overlapping.test("A".repeat(38) + "ABABAB" + "A".repeat(40)));
    assertFalse(overlapping.test("A".repeat(40) + "BABA" + "A".repeat(40)));
  }

  /**
   * An anchor of more pieces than 64 was once read as text, so it matched only a line that was the
   * anchor itself and never the line it was scrubbed from. It is read by its markers like any
   * other.
   */
  @Test
  void anAnchorOfMoreThan64PiecesIsReadByItsMarkersLikeAShorterOne() {
    var unit = "x[redacted: \u2026, 1 chars]";

    for (int units : new int[] {32, 33, 500}) {
      var anchor = unit.repeat(units);
      assertTrue(RedactedAnchor.lineMatcher(anchor).test("xa".repeat(units)), units + " markers");
      assertFalse(RedactedAnchor.lineMatcher(anchor).test("xa".repeat(units - 1)));
      assertFalse(RedactedAnchor.lineMatcher(anchor).test("xa".repeat(units + 1)));
      assertTrue(RedactedAnchor.lineMatcher(anchor).test(anchor), "a line that is the anchor");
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
      boolean expected = readAsBefore(anchor.toString(), line);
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

  /**
   * What reading a diff line costs is counted, not timed. A line of redacted values and the text
   * between them is read once: each piece costs one and the characters it stands for, so the line
   * costs its length and its pieces, at any size. One pass of the line for each marker would cost
   * the two multiplied.
   */
  @ParameterizedTest
  @ValueSource(ints = {1, 50, 5_000, 20_000})
  void aLineOfRedactedValuesCostsItsLengthAndOneForEachPiece(int values) {
    var matcher = RedactedAnchor.lineMatcher("k=[redacted: ab\u2026, 12 chars];".repeat(values));
    var line = "k=abzzzzzzzzzz;".repeat(values);
    // "k=" or ";k=", the shown prefix and the value, for each marker, and the last ";".
    int pieces = 3 * values + 1;

    var read = matcher.read(line);
    assertTrue(read.matched());
    assertEquals(line.length() + pieces, read.spent());
    // The last value is one character short: every piece before it is read first.
    var miss = matcher.read(line.substring(0, line.length() - 2) + ";");
    assertFalse(miss.matched());
    assertEquals(line.length() - 1 + pieces, miss.spent(), "read to its end, one character short");
    assertEquals(0, matcher.read("other").spent(), "told apart by how it starts");
  }

  /** The most one line may cost before it is given up: the readings of the line. */
  private static long mostFor(String line) {
    return (long) RedactedAnchor.MAX_READINGS * (line.length() + 2);
  }

  /**
   * The costliest anchor there is: key material markers with one of its own characters between
   * them, against one run of that character, where every marker can end almost anywhere. The line
   * is read a set number of times and then given up, so what it costs is bounded by the line alone:
   * the cap, and the one piece that was being read when it was reached. Giving up is told apart
   * from a line that is another line.
   */
  @ParameterizedTest
  @ValueSource(ints = {100, 1_000, 4_000})
  void anAnchorWhoseMarkersCanEndAnywhereIsGivenUpAfterASetNumberOfReadings(int markers) {
    var run = "A".repeat(41 * markers + 7);

    var matcher = RedactedAnchor.lineMatcher((KEY + "A").repeat(markers));
    assertFalse(matcher.gaveUp());
    var read = matcher.read(run);

    assertFalse(read.matched(), "the pieces would fit, read to the end");
    assertTrue(read.gaveUp());
    assertTrue(matcher.gaveUp(), "and the matcher says so to whoever searched with it");
    var ruledOut = matcher.read(run + "?");
    assertEquals(new RedactedAnchor.Read(false, 0, false), ruledOut, "told apart by how it ends");
    assertTrue(read.spent() > mostFor(run), read.spent() + " is past the cap, so it stopped");
    assertTrue(
        read.spent() <= mostFor(run) + run.length() + 2,
        read.spent() + " is the cap and one piece at most");
  }

  /**
   * The quote's lines are only told apart at its carriage return, so the first search meets none.
   */
  @Test
  void aLineGivenUpInTheSearchAtEveryLineBreakHoldsTheFindingToo() {
    var run = "A".repeat(41_007);
    var quote = "x();\r" + (KEY + "A").repeat(1_000);

    for (var last : List.of(run, run + "?")) {
      var resolver =
          new DiffLineResolver(
              Map.of(),
              List.of("src/A.java"),
              List.of("src/A.java"),
              path -> Optional.of(List.of("x();", last)),
              DiffLineResolver.RoundChanges.NONE);
      assertEquals(last.equals(run), resolver.isFindingPresent("src/A.java", quote));
    }
  }

  /**
   * What a matcher read of one line never changes what it reads of the next: each line is read
   * within its own cap, however many costly lines came before it.
   */
  @Test
  void aLineCostsTheSameHoweverManyCostlyLinesTheMatcherReadBeforeIt() {
    var matcher = RedactedAnchor.lineMatcher((KEY + "A").repeat(31) + KEY);
    var costly = "A".repeat(100_000);
    var itsLine = "A".repeat(31 * 41 + 40);

    var first = matcher.read(itsLine);
    assertTrue(first.matched());
    var costlyFirst = matcher.read(costly);
    for (int tried = 0; tried < 30; tried++) {
      assertEquals(costlyFirst, matcher.read(costly));
    }
    assertEquals(first, matcher.read(itsLine));
  }

  private static final String PEM_BODY =
      "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7VJTUt9Us8cKj";

  /** A file of {@code lines} beside a private key whose body line the scan redacts everywhere. */
  private static List<FileDiff> besideAPrivateKey(String... lines) {
    return List.of(
        added("keys/id.pem", FakeCredentials.pemHeader("RSA"), PEM_BODY, "-----END-----"),
        added("src/Legacy.java", lines));
  }

  /**
   * The scrub replaces a private key's body line wherever it occurs, also inside a longer base64
   * run on another line, so a scrubbed anchor can hold key material markers that all share one run.
   * Such a line may cost more than the cap and be given up. Giving a line up is not finding the
   * anchor's line gone: the finding is held as present, wherever its line stands among lines of the
   * same shape, and its quote is not placed.
   */
  @ParameterizedTest
  @ValueSource(ints = {8, 20, 31, 50, 64})
  void aLineTheScrubMadeCostlyIsPresentWhereverItStands(int repeats) {
    var line = "legacy = decode(" + (PEM_BODY + "A").repeat(repeats) + ");";
    var other = "legacy = decode(" + "A".repeat(41 * repeats - 1) + ");";
    var scan = new SecurityScan(true, false, 3.5, List.of()).scan(besideAPrivateKey(line));
    var anchor = SecurityScan.Scrubber.of(scan.redactions(), 3.5).scrub(line);
    assertEquals(repeats, markersIn(anchor), anchor);

    var read = RedactedAnchor.lineMatcher(anchor).read(line);
    assertTrue(read.matched() || read.gaveUp(), "found, or given up, never ruled out");
    assertTrue(read.spent() <= mostFor(line) + line.length() + 2, "within the cap and one piece");
    for (int before : new int[] {0, 1, 60, 500}) {
      for (int after : new int[] {0, 1}) {
        var lines = new ArrayList<String>(Collections.nCopies(before, other));
        lines.add(line);
        lines.addAll(Collections.nCopies(after, other));
        var file = added("src/Legacy.java", lines.toArray(String[]::new));
        var resolver = new DiffLineResolver(Map.of(file.filename(), file.patch()));
        assertTrue(
            resolver.isFindingPresent(file.filename(), anchor),
            repeats
                + " markers, after "
                + before
                + " lines of the same shape, last: "
                + (after == 0));
        if (!read.matched()) {
          assertTrue(resolver.locateQuote(file.filename(), anchor, before + 1).isEmpty());
        }
      }
    }
  }

  /**
   * A quote is placed on a line only when that line is known to be the only one. When the search
   * gave another line up, that line may hold the quote too: the finding is present, and nothing is
   * placed, on the head file's lines or among the removed ones.
   */
  @Test
  void aQuoteIsNotPlacedOnTheLineThatMatchedWhenAnotherLineWasGivenUp() {
    var anchor = "decode(" + (KEY + "A").repeat(50) + ")";
    var itsLine = "decode(" + "A".repeat(2_050) + ")";
    var costly = "decode(" + "A".repeat(200_000) + ")";
    var matcher = RedactedAnchor.lineMatcher(anchor);
    assertTrue(matcher.read(itsLine).matched());
    assertTrue(matcher.read(costly).gaveUp());

    // Counted over a whole file, the quote stands once only when no line was given up.
    assertTrue(DiffLineResolver.quotedOnceOn(anchor, List.of(itsLine, "x();", "y();"), 1));
    assertFalse(DiffLineResolver.quotedOnceOn(anchor, List.of(itsLine, "x();", costly), 1));

    var alone = added("src/Legacy.java", itsLine, "x();", "y();");
    var withCostly = added("src/Legacy.java", itsLine, "x();", costly);
    var placedAlone = new DiffLineResolver(Map.of(alone.filename(), alone.patch()));
    var resolver = new DiffLineResolver(Map.of(withCostly.filename(), withCostly.patch()));

    assertEquals(1, placedAlone.locateQuote(alone.filename(), anchor, 1).orElseThrow().startLine());
    assertTrue(resolver.isFindingPresent(withCostly.filename(), anchor));
    assertTrue(resolver.locateQuote(withCostly.filename(), anchor, 1).isEmpty());
    // A quote of two lines: its range is placed alone, and not beside a line given up.
    var twoLines = "x();\n" + anchor;
    var rangeAlone = added("src/Legacy.java", "x();", itsLine, "y();");
    var rangeWithCostly = added("src/Legacy.java", "x();", itsLine, "x();", costly);
    assertEquals(
        2,
        new DiffLineResolver(Map.of(rangeAlone.filename(), rangeAlone.patch()))
            .resolveSuggestionRange(rangeAlone.filename(), twoLines)
            .orElseThrow()
            .endLine());
    assertTrue(
        new DiffLineResolver(Map.of(rangeWithCostly.filename(), rangeWithCostly.patch()))
            .resolveSuggestionRange(rangeWithCostly.filename(), twoLines)
            .isEmpty());
    // Among removed lines: placed alone, and not beside a removed line given up.
    var removedAlone = "@@ -1,2 +1,1 @@\n-" + itsLine + "\n x();";
    var removedWithCostly = "@@ -1,3 +1,1 @@\n-" + itsLine + "\n x();\n-" + costly;
    assertTrue(
        new DiffLineResolver(Map.of("src/Legacy.java", removedAlone))
            .locateRemovedQuote("src/Legacy.java", anchor, 1)
            .isPresent());
    assertTrue(
        new DiffLineResolver(Map.of("src/Legacy.java", removedWithCostly))
            .locateRemovedQuote("src/Legacy.java", anchor, 1)
            .isEmpty());
  }

  /**
   * An anchor that is not in the diff is absent when every line was read to a verdict, and held
   * only when a line had to be given up.
   */
  @Test
  void anAbsentAnchorIsAbsentUnlessALineWasGivenUp() {
    var line = "legacy = decode(" + (PEM_BODY + "A").repeat(20) + ");";
    var scan = new SecurityScan(true, false, 3.5, List.of()).scan(besideAPrivateKey(line));
    var anchor = SecurityScan.Scrubber.of(scan.redactions(), 3.5).scrub(line);
    var ruledOut = added("src/Legacy.java", "legacy = encode(" + "A".repeat(900) + ");", "x();");
    var costly = added("src/Legacy.java", "legacy = decode(" + "A".repeat(200_000) + ");", "x();");

    assertFalse(
        new DiffLineResolver(Map.of(ruledOut.filename(), ruledOut.patch()))
            .isFindingPresent(ruledOut.filename(), anchor),
        "no line starts as the anchor does");
    assertFalse(
        new DiffLineResolver(Map.of(ruledOut.filename(), ruledOut.patch()))
            .isFindingPresent(ruledOut.filename(), "legacy = decode([redacted: ab…, 9 chars]);"),
        "a value marker is read to a verdict on every line");
    var short_ = added("src/Legacy.java", "legacy = decode(" + "A".repeat(700) + ");");
    assertFalse(
        new DiffLineResolver(Map.of(short_.filename(), short_.patch()))
            .isFindingPresent(short_.filename(), anchor),
        "too short for twenty markers: ruled out within the cap");
    var manyLine = "legacy = decode(" + (PEM_BODY + "A").repeat(50) + ");";
    var many =
        SecurityScan.Scrubber.of(
                new SecurityScan(true, false, 3.5, List.of())
                    .scan(besideAPrivateKey(manyLine))
                    .redactions(),
                3.5)
            .scrub(manyLine);
    var held = new DiffLineResolver(Map.of(costly.filename(), costly.patch()));
    assertTrue(
        RedactedAnchor.lineMatcher(many)
            .read("legacy = decode(" + "A".repeat(200_000) + ");")
            .gaveUp());
    assertTrue(held.isFindingPresent(costly.filename(), many), "a line was given up: held");
    assertFalse(
        held.isFindingPresent("src/Other.java", many), "another file's lines were never read");
  }

  /**
   * A line of redacted values or of a private key's runs costs a reading or two, and the same
   * however often the matcher is tried: here a thousand times on that line and on lines one
   * character off it.
   */
  @Test
  void aScrubbedLineIsFoundWhereverInAPatchItStands() {
    var tokens = Stream.generate(fake::githubToken).limit(100).toList();
    var tokenLine = "TOKENS = [\"" + String.join("\", \"", tokens) + "\"]";
    var body = Stream.generate(fake::pemBodyLine).limit(52).toList();
    var keyLine =
        "\"private_key\": \""
            + FakeCredentials.pemHeader("")
            + "\\n"
            + String.join("\\n", body)
            + "\\n-----END\",";
    for (var line : List.of(tokenLine, keyLine)) {
      var matcher = RedactedAnchor.lineMatcher(scrubbed(line, added("deploy/secrets", line)));
      var first = matcher.read(line);
      assertTrue(first.matched());
      assertTrue(first.spent() <= 2L * (line.length() + 2), "a reading or two: " + first.spent());
      for (int tried = 0; tried < 1_000; tried++) {
        assertFalse(matcher.test(line.substring(0, line.length() - 3) + "x\","));
        assertEquals(first, matcher.read(line));
      }
    }
  }

  /**
   * A diff line can hold a marker as text: this repository's own tests and documents do. The scrub
   * leaves such a line as it is, so the anchor is the line, and it is found by being equal to it.
   */
  @Test
  void aDiffLineThatHoldsAMarkerAsTextIsFoundByItsOwnAnchor() {
    for (var line :
        List.of(
            "key = " + KEY,
            "assertEquals(\"GITHUB_TOKEN=[redacted: ghp_\u2026, 40 chars]\", anchor);",
            "| `" + KEY + KEY + "` | [redacted: \u2026, 0 chars] |")) {
      var file = added("docs/notes.md", "# Notes", line, "end");
      assertEquals(line, scrubbed(line, file), "the scrub leaves the line as it is");
      assertTrue(RedactedAnchor.lineMatcher(line).test(line));
      assertTrue(
          new DiffLineResolver(Map.of(file.filename(), file.patch()))
              .isFindingPresent(file.filename(), line));
      assertFalse(RedactedAnchor.lineMatcher(line).test(line + " "));
    }
  }

  /**
   * #1563: a secret holding a character of two UTF-16 units is located from its scrubbed anchor.
   * The marker counts characters, as the match does, and its shown prefix ends on a whole one.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "p\uD83D\uDE00ssw0rd-Zq8vK2mX7tR4nB6yH1cJ5fL3",
        "Zq8\uD83D\uDE00vK2mX7tR4nB6yH1cJ5fL3wD9gS0aE",
        "\uD83D\uDE00\uD83D\uDE00Zq8vK2mX7tR4nB6yH1cJ5fL3wD9gS",
        "Zq8vK2mX7tR4nB6yH1cJ5fL3wD9gS0aE\uD83D\uDE00uT"
      })
  void aSecretHoldingACharacterOfTwoUnitsIsLocatedFromItsScrubbedAnchor(String secret) {
    var line = "password = \"" + secret + "\"";
    var file = added("config/app.py", "import os", line);
    var anchor = scrubbed(line, file);

    assertNotEquals(line, anchor, "the scan redacts it");
    assertTrue(
        anchor.contains(", " + secret.codePointCount(0, secret.length()) + " chars]"), anchor);
    assertFalse(
        Character.isHighSurrogate(anchor.charAt(anchor.indexOf('\u2026') - 1)),
        "the prefix ends on a whole character: " + escaped(anchor));
    assertTrue(RedactedAnchor.lineMatcher(anchor).test(line));
    assertTrue(
        new DiffLineResolver(Map.of(file.filename(), file.patch()))
            .isFindingPresent(file.filename(), anchor));
    assertFalse(RedactedAnchor.lineMatcher(anchor).test("password = \"" + secret + "x\""));
  }

  /**
   * Anchors stored before the marker counted characters state UTF-16 units. One whose shown prefix
   * holds a character of two units was located then, and still is; one whose prefix holds none
   * reads the same either way.
   */
  @Test
  void anAnchorWhoseMarkerCountsUtf16UnitsIsStillLocated() {
    var twoPairs = "\uD83D\uDE00\uD83D\uDE00";
    var rest = "Zq8vK2mX7tR4nB6yH1cJ5fL3w";
    var line = "password = \"" + twoPairs + rest + "\"";

    var inUnits =
        RedactedAnchor.lineMatcher("password = \"[redacted: " + twoPairs + "\u2026, 29 chars]\"");
    assertTrue(inUnits.test(line), "four units shown and 25 more");
    assertFalse(inUnits.test("password = \"" + twoPairs + rest + "xxx\""), "nor any other length");
    assertTrue(
        inUnits.test("password = \"" + twoPairs + rest + "xx\""),
        "read as characters too: two shown and 27 more");
    var inCharacters =
        RedactedAnchor.lineMatcher("password = \"[redacted: " + twoPairs + "\u2026, 27 chars]\"");
    assertTrue(inCharacters.test(line));
    // Read in units as well, the same marker stands for a value two characters shorter, one for
    // each character of two units in its prefix. A match the finding did not mean, in the holding
    // direction: the anchor does not say which count it was written with.
    assertTrue(
        inCharacters.test("password = \"" + twoPairs + rest.substring(2) + "\""),
        "four units shown and 23 more");
    assertFalse(inCharacters.test("password = \"" + twoPairs + rest.substring(1) + "\""));
    assertFalse(inCharacters.test("password = \"" + twoPairs + rest.substring(3) + "\""));
    // Too short for its prefix counted in units, long enough counted in characters.
    assertTrue(
        RedactedAnchor.lineMatcher("x[redacted: -\uD83D\uDE00\u2026, 2 chars]")
            .test("x-\uD83D\uDE00"));
    assertFalse(
        RedactedAnchor.lineMatcher("x[redacted: -\uD83D\uDE00\u2026, 2 chars]")
            .test("x-\uD83D\uDE00y"),
        "read one way only, and not this line");
    // No character of two units in the prefix: one reading, and its cost is counted once.
    var plain = RedactedAnchor.lineMatcher("k=[redacted: ab\u2026, 5 chars]");
    assertEquals(new RedactedAnchor.Read(true, 3 + 7, false), plain.read("k=abxyz"));
    assertEquals(new RedactedAnchor.Read(false, 2 * (3 + 7) - 2, false), inUnitsCost());
  }

  /**
   * An anchor read both ways is read within one cap, not one for each way: the costliest such
   * anchor costs the readings of the line and one piece, as any other does.
   */
  @Test
  void anAnchorReadBothWaysIsReadWithinOneCap() {
    var twoPairs = "\uD83D\uDE00\uD83D\uDE00";
    var anchor = (KEY + "A").repeat(200) + "[redacted: " + twoPairs + "\u2026, 9 chars]";
    var line = "A".repeat(20_000) + twoPairs + "zzzzzzz";

    var read = RedactedAnchor.lineMatcher(anchor).read(line);

    assertTrue(read.gaveUp());
    assertTrue(read.spent() > mostFor(line));
    assertTrue(read.spent() <= mostFor(line) + line.length() + 2, read.spent() + " for both ways");
  }

  /**
   * The two ways share the cap also when the first is read to a verdict: what it cost is taken from
   * what the second may cost. Here each way alone is under the cap and the two together are over
   * it, so the line is given up, and held, where a second cap would have read it out.
   */
  @Test
  void theSecondWayOfReadingAnAnchorHasWhatTheFirstLeftOfTheCap() {
    var twoPairs = "\uD83D\uDE00\uD83D\uDE00";
    var anchor = (KEY + "A").repeat(20) + "[redacted: " + twoPairs + "\u2026, 9 chars]!";
    // Four units shown and five more: the line the anchor names when it counts units.
    var line = "A".repeat(20_000) + twoPairs + "zzzzz!";

    var read = RedactedAnchor.lineMatcher(anchor).read(line);

    assertFalse(read.matched());
    assertTrue(read.gaveUp());
    assertTrue(read.spent() > mostFor(line), read.spent() + " for both ways");
    assertTrue(read.spent() <= mostFor(line) + line.length() + 2, read.spent() + " for both ways");
  }

  /**
   * An anchor read both ways may read one piece more than one read a single way: the first way can
   * be ruled out by the piece that passes the cap, and the second then reads its first piece before
   * the cap is looked at. That is the most: the cap and two pieces.
   */
  @Test
  void anAnchorReadBothWaysCostsTheCapAndTwoPiecesAtMost() {
    var matcher =
        RedactedAnchor.lineMatcher(
            (KEY + "A").repeat(32) + "[redacted: \uD83D\uDE00B\u2026, 3 chars]");
    var line = "A".repeat(300_000);

    var read = matcher.read(line);

    assertFalse(read.matched());
    assertTrue(read.gaveUp(), "the second way had nothing left to read with");
    assertTrue(read.spent() > mostFor(line) + line.length() + 2, read.spent() + ": two pieces");
    assertTrue(read.spent() <= mostFor(line) + 2L * (line.length() + 2), read.spent() + "");
  }

  /**
   * A line is ruled out, not given up, when the piece that takes the cost past the cap is also the
   * one that fits nowhere: the line was read to a verdict.
   */
  @Test
  void aLineRuledOutByThePieceThatPassesTheCapIsNotGivenUp() {
    // Sixty-four pieces that each read most of the line, then the prefix B as a piece of its own.
    var matcher =
        RedactedAnchor.lineMatcher((KEY + "A").repeat(32) + "[redacted: B\u2026, 3 chars]");
    var line = "A".repeat(300_000);

    var read = matcher.read(line);

    assertFalse(read.matched());
    assertTrue(read.spent() > mostFor(line), read.spent() + " is past the cap");
    assertFalse(read.gaveUp(), "no B in the line: ruled out");
    assertFalse(matcher.gaveUp());
  }

  /**
   * The shown prefix of a secret is one character in four of it at most, counted in characters: a
   * secret of characters of two units shows no more of itself than one of letters does.
   */
  @Test
  void aSecretOfWideCharactersShowsNoMoreThanAQuarterOfItsCharacters() {
    var eight = "\uD83D\uDE00\uD83D\uDE01\uD83D\uDE02\uD83D\uDE03".repeat(2);
    var hit = new SecretScanner.Hit(SecurityRule.GENERIC_SECRET, eight, "password");

    assertEquals("\uD83D\uDE00\uD83D\uDE01\u2026, 8 chars", SecretScanner.redact(hit));
    assertEquals(
        "\uD83D\uDE00\uD83D\uDE01\u2026, 16 chars",
        SecretScanner.redactInUnits(hit),
        "the earlier form: four units of sixteen");
    var keyHit = new SecretScanner.Hit(SecurityRule.PRIVATE_KEY, "-----BEGIN", null);
    assertEquals(SecretScanner.redact(keyHit), SecretScanner.redactInUnits(keyHit));
    var token = new SecretScanner.Hit(SecurityRule.GITHUB_TOKEN, fake.githubToken(), null);
    assertEquals(SecretScanner.redact(token), SecretScanner.redactInUnits(token));
  }

  /** A miss read both ways costs both readings. */
  private static RedactedAnchor.Read inUnitsCost() {
    return RedactedAnchor.lineMatcher("k=[redacted: \uD83D\uDE00\u2026, 5 chars]")
        .read("k=\uD83D\uDE00xy");
  }

  /**
   * Where giving up starts. On a line of up to 65,536 characters an anchor of 64 pieces or fewer is
   * always read to the end, as it was when 64 pieces was the most an anchor could hold. Past that,
   * markers that can each end in one place cost nothing extra, and only the ones that can end
   * anywhere use the readings up.
   */
  @Test
  void anAnchorIsGivenUpOnlyWhenItsMarkersUseUpTheReadingsOfTheLine() {
    var run = "A".repeat(60_000);

    assertTrue(RedactedAnchor.lineMatcher((KEY + "A").repeat(32)).test(run), "64 pieces");
    assertFalse(RedactedAnchor.lineMatcher((KEY + "A").repeat(32)).test(run + "?"));
    assertFalse(
        RedactedAnchor.lineMatcher((KEY + "A").repeat(80)).test(run),
        "160 pieces that can each end anywhere in the run: not read to the end");
    // A piece costs one reading of a character even when it reads none.
    var none = "[redacted: \u2026, 0 chars]";
    assertTrue(RedactedAnchor.lineMatcher("x" + none.repeat(100) + "y").test("xy"));
    assertFalse(RedactedAnchor.lineMatcher("x" + none.repeat(1_000) + "y").test("xy"));
    // The cap itself is within the cap: "xy" may cost 64 times 4, the two texts cost 2 each.
    assertEquals(
        new RedactedAnchor.Read(true, 256, false),
        RedactedAnchor.lineMatcher("x" + none.repeat(252) + "y").read("xy"));
    assertEquals(
        new RedactedAnchor.Read(false, 257, true),
        RedactedAnchor.lineMatcher("x" + none.repeat(253) + "y").read("xy"));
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

  /**
   * Whether {@code line} is the anchor line's as its markers have been read so far: by the pattern
   * of v0.9.3, by that pattern with a marker's length counting its shown prefix in characters as
   * the scrub now writes it, or as the anchor's own text.
   */
  private static boolean readAsBefore(String anchorLine, String line) {
    return formerPattern(anchorLine, true).matcher(line).matches()
        || formerPattern(anchorLine, false).matcher(line).matches()
        || anchorLine.equals(line);
  }

  private static Pattern formerPattern(String anchorLine) {
    return formerPattern(anchorLine, true);
  }

  /**
   * The pattern an anchor line was compiled to before it was matched piece by piece.
   *
   * @param prefixInUnits whether a marker's length counts its shown prefix in UTF-16 units, as
   *     v0.9.3 did; otherwise with the one difference #1563 made: the shown prefix is taken off the
   *     stated length in code points, the unit the pattern counts the rest of the value in
   */
  private static Pattern formerPattern(String anchorLine, boolean prefixInUnits) {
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
        var prefix = marker.group(1);
        int shown = prefixInUnits ? prefix.length() : prefix.codePointCount(0, prefix.length());
        int rest = Integer.parseInt(marker.group(2)) - shown;
        shape = rest < 0 ? null : Pattern.quote(prefix) + "[^\\s\"'`]{" + rest + "}";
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
        var matcher = RedactedAnchor.lineMatcher(anchor.toString());
        for (var line : lines) {
          boolean expected = readAsBefore(anchor.toString(), line);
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
      boolean expected = readAsBefore(anchor.toString(), line);
      matched += expected ? 1 : 0;

      assertEquals(
          expected,
          RedactedAnchor.lineMatcher(anchor.toString()).test(line),
          () -> "anchor <" + escaped(anchor) + "> line <" + escaped(line) + ">");
    }
    assertTrue(matched > 4_000, "the lines include many that match: " + matched);
  }
}
