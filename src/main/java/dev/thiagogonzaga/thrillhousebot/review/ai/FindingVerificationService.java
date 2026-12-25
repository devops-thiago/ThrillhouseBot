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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.service.Result;
import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.review.Confidence;
import dev.thiagogonzaga.thrillhousebot.review.EchoedKeys;
import dev.thiagogonzaga.thrillhousebot.review.PromptTemplateEscaper;
import dev.thiagogonzaga.thrillhousebot.review.ReviewDimensionRouter;
import dev.thiagogonzaga.thrillhousebot.review.RiskLevel;
import dev.thiagogonzaga.thrillhousebot.review.SuggestionFormatter;
import dev.thiagogonzaga.thrillhousebot.review.VerificationCoverage;
import io.quarkus.logging.Log;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import tools.jackson.databind.ObjectMapper;

/**
 * Second-pass audit of review findings: a skeptical verifier call re-evaluates each candidate
 * against the diff and project stack, dropping rejected findings and lowering inflated ones.
 *
 * <p>Fails open by design — any verifier error keeps the original findings, so a broken or slow
 * verification call can degrade quality but never lose a review. A finding kept that way is not
 * published as if it had been screened, though: {@link #markUnscreened} caps its confidence and
 * says so in its own text (#885).
 *
 * <p>The verifier is a billed review-path call, so it participates in the {@code
 * REVIEW_MAX_TOKENS_PER_REVIEW} spend ceiling like every other call the review makes: its {@link
 * Result#tokenUsage() provider-reported usage} is recorded straight into the {@link
 * ReviewTokenLedger} (the blocking call never passes through the streaming path's {@link
 * ReviewSessionContext} bind, so the observability listener cannot correlate it), and once the
 * ceiling is reached the call is skipped fail-open — the unverified findings are kept, which is
 * exactly this service's error contract.
 */
@ApplicationScoped
public class FindingVerificationService {

  private final FindingVerifier verifier;
  private final ThrillhouseConfig config;
  private final ObjectMapper mapper;
  private final ReviewTokenLedger tokenLedger;
  private final TruncatedResponseSalvager salvager;
  private final ResponseCaps responseCaps;

  @Inject
  public FindingVerificationService(
      FindingVerifier verifier,
      ThrillhouseConfig config,
      ObjectMapper mapper,
      ReviewTokenLedger tokenLedger,
      TruncatedResponseSalvager salvager,
      ResponseCaps responseCaps) {
    this.verifier = verifier;
    this.config = config;
    this.mapper = mapper;
    this.tokenLedger = tokenLedger;
    this.salvager = salvager;
    this.responseCaps = responseCaps;
  }

  private static final Pattern HEDGING =
      Pattern.compile("\\b(may|might|could|potentially|possibly)\\b", Pattern.CASE_INSENSITIVE);

  /**
   * Sentence/clause boundaries the hedging scan splits on, so a hedge is judged against the clause
   * it actually qualifies rather than against the whole finding body.
   */
  private static final Pattern CLAUSE_BOUNDARY = Pattern.compile("(?<=[.;!?])\\s+|\\R");

  /** The defect nouns a no-defect conclusion rules out; shared by the wordings below. */
  private static final String DEFECT_NOUN = "(?:defect|finding|issue|bug|problem)";

  /** The same nouns with their optional plural, where the wording ends on the noun. */
  private static final String DEFECT_NOUNS = DEFECT_NOUN + "s?\\b";

  /** The optional dismissive adjective before the noun ("no REAL issue", "no SUCH bug"). */
  private static final String DISMISSIVE_ADJECTIVE =
      "(?:real\\s+|actual\\s+|genuine\\s+|such\\s+)?";

  /**
   * The bare no-defect negation opening the concluding clause ("No finding here" as its own
   * sentence, "...; no defect beyond intent"). Deliberately anchored at the clause start so a real
   * finding that mentions "no issue" mid-argument about something else does not match (#635). One
   * wording of the {@linkplain #NO_DEFECT_CONCLUSIONS no-defect conclusion}.
   */
  private static final Pattern NO_DEFECT_AT_CLAUSE_START =
      Pattern.compile(
          "^\\W*+no\\s+" + DISMISSIVE_ADJECTIVE + DEFECT_NOUNS, Pattern.CASE_INSENSITIVE);

  /**
   * The same negation after an existential or consequence lead-in ("there is no defect", "so no
   * issue" mid-clause), the other anchoring that makes the bare negation a conclusion rather than a
   * mid-argument mention.
   */
  private static final Pattern NO_DEFECT_AFTER_LEAD_IN =
      Pattern.compile(
          "\\b(?:there\\s+(?:is|was|are|were)|so|thus|hence|therefore)\\s+no\\s+"
              + DISMISSIVE_ADJECTIVE
              + DEFECT_NOUNS,
          Pattern.CASE_INSENSITIVE);

  /** The negation worded on the noun's state ("no defect exists", "no issue found/remains"). */
  private static final Pattern NO_DEFECT_STATE =
      Pattern.compile(
          "\\bno\\s+" + DEFECT_NOUN + "s?\\s+(?:here|found|exists?|remains?)\\b",
          Pattern.CASE_INSENSITIVE);

