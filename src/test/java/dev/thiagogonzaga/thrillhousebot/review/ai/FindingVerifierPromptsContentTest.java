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

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Content guards on the verifier prompt's carve-outs. Prompt text is not executable, so what these
 * pin is that a carve-out the corpus needed is still present and still says the thing it was added
 * to say — the rejection ground it exempts, and the direction it must not reopen.
 */
class FindingVerifierPromptsContentTest {

  private static void assertContains(String haystack, String needle, String why) {
    assertTrue(haystack.contains(needle), why + " — missing marker: \"" + needle + "\"");
  }

  @Test
  void eachVerdictEchoesItsCandidatesKey() {
    // #1322: a verdict names its candidate by id and by key.
    var schema = FindingVerifierPrompts.RESPONSE_SCHEMA;
    assertContains(schema, "\"key\": \"<finding key>\"", "the verdict shape must carry the key");
    assertContains(schema, "candidate's \"key\" copied beside it", "the key must be copied");
  }

  @Test
  void verifierRejectsAFindingWhoseOwnTextConcludesTheCodeIsCorrect() {
    String sys = FindingVerifierPrompts.CORE_HEAD;
    assertContains(
        sys,
        "The finding's own text concludes that the code it flags is correct",
        "a finding that refutes itself is to be rejected (#1718)");
    assertContains(
        sys,
        "The code is actually correct but",
        "the ground must show the shape that was posted (#1718)");
  }

  @Test
  void selfRefutingGroundKeepsAFindingThatCallsAnotherPartCorrect() {
    String sys = FindingVerifierPrompts.CORE_HEAD;
    assertContains(
        sys,
        "calls ANOTHER part correct",
        "a finding on a wrong comment beside correct code must stay confirmable (#1718)");
    assertContains(
        sys,
        "names the case that fails",
        "a finding that names the case that fails must stay confirmable (#1718)");
  }

  @Test
  void verifierCarvesOutADemonstratedInjectionSink() {
    String sys = FindingVerifierPrompts.CORE_INJECTION_SINK;
    assertContains(
        sys,
        "An injection-sink finding",
        "the verifier must judge a demonstrated injection sink on its own terms (#605)");
    assertContains(
        sys,
        "dangerouslySetInnerHTML",
        "the carve-out must name the framework HTML-injection escape hatches it covers");
    assertContains(
        sys,
        "is NOT remembered framework behavior",
        "a sink and tainted value both visible must not be demoted as remembered behavior (#605)");
    assertContains(
        sys,
        "routing and rendering semantics",
        "the carve-out must name the rejection ground it exempts, which reads exactly this way");
    assertContains(
        sys,
        "lowers CONFIDENCE, never the risk",
        "an unshown mitigating layer must move confidence, not severity (#570)");
  }

  @Test
  void injectionSinkCarveOutStillRejectsASinkTheMaterialNeutralizes() {
    String sys = FindingVerifierPrompts.CORE_INJECTION_SINK;
    assertContains(
        sys,
        "Reject it only when the provided material shows the neutralizing",
        "the carve-out must keep the rejection path for a sink the material shows is sanitized");
    assertContains(
        sys,
        "not attacker-influenced",
        "a sink fed a literal must stay rejectable, so the carve-out is not a blanket exemption");
  }

  @Test
  void verifierDoesNotTreatStandardLibrarySemanticsAsUnestablished() {
    String sys = FindingVerifierPrompts.CORE_HEAD;
    assertContains(
        sys,
        "This ground also does NOT cover documented semantics of the language or its own",
        "the verifier must not reject a finding for resting on standard-library semantics (#589)");
    assertContains(
        sys,
        "List.max or head on an empty collection throws",
        "the carve-out must keep the Scala #21 regression example that was destroyed downstream");
    assertContains(
        sys,
        "established by the provided material\": judge it on whether the material shows the",
        "the carve-out must name the rejection wording it overrides (#589)");
    assertContains(
        sys,
        "triggering case (the empty collection, the out-of-range index) can reach the call",
        "such a finding must be judged on reachability of the triggering case, not on recall");
  }

  @Test
  void standardLibraryCarveOutKeepsTheGroundForRepoStateAndUnshownCallers() {
    String sys = FindingVerifierPrompts.CORE_HEAD;
    assertContains(
        sys,
        "state not shown (files, solution or project files, manifests), for unshown callers,",
        "repo state must stay a valid rejection ground — the C# #24 half of #589 is defensible");
    assertContains(
        sys,
        "and for unshown configuration; those genuinely are outside the material.",
        "unshown callers and configuration must stay valid rejection grounds (#589)");
  }

