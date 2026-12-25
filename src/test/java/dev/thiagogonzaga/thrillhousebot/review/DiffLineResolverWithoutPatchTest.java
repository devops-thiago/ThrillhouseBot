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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.RaisedAnchor;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.Side;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** What the resolver tells of a changed file GitHub lists without a patch. */
class DiffLineResolverWithoutPatchTest {

  private static final String FILE = "src/A.java";
  private static final String OTHER = "module/src/A.java";
  private static final String QUOTE = "a();";
  private static final Map<String, String> OTHERS_PATCH =
      Map.of(OTHER, "@@ -0,0 +1,2 @@\n+a();\n+checkEveryArgument();");

  private static DiffLineResolver resolver(
      Map<String, String> patches, Set<String> withoutPatch, Map<String, List<String>> head) {
    return resolver(patches, withoutPatch, head, DiffLineResolver.RoundChanges.NONE);
  }

  private static DiffLineResolver resolver(
      Map<String, String> patches,
      Set<String> withoutPatch,
      Map<String, List<String>> head,
      DiffLineResolver.RoundChanges changes) {
    return new DiffLineResolver(
        patches, withoutPatch, withoutPatch, path -> Optional.ofNullable(head.get(path)), changes);
  }

  private static DiffLineResolver holding(String... lines) {
    return resolver(Map.of(), Set.of(FILE), Map.of(FILE, List.of(lines)));
  }

  private static final DiffLineResolver UNREAD = resolver(Map.of(), Set.of(FILE), Map.of());

  @Test
  void theHeadFileTellsWhetherTheCodeIsThere() {
    assertTrue(holding("x();", QUOTE).isFindingPresent(FILE, QUOTE));
    assertFalse(holding("x();").isFindingPresent(FILE, QUOTE));
    assertFalse(holding("x();").mayHoldCode(FILE, QUOTE));
    assertFalse(holding().mayHoldCode(FILE, QUOTE), "an empty file holds nothing");
  }

  @Test
  void aFileThatCannotBeReadLeavesItUnknownAndNotPresent() {
    assertFalse(UNREAD.isFindingPresent(FILE, QUOTE));
    assertTrue(UNREAD.isPresenceUnknown(FILE, QUOTE, Side.RIGHT));
    assertTrue(UNREAD.isPresenceUnknown(FILE, QUOTE, Side.LEFT));
    assertTrue(UNREAD.mayHoldCode(FILE, QUOTE));
    assertFalse(UNREAD.isPresenceUnknown("src/B.java", QUOTE, Side.RIGHT));
    assertFalse(UNREAD.isPresenceUnknown(null, QUOTE, Side.RIGHT));
  }

  @Test
  void theCodeFoundInAFileThatIsNotTextIsPresent() {
    var resolver = holding("a\0", QUOTE);

    assertTrue(resolver.isFindingPresent(FILE, QUOTE));
    assertFalse(resolver.isPresenceUnknown(FILE, QUOTE, Side.RIGHT));
    assertTrue(resolver.isPresenceUnknown(FILE, "b();", Side.RIGHT));
  }

  @Test
  void aFindingThatQuotesNoCodeIsHeldAsOnAnyChangedFile() {
    assertTrue(UNREAD.isFindingPresent(FILE, null));
    assertTrue(UNREAD.isFindingPresent("repo/src/A.java", " "));
    assertFalse(UNREAD.isFindingPresent("src/B.java", null));
  }

  @Test
  void codeThePullRequestRemovesIsStillRemovedWhileTheHeadFileLacksIt() {
    assertTrue(holding("x();").isFindingPresent(FILE, QUOTE, Side.LEFT));
    assertFalse(holding(QUOTE).isFindingPresent(FILE, QUOTE, Side.LEFT));
  }

  @Test
  void aShortenedPathNamesTheFile() {
    var head = Map.of(FILE, List.of(QUOTE));
    var resolver = resolver(Map.of(), Set.of(FILE), head);

    assertTrue(resolver.isWithoutPatch("repo/src/A.java"));
    assertTrue(resolver.isFindingPresent("repo/src/A.java", QUOTE));
    assertTrue(UNREAD.isPresenceUnknown("repo/src/A.java", QUOTE, Side.RIGHT));
    assertFalse(resolver.isWithoutPatch(null));
  }

  @Test
  void aFileWithAPatchAndAPathOfTheSameEndingSaysNothingAboutIt() {
    var resolver =
        resolver(OTHERS_PATCH, Set.of(FILE), Map.of(FILE, List.of("x();"), OTHER, List.of(QUOTE)));

    assertFalse(resolver.isFindingPresent(FILE, QUOTE));
    assertFalse(
        resolver.addsEveryLineNear(FILE, QUOTE, 1, List.of("checkEveryArgument();"), 3),
        "a fix in the other file is no fix here");
    assertFalse(resolver.addsEveryLine(FILE, List.of("checkEveryArgument();")));
    assertNull(resolver.getLineText(FILE, 1));
    assertEquals(Optional.empty(), resolver.locateQuote(FILE, QUOTE, 1));
  }