  /** The negation on the entry's own standing ("not a defect", "not a real finding"). */
  private static final Pattern NOT_A_DEFECT =
      Pattern.compile(
          "\\bnot\\s+an?\\s+" + DISMISSIVE_ADJECTIVE + DEFECT_NOUN + "\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The same standing negation with a negating adverb before the article ("not actually a defect",
   * "not itself an issue"); held apart from {@link #NOT_A_DEFECT} only because one pattern carrying
   * both slots is more than the regex complexity budget allows. The adverbs are enumerated, never a
   * generic {@code \w+ly}: a degree adverb AFFIRMS the defect ("not merely / only / simply / purely
   * a defect" says it IS one, and more) and "not necessarily a defect" is a hedge — none of those
   * is a retraction, and matching them dropped real findings.
   */
  private static final Pattern NOT_ADVERBIALLY_A_DEFECT =
      Pattern.compile(
          "\\bnot\\s+(?:actually|really|truly|genuinely|itself)\\s+an?\\s+" + DEFECT_NOUN + "\\b",
          Pattern.CASE_INSENSITIVE);

  /** The negation on the code's state ("nothing defective is asserted", "nothing is wrong"). */
  private static final Pattern NOTHING_DEFECTIVE =
      Pattern.compile(
          "\\bnothing\\s+(?:\\w+\\s+)?(?:defective|wrong|broken)\\b", Pattern.CASE_INSENSITIVE);

  /** The negation worded as emptiness ("intentionally empty of defects", "free of issues"). */
  private static final Pattern DEVOID_OF_DEFECTS =
      Pattern.compile(
          "\\b(?:free|empty|devoid)\\s+of\\s+(?:\\w+\\s+)?" + DEFECT_NOUNS,
          Pattern.CASE_INSENSITIVE);

  /**
   * An explicit no-defect conclusion — the entry's own text ruling out the defect its title
   * asserts. One conclusion recognized by seven wordings, held in separate patterns only because a
   * single alternation of all of them is more than the regex complexity budget allows.
   */
  private static final List<Pattern> NO_DEFECT_CONCLUSIONS =
      List.of(
          NO_DEFECT_AT_CLAUSE_START,
          NO_DEFECT_AFTER_LEAD_IN,
          NO_DEFECT_STATE,
          NOT_A_DEFECT,
          NOT_ADVERBIALLY_A_DEFECT,
          NOTHING_DEFECTIVE,
          DEVOID_OF_DEFECTS);

  /**
   * What may follow the no-defect phrase for the clause to still be a whole-entry retraction:
   * punctuation and a few closers ("here", "at all", "whatsoever"), nothing more. Any other word
   * after the phrase means the clause goes on to say something — a scoped denial ("no defect in the
   * fast path"), an attributed one ("...'s no defect here conclusion is wrong"), or an asserting
   * continuation ("no defect on the happy path, but/so the error path leaks") — and a clause that
   * says more than "nothing is wrong" must not drop the finding.
   *
   * <p>Possessive quantifiers throughout: the alternatives are disjoint (a non-word run can never
   * re-parse as a closer word), so backtracking buys nothing — and a plain greedy {@code \W+}
   * nested under {@code *} is ambiguously quantified, exponential on long non-matching tails.
   */
  private static final Pattern RETRACTION_TAIL =
      Pattern.compile(
          "(?:\\W++|(?:here|at|all|whatsoever|anymore)\\b)*+", Pattern.CASE_INSENSITIVE);

  /** Where a sentence starts inside a paragraph: after a full stop, on a capital. */
  private static final Pattern SENTENCE_START = Pattern.compile("(?<=[.!?])\\s++(?=\\p{Lu})");

  /**
   * How the sentence before that ending closes: the case the finding works through comes out right.
   * Without it the ending may call only one part correct, beside a defect the analysis names.
   */
  private static final String CONCESSION = ", which is correct.";

  /**
   * The opening of a last sentence that takes the finding back by calling the code correct (#1718).
   * With {@link #COMMENT_WISH} it is a closed form, matched from the sentence's first word to the
   * full stop that ends the description: any other word keeps the finding, "the logic" and "the
   * calculation" among them, which may be one part beside another that is wrong.
   */
  private static final Pattern CORRECT_CODE =
      Pattern.compile(
          "(?:(?:So|Thus|In fact|However),? )?"
              + "the (?:code|implementation) is (?:actually |in fact )?correct",
          Pattern.CASE_INSENSITIVE);

  /**
   * What must follow {@link #CORRECT_CODE}: the one thing left to ask for is a comment. "The code
   * is correct" alone is not enough, because a finding about a wrong comment or description ends on
   * it ("The code is correct; the javadoc sentence is a false statement").
   */
  private static final Pattern COMMENT_WISH =
      Pattern.compile(
          ",? but (?:it |(?:it|the logic) is subtle and )?(?:could|would) benefit from"
              + " a(?: clarifying| short| brief|n inline|n explanatory)? comment\\.",
          Pattern.CASE_INSENSITIVE);

  /** A word before that ending, or in the title, that brings in a second problem. */
  private static final Pattern SECOND_PROBLEM =
      Pattern.compile(
          "\\b(?:also|additionally|moreover|furthermore|besides|another|second|secondly|as well)\\b",
          Pattern.CASE_INSENSITIVE);

  /** A text the finding may call wrong beside code that is correct. */
  private static final Pattern NAMED_TEXT =
      Pattern.compile(
          "comment|\\bdoc|javadoc|kdoc|readme|changelog|description", Pattern.CASE_INSENSITIVE);

  /** A title that joins two claims. */
  private static final Pattern JOINED_TITLE =
      Pattern.compile("\\band\\b|;", Pattern.CASE_INSENSITIVE);

  /**
   * A clause that asks the reader to check something rather than hedging the defect itself. The
   * review prompt REQUIRES this clause on a finding whose sink and tainted value are both in the
   * diff but whose mitigation might live in a layer that was not shown: "lower the confidence, name
   * in the description the exact layer to verify". Counting the hedge word inside that mandated
   * clause as a hedge of the claim charges the same uncertainty twice, on a security class where
   * the prompt guarantees the clause is present.
   */
  private static final Pattern VERIFICATION_CUE =
      Pattern.compile(
          "\\b(verify|verifying|verification|confirm\\w*|unverifiable|not shown|not visible"
              + "|outside the diff|not in the diff)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * Vulnerability classes named explicitly, per the review prompt's dimension-2 list. Matching one
   * of these is only the first half of the floor's test.
   */
  private static final Pattern INJECTION_SINK =
      Pattern.compile(
          "\\b(xss|cross[- ]site scripting|sql injection|command injection|shell injection"
              + "|path traversal|directory traversal|(unsafe|insecure) deserializ\\w*)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The raw-HTML sinks from the same list, named as the API rather than as a class. Read as a union
   * with {@link #INJECTION_SINK} — a finding naming either names a sink — and kept a second pattern
   * only because one alternation of both lists is more than the regex complexity budget allows.
   */
  private static final Pattern HTML_SINK_API =
      Pattern.compile(
          "\\b(dangerouslysetinnerhtml|bypasssecuritytrusthtml|v-html|inner_?html|outerhtml"
              + "|insertadjacenthtml|document\\.write)\\b",
          Pattern.CASE_INSENSITIVE);

  /** String-built SQL, which findings usually name by its shape rather than as "SQL injection". */
  private static final Pattern SQL = Pattern.compile("\\bsql\\b", Pattern.CASE_INSENSITIVE);

  private static final Pattern STRING_BUILT =
      Pattern.compile(
          "\\b(concatenat\\w*|interpolat\\w*|string[- ]?built|built from)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The finding's own statement that nothing neutralizes the tainted value, worded as an adjective
   * on the value itself. Deliberately keyed on an ABSENCE claim: it is what turns "this code uses
   * innerHTML" into "user data reaches an injection sink unmitigated", which is the class the
   * prompt floors at "high".
   */
  private static final Pattern UNMITIGATED_ADJECTIVE =
      Pattern.compile(
          "\\b(unsanitiz\\w*|unescaped|unvalidated|unparameteriz\\w*|non-parameteriz\\w*)",
          Pattern.CASE_INSENSITIVE);

  /**
   * The same absence claim worded as a missing step ("no sanitization", "never escaped"), with room
   * for a few words between the negator and the neutralizing verb. Read as a union with {@link
   * #UNMITIGATED_ADJECTIVE} and the pronoun-subject wording {@link #claimsAbsenceAsSubject
   * recognizes} in its finite and modal forms; the wordings are one claim recognized separately
   * only because one alternation of every wording is more than the regex complexity budget allows.
   */
  private static final Pattern MITIGATION_ABSENT =
      Pattern.compile(
          "\\b(no|not|without|missing|never|lacks?|absent)\\s+(\\w+[\\s-]+){0,3}"
              + "(sanitiz|escap|validat|parameteriz|encod)\\w*",
          Pattern.CASE_INSENSITIVE);

  /**
   * A neutralizing verb in its finite or participle forms — the verb of the pronoun-subject absence
   * claim {@link #claimsAbsenceAsSubject} recognizes ("Nothing sanitizes the value", "nobody
   * escapes it before render"). The verb is held to these forms because a defense noun in the same
   * stems must never re-match as the verb through the subject gap. One token of a three-pattern
   * read: {@link #NEGATING_SUBJECT_BEFORE_VERB} supplies the subject, {@link
   * #DEFENSE_OBJECT_AFTER_VERB} the direct-object exclusion — one wording held in three patterns
   * only because the single pattern that spelled all three out (subject, gap, verb and a trailing
   * lookahead) was more than the regex complexity budget allows.
   */
  private static final Pattern ABSENCE_SUBJECT_VERB =
      Pattern.compile(
          "\\b(sanitiz|escap|validat|parameteriz|encod)(es|ed|ing)\\b", Pattern.CASE_INSENSITIVE);

  /**
   * The same verb token with a modal ("Nothing <i>can sanitize</i> the value", "nobody <i>could
   * escape</i> it in time"): {@link #ABSENCE_SUBJECT_VERB}'s finite-only suffix group never sees
   * the bare infinitive a modal takes, so this common wording read as no absence claim at all
   * (#696). Under-fire is the safe direction, but not a reason to keep a hole this common. {@link
   * #claimsAbsenceAsSubject} holds it to the same subject prefix and the same defense-noun-object
   * rejection, for the same reason: "nothing can escape validation" says every value IS validated.
   * One non-negator gap word is admitted between the modal and the verb, so an adverb ("Nothing can
   * ever sanitize") does not hide the claim — mirroring {@link #MITIGATION_DO_SUPPORTED}'s adverb
   * gap.
   */
  private static final Pattern ABSENCE_MODAL_VERB =
      Pattern.compile(
          "\\b(can|could|will|would|may|might|must)\\s+(?!(no|not|never)\\b)(\\w+\\s+)?"
              + "(sanitiz|escap|validat|parameteriz|encod)e\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The negating pronoun subject within three words of the text BEFORE a {@link
   * #ABSENCE_SUBJECT_VERB} match — anchored to that boundary with {@code \z}, it is the verbatim
   * subject-and-gap prefix of the one-pattern form. {@link #MITIGATION_ASSERTED_SUBJECT} excludes
   * the same pronouns from its subject slot, and {@link #assertsMitigation} drops an
   * auxiliary-order match they precede ("Nothing is sanitized"), so the two never read one sentence
   * both ways.
   */
  private static final Pattern NEGATING_SUBJECT_BEFORE_VERB =
      Pattern.compile("\\b(nothing|nobody)\\s+(\\w+[\\s-]+){0,3}\\z", Pattern.CASE_INSENSITIVE);

  /** The pronouns of {@link #NEGATING_SUBJECT_BEFORE_VERB}, for its backward reading (#1030). */
  private static final List<String> NEGATING_PRONOUNS = List.of("nothing", "nobody");

  /**
   * A defense-stemmed word within two words AFTER the verb — the verbatim body of the one-pattern
   * form's trailing negative lookahead, applied by {@link #claimsAbsenceAsSubject} at the match end
   * via {@code lookingAt}. A defense noun as the verb's direct object flips the sentence's meaning
   * — "Nothing escapes validation" says every value IS validated — so a modified or tool-named
   * object ("nothing escapes heavy validation", "nothing escapes the sanitizer") is rejected too,
   * keeping the over-fire direction closed (#594) while "nothing escapes the value" stays an
   * absence claim — a defense noun further than two words out ("nothing escapes the value before
   * validation") no longer flips the reading. The defense stems match the verb group plus "filter"
   * — "parameteriz" included, so "nothing escapes parameterization" reads as the mitigation it
   * asserts (#696) — and the separator admits clause-break punctuation (semicolon, colon, dashes)
   * besides whitespace, so a defense noun across a clause break ("Nothing escapes; the sanitizer
   * runs on render") still flips the reading. The comma and sentence-ending punctuation are
   * deliberately excluded: a comma carries coordination ("Nothing escapes, sanitizes, or validates
   * the value") and appositive denials ("Nothing escapes, but the sanitizer is disabled"), both of
   * which must stay absence claims, and a defense noun in the NEXT sentence must not defuse this
   * sentence's absence claim. A comma-coordinated ASSERTED mitigation ("Nothing escapes, but the
   * sanitizer runs on render") keeps its absence claim registered here by the same exclusion —
   * {@link #hasUndeniedDefenseAction} reads the follow-up clause and defeats the floor instead
   * (#696). Accepted residual, the safe under-fire direction: a DENIED defense across the clause
   * break ("Nothing escapes; the sanitizer is disabled") still flips the reading, because a regex
   * cannot carry the denial back over the punctuation.
   */
  private static final Pattern DEFENSE_OBJECT_AFTER_VERB =
      Pattern.compile(
          "[\\s;:\\u2013\\u2014-]+(\\w+[\\s;:\\u2013\\u2014-]+){0,2}"
              + "(sanitiz|escap|validat|parameteriz|encod|filter)",
          Pattern.CASE_INSENSITIVE);

  /**
   * A finding that RULES THE SINK OUT rather than reporting it ("so there is no SQL injection",
   * "not vulnerable to XSS"). Both floor signals are token matches, so such a sentence satisfies
   * them out of its own negation — the sink name sits inside the denial, and a phrase like "not
   * concatenated but parameterized" matches the absence group on the very mitigation it asserts.
   * The gap is one word, so an assertion of the defect that merely contains a negation ("no
   * protection against SQL injection") is not mistaken for a denial — and the one word it does
   * admit must not be a bridge verb ("does not prevent SQL injection", "never blocks XSS"), which
   * asserts the defect rather than denying the sink. That exclusion lives in {@link
   * #deniesTheSink}, which drops a match whose gap word is a {@link #BRIDGE_VERB_GAP} — folding it
   * into this pattern as a lookahead puts it over the regex complexity budget — while "no SQL
   * injection here" stays a denial.
   */
  private static final Pattern SINK_DENIED =
      Pattern.compile(
          "\\b(no|not|never)\\s+(\\w+[\\s-]+)?"
              + "(xss|cross[- ]site scripting|sql injection|command injection|shell injection"
              + "|path traversal|directory traversal)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * A bridge verb filling {@link #SINK_DENIED}'s one-word gap ("does not <i>prevent</i> SQL
   * injection"): the negation then targets the missing defense, not the sink, so the sentence
   * asserts the defect and must not read as a denial. The stems are the warding-off family
   * (prevent, stop, block, guard, protect, defend, prohibit, forbid, disallow, preclude, thwart,
   * hinder, impede); an adjective or quantifier gap ("no possible SQL injection") stays a denial.
   * Matched against the gap group whole, so a bridge verb elsewhere in the finding changes nothing.
   * Read as a union with {@link #NEUTRALIZING_VERB_GAP}; one family per pattern only because one
   * alternation of both is more than the regex complexity budget allows.
   */
  private static final Pattern BRIDGE_VERB_GAP =
      Pattern.compile(
          "(prevent|stop|block|guard|protect|defend|prohibit|forbid|disallow|preclude|thwart"
              + "|hinder|impede)\\w*[\\s-]+",
          Pattern.CASE_INSENSITIVE);

  /**
   * The bridge verbs that remove the defect (mitigate, eliminate, avoid, fix, address, handle) or
   * neutralize the value (sanitize, escape, validate, filter, neutralize); the second half of
   * {@link #BRIDGE_VERB_GAP}'s union.
   */
  private static final Pattern NEUTRALIZING_VERB_GAP =
      Pattern.compile(
          "(mitigat|eliminat|avoid|fix|address|handle|sanitiz|escap|validat|filter|neutraliz)"
              + "\\w*[\\s-]+",
          Pattern.CASE_INSENSITIVE);

  /**
   * The same denial worded about the exposure rather than the class ("not exploitable", "no
   * vulnerability here"). Read as a union with {@link #SINK_DENIED}, from which it is separated
   * only because one alternation of both wordings is more than the regex complexity budget allows.
   */
  private static final Pattern EXPLOITABILITY_DENIED =
      Pattern.compile(
          "\\b(no|not|never)\\s+(\\w+[\\s-]+)?(vulnerab|exploitab)\\w*\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * A finding that states the mitigation IS present ("it is escaped on render"), worded on a
   * be-copula. An absence claim about one layer must not floor the class when the same text says
   * another layer neutralizes the value. Negated forms are excluded, so "is not escaped" and "was
   * never sanitized" stay absence claims instead of defeating themselves. This auxiliary-order
   * wording cannot see its own subject, so a pronoun-negated subject ("Nothing is sanitized") is
   * excluded in {@link #assertsMitigation}, which drops a match directly preceded by a {@link
   * #NEGATING_SUBJECT} — folding that in as lookbehinds would push the pattern over the regex
   * complexity budget.
   *
   * <p>Read as a union with {@link #MITIGATION_ASSERTED_GET} and {@link
   * #MITIGATION_ASSERTED_SUBJECT}: one assertion split across three patterns only because one
   * alternation of every auxiliary and the subject-slot wording is more than the regex complexity
   * budget allows — and none of the copulas, verb forms or the one-word gap may be dropped to buy
   * it back, since each narrows what it matches (#594, #608).
   */
  private static final Pattern MITIGATION_ASSERTED_BE =
      Pattern.compile(
          "\\b(is|are|was|were)\\s+(?!(no|not|never)\\b)(\\w+[\\s-]+)?"
              + "(sanitiz|escap|validat|parameteriz|encod)(ed|es|ing)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The same auxiliary-order assertion on its remaining auxiliaries — the get-passive ("gets
   * escaped"), the bare perfect ("been sanitized") and the copula-elided adverb ("already
   * validated"); the second leg of {@link #MITIGATION_ASSERTED_BE}'s union.
   */
  private static final Pattern MITIGATION_ASSERTED_GET =
      Pattern.compile(
          "\\b(gets|been|already)\\s+(?!(no|not|never)\\b)(\\w+[\\s-]+)?"
              + "(sanitiz|escap|validat|parameteriz|encod)(ed|es|ing)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The same assertion worded with the mitigating layer in the subject slot ("React escapes them");
   * the third leg of {@link #MITIGATION_ASSERTED_BE}'s union. The negating pronouns are excluded
   * from the subject slot so a pronoun-worded absence claim never reads as a mitigation. The
   * coordinators stay IN the subject slot — a conjoined verb pair ("the framework renders the
   * output and escapes it") has no other subject-verb match when its first verb is not
   * defense-listed, and dropping "and escapes" would over-fire the floor on an asserted mitigation
   * (#696). A coordinator continuing a pronoun-negated verb chain instead ("Nothing escapes,
   * sanitizes, or validates the value") is dropped in {@link #hasUnnegatedAssertedMatch} by the
   * {@link #continuesAbsenceChain} check, which reads the chain back to its negated subject.
   */
  private static final Pattern MITIGATION_ASSERTED_SUBJECT =
      Pattern.compile(
          "\\b(?!(no|not|never|nothing|nobody)\\b)\\w+\\s+"
              + "(sanitizes|escapes|validates|parameterizes|encodes)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * One link of the pronoun-negated defense-verb chain closing the text before a
   * coordinator-subject {@link #MITIGATION_ASSERTED_SUBJECT} match: in "Nothing escapes, sanitizes,
   * <i>or validates</i> the value", the "or validates" pair continues the ONE absence claim the
   * chain opened, so it must not read as a mitigation — while "the framework renders the output
   * <i>and escapes</i> it" has no such chain before its coordinator and stays the asserted
   * mitigation it is. {@link #continuesAbsenceChain} walks these links back from the coordinator
   * until {@link #NEGATING_SUBJECT_BEFORE_VERB} confirms the negated subject; one link per pattern,
   * end-anchored like {@link #NEGATING_SUBJECT}, only because the single pattern that spelled the
   * whole chain out was more than the regex complexity budget allows. Consulted only for a match
   * whose subject slot holds a {@link #COORDINATOR_SUBJECT}, so a real subject earlier in the
   * sentence is never chained away: a clause with its own subject ("Nothing escapes, the framework
   * sanitizes, or validates ...") breaks the link run — the non-defense word before its verb ends
   * the walk, and the subject-verb pair itself already defeats the floor as a mitigation. Accepted
   * residual, the safe under-fire direction: a chain verb carrying its own object ("Nothing
   * escapes, sanitizes the value, or validates ...") also breaks the run, so its trailing
   * coordinator pair reads as a mitigation and the floor stays silent — carrying objects through
   * the links is an open-ended grammar problem, and the absence claim was already registered by the
   * chain's earlier verbs.
   */
  private static final Pattern ABSENCE_CHAIN_LINK =
      Pattern.compile(
          "\\b(sanitiz|escap|validat|parameteriz|encod)\\w*[,\\s]+\\z", Pattern.CASE_INSENSITIVE);

  /**
   * The coordinator subject that hands a {@link #MITIGATION_ASSERTED_SUBJECT} match to {@link
   * #continuesAbsenceChain}. Matched against the match's own span, anchored at its start.
   */
  private static final Pattern COORDINATOR_SUBJECT =
      Pattern.compile("^(and|or|nor)\\b", Pattern.CASE_INSENSITIVE);

  /**
   * A pronoun subject that negates the clause it opens: a {@link #MITIGATION_ASSERTED_BE} or {@link
   * #MITIGATION_ASSERTED_GET} match starting right after one ("Nothing <i>is sanitized</i> before
   * render") is the absence claim in auxiliary order, not a mitigation. Anchored to the end of the
   * text before the match, so a pronoun elsewhere in the finding changes nothing.
   */
  private static final Pattern NEGATING_SUBJECT =
      Pattern.compile("\\b(nothing|nobody)\\s*$", Pattern.CASE_INSENSITIVE);

  /**
   * The mitigation asserted with do-support ("the framework does escape the value", "React did
   * sanitize it"): emphatic, but still a statement of fact, and invisible to the copula and
   * subject-slot patterns {@link #MITIGATION_ASSERTED_BE}, {@link #MITIGATION_ASSERTED_GET} and
   * {@link #MITIGATION_ASSERTED_SUBJECT}. One gap word is admitted between the auxiliary and the
   * verb, so an emphatic adverb ("does always escape") does not hide the assertion (#696); the gap
   * word must not be a negator, so "does not escape" and "did never sanitize" stay absence claims.
   * Modals are deliberately absent — "should escape" is a recommendation, not an assertion. Kept a
   * separate pattern because folding it into the others would put them back over the regex
   * complexity budget.
   */
  private static final Pattern MITIGATION_DO_SUPPORTED =
      Pattern.compile(
          "\\b(do|does|did)\\s+(?!(no|not|never)\\b)(\\w+\\s+)?"
              + "(sanitiz|escap|validat|parameteriz|encod)es?\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The mitigation asserted as the defense itself operating ("the sanitizer runs on render", "the
   * validation applies to every request"): a defense-stemmed subject with an operate-family verb
   * after it. Invisible to every other mitigation pattern — the clause has no auxiliary and its
   * verb is not in the subject-slot list — and exactly the wording a comma-coordinated follow-up
   * takes ("Nothing escapes, but the sanitizer runs on render"), where {@link
   * #DEFENSE_OBJECT_AFTER_VERB}'s comma exclusion keeps the absence claim registered, so without
   * this pattern the floor over-fired on a sentence that asserts the defense runs (#696). One gap
   * word is admitted between the subject and the verb, mirroring {@link #MITIGATION_DO_SUPPORTED}'s
   * adverb gap, so "the sanitizer always runs" is not hidden by its adverb; the gap word must not
   * be a negator, so "the sanitizer never runs" stays an absence statement, and {@link
   * #hasUndeniedDefenseAction} drops a match preceded by a {@link #NEGATING_DETERMINER}, so "no
   * sanitizer runs" stays one too. Held in two patterns — {@link #DEFENSE_ACTION_SUBJECT} is the
   * subject-and-gap prefix, end-anchored before this verb token, with the gap word captured so the
   * negator exclusion moves into {@link #hasUndeniedDefenseAction} — only because the single
   * pattern that spelled both out was more than the regex complexity budget allows.
   */
  private static final Pattern DEFENSE_ACTION_VERB =
      Pattern.compile(
          "\\b(runs?|ran|running|executes?|executed|applies|applied|fires?|fired)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The defense-stemmed subject and its one-word gap before a {@link #DEFENSE_ACTION_VERB} token,
   * end-anchored like {@link #NEGATING_SUBJECT_BEFORE_VERB}; the gap word is captured for the
   * negator exclusion in {@link #hasUndeniedDefenseAction}.
   */
  private static final Pattern DEFENSE_ACTION_SUBJECT =
      Pattern.compile(
          "\\b(sanitiz|escap|validat|parameteriz|encod|filter)\\w*\\s+((\\w+)\\s+)?\\z",
          Pattern.CASE_INSENSITIVE);

  /** The gap word that turns a defense-action pair into its own denial ("sanitizer never runs"). */
  private static final Pattern DEFENSE_ACTION_NEGATOR_GAP =
      Pattern.compile("no|not|never", Pattern.CASE_INSENSITIVE);

  /**
   * A negating determiner or preposition closing the text before a {@link #DEFENSE_ACTION_SUBJECT}
   * match ("<i>no</i> sanitizer runs", "<i>without</i> escaping applied"), with room for two
   * modifiers ("no working sanitizer runs", "not a single sanitizer runs"): the clause then states
   * the defense does NOT operate and must not read as a mitigation. Anchored to the end of the text
   * before the match, like {@link #NEGATING_SUBJECT}. Accepted residual, matching pre-#696
   * behavior: an idiomatic negator ("no doubt the sanitizer runs", "not to mention") also satisfies
   * this pattern and denies a genuinely asserted mitigation — exempting idioms is an open-ended
   * lexicon problem a bounded regex cannot close.
   */
  private static final Pattern NEGATING_DETERMINER =
      Pattern.compile(
          "\\b(no|not|never|without|nor)\\s+(\\w+\\s+){0,2}\\z", Pattern.CASE_INSENSITIVE);

  /**
   * A conditional clause — a hypothesis the finding raises, not a fact it states. Matches from the
   * conditional marker to the end of that clause, so only the hypothetical span is removed and
   * whatever the finding asserts around it survives.
   *
   * <p>Both floor defeaters are assertion tests, and neither regex can carry mood: "If the feedback
   * API sanitizes body on write, the exploit is neutralized" satisfies {@link
   * #MITIGATION_ASSERTED_SUBJECT} on the token pair "API sanitizes" even though the sentence goes
   * on to reject the hypothesis ("but a sanitizer you cannot see is not a sanitizer"). That
   * phrasing is not incidental — #575's review prompt REQUIRES a demonstrated-sink finding whose
   * mitigating layer was not shown to name the exact layer to verify, so the instruction
   * manufactures the wording the defeater then reads as a mitigation (#608). Scoping to the clause
   * is the same narrowing the hedging scan already needed for the same reason.
   *
   * <p>The clause ends at a real clause boundary — strong punctuation, or a coordinator that opens
   * the consequent ("but", "so", "then"...) — and deliberately NOT at a comma. A coordinator
   * immediately followed by a comma is a parenthetical still inside the protasis ("If, however, the
   * API always sanitizes the body on write, ...") and does not end the span; stopping there left
   * the mitigation verb in text read as asserted, the under-firing this pattern exists to remove. A
   * protasis carries its own commas ("If the feedback API, per its own contract, always sanitizes
   * the body on write, ..."), and stopping at the first one left the mitigation verb sitting in
   * text read as asserted, which is the very under-firing this pattern exists to remove. The
   * coordinator boundary is what keeps the consequent: "If it were stored as plain text this would
   * be moot, but React escapes it at render" still asserts its mitigation, and that assertion must
   * still defeat the floor, since over-firing the floor is the dangerous direction (#594).
   *
   * <p>Residual trade-off, chosen deliberately: a consequent separated by a bare comma and nothing
   * else ("If you follow the render path, React escapes the value") is swallowed with the protasis,
   * so its mitigation no longer defeats the floor — and so is a comma-spliced consequent whose
   * coordinator itself trails a comma ("this would be moot, however, React escapes it"), since a
   * regex cannot tell that parenthetical from the one inside the protasis. In the other direction,
   * a coordinator word used adverbially without a following comma ("If, however unlikely, ..." or
   * "If, but only if, ...") still ends the span early and can leave a protasis verb read as
   * asserted: recognizing comma-delimited parentheticals in general needs pairing the delimiters,
   * which a bounded regex cannot do, and that phrasing is rare in review findings — accepted as
   * residual under-fire, the safe direction. Commas cannot serve both roles, and this is the safer
   * half — the finding must ALSO name a sink and ALSO claim nothing sanitizes it before the floor
   * can fire at all, and the floor only lifts risk, leaving confidence and every other signal where
   * the model put them.
   *
   * <p>Plain "should" is NOT a marker. Only inverted "Should the API sanitize ..." is a hypothesis,
   * and its bare infinitive matches none of the mitigation-asserted patterns' verb forms, so
   * listing it bought nothing — while "It should be noted that the API sanitizes body on write" is
   * an assertion, and treating it as a hypothesis hid a real mitigation from the defeater.
   */
  private static final Pattern CONDITIONAL_CLAUSE =
      Pattern.compile(
          "\\b(if|unless|whether|in case|assuming|provided that)\\b"
              + "(?:(?!\\b(but|so|then|however|therefore|otherwise)\\b(?!,))"
              + "[^;:.!?\\n\\r\\u2013\\u2014])*",
          Pattern.CASE_INSENSITIVE);

  /**
   * Code a finding quotes: a span between backticks, straight or curly double quotes, or single
   * quotes, on one line. A single quote counts only outside a word, so the apostrophes of "can't"
   * and "user's" never pair up into a span. The group of the alternative that matched is the quoted
   * text.
   */
  private static final Pattern QUOTED_SPAN =
      Pattern.compile(
          "`([^`\\n]{1,300})`|[\"\u201C]([^\"\u201C\u201D\\n]{1,300})[\"\u201D]|(?<!\\w)'([^'\\n]{1,300})'(?!\\w)");

  /**
   * A call expression a finding names without quoting it ({@code r.PathValue("id")}, {@code
   * q.get("ward")}): a dotted name and an argument list with no nested parentheses.
   */
  private static final Pattern CALL_EXPRESSION =
      Pattern.compile("([A-Za-z_][\\w.]{0,80}\\([^()\\n]{0,80}\\))");

  private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");

  /** Quoted code shorter than this is a name or a word, not a fragment of the path. */
  private static final int MIN_FRAGMENT_CHARS = 6;

  /** The sink and the value's way to it: code quoted from two different lines of the diff. */
  private static final int TAINT_PATH_FRAGMENTS = 2;

  /** The floor an unmitigated-injection-sink finding may never publish below (#570). */
  private static final RiskLevel INJECTION_SINK_FLOOR = RiskLevel.HIGH;

  private static final String HIGH_LABEL = "high";

  private static final String MEDIUM_LABEL = "medium";

  /**
   * The paragraph {@link #markUnscreened} appends to a finding the second-pass audit did not rule
   * on (#885). Worded so it names only what is true on every path that reaches it — no verdict, and
   * a confidence ceiling — and deliberately free of hedge words and of the escalation terms {@code
   * SeverityCalibrator} reads, so it cannot move a later deterministic pass. The similarity passes
   * read descriptions through {@link #withoutUnverifiedNote}, so two findings carrying the same
   * note do not look alike because of it.
   */
  public static final String UNVERIFIED_NOTE =
      "_Unverified: the second-pass audit returned no verdict on this finding, so its confidence is"
          + " capped at medium._";

  /** The verifier response's only field, and the array salvage keys on when the body is cut. */
  private static final String VERDICTS = "verdicts";

  /**
   * The decision labels the audit acts on, and so the only ones {@link #candidatesCovered} counts
   * as a screened candidate. Read through {@link #decisionOf} by both that count and {@link
   * #apply}'s switch, so what the review DOES with a verdict and what it CLAIMS it verified cannot
   * drift (#710): every other label — absent, blank, or a word this service does not recognize —
   * lands in {@code apply}'s fail-open default, where the finding posts {@linkplain #markUnscreened
   * marked unscreened} (#885). The strictness matches {@link #strictRisk}/{@link
   * #strictConfidence}: an uninterpretable label from model output is treated as absent rather than
   * guessed at.
   */
  private static final Set<String> ACTED_ON_DECISIONS =
      Set.of("confirmed", "downgraded", "rejected");

  /**
   * Audits the response's findings; {@code diff}, {@code projectStack} and {@code previousFindings}
   * must already be escaped for prompt templating, the same values handed to the review call.
   * Previous findings let the verifier reject re-raises of answered findings. {@code
   * ledgerSessionId} is the review's {@link ReviewTokenLedger} key ({@link
   * ReviewTokenLedger#keyFor}): the call's usage is recorded against it, and once the review's
   * spend ceiling is reached the call is skipped fail-open, keeping the unverified findings — each
   * one {@linkplain #markUnscreened marked unscreened} rather than published as if it had been
   * screened (#885).
   */
  public ReviewResponse verify(
      long ledgerSessionId,
      ReviewResponse response,
      String diff,
      String projectStack,
      String previousFindings) {
    return verify(ledgerSessionId, response, diff, projectStack, previousFindings, coverage -> {});
  }

  /**
   * The {@link #verify(long, ReviewResponse, String, String, String)} variant that also reports how
   * much of the candidate set the verifier actually covered, so the posted review can disclose an
   * unverified or partially verified finding set instead of leaving that state log-only (#623). The
   * sink receives exactly one {@link VerificationCoverage} per attempted verification — nothing is
   * reported when the verifier is disabled or there is nothing to verify — and the fail-open
   * contract is untouched: coverage changes what the review says, never which findings it keeps.
   */
  public ReviewResponse verify(
      long ledgerSessionId,
      ReviewResponse response,
      String diff,
      String projectStack,
      String previousFindings,
      Consumer<VerificationCoverage> coverageSink) {
    return verify(
        ledgerSessionId, response, "", diff, projectStack, previousFindings, coverageSink);
  }

  /**
   * The variant that also hands the verifier the PR title and description, pre-escaped and fenced
   * the same way the review call receives them.
   *
   * <p>#711: without it a candidate weighing the description against the code is unverifiable by
   * construction — the claim's other half is simply absent — and the verifier's own prompt tells it
   * to reject a claim whose material is not provided. Across one dogfood round, five PRs planted
   * the same description-versus-code mismatch and the verifier rejected two of them on exactly that
   * ground while keeping three, which is a coin flip rather than a judgement: the code fact was
   * equally checkable in all five. Supplying the material makes the ground inapplicable instead of
   * asking the model to remember not to apply it.
   *
   * <p>Empty {@code prContext} is the honest default for a caller that has none, and leaves the
   * section out of the prompt entirely rather than sending an empty heading.
   */
  public ReviewResponse verify(
      long ledgerSessionId,
      ReviewResponse response,
      String prContext,
      String diff,
      String projectStack,
      String previousFindings,
      Consumer<VerificationCoverage> coverageSink) {
    return verify(
        ledgerSessionId,
        response,
        new Material(prContext, diff, projectStack, previousFindings, FindingEvidence.NONE),
        coverageSink);
  }

  /**
   * The variant the others delegate to, whose {@link Material} also hands each candidate the
   * evidence it rests on that the verifier's own slots do not carry: what its cited {@code
   * path:line} resolves to in the repository at the head commit (#650), and what the review context
   * sections the verifier is not given say about it (#475).
   *
   * <p>The verifier's material is a diff, so a finding whose evidence sits in the same file just
   * outside the nearest hunk — or in a coverage report or a maintainer rule it was never handed —
   * reads to it as a claim about material nobody showed it, the ground its own prompt tells it to
   * reject on. Both resolutions are deterministic and add no model call; they ride on the candidate
   * rather than in slots of their own, so a finding is judged against its own grounding, and a
   * context dimension added to the review pass needs no new verifier input.
   *
   * <p>{@link FindingEvidence#NONE} is the honest default for a caller that resolved none, and
   * leaves both candidate fields out entirely.
   */
  public ReviewResponse verify(
      long ledgerSessionId,
      ReviewResponse response,
      Material material,
      Consumer<VerificationCoverage> coverageSink) {
    return floorEstablishedConfidence(
        floorInjectionSinkRisk(audit(ledgerSessionId, response, material, coverageSink)),
        response,
        material.diff(),
        material.evidence());
  }

  /**
   * The verifier system prompt for these candidates (#665). With dimension routing on, a routed
   * carve-out is carried only when some candidate is anchored in a file of a kind its dimension
   * covers — a mock-fidelity finding sits on a stub line, a config-key documentation finding on the
   * documentation line, an artifact-reference finding in the file naming the artifact — judged from
   * the path alone, with every dimension for a path the router does not recognize. Off, it is the
   * monolithic prompt.
   */
  private String verifierSystemPrompt(List<ReviewResponse.Finding> candidates) {
    if (!config.review().dimensionRoutingEnabled()) {
      return FindingVerifierPrompts.SYSTEM;
    }
    var dimensions =
        ReviewDimensionRouter.dimensionsForPaths(
            candidates.stream().map(ReviewResponse.Finding::file).toList());
    return FindingVerifierPrompts.verifierSystemPrompt(dimensions);
  }

  /**
   * The verifier's answer, the call made once more when it returns no body and the spend ceiling
   * allows it (#1079: kotlin ThrillhouseBot-test#276 posted all 17 round-1 findings unverified on
   * one empty body).
   */
  private String answerOrRepeat(long ledgerSessionId, Supplier<String> call, int candidates) {
    var raw = call.get();
    if ((raw == null || raw.isBlank()) && !tokenLedger.ceilingReached(ledgerSessionId)) {
      Log.warnf(
          "Finding verification returned no response body — repeating the call once for the %d"
              + " candidate finding(s)",
          candidates);
      raw = call.get();
    }
    return raw;
  }

  /** The audit itself; {@link #verify} applies the deterministic severity floor to its result. */
  private ReviewResponse audit(
      long ledgerSessionId,
      ReviewResponse response,
      Material material,
      Consumer<VerificationCoverage> coverageSink) {
    var evidence = material.evidence();
    ReviewResponse screened = demoteHedgedBlockingFindings(dropSelfRetractedFindings(response));
    if (!config.review().verifierEnabled() || screened.findings().isEmpty()) {
      return screened;
    }
    if (tokenLedger.ceilingReached(ledgerSessionId)) {
      // The verifier is a fresh billed call; once the ceiling is reached it is not made. Skipping
      // fail-open keeps the unverified findings — degraded quality, never a lost review.
      Log.warnf(
          "Finding verification for review session %d skipped at the review's token spend ceiling"
              + " (%d tokens spent, ceiling %d — REVIEW_MAX_TOKENS_PER_REVIEW); keeping the %d"
              + " unverified finding(s)",
          ledgerSessionId,
          tokenLedger.tokensSpent(ledgerSessionId),
          tokenLedger.ceiling(),
          screened.findings().size());
      coverageSink.accept(new VerificationCoverage(screened.findings().size(), 0));
      return markUnscreened(screened);
    }
    try {
      var candidates =
          PromptTemplateEscaper.escape(renderCandidates(screened.findings(), evidence));
      var systemPrompt = verifierSystemPrompt(screened.findings());
      Supplier<String> call =
          () ->
              meteredVerifierCall(
                  ledgerSessionId,
                  () ->
                      verifier.verify(
                          candidates,
                          Objects.requireNonNullElse(material.prContext(), ""),
                          material.diff(),
                          material.projectStack(),
                          Objects.requireNonNullElse(material.previousFindings(), ""),
                          systemPrompt));
      var raw = answerOrRepeat(ledgerSessionId, call, screened.findings().size());
      if (raw == null || raw.isBlank()) {
        // The unwrap helper's documented "no response" soft failure, which this caller has to
        // honour like every other one: a reasoning model can spend the whole output budget on
        // reasoning tokens and return an empty body with no length stop. Keeping the unverified
        // findings is this service's error contract; handing the absent body to the JSON
        // extraction instead reported an expected outcome as a verification fault.
        Log.warnf(
            "Finding verification returned no response body — keeping the %d unverified finding(s)",
            screened.findings().size());
        coverageSink.accept(new VerificationCoverage(screened.findings().size(), 0));
        return markUnscreened(screened);
      }
      var verification = parseOrSalvage(raw, screened.findings());
      var applied = apply(screened, verification, evidence.outcomes());
      // Accepted only after apply() succeeded: the fail-open catch below records (N, 0) for any
      // failure, so recording before it could double this attempt's candidates if apply threw.
      coverageSink.accept(
          new VerificationCoverage(
              screened.findings().size(),
              (int) candidatesCovered(verification.verdicts(), screened.findings())));
      return applied;
    } catch (AiResponseTruncatedException e) {
      return salvageTruncatedVerdicts(screened, e, evidence.outcomes(), coverageSink);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Finding verification failed — keeping the %d unverified finding(s)",
          screened.findings().size());
      coverageSink.accept(new VerificationCoverage(screened.findings().size(), 0));
      return markUnscreened(screened);
    }
  }

  /**
   * Parses the verifier body, salvaging the verdicts that completed when it arrives cut mid-JSON
   * (#546). Production has seen the body cut with no {@code finish_reason=length} reported, so it
   * never reaches the truncation lane above: it landed in the generic catch and every verdict was
   * thrown away, leaving a response that carried nine complete verdicts and a tenth cut off
   * contributing nothing. The cut body is well-formed up to the cut, so {@link
   * TruncatedResponseSalvager} recovers the verdicts that closed — the same machinery the review
   * lane already uses, not a second parser.
   *
   * <p>Salvage is strictly additive to the fail-open contract: a candidate whose verdict fell on
   * the far side of the cut simply has no verdict, and {@link #apply} keeps such a finding,
   * {@linkplain #markUnscreened marked unscreened} — a missing verdict never rejects or downgrades
   * anything. When nothing at all is recoverable the parse failure is rethrown, so the caller logs
   * and fails open as before.
   */
  private VerificationResponse parseOrSalvage(String raw, List<ReviewResponse.Finding> findings) {
    try {
      return mapper.readValue(ReviewResponseParser.extractJson(raw), VerificationResponse.class);
    } catch (RuntimeException e) {
      // Nothing recoverable: the caller gets the parse failure itself.
      var salvaged =
          Optional.of(salvager.salvageArray(raw, VERDICTS, VerificationResponse.Verdict.class))
              .filter(verdicts -> !verdicts.isEmpty())
              .orElseThrow(() -> e);
      var candidates = findings.size();
      var verified = candidatesCovered(salvaged, findings);
      Log.warnf(
          "Finding verification response was cut mid-JSON (%s); salvaged %d verdict(s) covering %d"
              + " of %d candidate finding(s) — the remaining %d stay unverified",
          e.getMessage(), salvaged.size(), verified, candidates, candidates - verified);
      return new VerificationResponse(salvaged);
    }
  }

  /**
   * Applies the verdicts that closed before the model's response-length cap cut the body (#599).
   * Same salvage as {@link #parseOrSalvage}, on the other lane that reaches a cut body: this one
   * arrives as a reported {@code finish_reason=length} rather than as a parse failure, so it never
   * passed through the parse path at all.
   *
   * <p>The cut text only became reachable here when {@link AiResponses#textOrThrowOnTruncation} was
   * given {@link Result#content()} to carry on the failure (#592/#580) — before that the blocking
   * lanes passed {@code null}, so a verification call cut mid-JSON discarded every verdict it had
   * already paid for, including the complete ones. Nothing else about the lane changes: the
   * truncation is still not retried, and a body with nothing recoverable in it (no partial body at
   * all, or a cut before the first verdict closed) fails open exactly as before, keeping every
   * unverified finding.
   */
  private ReviewResponse salvageTruncatedVerdicts(
      ReviewResponse screened,
      AiResponseTruncatedException e,
      Outcomes outcomes,
      Consumer<VerificationCoverage> coverageSink) {
    var candidates = screened.findings().size();
    var salvaged =
        salvager.salvageArray(e.partialBody(), VERDICTS, VerificationResponse.Verdict.class);
    if (salvaged.isEmpty()) {
      // The verifier fails open by design; say why so a cap is not mistaken for a provider fault.
      Log.warnf("Finding verification — keeping unverified findings. %s", e.getMessage());
      coverageSink.accept(new VerificationCoverage(candidates, 0));
      return markUnscreened(screened);
    }
    var verified = candidatesCovered(salvaged, screened.findings());
    Log.warnf(
        "Finding verification was cut at the model's response-length cap; salvaged %d verdict(s)"
            + " covering %d of %d candidate finding(s) — the remaining %d stay unverified. %s",
        salvaged.size(), verified, candidates, candidates - verified, e.getMessage());
    var applied = apply(screened, new VerificationResponse(salvaged), outcomes);
    coverageSink.accept(new VerificationCoverage(candidates, (int) verified));
    return applied;
  }

  /**
   * How many distinct candidates the verdicts actually screened — the {@code verified} half of the
   * {@link VerificationCoverage} every lane reports, and so what the published review claims a
   * second stage ruled on (#623). Salvage is best-effort over model output, so a verdict can carry
   * an id outside the 1-based candidate range; counting only the ids in range keeps the log honest
   * about what stayed unverified.
   *
   * <p>Duplicate ids are collapsed through {@link #byCandidateId} before any label is read, so the
   * verdict counted for an id is exactly the one {@link #apply} acted on (#735).
   *
   * <p>An id alone is not coverage. A verdict whose decision label is absent, blank or not one of
   * {@link #ACTED_ON_DECISIONS} falls into {@link #apply}'s fail-open default, where the candidate
   * posts unscreened ({@link #markUnscreened}) — the same state a candidate with no verdict at all
   * ends in — so counting it screened published an unverified finding inside a set the review
   * called fully verified (#710). That is the harm #623 exists to prevent, and it is the dangerous
   * direction: the empty-body path keeps every finding unverified and says so, while a set that
   * mixes verified and unverified findings and reads as fully screened tells the reader nothing is
   * outstanding. Undercounting instead only costs an over-cautious clause on a finding the audit
   * did rule on in words this service cannot read.
   *
   * <p>Both cut lanes (#546/#617) measure through here, which settles the two edges a cut can land
   * on. Nothing decidable salvaged reports {@code (N, 0)} — {@link
   * VerificationCoverage.Outcome#NONE}, the same disclosure the empty-body path renders, because
   * the findings are in the same state: the verifier ruled on none of them. A cut whose salvage
   * covers every candidate reports {@code (N, N)} — genuinely {@link
   * VerificationCoverage.Outcome#FULL}, and deliberately silent. That is not a hypothetical shape:
   * a body cut after the verdicts array closed raises Jackson's "expected close marker for Object"
   * against the ROOT object, and every verdict in it is complete. What the cut destroyed there is
   * the body's tail — the closing punctuation, or elements for ids that do not exist — so every
   * finding did receive a decision the audit applied, and disclosing a gap would tell the reader a
   * fully screened set was not screened. The cut is logged either way, so an operator chasing the
   * response-length cap keeps the signal the reader does not need.
   *
   * <p>A verdict whose echoed key names no candidate (#1322, #1402) is not coverage either: {@link
   * #byCandidateId} leaves it out for both readers.
   */
  private static long candidatesCovered(
      List<VerificationResponse.Verdict> salvaged, List<ReviewResponse.Finding> candidates) {
    return byCandidateId(salvaged, namedCandidates(salvaged, candidates)).values().stream()
        .filter(verdict -> ACTED_ON_DECISIONS.contains(decisionOf(verdict)))
        .count();
  }

  /**
   * The one verdict per candidate id, first element wins — the single collapse both {@link #apply}
   * and {@link #candidatesCovered} resolve duplicates through, so neither can read a verdict the
   * other ignored (#735).
   *
   * <p>Sharing {@link #decisionOf} was only half of what #710 needs. The two readers also have to
   * agree on <em>which</em> verdict an id's decision is read from, and they did not: {@code apply}
   * collapsed duplicates first and read the label from the survivor, while the count filtered by
   * label first and de-duplicated the ids that were left. An id carrying an undecidable element
   * followed by a decidable one therefore landed in {@code apply}'s fail-open default — the finding
   * posts unscreened — while the count called that candidate screened, which is the
   * published-set-reads-as-fully-screened harm #623 exists to prevent, reached by a narrower route.
   * The drift is one-directional (the reverse order already agreed), so it only ever over-counted,
   * i.e. exclusively toward the dangerous side.
   *
   * <p>Duplicates are model output, not a hypothetical: the collapse predates this fix, first-wins
   * is the behaviour the audit already applies, and the count now inherits it rather than inventing
   * a second resolution.
   *
   * <p>A verdict counts for the candidate its echoed key names ({@link #candidateKey}, #1322,
   * #1402), read through {@link EchoedKeys#resolve}: its own id when that candidate has the key,
   * otherwise the one candidate that has it, unless a verdict whose id and key agree, or an earlier
   * verdict read by its key, already names that candidate. A verdict with no key, or a key no
   * candidate or two candidates have, is left out, so its candidate posts unscreened as if the
   * verifier had not ruled on it: a swapped id can neither reject nor downgrade the wrong finding.
   */
  private static Map<Integer, VerificationResponse.Verdict> byCandidateId(
      List<VerificationResponse.Verdict> verdicts, int[] named) {
    var byId = new HashMap<Integer, VerificationResponse.Verdict>();
    for (var i = 0; i < verdicts.size(); i++) {
      if (named[i] > 0) {
        byId.putIfAbsent(named[i], verdicts.get(i));
      }
    }
    return byId;
  }

  /** For each verdict, the number of the candidate its echoed key names, or 0 (#1402). */
  private static int[] namedCandidates(
      List<VerificationResponse.Verdict> verdicts, List<ReviewResponse.Finding> candidates) {
    return EchoedKeys.resolve(
        candidates.stream().map(FindingVerificationService::candidateKey).toList(),
        verdicts.stream().map(VerificationResponse.Verdict::id).toList(),
        verdicts.stream().map(VerificationResponse.Verdict::key).toList());
  }

  /**
   * The key a candidate is shown with and its verdict must echo: the finding key over its file,
   * line and title ({@link SuggestionFormatter#findingKey}), the same digest the thread marker
   * carries.
   */
  static String candidateKey(ReviewResponse.Finding finding) {
    return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
  }

  /**
   * The verdict's decision, normalized the one way both {@link #apply} and {@link
   * #candidatesCovered} read it; the empty string for a candidate with no verdict and for a verdict
   * carrying no label. One reader so the two cannot disagree about what counts as a decision — the
   * drift #710 was filed on.
   *
   * <p>Stripped, so the strictness genuinely matches {@link #strictRisk}/{@link #strictConfidence}
   * as documented: {@code "rejected "} was unreadable as a decision while {@code "high "} was a
   * readable rating, an asymmetry nothing intended (#735). Both readers take the same value, so
   * this never drove a drift — it only cost an over-cautious keep and an under-count.
   */
  private static String decisionOf(VerificationResponse.Verdict verdict) {
    return verdict == null || verdict.verdict() == null
        ? ""
        : verdict.verdict().strip().toLowerCase(Locale.ROOT);
  }

  /**
   * The verifier call's answer text, its usage recorded first: a truncated response was still
   * billed, so its spend counts. {@code null} or blank for no response body. A call whose reasoning
   * spent the whole cap before any answer is repeated once at a lower effort (#1169).
   */
  private String meteredVerifierCall(long ledgerSessionId, Supplier<Result<String>> call) {
    var result =
        ReasoningRepeat.blocking(
            "Finding verification for review session " + ledgerSessionId,
            call,
            () -> ReasoningRepeat.effortFor(config, true),
            () -> ReasoningRepeat.enableHint(config),
            () -> tokenLedger.ceilingReached(ledgerSessionId),
            answer -> recordVerifierUsage(ledgerSessionId, answer),
            () -> tokenLedger.recordReasoningStepDown(ledgerSessionId));
    return AiResponses.textOrThrowOnTruncation(
        result, "Finding verification", responseCaps.forLane(AiResponses.ModelLane.CONCISE));
  }

  /**
   * Records the verifier call's provider-reported usage in the review's ledger. The blocking AI
   * service returns usage on its {@link Result}, so it is recorded here directly — the
   * observability listener only correlates calls made under the streaming path's session bind,
   * which this call never is. A missing result or usage (a provider that omits it) records nothing;
   * the ledger itself tolerates a null side of the count.
   */
  private void recordVerifierUsage(long ledgerSessionId, Result<String> result) {
    var usage = result == null ? null : result.tokenUsage();
    if (usage == null) {
      return;
    }
    tokenLedger.recordUsage(ledgerSessionId, usage.inputTokenCount(), usage.outputTokenCount());
  }

  /**
   * Deterministic backstop for #635: an entry whose own description concludes that no defect exists
   * is not a finding at all — the reviewer investigated a candidate, found it fine, and emitted the
   * analysis anyway, with a title asserting a defect the body disclaims. Dropping it here saves the
   * verifier the round trip of rejecting it, and keeps it out of the published review on the ~1/3
   * of runs where verification fails open (#623).
   *
   * <p>Read on the description's CONCLUDING clause only — the last non-blank one — because that is
   * where a genuine retraction lands ("...; no finding here."), while a mid-body denial about one
   * code path followed by an asserted defect ("no issue on the happy path; the error path leaks")
   * is a real finding that must survive. Within that clause the phrase must also be the final
   * assertion — only a {@linkplain #RETRACTION_TAIL closing tail} may follow it — so a scoped
   * denial ("no defect in the fast path"), an attributed one ("the previous review's no defect here
   * conclusion is wrong"), and an asserting continuation ("no defect on the happy path, but/so the
   * error path leaks") all keep the finding. Under-fire is the safe direction — a retraction this
   * scan misses still reaches the verifier, which is today's behavior.
   *
   * <p>A finding whose last sentence calls the code correct and only asks for a comment goes the
   * same way, under the narrower test of {@link #endsOnCorrectCode} and {@link #mayBeDropped}
   * (#1718).
   */
  static ReviewResponse dropSelfRetractedFindings(ReviewResponse response) {
    if (response.findings().isEmpty()) {
      return response;
    }
    var kept = new ArrayList<ReviewResponse.Finding>(response.findings().size());
    for (ReviewResponse.Finding finding : response.findings()) {
      if (retractsItself(finding)
          && (concludesNoDefect(finding.description()) || mayBeDropped(finding))) {
        Log.infof(
            "Dropping finding '%s' (%s:%d): its own description concludes no defect exists",
            LogSafe.oneLine(finding.title()), LogSafe.oneLine(finding.file()), finding.line());
      } else {
        kept.add(finding);
      }
    }
    if (kept.size() == response.findings().size()) {
      return response;
    }
    return ReviewResponse.builder()
        .findings(kept)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(recount(response.summary(), kept))
        .build();
  }

  /**
   * Whether the finding's own text takes back the defect its title asserts, whatever its risk: the
   * reading a merge leaves a copy out by, since the merged finding can end at another risk.
   */
  public static boolean retractsItself(ReviewResponse.Finding finding) {
    return finding.description() != null
        && !finding.description().isBlank()
        && (concludesNoDefect(finding.description()) || endsOnCorrectCode(finding));
  }

  /**
   * Whether a finding that {@linkplain #endsOnCorrectCode ends on correct code} is dropped without
   * the verifier: its risk is medium or low, and its suggestion, when it still has one, changes no
   * code. An earlier step can remove the suggestion, so having none says nothing.
   */
  private static boolean mayBeDropped(ReviewResponse.Finding finding) {
    var grade = strictRisk(finding.risk());
    return (grade == RiskLevel.MEDIUM || grade == RiskLevel.LOW)
        && (finding.suggestionNew() == null
            || SuggestionFormatter.addsOnlyComments(
                finding.file(), finding.suggestionOld(), finding.suggestionNew()));
  }

  /**
   * Whether the description ends on "..., which is correct. The code is correct, but could benefit
   * from a comment" (#1718), read in English only. It is a closed form, not a reading of the text,
   * so everything it does not hold word for word keeps the finding: a description of more than one
   * paragraph, a title or an analysis with a word that brings in a second problem or a text that
   * may be the wrong part, and an injection sink the finding says nothing neutralizes.
   */
  private static boolean endsOnCorrectCode(ReviewResponse.Finding finding) {
    var text = finding.description().strip();
    var start = 0;
    var sentences = SENTENCE_START.matcher(text);
    while (sentences.find()) {
      start = sentences.end();
    }
    var analysis = text.substring(0, start).stripTrailing();
    var opening = CORRECT_CODE.matcher(text).region(start, text.length());
    if (!analysis.endsWith(CONCESSION)
        || !opening.lookingAt()
        || !COMMENT_WISH.matcher(text).region(opening.end(), text.length()).matches()) {
      return false;
    }
    if (text.lines().count() > 1 || assertsUnmitigatedSink(finding)) {
      return false;
    }
    var title = Objects.requireNonNullElse(finding.title(), "");
    var rest = title + "\n" + analysis;
    return !JOINED_TITLE.matcher(title).find()
        && !SECOND_PROBLEM.matcher(rest).find()
        && !NAMED_TEXT.matcher(rest).find();
  }

  /** Whether the text's last non-blank clause is an unretracted no-defect conclusion. */
  private static boolean concludesNoDefect(String description) {
    // The text is stripped first, so split (which drops trailing empty strings) always leaves the
    // clause holding the final non-whitespace character in the last slot.
    String[] clauses = CLAUSE_BOUNDARY.split(description.strip());
    String last = clauses[clauses.length - 1];
    for (Pattern wording : NO_DEFECT_CONCLUSIONS) {
      Matcher conclusion = wording.matcher(last);
      // The phrase must be the clause's FINAL assertion: only a closing tail may follow it. A
      // clause that goes on to scope the denial, attribute it, or assert something else is not a
      // retraction of the whole entry, so it keeps the finding.
      while (conclusion.find()) {
        if (RETRACTION_TAIL.matcher(last).region(conclusion.end(), last.length()).matches()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Deterministic guard that runs even when the AI verifier is disabled or fails: a
   * blocking-eligible finding whose own wording hedges ("may", "might", "could"...) is by
   * definition not a demonstrated failure, so its confidence drops to medium — it still posts, but
   * can no longer request changes on its own.
   *
   * <p>The hedge is read clause by clause: a hedge word inside a clause that names something to
   * verify is the verification request the prompt mandates next to a demonstrated defect, not a
   * hedge of the defect. Scanning the whole body made that mandated clause self-defeating on the
   * security class it was written for — a demonstrated injection whose description named the
   * unshown sanitizing layer lost its blocking confidence for saying so (#570).
   */
  static ReviewResponse demoteHedgedBlockingFindings(ReviewResponse response) {
    if (response.findings().isEmpty()) {
      return response;
    }
    var adjusted = new ArrayList<ReviewResponse.Finding>(response.findings().size());
    var changed = false;
    for (ReviewResponse.Finding finding : response.findings()) {
      if (isBlockingEligible(finding) && containsHedging(finding)) {
        Log.infof(
            "Demoting hedged %s finding '%s' to medium confidence",
            LogSafe.oneLine(finding.risk()), LogSafe.oneLine(finding.title()));
        adjusted.add(
            finding.with(
                finding.risk(),
                MEDIUM_LABEL,
                finding.file(),
                finding.line(),
                finding.title(),
                finding.description(),
                finding.suggestionOld(),
                finding.suggestionNew()));
        changed = true;
      } else {
        adjusted.add(finding);
      }
    }
    if (!changed) {
      return response;
    }
    return ReviewResponse.builder()
        .findings(adjusted)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(response.summary())
        .build();
  }

  /**
   * Deterministic severity floor for the one class the review prompt already pins (#570): a finding
   * that names an injection sink AND states that nothing sanitizes, escapes, validates, encodes or
   * parameterizes the value reaching it publishes at no less than "high" risk.
   *
   * <p>Applied to the audit's OUTPUT, so it holds however the level was arrived at — the review
   * call rating the class low in one framework and high in another, or the verifier taking it down
   * because a rendering or query-dialect semantic "is not verifiable here". Both were observed on
   * the same planted defect in two frameworks, published as CRITICAL inline against MEDIUM
   * collapsed; the prompt-side floor alone did not hold, because nothing downstream enforced it.
   *
   * <p>Only risk moves, and only upward: severity is a property of the defect class and its blast
   * radius, while "some layer I was not shown might neutralize this" is a statement about
   * confidence. Confidence is therefore left exactly where the model or the verifier put it — the
   * hedge survives, the misclassification does not. Placement follows: {@code Finding.postsInline}
   * keeps a high-risk finding on an inline thread however low its confidence, so the same defect
   * class stops landing in the collapsed "Things to double-check" block in one framework and on the
   * diff in another.
   *
   * <p>The trigger needs BOTH halves stated in the finding's own words, so it does not fire on a
   * mention of a sink in passing (a sink rendering a literal template) or on an unrelated finding
   * that happens to say "unvalidated". Both halves are token matches, though, so a sentence that
   * RULES THE SINK OUT can satisfy them out of its own negation ("not concatenated but
   * parameterized, so no SQL injection is possible"); two defeaters — a denied sink, and a
   * mitigation the finding says IS present — suppress the floor for exactly those. Both are read on
   * what the finding ASSERTS, with {@linkplain #CONDITIONAL_CLAUSE conditional clauses} removed
   * first: a hypothesis the finding raises and rejects in the same breath is not a statement that
   * the sink is safe, and the review prompt requires that hypothesis on this very class (#608). A
   * critical keeps its level: the floor lifts, never lowers.
   */
  static ReviewResponse floorInjectionSinkRisk(ReviewResponse response) {
    if (response.findings().isEmpty()) {
      return response;
    }
    var adjusted = new ArrayList<ReviewResponse.Finding>(response.findings().size());
    var changed = false;
    for (ReviewResponse.Finding finding : response.findings()) {
      if (!belowInjectionSinkFloor(finding)) {
        adjusted.add(finding);
        continue;
      }
      Log.infof(
          "Raising unmitigated-injection-sink finding '%s' from %s to %s risk; confidence stays %s",
          LogSafe.oneLine(finding.title()),
          LogSafe.oneLine(finding.risk()),
          HIGH_LABEL,
          LogSafe.oneLine(finding.confidence()));
      adjusted.add(
          finding.with(
              HIGH_LABEL,
              finding.confidence(),
              finding.file(),
              finding.line(),
              finding.title(),
              finding.description(),
              finding.suggestionOld(),
              finding.suggestionNew()));
      changed = true;
    }
    if (!changed) {
      return response;
    }
    return ReviewResponse.builder()
        .findings(adjusted)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(recount(response.summary(), adjusted))
        .build();
  }

  /**
   * Deterministic confidence floor for two findings whose evidence is established rather than hoped
   * for: neither publishes at confidence "low", the label that sends a medium finding to the
   * collapsed "Things to double-check" block and tells every reader to discount a high one.
   *
   * <ul>
   *   <li>An unmitigated injection sink whose taint path is in the diff (#926): the finding asserts
   *       the class {@link #floorInjectionSinkRisk} floors, and it quotes code from two different
   *       lines of the diff verbatim — the sink and the value's way to it. Round 10 posted four
   *       CRITICAL SQL injections at "low" confidence, each quoting the request read and the
   *       concatenated query from the same diff; nothing about that path was unseen.
   *   <li>A finding that cites a check this commit's CI had already failed (#952): {@link
   *       FindingEvidence#failingChecks} says the review's CI context records it. A test failure
   *       counted by hand is a hypothesis; the same failure reported by CI is a measurement, and
   *       two HIGH off-by-ones the failing test confirmed were posted as low-confidence items.
   * </ul>
   *
   * <p>Only "low" moves, and only to "medium": blocking under the default strictness needs "high",
   * so a floored finding still informs the verdict without deciding it, and every hedge, verifier
   * demotion or unverified cap that left a finding at "medium" stands.
   *
   * <p>Risk moves for the CI-cited finding alone, and only back up: when the audit lowered its risk
   * below what the review raised it at, the raised risk is restored (#952, #156: the two HIGH
   * defects the failing test confirmed were posted as MEDIUM). The failure measures the defect the
   * review graded, so a demotion the audit argued from reasoning does not stand against it. The
   * finding is paired with its raised copy by file, line and title; one the audit retitled or moved
   * keeps the audit's grade.
   *
   * <p>A floored finding posts inline with its suggestion, and an audit that took the finding down
   * to "low" — the review raised it higher in {@code raised} — doubted the finding as it was
   * written, its fix included. So such a lifted finding keeps its anchor but loses {@code
   * suggestion_new}: the established evidence restores the finding, not a fix the audit may have
   * judged unreliable. A fix the audit judged on its own (#1080) is already corrected or dropped by
   * then.
   *
   * @param raised the findings as the review raised them, before the audit
   */
  static ReviewResponse floorEstablishedConfidence(
      ReviewResponse response, ReviewResponse raised, String diff, FindingEvidence evidence) {
    return floorEstablishedConfidence(response, raised, codeLines(diff), evidence);
  }

  /**
   * The CI half of {@link #floorEstablishedConfidence}, applied to findings already verified: each
   * one at low confidence that cites a check {@code failing} records is lifted to medium, its
   * suggestion kept. The orchestrator applies it over the CI section it refreshed after the model
   * call, to a check that failed while the review ran (#1092, #952). The same instance when nothing
   * is lifted.
   */
  public static ReviewResponse floorCiCitedConfidence(
      ReviewResponse response, FailingChecks failing) {
    return floorEstablishedConfidence(
        response,
        response,
        List.of(),
        new FindingEvidence(CitedLocations.NONE, ContextEvidence.NONE, failing));
  }

  private static ReviewResponse floorEstablishedConfidence(
      ReviewResponse response,
      ReviewResponse raised,
      List<String> diffLines,
      FindingEvidence evidence) {
    if (response.findings().isEmpty()) {
      return response;
    }
    Set<String> raisedAboveLow =
        raised.findings().stream()
            .filter(finding -> Confidence.fromString(finding.confidence()) != Confidence.LOW)
            .map(FindingVerificationService::identity)
            .collect(Collectors.toSet());
    Map<String, String> raisedRisk = new HashMap<>();
    raised.findings().forEach(finding -> raisedRisk.putIfAbsent(identity(finding), finding.risk()));
    var adjusted = new ArrayList<ReviewResponse.Finding>(response.findings().size());
    var changed = false;
    for (ReviewResponse.Finding finding : response.findings()) {
      var floored = established(finding, raisedAboveLow, raisedRisk, diffLines, evidence);
      adjusted.add(floored);
      changed |= floored != finding;
    }
    if (!changed) {
      return response;
    }
    return ReviewResponse.builder()
        .findings(adjusted)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(response.summary())
        .build();
  }

  /**
   * {@code finding} with the floors of {@link #floorEstablishedConfidence} applied: confidence
   * lifted from low to medium on established evidence, and the raised risk restored on a CI
   * citation. The same instance when neither applies.
   */
  private static ReviewResponse.Finding established(
      ReviewResponse.Finding finding,
      Set<String> raisedAboveLow,
      Map<String, String> raisedRisk,
      List<String> diffLines,
      FindingEvidence evidence) {
    boolean ciCited = evidence.failingChecks().cites(finding);
    String risk = ciCited ? restoredRisk(finding, raisedRisk.get(identity(finding))) : null;
    boolean lift =
        Confidence.fromString(finding.confidence()) == Confidence.LOW
            && (ciCited || taintPathInDiff(finding, diffLines));
    if (!lift && risk == null) {
      return finding;
    }
    boolean auditLowered = lift && raisedAboveLow.contains(identity(finding));
    if (lift) {
      Log.infof(
          "Raising %s finding '%s' from low to medium confidence: its evidence is established%s",
          LogSafe.oneLine(finding.risk()),
          LogSafe.oneLine(finding.title()),
          auditLowered ? "; the audit lowered it, so its suggested fix is dropped" : "");
    }
    if (risk != null) {
      Log.infof(
          "Restoring %s finding '%s' to the %s risk it was raised at: a failing CI check confirms"
              + " it",
          LogSafe.oneLine(finding.risk()), LogSafe.oneLine(finding.title()), risk);
    }
    return finding.with(
        risk == null ? finding.risk() : risk,
        lift ? MEDIUM_LABEL : finding.confidence(),
        finding.file(),
        finding.line(),
        finding.title(),
        finding.description(),
        finding.suggestionOld(),
        auditLowered ? null : finding.suggestionNew());
  }

  /**
   * Whether the finding asserts an unmitigated injection sink, on the same reading {@link
   * #floorInjectionSinkRisk} uses, and quotes code from at least {@link #TAINT_PATH_FRAGMENTS}
   * different lines of the diff. Counting lines rather than fragments keeps two quotes of the one
   * concatenated query from passing for a path; two lines are the sink and the value's way to it in
   * every round-10 case, though a finding quoting two lines of the sink alone would pass too, at
   * the cost of a "medium" label on a claim it already makes in full.
   */
  private static boolean taintPathInDiff(ReviewResponse.Finding finding, List<String> diffLines) {
    if (!assertsUnmitigatedSink(finding)) {
      return false;
    }
    String text = findingText(finding);
    // Each distinct fragment once (a call expression can also be a quoted span), and the diff is
    // scanned only until the second line is found.
    var fragments = new LinkedHashSet<String>();
    for (Pattern span : List.of(QUOTED_SPAN, CALL_EXPRESSION)) {
      Matcher m = span.matcher(text);
      while (m.find()) {
        fragments.add(collapsedWhitespace(quotedText(m)).strip());
      }
    }
    var quotedLines = new HashSet<Integer>();
    for (String fragment : fragments) {
      if (fragment.length() >= MIN_FRAGMENT_CHARS) {
        IntStream.range(0, diffLines.size())
            .filter(i -> diffLines.get(i).contains(fragment))
            .findFirst()
            .ifPresent(quotedLines::add);
        if (quotedLines.size() >= TAINT_PATH_FRAGMENTS) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The diff's code lines — added, removed and context lines inside its hunks — with the line
   * marker dropped and whitespace collapsed. File headings, fences and hunk headers are left out,
   * so a finding that only names two files, whose paths appear in those headings, quotes no code.
   */
  private static List<String> codeLines(String diff) {
    var code = new ArrayList<String>();
    boolean inHunk = false;
    for (String line : Objects.requireNonNullElse(diff, "").lines().toList()) {
      if (line.startsWith("@@")) {
        inHunk = true;
      } else if (line.startsWith("diff --git ")
          || line.startsWith("### ")
          || line.startsWith("```")) {
        inHunk = false;
      } else if (isCodeLine(line)
          && (inHunk || (!line.startsWith("+++ ") && !line.startsWith("--- ")))) {
        code.add(collapsedWhitespace(line.substring(1)).strip());
      }
    }
    return code;
  }

  private static boolean isCodeLine(String line) {
    return !line.isEmpty() && "+- ".indexOf(line.charAt(0)) >= 0;
  }

  /**
   * The risk the review raised {@code finding} at, lower-cased, when the audit graded it lower;
   * {@code null} when there is no raised copy or the audit kept or raised the grade.
   */
  private static String restoredRisk(ReviewResponse.Finding finding, String raised) {
    if (raised == null) {
      return null;
    }
    RiskLevel before = RiskLevel.fromString(raised);
    return before.compareTo(RiskLevel.fromString(finding.risk())) < 0
        ? before.name().toLowerCase(Locale.ROOT)
        : null;
  }

  /**
   * A finding's location and title, the key a finding is paired with its raised copy on. A finding
   * the audit retitled or moved has no raised copy under it.
   */
  private static String identity(ReviewResponse.Finding finding) {
    return finding.file() + "\u0000" + finding.line() + "\u0000" + finding.title();
  }

  /** The text of whichever alternative of a span pattern matched. */
  private static String quotedText(Matcher m) {
    return IntStream.rangeClosed(1, m.groupCount())
        .mapToObj(m::group)
        .filter(Objects::nonNull)
        .findFirst()
        .orElse("");
  }

  private static String collapsedWhitespace(String text) {
    return WHITESPACE_RUN.matcher(text).replaceAll(" ");
  }

  private static boolean belowInjectionSinkFloor(ReviewResponse.Finding finding) {
    // Both enums declare constants most- to least-severe, so a higher ordinal is a lower rating.
    return RiskLevel.fromString(finding.risk()).ordinal() > INJECTION_SINK_FLOOR.ordinal()
        && assertsUnmitigatedSink(finding);
  }

  /** The finding's title and description, the text both injection-sink readings scan. */
  private static String findingText(ReviewResponse.Finding finding) {
    return (finding.title() == null ? "" : finding.title())
        + "\n"
        + (finding.description() == null ? "" : finding.description());
  }

  /**
   * Whether the finding asserts an injection sink nothing neutralizes, the class {@link
   * #floorInjectionSinkRisk} floors and {@link #floorEstablishedConfidence} reads.
   */
  private static boolean assertsUnmitigatedSink(ReviewResponse.Finding finding) {
    String text = findingText(finding);
    // The trigger is read on the whole finding; the defeaters only on what it ASSERTS. A denial or
    // a mitigation raised as a hypothesis the finding then rejects is not a statement that the sink
    // is safe, and the review prompt mandates exactly that hypothesis on this class (#608).
    String asserted = CONDITIONAL_CLAUSE.matcher(text).replaceAll(" ");
    return namesInjectionSink(text)
        && claimsNothingNeutralizesIt(text)
        // Either defeater anywhere in the finding's assertions suppresses the floor. Under-firing
        // only costs a finding the lift it should have had (which is where this class already
        // stood), while over-firing escalates a non-defect and, at high confidence, blocks the
        // merge on it.
        && !deniesTheSink(asserted)
        && !assertsMitigation(asserted);
  }

  /**
   * A hit from any of the mitigation-asserted patterns or {@link #MITIGATION_DO_SUPPORTED}, unless
   * the match opens with a negating pronoun subject: "Nothing is sanitized" is the absence claim in
   * auxiliary order, and {@link #MITIGATION_ASSERTED_BE} and {@link #MITIGATION_ASSERTED_GET} start
   * at the auxiliary so they never see the subject.
   */
  private static boolean assertsMitigation(String asserted) {
    return hasUnnegatedAssertedMatch(asserted)
        || hasUnnegatedMatch(MITIGATION_DO_SUPPORTED, asserted)
        || hasUndeniedDefenseAction(asserted);
  }

  /**
   * A defense-action pair — a {@link #DEFENSE_ACTION_VERB} token whose text up to the token
   * satisfies {@link #DEFENSE_ACTION_SUBJECT} — unless its gap word is a {@link
   * #DEFENSE_ACTION_NEGATOR_GAP} ("the sanitizer never runs") or a {@link #NEGATING_DETERMINER}
   * closes the text before the subject ("no sanitizer runs"): "the sanitizer runs on render"
   * asserts the defense operates, while both negated forms state it does not. Regions instead of
   * substrings, like every other before-the-match check here.
   */
  private static boolean hasUndeniedDefenseAction(String asserted) {
    Matcher verb = DEFENSE_ACTION_VERB.matcher(asserted);
    Matcher subject = DEFENSE_ACTION_SUBJECT.matcher(asserted);
    Matcher denial = NEGATING_DETERMINER.matcher(asserted);
    while (verb.find()) {
      if (subject.region(0, verb.start()).find()) {
        String gap = subject.group(3);
        if ((gap == null || !DEFENSE_ACTION_NEGATOR_GAP.matcher(gap).matches())
            && !denial.region(0, subject.start()).find()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * {@link #hasUnnegatedMatch} over the three mitigation-asserted patterns walked as ONE
   * alternation: at each step the leftmost match across the three wins — a position tie in the
   * patterns' declared order — and scanning resumes after it, exactly where the single pattern's
   * own scan resumed. Checking the patterns one whole pass at a time instead would also surface
   * matches the one-alternation scan stepped over, and a defeater must not fire on text its
   * one-pattern form never read as a mitigation.
   */
  private static boolean hasUnnegatedAssertedMatch(String asserted) {
    Matcher[] wordings = {
      MITIGATION_ASSERTED_BE.matcher(asserted),
      MITIGATION_ASSERTED_GET.matcher(asserted),
      MITIGATION_ASSERTED_SUBJECT.matcher(asserted)
    };
    Matcher negation = NEGATING_SUBJECT.matcher(asserted);
    var starts = new int[] {-1, -1, -1};
    var ends = new int[wordings.length];
    var from = 0;
    while (true) {
      var leftmost = leftmostWording(wordings, starts, ends, from);
      if (leftmost == -1) {
        return false;
      }
      // A region instead of a substring, so dropping a negated match never copies the text; the
      // pattern's $ honors the region end under the matcher's default anchoring bounds.
      if (!negation.region(0, starts[leftmost]).find()
          && !continuesAbsenceChain(asserted, starts[leftmost], ends[leftmost])) {
        return true;
      }
      // No wording matches an empty string, so the scan always advances.
      from = ends[leftmost];
      starts[leftmost] = -1;
    }
  }

  /**
   * Whether a mitigation-asserted match is really the tail of a coordinated absence claim: its
   * subject slot holds a {@link #COORDINATOR_SUBJECT} and an unbroken run of {@link
   * #ABSENCE_CHAIN_LINK}s walks back from it to a {@link #NEGATING_SUBJECT_BEFORE_VERB}, as in
   * "Nothing escapes, sanitizes, <i>or validates</i> the value". Each link starts strictly before
   * the previous one, so the walk always terminates.
   */
  private static boolean continuesAbsenceChain(String asserted, int start, int end) {
    if (!COORDINATOR_SUBJECT.matcher(asserted).region(start, end).lookingAt()) {
      return false;
    }
    Matcher link = ABSENCE_CHAIN_LINK.matcher(asserted);
    Matcher negated = NEGATING_SUBJECT_BEFORE_VERB.matcher(asserted);
    var at = start;
    while (link.region(0, at).find()) {
      at = link.start();
      if (negated.region(0, at).find()) {
        return true;
      }
    }
    return false;
  }

  /** A wording with no further matches; loses every comparison for the leftmost slot. */
  private static final int NO_MORE_MATCHES = Integer.MAX_VALUE;

  /**
   * The index of the wording holding the leftmost live candidate at or past {@code from}, or -1
   * when every wording is out of matches; a position tie keeps the lowest index, the patterns'
   * declared order. Only a consumed or overtaken candidate is re-found — one at or past {@code
   * from} is still that wording's next match, since the find that produced it proved nothing of
   * that wording starts before it — so the walk stays a single pass per wording instead of
   * rescanning all three from every resume point.
   */
  private static int leftmostWording(Matcher[] wordings, int[] starts, int[] ends, int from) {
    var leftmost = -1;
    var best = NO_MORE_MATCHES;
    for (var i = 0; i < wordings.length; i++) {
      if (starts[i] < from) {
        if (wordings[i].find(from)) {
          starts[i] = wordings[i].start();
          ends[i] = wordings[i].end();
        } else {
          starts[i] = NO_MORE_MATCHES;
        }
      }
      if (starts[i] < best) {
        best = starts[i];
        leftmost = i;
      }
    }
    return leftmost;
  }

  private static boolean hasUnnegatedMatch(Pattern mitigation, String asserted) {
    Matcher asserts = mitigation.matcher(asserted);
    Matcher negation = NEGATING_SUBJECT.matcher(asserted);
    while (asserts.find()) {
      if (!negation.region(0, asserts.start()).find()) {
        return true;
      }
    }
    return false;
  }

  private static boolean namesInjectionSink(String text) {
    return INJECTION_SINK.matcher(text).find()
        || HTML_SINK_API.matcher(text).find()
        || (SQL.matcher(text).find() && STRING_BUILT.matcher(text).find());
  }

  /** The absence claim in any of its four wordings; one claim, three recognizers. */
  private static boolean claimsNothingNeutralizesIt(String text) {
    return UNMITIGATED_ADJECTIVE.matcher(text).find()
        || MITIGATION_ABSENT.matcher(text).find()
        || claimsAbsenceAsSubject(text);
  }

  /**
   * The absence claim worded with a pronoun subject, finite ("Nothing sanitizes the value") or
   * modal ("Nothing can sanitize the value", #696): an {@link #ABSENCE_SUBJECT_VERB} or {@link
   * #ABSENCE_MODAL_VERB} token whose text up to the token satisfies {@link
   * #NEGATING_SUBJECT_BEFORE_VERB} and whose text from the token's end does not open on a {@link
   * #DEFENSE_OBJECT_AFTER_VERB}. Checking every verb token against an anchored prefix and an
   * anchored trailer decides exactly the parses the one-pattern form decided through backtracking
   * and its trailing lookahead — including the parse where a defense noun flips an earlier verb's
   * reading while a later verb in the same subject gap stays clean — so the split changes what the
   * analyzer counts, not what the recognizer accepts.
   *
   * <p>The subject prefix is read backwards from each token ({@link #negatingSubjectEndsAt}), so a
   * token costs its own three-word window rather than a search of everything before it, and a
   * description of many verb tokens is read in linear time (#1030).
   */
  static boolean claimsAbsenceAsSubject(CharSequence text) {
    return claimsAbsenceOnVerbToken(ABSENCE_SUBJECT_VERB, text)
        || claimsAbsenceOnVerbToken(ABSENCE_MODAL_VERB, text);
  }

  private static boolean claimsAbsenceOnVerbToken(Pattern verbToken, CharSequence text) {
    Matcher verb = verbToken.matcher(text);
    // A region rather than a substring, so stepping through the verb tokens never copies the text;
    // with the matcher's default opaque and anchoring bounds a region IS the whole input to the
    // pattern, so the semantics stay those of a substring.
    Matcher object = DEFENSE_OBJECT_AFTER_VERB.matcher(text);
    while (verb.find()) {
      if (negatingSubjectEndsAt(text, verb.start())
          && !object.region(verb.end(), text.length()).lookingAt()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code text} up to {@code end} ends on a negating pronoun subject and at most three gap
   * words — exactly what {@link #NEGATING_SUBJECT_BEFORE_VERB} finds in that prefix, read backwards
   * from {@code end} instead of searched for from the start, so the work is bounded by the window
   * rather than the prefix (#1030). Backwards the parse is unique: each gap word is a maximal run
   * of word characters and its separator the maximal run of whitespace and hyphens after it, and
   * the separator after the pronoun must be whitespace alone.
   */
  static boolean negatingSubjectEndsAt(CharSequence text, int end) {
    int at = end;
    for (int gapWords = 0; gapWords <= 3; gapWords++) {
      int separator = at;
      boolean whitespaceOnly = true;
      while (separator > 0 && isGapSeparator(text.charAt(separator - 1))) {
        whitespaceOnly &= text.charAt(separator - 1) != '-';
        separator--;
      }
      int word = separator;
      while (word > 0 && isRegexWordChar(text.charAt(word - 1))) {
        word--;
      }
      if (separator == at || word == separator) {
        return false;
      }
      if (whitespaceOnly && isNegatingPronoun(text, word, separator)) {
        return true;
      }
      at = word;
    }
    return false;
  }

  /**
   * {@code \s} or a hyphen: the separator {@link #NEGATING_SUBJECT_BEFORE_VERB} puts after a word.
   */
  private static boolean isGapSeparator(char c) {
    return c == '-' || c == ' ' || (c >= '\t' && c <= '\r');
  }

  /** {@code \w} as the patterns read it: an ASCII letter, digit or underscore. */
  private static boolean isRegexWordChar(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
  }

  /** Whether {@code text} from {@code start} to {@code end} is "nothing" or "nobody", any case. */
  private static boolean isNegatingPronoun(CharSequence text, int start, int end) {
    for (var pronoun : NEGATING_PRONOUNS) {
      if (end - start == pronoun.length() && equalsIgnoringAsciiCase(text, start, pronoun)) {
        return true;
      }
    }
    return false;
  }

  private static boolean equalsIgnoringAsciiCase(CharSequence text, int start, String lower) {
    for (int i = 0; i < lower.length(); i++) {
      char c = text.charAt(start + i);
      char folded = c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c;
      if (folded != lower.charAt(i)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The sink denied by class ("no SQL injection") or by exposure ("not exploitable"). A class match
   * whose one-word gap is a bridge verb ("does not prevent SQL injection") asserts the defect
   * rather than denying the sink, so it does not count as a denial.
   */
  private static boolean deniesTheSink(String asserted) {
    Matcher denial = SINK_DENIED.matcher(asserted);
    while (denial.find()) {
      String gap = denial.group(2);
      if (gap == null
          || !(BRIDGE_VERB_GAP.matcher(gap).matches()
              || NEUTRALIZING_VERB_GAP.matcher(gap).matches())) {
        return true;
      }
    }
    return EXPLOITABILITY_DENIED.matcher(asserted).find();
  }

  private static boolean isBlockingEligible(ReviewResponse.Finding finding) {
    RiskLevel risk = RiskLevel.fromString(finding.risk());
    return (risk == RiskLevel.CRITICAL || risk == RiskLevel.HIGH)
        && Confidence.fromString(finding.confidence()) == Confidence.HIGH;
  }

  private static boolean containsHedging(ReviewResponse.Finding finding) {
    return hedgesTheClaim(finding.title()) || hedgesTheClaim(finding.description());
  }

  /**
   * Whether the finding's own wording hedges the DEFECT, judged clause by clause. A hedge word
   * inside a clause that names something to verify does not hedge the claim — it is the
   * verification request the prompt asks for alongside a defect the material demonstrates, so on
   * its own it must not cost the finding its blocking confidence (#570).
   */
  private static boolean hedgesTheClaim(String text) {
    if (text == null) {
      return false;
    }
    for (String clause : CLAUSE_BOUNDARY.split(text)) {
      if (HEDGING.matcher(clause).find() && !VERIFICATION_CUE.matcher(clause).find()) {
        return true;
      }
    }
    return false;
  }

  /**
   * The shape each candidate is presented in; ids are 1-based positions in the findings list.
   *
   * <p>{@code cited_location} carries what the finding's cited {@code file:line} actually resolves
   * to in the repository at the head commit (#650), and {@code context_evidence} what the review
   * context sections the verifier is not given actually say about this finding (#475). Both are
   * absent when nothing resolved. They ride on the candidate rather than in sections of their own,
   * so the evidence stays bound to the finding it belongs to and the verifier's input slots stay as
   * they are while this material grows — which is what lets the next context dimension reach the
   * verifier without a slot of its own.
   */
  @RegisterForReflection
  record Candidate(
      int id,
      String key,
      String risk,
      String confidence,
      String file,
      int line,
      String title,
      String description,
      @JsonProperty("suggestion_old") String suggestionOld,
      @JsonProperty("suggestion_new") String suggestionNew,
      @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("cited_location")
          String citedLocation,
      @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("context_evidence")
          String contextEvidence) {

    static Candidate of(int id, ReviewResponse.Finding f, FindingEvidence evidence) {
      return new Candidate(
          id,
          candidateKey(f),
          f.risk(),
          f.confidence(),
          f.file(),
          f.line(),
          f.title(),
          f.description(),
          f.suggestionOld(),
          f.suggestionNew(),
          evidence.citedLocations().forFinding(f),
          evidence.contextEvidence().forFinding(f));
    }
  }

  /**
   * What {@link #verify} shows the verifier besides the candidates: one value per slot of its
   * prompt, each already escaped for prompt templating like the value the review call is handed,
   * and the evidence each candidate carries into it.
   *
   * @param prContext the PR title and description, escaped and fenced the way the review call
   *     receives them (#711) and bounded to the verifier's share of the call's budget by the
   *     production caller (#736); empty or {@code null} leaves the section out of the prompt rather
   *     than sending an empty heading
   * @param diff the reviewed diff
   * @param projectStack the project stack section
   * @param previousFindings the findings of earlier rounds, which let the verifier reject re-raises
   *     of answered findings; {@code null} reads as empty
   * @param evidence what each candidate rests on beyond the slots (#650, #475); {@link
   *     FindingEvidence#NONE} attaches nothing
   */
  public record Material(
      String prContext,
      String diff,
      String projectStack,
      String previousFindings,
      FindingEvidence evidence) {}

  /**
   * Per-finding evidence about where a finding's cited {@code path:line} really points (#650),
   * resolved deterministically before the call and attached to the candidate it belongs to.
   */
  @FunctionalInterface
  public interface CitedLocations {

    /** Resolves nothing, which leaves the verifier's material exactly as it was before #650. */
    CitedLocations NONE = finding -> null;

    /** The resolved location for one finding, or {@code null} when nothing was resolved. */
    String forFinding(ReviewResponse.Finding finding);
  }

  /**
   * Per-finding evidence from the review context sections the reviewer is given and the verifier is
   * not — the patch-coverage measurement, the maintainers' path-scoped rules (#475) — matched
   * deterministically before the call and attached to the candidate it belongs to.
   */
  @FunctionalInterface
  public interface ContextEvidence {

    /** Matches nothing, which leaves the verifier's material exactly as it was before #475. */
    ContextEvidence NONE = finding -> null;

    /** The context material for one finding, or {@code null} when none was matched. */
    String forFinding(ReviewResponse.Finding finding);
  }

  /**
   * Everything one call's findings carry into the verifier beyond the finding itself. The two
   * travel as one value because they are one thing to the verifier — material it was not given and
   * cannot look up — and because they are charged to one character budget.
   */
  public record FindingEvidence(
      CitedLocations citedLocations,
      ContextEvidence contextEvidence,
      FailingChecks failingChecks,
      Outcomes outcomes) {

    /** Evidence whose caller keeps no account of the verdicts. */
    public FindingEvidence(
        CitedLocations citedLocations,
        ContextEvidence contextEvidence,
        FailingChecks failingChecks) {
      this(citedLocations, contextEvidence, failingChecks, Outcomes.NONE);
    }

    /** Attaches nothing, the honest default for a caller that resolved no evidence. */
    public static final FindingEvidence NONE =
        new FindingEvidence(CitedLocations.NONE, ContextEvidence.NONE, FailingChecks.NONE);

    /** Evidence from a review whose CI context recorded no failing check. */
    public FindingEvidence(CitedLocations citedLocations, ContextEvidence contextEvidence) {
      this(citedLocations, contextEvidence, FailingChecks.NONE);
    }
  }

  /** Takes each verdict that kept a finding, for the review's account of it (#1435). */
  @FunctionalInterface
  public interface Outcomes {

    /** Keeps no account. */
    Outcomes NONE = (finding, outcome) -> {};

    /** What the verifier did with {@code finding}, which it kept, as a fixed phrase. */
    void recordOutcome(ReviewResponse.Finding finding, String outcome);
  }

  /**
   * Whether a finding cites a check this commit's CI had already failed when the review started, as
   * the review's CI-failure context recorded it (#952). Read by {@link
   * #floorEstablishedConfidence}.
   */
  @FunctionalInterface
  public interface FailingChecks {

    /** Records no failing check, so no finding cites one. */
    FailingChecks NONE = finding -> false;

    /** Whether this finding cites a failing check of this commit. */
    boolean cites(ReviewResponse.Finding finding);
  }

  String renderCandidates(List<ReviewResponse.Finding> findings, FindingEvidence evidence) {
    var candidates = new ArrayList<Candidate>(findings.size());
    for (var i = 0; i < findings.size(); i++) {
      candidates.add(Candidate.of(i + 1, findings.get(i), evidence));
    }
    return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(candidates);
  }

  private ReviewResponse apply(
      ReviewResponse response, VerificationResponse verification, Outcomes outcomes) {
    var named = namedCandidates(verification.verdicts(), response.findings());
    var byId = byCandidateId(verification.verdicts(), named);
    logUnmatched(verification.verdicts(), named);
    var kept = new ArrayList<ReviewResponse.Finding>();
    var rejected = 0;
    var downgraded = 0;
    var unscreened = 0;
    var revised = 0;
    for (var i = 0; i < response.findings().size(); i++) {
      var finding = response.findings().get(i);
      var verdict = byId.get(i + 1);
      switch (decisionOf(verdict)) {
        case "rejected" -> {
          rejected++;
          Log.infof(
              "Verifier rejected finding '%s' (%s:%d): %s",
              LogSafe.oneLine(finding.title()),
              LogSafe.oneLine(finding.file()),
              finding.line(),
              LogSafe.oneLine(verdict.reason()));
        }
        // #1080: a verdict that keeps the finding also judges its suggestion and side claims.
        case "downgraded" -> {
          downgraded++;
          var revision = FindingRevisions.revised(finding, verdict);
          revised += revision == finding ? 0 : 1;
          var lowered = downgrade(revision, verdict);
          outcomes.recordOutcome(finding, outcomeOf(finding, lowered));
          kept.add(lowered);
        }
        case "confirmed" -> {
          var revision = FindingRevisions.revised(finding, verdict);
          revised += revision == finding ? 0 : 1;
          outcomes.recordOutcome(finding, outcomeOf(finding, revision));
          kept.add(revision);
        }
        // Unknown decision, or no verdict at all — fail open and keep the finding, but not as a
        // screened one (#885). The same labels candidatesCovered leaves out of the coverage count,
        // so the findings marked here are exactly the ones the round-level disclosure counts.
        default -> {
          unscreened++;
          kept.add(markUnscreened(finding));
        }
      }
    }

    if (rejected == 0 && downgraded == 0 && unscreened == 0 && revised == 0) {
      return response;
    }
    Log.infof(
        "Finding verification: %d kept, %d downgraded, %d rejected, %d kept unscreened",
        kept.size() - downgraded - unscreened, downgraded, rejected, unscreened);
    return ReviewResponse.builder()
        .findings(kept)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(recount(response.summary(), kept))
        .build();
  }

  /** What changed between a finding as raised and as the verifier kept it. */
  private static String outcomeOf(ReviewResponse.Finding raised, ReviewResponse.Finding kept) {
    var outcome = new StringBuilder("kept by the second pass");
    if (!Objects.equals(raised.risk(), kept.risk())
        || !Objects.equals(raised.confidence(), kept.confidence())) {
      outcome.append(" at a lower grade");
    }
    if (!Objects.equals(raised.suggestionNew(), kept.suggestionNew())) {
      outcome.append(
          kept.suggestionNew() == null ? ", suggestion removed" : ", suggestion replaced");
    }
    if (!Objects.equals(raised.description(), kept.description())) {
      outcome.append(", a claim removed");
    }
    return outcome.toString();
  }

  /**
   * Logs each verdict {@link #byCandidateId} read under another candidate's number, or left out
   * because its echoed key names no candidate (#1322, #1402), so neither happens unseen.
   */
  private static void logUnmatched(List<VerificationResponse.Verdict> verdicts, int[] named) {
    for (var i = 0; i < verdicts.size(); i++) {
      var verdict = verdicts.get(i);
      if (named[i] == 0) {
        Log.infof(
            "Ignoring the verifier's '%s' verdict for candidate #%d: it echoes key '%s', which no"
                + " candidate or two candidates have, or whose candidate another verdict already"
                + " names; the candidate stays unscreened unless another verdict names it",
            LogSafe.oneLine(verdict.verdict()), verdict.id(), LogSafe.oneLine(verdict.key()));
      } else if (named[i] != verdict.id()) {
        Log.infof(
            "Reading the verifier's '%s' verdict numbered #%d as candidate #%d's: it echoes that"
                + " candidate's key '%s'",
            LogSafe.oneLine(verdict.verdict()),
            verdict.id(),
            named[i],
            LogSafe.oneLine(verdict.key()));
      }
    }
  }

  /**
   * {@link #markUnscreened(ReviewResponse.Finding)} over a whole finding set: the fail-open exits
   * where the verifier ruled on nothing — the spend-ceiling skip, an empty body, a cut with nothing
   * salvageable, any failure the catch absorbs. Nothing is dropped and the risk counts do not move,
   * so the summary stands as it is.
   */
  public static ReviewResponse markUnscreened(ReviewResponse response) {
    return ReviewResponse.builder()
        .findings(
            response.findings().stream().map(FindingVerificationService::markUnscreened).toList())
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(response.summary())
        .build();
  }

  /**
   * What a finding the second-pass audit did not rule on is published as (#885): kept — the
   * reviewer's own pass raised it, and dropping it because the verifier could not answer is the
   * loss this service's fail-open contract exists to prevent (#623) — but with its confidence
   * capped at medium and {@link #UNVERIFIED_NOTE} appended to its description, so the finding
   * itself says what the round-level {@link VerificationCoverage} disclosure says about the set.
   *
   * <p>Why medium and not low. The cap's job is to stop an unscreened finding from deciding the
   * verdict alone: under the default {@code BlockingStrictness.BALANCED} and under {@code LENIENT},
   * blocking needs high confidence, so a capped finding informs the verdict without requesting
   * changes by itself. Low would also move a medium- or low-risk finding off the diff into the
   * collapsed "Things to double-check" block ({@code Finding.postsInline}) and make it eligible for
   * the litigated-anchor withhold ({@code FollowUpAnalyzer.withoutPreviouslyLitigated}), which
   * drops lower-confidence findings — so a verifier that returned nothing could cost a finding its
   * place, or the finding itself, which is exactly what the fail-open contract rules out. The
   * verifier's silence says nothing about the finding's merit; it only removes the second opinion
   * that would have justified letting it block. Medium says precisely that, and the published
   * comment already carries "medium confidence — verify before acting" beside it.
   *
   * <p>{@code STRICT} is left as the operator configured it: that mode blocks on critical/high risk
   * regardless of confidence, verifier demotions included, and an unscreened finding follows the
   * same rule. A finding already at medium or low confidence keeps its level — the cap only lowers.
   *
   * <p>A whole round on this path — the case #871 hit on an empty body — publishes every finding
   * this way: all of them post where they would have posted, none can request changes on its own
   * under the default mode, each says it was not verified, and the banner states the counts.
   * Holding the findings for a later round instead was declined: it delays every finding on the
   * round where it matters, and needs state the rejection memory (#711) does not carry, for a path
   * that is rare in production — the one recorded occurrence is #871's, and a week of logs since
   * shows none. Nothing is marked when the verifier is disabled: that is the operator's
   * configuration, not a failure to screen.
   *
   * <p>Idempotent: a finding already carrying the note gets it once.
   */
  public static ReviewResponse.Finding markUnscreened(ReviewResponse.Finding finding) {
    var confidence =
        Confidence.fromString(finding.confidence()) == Confidence.HIGH
            ? MEDIUM_LABEL
            : finding.confidence();
    return finding.with(
        finding.risk(),
        confidence,
        finding.file(),
        finding.line(),
        finding.title(),
        withUnverifiedNote(finding.description()),
        finding.suggestionOld(),
        finding.suggestionNew());
  }

  private static String withUnverifiedNote(String description) {
    if (description == null || description.isBlank()) {
      return UNVERIFIED_NOTE;
    }
    if (description.contains(UNVERIFIED_NOTE)) {
      return description;
    }
    return description.stripTrailing() + "\n\n" + UNVERIFIED_NOTE;
  }

  /**
   * The description without {@link #UNVERIFIED_NOTE}, for the passes that compare findings by their
   * wording (#885). Two unscreened findings share the note verbatim, and a whole round on the
   * fail-open path gives every finding it; read into a token overlap or a phrase match, that shared
   * paragraph could merge two distinct findings or cross-reference one to the other. The note says
   * something about the round, not about the defect, so similarity must not see it.
   */
  public static String withoutUnverifiedNote(String description) {
    if (description == null || !description.contains(UNVERIFIED_NOTE)) {
      return description;
    }
    // Taking the note out can join two runs of combining marks that each came in cut.
    return CombiningMarks.bounded(description.replace(UNVERIFIED_NOTE, "").strip());
  }

  /** Applies the verdict's risk/confidence, but only ever in the lowering direction. */
  static ReviewResponse.Finding downgrade(
      ReviewResponse.Finding finding, VerificationResponse.Verdict verdict) {
    RiskLevel risk = lowered(RiskLevel.fromString(finding.risk()), verdict.risk());
    Confidence confidence =
        loweredConfidence(Confidence.fromString(finding.confidence()), verdict.confidence());
    return finding.with(
        risk.name().toLowerCase(Locale.ROOT),
        confidence.name().toLowerCase(Locale.ROOT),
        finding.file(),
        finding.line(),
        finding.title(),
        finding.description(),
        finding.suggestionOld(),
        finding.suggestionNew());
  }

  /**
   * Both enums declare constants from most to least severe, so higher ordinal = lower rating.
   * Proposed ratings are parsed strictly — the lenient {@code fromString} defaults would turn a
   * garbled verifier label into the lowest rating, silently collapsing a critical finding.
   */
  private static RiskLevel lowered(RiskLevel original, String proposed) {
    RiskLevel candidate = strictRisk(proposed);
    return candidate != null && candidate.ordinal() > original.ordinal() ? candidate : original;
  }

  private static Confidence loweredConfidence(Confidence original, String proposed) {
    Confidence candidate = strictConfidence(proposed);
    return candidate != null && candidate.ordinal() > original.ordinal() ? candidate : original;
  }

  /** Exact known labels only; null for anything else so the caller keeps the original rating. */
  private static RiskLevel strictRisk(String value) {
    if (value == null) {
      return null;
    }
    return switch (value.strip().toLowerCase(Locale.ROOT)) {
      case "critical" -> RiskLevel.CRITICAL;
      case HIGH_LABEL -> RiskLevel.HIGH;
      case MEDIUM_LABEL -> RiskLevel.MEDIUM;
      case "low" -> RiskLevel.LOW;
      default -> null;
    };
  }

  private static Confidence strictConfidence(String value) {
    if (value == null) {
      return null;
    }
    return switch (value.strip().toLowerCase(Locale.ROOT)) {
      case HIGH_LABEL -> Confidence.HIGH;
      case MEDIUM_LABEL -> Confidence.MEDIUM;
      case "low" -> Confidence.LOW;
      default -> null;
    };
  }

  /**
   * Recomputes the summary counts from {@code findings}, preserving every other field; {@code
   * original} itself when its counts already match.
   */
  public static ReviewResponse.Summary recount(
      ReviewResponse.Summary original, List<ReviewResponse.Finding> findings) {
    if (original == null) {
      return null;
    }
    var recounted =
        original.toBuilder()
            .totalFindings(findings.size())
            .critical(countRisk(findings, RiskLevel.CRITICAL))
            .high(countRisk(findings, RiskLevel.HIGH))
            .medium(countRisk(findings, RiskLevel.MEDIUM))
            .low(countRisk(findings, RiskLevel.LOW))
            .build();
    return recounted.equals(original) ? original : recounted;
  }

  private static int countRisk(List<ReviewResponse.Finding> findings, RiskLevel risk) {
    return (int) findings.stream().filter(f -> RiskLevel.fromString(f.risk()) == risk).count();
  }
}