  @Test
  void severityCalibrationExemptsBothDemonstrableClassesFromTheMediumCap() {
    String sys = FindingVerifierPrompts.CORE_TAIL;
    assertContains(
        sys,
        "semantics is not one of those, so that cap does not apply to it either",
        "the medium/low cap must not apply to a standard-library semantics claim (#589)");
    assertContains(
        sys,
        "visible in the provided material is likewise demonstrable here and is not capped",
        "the medium/low cap must not apply to a demonstrated injection sink (#605)");
  }

  @Test
  void verifierDoesNotTreatBuildToolConventionsAsUnestablished() {
    String sys = FindingVerifierPrompts.CORE_HEAD;
    assertContains(
        sys,
        "This ground likewise does NOT cover",
        "the verifier must not reject a finding for resting on build-tool conventions (#646)");
    assertContains(
        sys,
        "documented conventions of a build tool or framework that the provided material itself",
        "the carve-out must name the class it covers: conventions the material itself configures");
    assertContains(
        sys,
        "<base>-all.jar",
        "the kotlin #56 regression rested on Shadow's default naming, so it must be named");
    assertContains(
        sys,
        "a lockfile-based install step requires the lockfile to be committed",
        "the python #51 regression rested on lockfile requirements, so it must be named");
    assertContains(
        sys,
        "a framework CLI runs only the targets its project",
        "the angular #61 regression rested on CLI architect targets, so it must be named");
    assertContains(
        sys,
        "not on whether the diff restates the tool's documentation",
        "such a finding is judged on the build file shown, not on the diff proving the tool");
  }

  @Test
  void verifierJudgesAnArtifactReferenceFindingOnTheProducingSideItIsShown() {
    String sys = FindingVerifierPrompts.CARVE_OUT_ARTIFACT_REFERENCE;
    assertContains(
        sys,
        "An artifact-reference finding",
        "the verifier must judge a build/run instruction naming an unproduced path (#646)");
    assertContains(
        sys,
        "asserts a NON-EXISTENCE, so no quoted line",
        "the carve-out must name why the class cannot satisfy the quote/establish grounds");
    assertContains(
        sys,
        "lowers CONFIDENCE only and is never a rejection",
        "an unshown pre-existing file must move confidence, not delete the finding (#646)");
    assertContains(
        sys,
        "invent unshown material that rescues the code",
        "the unshown-material grounds must not be run in reverse to rescue the code (#646)");
    assertContains(
        sys,
        "\"Not in the diff\" describes the window",
        "the material window is not the world — the framing recorded on #636");
  }

  @Test
  void artifactReferenceCarveOutKeepsItsRejectionPathsAndTheUnshownArtifactCap() {
    String sys = FindingVerifierPrompts.CARVE_OUT_ARTIFACT_REFERENCE;
    assertContains(
        sys,
        "producing step or the committed file that satisfies the reference,",
        "a reference the material shows satisfied must stay rejectable (#646)");
    assertContains(
        sys,
        "rests on nothing",
        "a finding naming neither a build file nor a committed filename must stay rejectable");
    assertContains(
        FindingVerifierPrompts.CORE_TAIL,
        "That cap is about an artifact whose CONTENTS or BEHAVIOR you cannot see, not",
        "the unshown-artifact severity cap must not swallow an artifact-reference finding (#646)");
  }

  @Test
  void verifierTreatsAResolvedCitedLocationAsEstablishedMaterial() {
    String sys = FindingVerifierPrompts.CORE_TAIL;
    assertContains(
        sys,
        "A candidate may carry a \"cited_location\" field",
        "the verifier must be told what the resolved cited location is (#650)");
    assertContains(
        sys,
        "material of the same standing as the diff",
        "the resolved content is repository fact, not another claim to be doubted (#650)");
    assertContains(
        sys,
        "citation is off by a few lines, not the finding",
        "a near-miss line number must not cost a correct finding its verdict (#636/#650)");
    assertContains(
        sys,
        "shown and do NOT reject it for quoting code \"not present verbatim in the diff\"",
        "the resolved content must disarm the ground that deleted the #636 finding");
    assertContains(
        sys,
        "the cited line does not exist in the file",
        "a finding anchored to a location that is not there must stay rejectable (#650)");
    assertContains(
        sys,
        "The field never rewrites the finding's own \"file\" and \"line\"",
        "the maintainer must still see the citation the model wrote (#650)");
    assertContains(
        sys,
        "nothing was resolved for this finding, or\n"
            + "that what was resolved outgrew the space this material is allowed",
        "a resolved note dropped at the evidence budget leaves the field absent too, so absence"
            + " must name both causes (#1033)");
    assertContains(
        sys,
        "outgrew the space this material is allowed. It implies nothing\neither way about the"
            + " finding",
        "an absent cited location must stay neutral: it establishes neither correctness nor a"
            + " defect (#1033)");
  }