  @Test
  void aFileWithoutAPatchSaysNothingAboutOneThatHasOne() {
    var resolver = resolver(OTHERS_PATCH, Set.of(FILE), Map.of(FILE, List.of("b();")));

    assertFalse(resolver.isWithoutPatch(OTHER));
    assertFalse(resolver.mayHoldCode(OTHER, "b();"));
  }

  @Test
  void aFindingIsStillPresentWhileThatIsUnknownOnTheSideItWasRaisedOn() {
    var finding =
        ReviewResponse.Finding.builder().file(FILE).line(1).title("t").suggestionOld(QUOTE).build();
    var raised = new HashMap<String, RaisedAnchor>();
    var changes =
        new DiffLineResolver.RoundChanges() {
          @Override
          public DiffLineResolver.FileChange since(int round, String path) {
            return DiffLineResolver.FileChange.CHANGED;
          }

          @Override
          public Optional<RaisedAnchor> raisedAnchor(String key) {
            return Optional.ofNullable(raised.get(key));
          }
        };
    var unread = resolver(Map.of(), Set.of(FILE), Map.of(), changes);
    var restored = resolver(Map.of(), Set.of(FILE), Map.of(FILE, List.of(QUOTE)), changes);

    assertTrue(unread.isFindingStillPresent(finding, FILE));
    assertTrue(unread.isPresenceUnknown(finding, FILE));
    assertFalse(unread.isFindingStillPresent(finding, "src/B.java"), "no longer changed");

    raised.put(FollowUpRounds.key(finding), new RaisedAnchor(Side.LEFT, true));
    assertTrue(unread.isFindingStillPresent(finding, FILE));
    assertFalse(restored.isFindingStillPresent(finding, FILE), "the removed code is back");
  }

  @Test
  void theFilesListedWithoutAPatchAreTheOnesStillThere() {
    var files =
        List.of(
            FileDiff.builder("patched").status("modified").patch("@@ -1 +1 @@\n+a").build(),
            FileDiff.builder("large").status("modified").additions(9000).build(),
            FileDiff.builder("binary").status("modified").patch(" ").build(),
            FileDiff.builder("moved").status("renamed").previousFilename("was").build(),
            FileDiff.builder("gone").status("removed").deletions(9000).build(),
            FileDiff.builder(null).status("modified").build());

    assertEquals(Set.of("large", "binary", "moved"), ReviewDiffFormatter.withoutPatch(files));
  }

  @Test
  void aLineEndedByACarriageReturnAloneIsALineOfTheFile() {
    var text = "class A {\r" + QUOTE + "\rb();\r}\nlast();\r\n";
    var lines = CitedLocationResolver.splitLines(text);

    assertEquals(2, lines.size(), "the diff's line numbers count line feeds alone");
    assertTrue(resolver(Map.of(), Set.of(FILE), Map.of(FILE, lines)).isFindingPresent(FILE, QUOTE));
    var patched = resolver(Map.of(FILE, "@@ -1 +1 @@\n+other();"), Set.of(), Map.of(FILE, lines));
    assertTrue(patched.isFindingPresent(FILE, QUOTE + "\nb();"));
    assertTrue(patched.isFindingPresent(FILE, "last();"));
    assertFalse(patched.isFindingPresent(FILE, "c();"));
  }

  @Test
  void aQuoteThatHoldsACarriageReturnIsFoundAsTheDiffShowsItOrLineByLine() {
    var lines = List.of("a();", "x();\ry();", "z();", "last();\r");
    var patched = resolver(Map.of(FILE, "@@ -1 +1 @@\n+a();"), Set.of(), Map.of(FILE, lines));
    var unpatched = resolver(Map.of(), Set.of(FILE), Map.of(FILE, lines));

    for (var resolver : List.of(patched, unpatched)) {
      for (var quote :
          List.of(
              "x();\ry();\nz();", "x();\ry();", "x();\r\ny();", "x();\ny();\nz();", "last();")) {
        assertTrue(resolver.isFindingPresent(FILE, quote), quote);
      }
      assertFalse(resolver.isFindingPresent(FILE, "y();\rx();"));
    }
  }

  @Test
  void onlyACarriageReturnWithinALineSplitsIt() {
    var ended = holding("x();\r", "y();\r");

    assertTrue(ended.isFindingPresent(FILE, "x();\ry();"), "the quote alone holds one");
    assertTrue(ended.isFindingPresent(FILE, "x();\ny();"));
    assertFalse(ended.isFindingPresent(FILE, "z();"));
    assertFalse(holding("x();", "y();").isFindingPresent(FILE, "y();\rx();"));
  }

  @Test
  void removedCodeIsBackWhenTheHeadFileHoldsItAtACarriageReturn() {
    var back = holding("x();\r" + QUOTE + "\ry();");

    assertFalse(back.isFindingPresent(FILE, QUOTE, Side.LEFT));
    assertTrue(back.isFindingPresent(FILE, "b();", Side.LEFT));
  }

  @Test
  void aFindingWithNoFileIsOnNoUnchangedFile() {
    var unchanged =
        resolver(
            Map.of(), Set.of(), Map.of(), (round, path) -> DiffLineResolver.FileChange.UNCHANGED);

    assertTrue(unchanged.isUnchangedInPlace(0, FILE));
    assertFalse(unchanged.isUnchangedInPlace(0, null));
    assertNull(unchanged.placeNow(0, null, Map.of()).path());
  }
}