  @Test
  void verifierTreatsMatchedContextEvidenceAsEstablishedMaterial() {
    String sys = FindingVerifierPrompts.CORE_TAIL;
    assertContains(
        sys,
        "A candidate may also carry a \"context_evidence\" field",
        "the verifier must be told what the matched context material is (#475)");
    assertContains(
        sys,
        "for this finding, the field IS that material",
        "a coverage measurement or a maintainer rule must not read as unshown material (#475)");
    assertContains(
        sys,
        "is not weakened by a test in the",
        "a claim about a line no test runs must survive the in-diff-test ground (#115/#475)");
    assertContains(
        sys,
        "the attribution earns the finding",
        "a grounding the context does not carry must buy the finding nothing (#475)");
    assertContains(
        sys,
        "A quoted measurement nobody took is not evidence",
        "a fabricated measurement must not become a licence to publish (#475)");
    assertContains(
        sys,
        "outgrew the space this material is allowed",
        "absence has two causes and the prompt must not name only one of them (#475 review)");
    assertContains(
        sys,
        "the CI checks this commit had already failed that the finding cites",
        "a finding tied to a failing check must reach the verifier with that check (#952)");
    assertContains(
        sys,
        "that check failing on\n  this commit is established",
        "a failure CI reported is not an unsettled test-failure claim to demote (#952)");
    assertContains(
        sys,
        "That is the general rule for every context section",
        "the next context dimension must follow this pattern rather than add a slot (#475)");
  }

  @Test
  void verifierJudgesTheSuggestionApartFromTheFinding() {
    // #1080: scala ThrillhouseBot-test#248 and go #247 posted real findings with broken fixes.
    String sys = FindingVerifierPrompts.CORE_TAIL;
    assertContains(
        sys,
        "a cursor\ninitialised to None and then looped while it is defined never fetches a page",
        "the scala loop that never runs is the example of a broken suggestion");
    assertContains(
        sys,
        "a COPY destination\nchanged while the ENTRYPOINT keeps the old path",
        "the go rename the ENTRYPOINT still names is the second example");
    assertContains(
        sys,
        "\"suggestion\": \"replace\" with \"suggestion_new\" set to the corrected code",
        "a correctable suggestion is replaced, not only flagged");
    assertContains(sys, "\"suggestion\": \"drop\"", "an uncorrectable one is dropped");
    assertContains(
        sys,
        "A broken suggestion is not by itself a reason to downgrade or reject a real finding.",
        "the finding is kept when only its fix is wrong");
  }

  @Test
  void verifierCutsOnlyContradictedSideClaimsCopiedWhole() {
    String sys = FindingVerifierPrompts.CORE_TAIL;
    assertContains(
        sys,
        "a test or fixture said to break or\npass when the diff shows otherwise",
        "zig ThrillhouseBot-test#250's fixture claim is the example");
    assertContains(sys, "Copy each such sentence exactly, whole, into \"cut\".", "exact copy");
    assertContains(
        sys,
        "Never list the sentence that states the defect, and list nothing when in doubt.",
        "the defect itself is never cut");
  }

  @Test
  void theResponseSchemaCarriesTheSuggestionAndCutFields() {
    String schema = FindingVerifierPrompts.RESPONSE_SCHEMA;
    assertContains(schema, "\"suggestion\": \"keep\" | \"replace\" | \"drop\"", "labels");
    assertContains(schema, "\"suggestion_new\": \"<corrected code, only\nwith replace>\"", "code");
    assertContains(
        schema, "\"cut\": [\"<a sentence copied exactly from the description>\"]", "cut");
  }
}
