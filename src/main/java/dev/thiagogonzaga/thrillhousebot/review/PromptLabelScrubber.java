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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes the review prompt's own vocabulary from text the model wrote before it is posted (#918).
 * The prompt organizes its guidance into numbered and named blocks, and a model citing them writes
 * "Dimension 7 artifact-name mismatch", "Comment-contradiction (dimension 4)" or "Parsing-rule
 * probe (heuristic section)" into a finding a maintainer reads — a reference to instructions the
 * maintainer has never seen. The prompt now asks the model not to (see {@code
 * PrReviewPrompts.CORE_FINDING_FIELDS_AND_SEVERITY}); this is the deterministic guard behind that
 * request.
 *
 * <p>Every rule matches only a shape the prompt itself produces, because a false positive rewrites
 * a maintainer-facing sentence about their code. So the word "dimension" on its own is never
 * touched, nor a number after it that reads as a tensor or array axis ("dimension 1 of the output",
 * "Dimension 3 indexes the batch"); a numbered label is removed only as a parenthetical, as the
 * label that opens a sentence when the prompt's own class vocabulary follows it, or after the few
 * verbs that cite it ("this is dimension 5", "under dimension 10"), and only for the numbers the
 * prompt used, 1 through 10. A heading name is removed only in the capitals the prompt prints it
 * in. Citations in other shapes are left in place: a leftover label is the cheaper mistake. Code —
 * a fenced block, an inline code span — and HTML comments (the bot's own markers) are left exactly
 * as written; the one exception is the prompt's example locator, which is rewritten to a
 * placeholder wherever it appears unless it is one of the real paths the caller passes — the files
 * the findings are filed on and the summary describes, which are the paths of this pull request the
 * text can be about.
 *
 * <p>Some prompt vocabulary is rewritten rather than removed, because a sentence leans on it
 * (#950): a learning id ("[L51]") becomes "a maintainer's earlier decision", the config-key block's
 * name ("the config-key definitions section") becomes "the configuration code", and "the provided
 * material" — the prompts' name for everything they hand the model — becomes "the reviewed code".
 *
 * <p>Notes on how the model's input reached it are dropped or reworded too (#975): a withheld
 * file's "(excluded from review scope by the ignore list)", {@code (supplied from <path>)} (which
 * reads {@code (in <path>)}), "as provided with this review", "config key definition for" (which
 * reads "definition of"), and a clause narrating the confidence rule the model applied ("I am
 * rating this claim at the required … confidence").
 *
 * <p>The model's working notes go as well (#964): a self-correction ("(line 24 — wait, the binding
 * is …)", "BedReporter... rather, grep confirms …") keeps the correction and loses what it
 * corrected, and the names other stages use — the verifier's "confirmed findings", the batch
 * planner's "no findings in this batch" — are dropped, because a reader sees neither stage. So are
 * the summary call's count of the findings it was shown ("among the three verified above") and the
 * verifier's CI note restated ("confirmed rather than counted"), #1075.
 *
 * <p>So do the prompt's terms for the files it did not send ("the withheld list", "a withheld
 * path"), which read "the files not shown"; a response key cited as a place to look ("see
 * description_gaps"), which reads as the section a reader sees; a clause routing a gap to the
 * summary ("the summary should carry the description gap"); and the injection rule's "Name the
 * exact layer to verify:" echoed as an imperative (#1195).
 *
 * <p>The prompts' two names for their own input, "material" for what a call was given and
 * "withheld" for what it was not sent, are ordinary words too, and a sentence about the change may
 * use either ("the review material for each unit", "the tax withheld from the payout"). A rewrite
 * of such a sentence is worse than a leaked word, so each is rewritten only where the grammar ties
 * it to the review: a sentence that finds nothing in "the material" or says what it does not show,
 * a judgement "based on the material", "withheld from AI review", "withheld by the review", "was
 * withheld, so it cannot be verified". The same holds for "the computed findings" as a sentence's
 * evidence and for "G-labeled". The words in any other shape are posted as written.
 */
public final class PromptLabelScrubber {

  /**
   * Put in front of a pattern that opens with a run of blanks: the run is matched from its first
   * blank only. Such a pattern otherwise starts at every blank of a run and reads the rest of the
   * run each time, which is quadratic in the length of a run the model wrote, and no match is lost:
   * one starting inside a run goes on exactly as the one starting at its head.
   */
  private static final String RUN_START = "(?<![ \\t])";

  /** The example locator the bot's instructions used, and its placeholder-shaped matcher. */
  private static final String EXAMPLE_PATH = "path/to/File.java";

  private static final Pattern EXAMPLE_LOCATOR =
      Pattern.compile("(?<![\\w/.-])" + Pattern.quote(EXAMPLE_PATH) + "(:\\d+)?(?![\\w/])");

  /** A one-line parenthetical; whether its content is a label is decided by {@link #isLabel}. */
  private static final Pattern PARENTHETICAL = Pattern.compile("\\(([^()\\n]{1,80})\\)");

  /** A numbered dimension citation; whether its context makes it a label is decided in code. */
  private static final Pattern NUMBERED =
      Pattern.compile("\\b(?:review )?dimension (\\d{1,2})\\b", Pattern.CASE_INSENSITIVE);

  /** Separates the numbers of "(dimensions 4, 5 and 8)". */
  static final Pattern NUMBER_SEPARATOR = Pattern.compile(" ?[,/&] ?| and | or ");

  /**
   * The block names exactly as the prompt prints them, capitals included. Matched case-sensitively:
   * "(security)" or "(regressions)" is an ordinary aside about the code, "(SECURITY)" is the label.
   */
  private static final Set<String> HEADING_NAMES =
      Set.of(
          "FUNCTIONAL CORRECTNESS",
          "SECURITY",
          "REGRESSIONS",
          "COMMENT CONTRADICTS CODE",
          "CODE QUALITY AND ALGORITHMIC COMPLEXITY",
          "PAGINATION / TRUNCATION",
          "CONFIG / IaC CORRECTNESS",
          "MOCK FIDELITY",
          "PRODUCER → CONSUMER CONTRACT",
          "CONFIG KEY DOCUMENTATION COMPLETENESS");

  /** The heuristic block's name, as cited in parentheses. */
  private static final Set<String> SECTION_NAMES =
      Set.of(
          "heuristic section",
          "the heuristic section",
          "heuristic failure-mode section",
          "heuristic failure mode section");

  /** A word after "dimension N" that reads it as a tensor or array axis, not a label. */
  private static final Set<String> AXIS_WORDS =
      Set.of(
          "of", "is", "was", "has", "in", "at", "to", "and", "or", "for", "with", "along", "size",
          "index", "axis");

  /**
   * The words a label opening a clause is followed by: the prompt's own class vocabulary, as in
   * "Dimension 7 artifact-name mismatch" or "Dimension 10 documentation completeness". Anything
   * else — "Dimension 3 indexes the batch" — is a sentence about an axis and stays.
   */
  private static final Set<String> LABEL_WORDS =
      Set.of(
          "artifact",
          "documentation",
          "doc",
          "supply",
          "comment",
          "stale",
          "config",
          "configuration",
          "mock",
          "stub",
          "producer",
          "contract",
          "pagination",
          "truncation",
          "security",
          "regression",
          "regressions",
          "functional",
          "correctness",
          "code",
          "quality",
          "algorithmic",
          "complexity",
          "quadratic",
          "trace",
          "description",
          "iac",
          "heuristic",
          "parsing",
          "injection",
          "infrastructure",
          "mismatch",
          "class",
          "check");

  /** Verbs that cite a label mid-sentence and stay: "This is dimension 5, class (c)". */
  private static final List<String> CITING_VERBS =
      List.of("falls under", "this is", "that is", "it is");

  /** Prepositions whose whole citation goes: "a documentation gap under dimension 10." */
  private static final List<String> CITING_PREPOSITIONS = List.of("under", "per");

  /** Characters after which a label opens a clause: sentence ends, colons, dashes, table pipes. */
  private static final String CLAUSE_OPENERS = ".!?:;—–|";

  /** "but, as class guidance notes, does not pin images" — an aside quoting the prompt. */
  private static final Pattern GUIDANCE_ASIDE =
      Pattern.compile(
          ", as (?:the )?(?:class )?guidance (?:notes|says|states), ", Pattern.CASE_INSENSITIVE);

  /** "acceptance criterion, which this PR must quote: ..." — the prompt's rule, restated. */
  private static final Pattern RESTATED_RULE =
      Pattern.compile(
          ",? which (?:this|the) (?:PR|pull request|finding) must quote(?![^:.;,])",
          Pattern.CASE_INSENSITIVE);

  /**
   * One or more learning ids as the prompt prints them ({@code [L12]}), joined as "[L51]/[L52]" or
   * "[L51], [L52] and [L53]" (#950). Not an index ({@code arr[L1]}) and not a markdown link's text
   * ({@code [L10](...)}).
   */
  private static final String LEARNING_ID_GROUP =
      "(?<![\\w\\[\\]])\\[L\\d{1,18}](?:[ /,&]{1,3}(?:(?:and|or) )?\\[L\\d{1,18}])*(?![(\\[])";

  private static final Pattern LEARNING_IDS = Pattern.compile(LEARNING_ID_GROUP);

  /**
   * "([L51]/[L52]/[L53])" or "(see [L12])", with the blanks before it; whether the words before the
   * ids are only a citing lead is decided by {@link #CITING_LEADS}.
   */
  private static final Pattern LEARNING_ID_PARENTHETICAL =
      Pattern.compile(RUN_START + "[ \\t]*\\(([^()\\n]{0,6}?)" + LEARNING_ID_GROUP + "\\)");

  /** What may stand before the ids of a parenthetical that goes whole: "(see [L12])". */
  private static final Set<String> CITING_LEADS =
      Set.of("", "see", "per", "cf", "cf.", "e.g.", "e.g.,");

  /** "the decision [L12]": the noun already says what the id stood for. */
  private static final Pattern NAMED_LEARNING_IDS =
      Pattern.compile("\\b((?i:decision|learning)s?) " + LEARNING_ID_GROUP);

  /**
   * The blanks between a word and what follows it at the end of a text: spaces and tabs, a
   * non-breaking space, or one hard line wrap — not a paragraph break.
   */
  private static final String WRAP_BLANKS = "(?:[ \\t\\u00A0]+|[ \\t\\u00A0]*\\n[ \\t\\u00A0]*)\\z";

  /** An article ending the text before a learning id: "the [L12]". */
  private static final Pattern ARTICLE_BEFORE =
      Pattern.compile("(?<![\\w-])(a|an|the)" + WRAP_BLANKS, Pattern.CASE_INSENSITIVE);

  /** The config-key context block's heading, cited by name (#950). */
  private static final Pattern CONFIG_KEY_HEADING =
      Pattern.compile(
          "(?<![\\w-])(the )?\"?config(?:uration)?[- ]keys? definitions from the repository\"?"
              + "(?: (?:sections?|blocks?))?",
          Pattern.CASE_INSENSITIVE);

  private static final String CONFIG_KEY_CODE = "the repository's configuration code";

  /** A determiner ending the text before the heading's name: "the repository's", "its", "this". */
  private static final Pattern DETERMINER_BEFORE =
      Pattern.compile(
          "(?:'s|(?<![\\w-])(?:its|this|that|a|an|their|our|your))" + WRAP_BLANKS,
          Pattern.CASE_INSENSITIVE);

  /** "config-key definitions section", "config key definition block" and the like (#950). */
  private static final Pattern CONFIG_KEY_SECTION =
      Pattern.compile(
          "(?<![\\w-])config(?:uration)?[- ]keys? definitions? (?:sections?|blocks?)\\b",
          Pattern.CASE_INSENSITIVE);

  /** The prompts' name for everything they hand the model (#950). */
  private static final Pattern PROVIDED_MATERIAL =
      Pattern.compile("(?<![\\w-])(the )?provided materials?\\b", Pattern.CASE_INSENSITIVE);

  /**
   * "the material", the prompts' short form of the same name, with the words the prompts put before
   * the noun ("the changed material") or a model puts there ("the review material"). It is also an
   * ordinary phrase ("the course fetches the material", "the review material for each unit"), so it
   * is never rewritten by itself: only inside {@link #NOTHING_IN_THE_MATERIAL}, {@link
   * #THE_MATERIAL_SHOWS_NOTHING} and {@link #JUDGED_FROM_THE_MATERIAL}, sentences whose grammar
   * makes it the evidence a review looked through. {@code PromptLabelScrubberTest} reads the prompt
   * sources and fails when they put a word before "material" that is not here.
   */
  private static final String THE_MATERIAL =
      "(?<np>(?:the|this)\\s++(?:(?:provided|supplied|given|review|reviewed|shown|available|changed"
          + "|context|established|quoted)\\s++)?+material)\\b";

  /** A verb that reads evidence, whole: "shows", never "showcase". */
  private static final String SHOWS =
      "(?:shows|showed|confirms|confirmed|establishes|established|indicates|suggests|proves"
          + "|demonstrates|says|states)\\b";

  /**
   * A sentence that looks through the material and finds nothing: "nothing in the material shows
   * …", "… anywhere in the material." What nothing in it does to the code ("nothing in the material
   * builds dist/bundle.js") is left, as #954 pinned it.
   */
  private static final Pattern NOTHING_IN_THE_MATERIAL =
      Pattern.compile(
          "(?<![\\w-])(?:nothing|anywhere|nowhere|elsewhere)\\s++in\\s++"
              + THE_MATERIAL
              + "(?=\\s++"
              + SHOWS
              + "|[.,;:)]|\\s*+\\z)",
          Pattern.CASE_INSENSITIVE);

  /**
   * A sentence that says what the material does not show: "the material shows no …", "contains no
   * …", "does not show …", "only shows …", "lacks …", with "in this diff" after the noun or not.
   * "The material shows a cover image" says what something shows, and is left.
   */
  private static final Pattern THE_MATERIAL_SHOWS_NOTHING =
      Pattern.compile(
          "(?<![\\w-])"
              + THE_MATERIAL
              + "(?=(?:\\s++in\\s++this\\s++(?:diff|change|pull\\s++request|PR))?+\\s++(?:"
              + "(?:shows|contains|includes|provides|establishes|confirms)\\s++(?:no|nothing)\\b"
              + "|(?:does\\s++not|doesn['’]t|did\\s++not|didn['’]t|cannot|can['’]t)\\s++"
              + "(?:show|contain|include|confirm|establish|provide|demonstrate|say|tell)\\b"
              + "|only\\s++(?:shows|contains|includes)\\b|lacks\\b))",
          Pattern.CASE_INSENSITIVE);

  /** A judgement taken from the material: "based on the material", "from the material whether". */
  private static final Pattern JUDGED_FROM_THE_MATERIAL =
      Pattern.compile(
          "(?<![\\w-])(?:based\\s++on\\s++"
              + THE_MATERIAL
              + "|from\\s++"
              + THE_MATERIAL.replace("<np>", "<np2>")
              + "(?=\\s++whether\\b))",
          Pattern.CASE_INSENSITIVE);

  /** "unshown material": the prompts' name for what a call was not handed. */
  private static final Pattern UNSHOWN_MATERIAL =
      Pattern.compile("(?<![\\w-])unshown[- ]material\\b", Pattern.CASE_INSENSITIVE);

  /**
   * "the computed findings", the summary call's name for the findings it is handed, where a
   * sentence ends on them as its evidence ("not borne out by the computed findings."). Findings a
   * change computes ("caches computed findings between runs") are left.
   */
  private static final Pattern COMPUTED_FINDINGS =
      Pattern.compile(
          "(?<![\\w-])(?<=\\b(?:by|from|in|per|among|against) )the computed findings\\b"
              + "(?=[.,;:)]|\\s*+\\z)",
          Pattern.CASE_INSENSITIVE);

  /** "G-labeled": the labels the summary call's carried gaps are handed under (G1, G2, …). */
  private static final Pattern G_LABELED =
      Pattern.compile("(?<![\\w-])(an? )?G-labell?ed\\b", Pattern.CASE_INSENSITIVE);

  /**
   * The model narrating the confidence rule it applied (#975): "I am rating this claim at the
   * required arithmetic-claim confidence until that log names the test." Only a rating "at the
   * required" (or prescribed, capped …) level — the prompt's rule, not a reason — so a reply that
   * answers "why medium?" with "I rated it at medium confidence because …" stays.
   */
  private static final Pattern SELF_RATED_CONFIDENCE =
      Pattern.compile(
          "\\bI(?: am|'m|’m| have|'ve|’ve)? (\\p{L}{3,8}) (?:this|the|it)(?: claim| finding| issue)?"
              + " (?:at|to) the (\\p{L}{6,10}) ");

  /**
   * The verbs and qualifiers a rating clause uses ("I am <verb> this claim at the <qualifier>").
   */
  private static final Set<String> RATING_VERBS =
      Set.of(
          "rate", "rated", "rating", "keep", "keeping", "kept", "hold", "holding", "held", "cap",
          "capped", "capping");

  private static final Set<String> RATING_QUALIFIERS =
      Set.of("required", "prescribed", "mandated", "permitted", "allowed", "maximum", "capped");

  /**
   * The note the review call's withheld-file list puts after an ignored path (#975), quoted as if
   * the pull request said it: "rust/Cargo.lock (excluded from review scope by the ignore list)".
   */
  private static final Pattern WITHHELD_NOTE =
      Pattern.compile(
          RUN_START
              + "[ \\t]*\\((?:excluded|omitted|withheld)(?: from (?:AI )?review(?: scope)?)? by the"
              + " ignore list\\)",
          Pattern.CASE_INSENSITIVE);

  /** "(supplied from kotlin/.../Config.kt)": how a context block reached the model (#975). */
  private static final Pattern SUPPLIED_FROM =
      Pattern.compile("\\(supplied from (?=[\\w.-]*[/.]\\w|\\z)", Pattern.CASE_INSENSITIVE);

  /** "config key definition for POLL_INTERVAL": the block's name as a noun phrase (#975). */
  private static final Pattern CONFIG_KEY_DEFINITION_FOR =
      Pattern.compile(
          "(?<![\\w-])config(?:uration)?[- ]keys? (definitions?) (?:for|of)\\b",
          Pattern.CASE_INSENSITIVE);

  /** "(as provided with this review)": the same note as a parenthetical, which goes whole. */
  private static final Pattern PROVIDED_WITH_REVIEW_PARENTHETICAL =
      Pattern.compile(
          RUN_START
              + "[ \\t]*\\((?:as )?(?:provided|supplied|given) (?:with|to|for) this review\\)",
          Pattern.CASE_INSENSITIVE);

  /**
   * "(as provided with this review, the parser must reject it)": the note leading a parenthetical
   * that goes on (#986). The note and its comma, if any, go; the parenthetical keeps the rest.
   */
  private static final Pattern PROVIDED_WITH_REVIEW_PARENTHETICAL_LEAD =
      Pattern.compile(
          "\\([ \\t]*(?:as )?(?:provided|supplied|given) (?:with|to|for) this review\\b,?[ \\t]*",
          Pattern.CASE_INSENSITIVE);

  /**
   * "from issue #117 as provided with this review": a note on the model's input (#975). Never right
   * after "as", which belongs to the note (#986).
   *
   * <p>The blanks before the note are read from the first one that may open it: the head of their
   * run, or the second blank of a run that follows "as", whose first blank may not. Read from every
   * blank of a run, the pattern took time quadratic in the run's length. The blanks are a run with
   * at most one line break in it and are never given back: the note opens with a letter, which is
   * also how the lookahead tells that at least one blank is there.
   */
  private static final Pattern PROVIDED_WITH_REVIEW =
      Pattern.compile(
          "(,)?(?<!\\bas)(?<![ \\t](?<!\\bas.))"
              + "(?!\\w)[ \\t]*+\n?+[ \\t]*+(?:as )?(?:provided|supplied|given)"
              + " (?:with|to|for) this review\\b(,)?",
          Pattern.CASE_INSENSITIVE);

  /** What may stand right before the mid-line note for its trailing comma to go with it (#986). */
  private static final String NOTE_OPENERS = ":—–-(";

  /**
   * The same note opening a line, the text, a sentence, or a clause after a colon or dash (#986):
   * it goes with its comma, and the rest is capitalized when the note was.
   */
  private static final Pattern PROVIDED_WITH_REVIEW_OPENING =
      Pattern.compile(
          "(?<![^.!?\\n:—–-])([ \\t]*)([Aa])s (?:provided|supplied|given) (?:with|to|for) this"
              + " review\\b,?[ \\t]*"
              + "(\\p{Ll})?");

  /**
   * "(line 24 — wait, the binding is …)": the model correcting itself inside a parenthetical
   * (#964). What it doubted goes with the marker; the correction after it stays.
   */
  private static final Pattern PARENTHETICAL_SELF_CORRECTION =
      Pattern.compile("\\([^()\\n]{1,40}?[ \\t]+[—–-][ \\t]+[Ww]ait,[ \\t]++(?!then\\b)");

  /**
   * "X — wait, Y" outside a parenthetical: the marker goes, the dash and both sides stay. Neither
   * rule reads "wait, then …", an instruction to wait, as a correction.
   */
  private static final Pattern DASH_SELF_CORRECTION =
      Pattern.compile(RUN_START + "[ \\t]+([—–-])[ \\t]+[Ww]ait,[ \\t]++(?!then\\b)");

  /**
   * "BedReporter... rather, grep across the added files confirms …": a sentence the model broke off
   * at an ellipsis and restarted (#964). The broken-off start goes with the marker, and the restart
   * opens the sentence; a list or quote marker before it stays. Only a start of one token — a name
   * the model began to cite, possibly dotted — reads as broken off: "It fails fast... rather, it
   * surfaces the error" is a whole clause, and "rather," there is the connective, so it stays.
   */
  private static final Pattern RESTARTED_SENTENCE =
      Pattern.compile(
          RUN_START
              + "([ \\t]*)[^\\s.!?…](?:[^\\s.!?…]|\\.(?=\\w)){0,59}"
              + "(?:\\.\\.\\.|…)[ \\t]+(\\p{L}{4,8}),[ \\t]+(\\p{L})");

  /**
   * The same restart when the broken-off start is one code span: "`foo.bar()`... rather, grep
   * confirms it." The span is the name the model began to cite, so it goes with the marker. Read on
   * the whole text, since prose is otherwise scrubbed between code spans, and never inside a fenced
   * block.
   */
  private static final Pattern RESTARTED_AFTER_CODE_SPAN =
      Pattern.compile(
          "(?<![^.!?\\n])([ \\t]*(?:[-*+>][ \\t]+)?)`[^`\\n]{1,80}`"
              + "(?:\\.\\.\\.|…)[ \\t]+(\\p{L}{4,8}),[ \\t]+(\\p{L})");

  /** The words that restart a broken-off sentence, in any case: "rather,", "Wait,", "actually,". */
  private static final Set<String> RESTART_CONNECTORS = Set.of("rather", "wait", "actually");

  /**
   * "hosts the two confirmed findings": the verifier's verdict name for a posted finding (#964).
   */
  private static final Pattern CONFIRMED_FINDINGS =
      Pattern.compile("(?<![\\w-])(confirmed) (findings?)\\b", Pattern.CASE_INSENSITIVE);

  /**
   * "no findings in this batch" as an aside — a parenthetical, a clause after a separator or a
   * sentence of its own (#964). A batch is how the review split the diff, which no reader sees, and
   * "no findings" in a batch says nothing about the file's findings from other rounds. Whether its
   * context makes it an aside is decided by {@link #removeNoFindingsAsides}.
   */
  private static final Pattern NO_FINDINGS_IN_BATCH =
      Pattern.compile(
          "\\bno (?:new )?(?:finding|issue)s? (?:in|for|from) this batch\\b(?! of\\b)",
          Pattern.CASE_INSENSITIVE);

  /** "the findings in this batch": the batch goes, the findings stay (#964). */
  private static final Pattern FINDINGS_IN_BATCH =
      Pattern.compile(
          "\\b((?:finding|issue)s?(?: (?:were |was )?(?:raised|reported|found|flagged))?) (?:in|for|from)"
              + " this batch\\b(?! of\\b)",
          Pattern.CASE_INSENSITIVE);

  /**
   * "which no finding among the three verified above explains": the summary call counting the
   * findings its prompt listed as verified (#1075). A reader sees no such list, so the count goes;
   * "verified by the added test" and the like say nothing about the prompt and stay.
   */
  private static final Pattern AMONG_THE_VERIFIED =
      Pattern.compile(
          "(?<!\\s)\\s+among\\s+the\\s+(?:(\\w{1,9})\\s+)?(?:verified|confirmed)\\s+(?:findings?\\s+)?"
              + "(?:above|below)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * The same count opening the text, a line or a sentence: "Among the three verified above, the
   * second explains it.", also after a list marker ({@link #opensCountSentence} decides). The count
   * and its comma go, and the rest opens the sentence.
   */
  private static final Pattern AMONG_THE_VERIFIED_OPENING =
      Pattern.compile(
          RUN_START
              + "([ \\t]*+)among the (?:(\\w{1,9}) )?(?:verified|confirmed) (?:findings? )?"
              + "(?:above|below)\\b,?[ \\t]*(\\p{L})?",
          Pattern.CASE_INSENSITIVE);

  /**
   * The count words {@link #AMONG_THE_VERIFIED} reads as the summary call's ("three", "several",
   * "many"); a number in digits is one too.
   */
  private static final Set<String> COUNT_WORDS =
      Set.of(
          "one",
          "two",
          "three",
          "four",
          "five",
          "six",
          "seven",
          "eight",
          "nine",
          "ten",
          "eleven",
          "twelve",
          "thirteen",
          "fourteen",
          "fifteen",
          "sixteen",
          "seventeen",
          "eighteen",
          "nineteen",
          "twenty",
          "thirty",
          "forty",
          "fifty",
          "dozen",
          "hundred",
          "several",
          "many",
          "few",
          "numerous",
          "dozens",
          "multiple",
          "both",
          "various");

  /**
   * "the bug is confirmed rather than counted", "the failure is measured, not predicted": the
   * verifier's note on a failing CI check ("CI's own measurement, not a count anyone made"),
   * restated (#1075). The verdict word stays; the contrast with the rule goes.
   */
  private static final Pattern NOT_COUNTED =
      Pattern.compile(
          "\\b(confirmed|measured),?\\s+(?:rather\\s+than|instead\\s+of|not)\\s+(?:counted|predicted)\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * "the withheld list contains only the README rename" (#1195): the review call's list of files
   * whose content it was not sent, read as a fact about the pull request. It reads "the only file
   * not shown is the README rename", or "the only files not shown are …" when {@link #pluralObject}
   * reads what follows as plural.
   */
  private static final Pattern WITHHELD_LIST_ONLY =
      Pattern.compile(
          "(?<![\\w-])(the )?withheld list (?:contains|holds|has|shows|lists|names) only ",
          Pattern.CASE_INSENSITIVE);

  /** "withheld list", "withheld path(s)" anywhere else: the prompt's names for the same list. */
  private static final Pattern WITHHELD_TERM =
      Pattern.compile("(?<![\\w-])(withheld) (list|paths?)\\b", Pattern.CASE_INSENSITIVE);

  /** "withheld or omitted file list": the same list under both of the prompts' words for it. */
  private static final Pattern WITHHELD_OR_OMITTED_LIST =
      Pattern.compile(
          "(?<![\\w-])(withheld) (?:or|and) omitted (?:file |path )?list\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * "withheld from AI review", "withheld from this diff": how the prompts say a file was not sent.
   * Only before the review's own nouns, so "withheld from the payout" stays.
   */
  private static final Pattern WITHHELD_FROM =
      Pattern.compile(
          "(?<![\\w-])(withheld) from (?=(?:(?:the|this|that|AI|automated) ){0,2}"
              + "(?:review|diff|prompt)\\b)",
          Pattern.CASE_INSENSITIVE);

  /** "files withheld by the review": the same, with the review as the one that withheld. */
  private static final Pattern WITHHELD_BY_THE_REVIEW =
      Pattern.compile(
          "(?<![\\w-])(withheld) by (?=the (?:AI )?review\\b)", Pattern.CASE_INSENSITIVE);

  /**
   * "was withheld, so it cannot be verified": a file the review could not read, said in the
   * prompts' word. "Was withheld" by itself is what a change does with a payment, and stays.
   */
  private static final Pattern WAS_WITHHELD_SO_UNVERIFIED =
      Pattern.compile(
          "(?<![\\w-])(?<=\\b(?:is|are|was|were) )(withheld)(?=,? (?:so|and) (?:it|they|that|this) "
              + "(?:cannot|can['’]t|could not) be (?:verified|checked|confirmed|reviewed|read)\\b)",
          Pattern.CASE_INSENSITIVE);

  /**
   * A response key cited as a place to look (#1195): "see description_gaps", "listed in
   * addressed_gaps". Only after a citing word, so "description_gaps is never null" about the code
   * that reads the key stays; {@link #citesKey} decides what may follow it.
   */
  private static final Pattern CITED_KEY =
      Pattern.compile(
          "\\b((?i:see|in|under|into|per|cf\\.?)) (description_gaps|addressed_gaps"
              + "|previous_findings_status)(?![\\w\"'(\\[=])");

  /**
   * A word after a key that makes the sentence about the key itself: "in description_gaps field".
   */
  private static final Set<String> KEY_NOUNS =
      Set.of(
          "field",
          "fields",
          "key",
          "keys",
          "property",
          "array",
          "arrays",
          "list",
          "entry",
          "entries",
          "element",
          "elements",
          "value",
          "values",
          "accessor",
          "member",
          "parameter",
          "component",
          "column",
          "json",
          "schema");

  /**
   * "the summary should carry the description gap" (#1195): an instruction to the pipeline about
   * where a gap goes. Only a clause that ends there; {@link #removeClause} decides whether it goes.
   */
  private static final Pattern SUMMARY_ROUTING =
      Pattern.compile(
          "\\b[Tt]he summary ((?:needs|ought) to|\\w++) (\\w++) (?:(\\w++) )?description[ _-]"
              + "gaps?(?=[ \\t]*+(?:[.!?\\n]|\\z))");

  /** The words {@link #SUMMARY_ROUTING} accepts in its three slots; checked in code, not regex. */
  private static final Set<String> ROUTING_MODALS =
      Set.of("should", "must", "will", "needs to", "ought to");

  private static final Set<String> ROUTING_VERBS =
      Set.of(
          "carry", "list", "include", "record", "hold", "note", "flag", "mention", "report",
          "cover");

  private static final Set<String> ROUTING_ARTICLES = Set.of("the", "this", "that", "a", "an");

  /**
   * "Name the exact layer to verify: check whether …" (#1195): the injection rule's instruction,
   * echoed as an imperative opening a sentence. It goes, and what it introduced opens the sentence.
   */
  private static final Pattern NAME_THE_LAYER =
      Pattern.compile(
          "[Nn]ame (?:in the description )?the exact layer to verify[ \\t]*[:—–][ \\t]*(\\p{L})?");

  private PromptLabelScrubber() {}

  /** {@link #scrub(String, Collection)} for text that names no file of the pull request. */
  public static String scrub(String text) {
    return scrub(text, Set.of());
  }

  /**
   * The text without the prompt's labels, section names, restated rules and example locators.
   * Idempotent, and the identity on text that carries none of them.
   *
   * @param realPaths paths known to be real — the callers here pass the files the findings are
   *     filed on and the summary describes, not the pull request's whole file list; an example
   *     locator equal to one of them is kept
   */
  public static String scrub(String text, Collection<String> realPaths) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    return scrubAroundCode(removeRestartsAfterCodeSpans(text), realPaths);
  }

  /**
   * {@code text} scrubbed between its code spans, fenced blocks and markers, which stay as written.
   */
  private static String scrubAroundCode(String text, Collection<String> realPaths) {
    var out = new StringBuilder(text.length());
    int prose = 0;
    int i = 0;
    while (i < text.length()) {
      int end = protectedEnd(text, i);
      if (end < 0) {
        i++;
        continue;
      }
      out.append(scrubProse(text.substring(prose, i), prose > 0)).append(text, i, end);
      prose = end;
      i = end;
    }
    out.append(scrubProse(text.substring(prose), prose > 0));
    return replaceExamplePaths(out.toString(), realPaths);
  }

  /** A finding with its title and description scrubbed; the same instance when neither changed. */
  public static Finding scrub(Finding finding, Collection<String> realPaths) {
    var title = scrub(finding.title(), realPaths);
    var description = scrub(finding.description(), realPaths);
    if (Objects.equals(title, finding.title())
        && Objects.equals(description, finding.description())) {
      return finding;
    }
    return new Finding(
        finding.risk(),
        finding.confidence(),
        finding.file(),
        finding.line(),
        title,
        description,
        finding.suggestionOld(),
        finding.suggestionNew());
  }

  /** The findings scrubbed, against the files they are filed on as the real paths. */
  public static List<Finding> scrubFindings(List<Finding> findings) {
    var paths = new HashSet<String>();
    findings.forEach(f -> addPath(paths, f.file()));
    return findings.stream().map(f -> scrub(f, paths)).toList();
  }

  /**
   * A review result with its findings, the earlier rounds' findings still open, its
   * previous-finding notes and its rendered summary scrubbed — the publisher's guard for whatever
   * reached it without passing the pipeline's (a round carried over from storage written before
   * #918). The same instance when nothing changed.
   */
  public static ReviewResult scrub(ReviewResult result) {
    var findings = scrubFindings(result.findings());
    var summary = scrubMarkdown(result.summaryMarkdown(), result.findings());
    // A status note is posted too: a reopened decline's note goes into the review body.
    var statuses =
        result.previousStatuses().stream().map(s -> s.withNote(scrub(s.note()))).toList();
    var openPrevious = scrubFindings(result.openPreviousFindings());
    if (findings.equals(result.findings())
        && Objects.equals(summary, result.summaryMarkdown())
        && statuses.equals(result.previousStatuses())
        && openPrevious.equals(result.openPreviousFindings())) {
      return result;
    }
    return new ReviewResult(
        findings,
        result.criticalCount(),
        result.highCount(),
        result.mediumCount(),
        result.lowCount(),
        result.highestRisk(),
        result.reviewState(),
        result.isFirstReview(),
        summary,
        statuses,
        result.offendingCiChecks(),
        result.omittedFiles(),
        result.ciUnreadable(),
        result.requiredContextsKnown(),
        result.truncation(),
        result.blockingWithheldByConfidence(),
        openPrevious,
        result.priorRoundsUnreadable());
  }

  /** Rendered markdown scrubbed against the files {@code findings} are filed on. */
  public static String scrubMarkdown(String markdown, List<Finding> findings) {
    var paths = new HashSet<String>();
    findings.forEach(f -> addPath(paths, f.file()));
    return scrub(markdown, paths);
  }

  /**
   * A model response with every prose field a reader sees scrubbed: each finding's title and
   * description, each previous-finding note, and the summary's assessment, purpose, description
   * gaps and file summaries. Code fields — suggestions, paths, labels, the diagram — are untouched.
   * The same instance when nothing leaked.
   */
  public static ReviewResponse scrub(ReviewResponse response) {
    var paths = new HashSet<String>();
    response.findings().forEach(f -> addPath(paths, f.file()));
    var summary = response.summary();
    if (summary != null) {
      summary.fileSummaries().forEach(s -> addPath(paths, s.path()));
    }
    var findings =
        response.findings().stream()
            .map(
                f ->
                    new ReviewResponse.Finding(
                        f.risk(),
                        f.confidence(),
                        f.file(),
                        f.line(),
                        scrub(f.title(), paths),
                        scrub(f.description(), paths),
                        f.suggestionOld(),
                        f.suggestionNew()))
            .toList();
    var statuses =
        response.previousFindingsStatus().stream()
            .map(
                s ->
                    new ReviewResponse.PreviousFindingStatus(
                        s.id(), s.status(), scrub(s.note()), s.key()))
            .toList();
    var scrubbed =
        new ReviewResponse(findings, statuses, summary == null ? null : scrub(summary, paths));
    return scrubbed.equals(response) ? response : scrubbed;
  }

  private static ReviewResponse.Summary scrub(ReviewResponse.Summary s, Set<String> paths) {
    var scrubbed =
        new ReviewResponse.Summary(
            s.totalFindings(),
            s.critical(),
            s.high(),
            s.medium(),
            s.low(),
            scrub(s.overallAssessment(), paths),
            scrub(s.prPurpose(), paths),
            s.descriptionGaps().stream().map(g -> scrub(g, paths)).toList(),
            s.suggestedLabels(),
            s.fileSummaries().stream()
                .map(f -> new ReviewResponse.FileSummary(f.path(), scrub(f.summary(), paths)))
                .toList(),
            s.walkthroughDiagram());
    // The same instance when nothing leaked, so a caller holding the model's summary still does.
    return scrubbed.equals(s) ? s : scrubbed;
  }

  private static void addPath(Set<String> paths, String path) {
    if (path != null) {
      paths.add(path);
    }
  }

  /**
   * Where the code or marker starting at {@code i} ends — a fenced block, an HTML comment or a
   * one-line code span — or -1 when none starts there. An unclosed fence or comment runs to the
   * end.
   */
  private static int protectedEnd(String text, int i) {
    int fenceEnd = MarkdownFences.endAt(text, i);
    if (fenceEnd >= 0) {
      return fenceEnd;
    }
    if (text.startsWith("<!--", i)) {
      return closeAt(text, i + 4, "-->");
    }
    if (text.charAt(i) == '`') {
      int close = text.indexOf('`', i + 1);
      int newline = text.indexOf('\n', i + 1);
      if (close > 0 && (newline < 0 || close < newline)) {
        return close + 1;
      }
    }
    return -1;
  }

  private static int closeAt(String text, int from, String closer) {
    int close = text.indexOf(closer, from);
    return close < 0 ? text.length() : close + closer.length();
  }

  private static String scrubProse(String prose, boolean followsCode) {
    if (prose.isEmpty()) {
      return prose;
    }
    var s = removeLabelParentheticals(prose);
    s = removeNumberedLabels(s);
    s = GUIDANCE_ASIDE.matcher(s).replaceAll(" ");
    s = RESTATED_RULE.matcher(s).replaceAll("");
    s = rewriteLearningIds(s);
    s = rewriteConfigKeyHeading(s);
    var headed = s;
    s =
        CONFIG_KEY_SECTION
            .matcher(headed)
            .replaceAll(
                m ->
                    opensSentence(headed, m.start(), 0)
                        ? "Configuration code"
                        : "configuration code");
    s =
        PROVIDED_MATERIAL
            .matcher(s)
            .replaceAll(
                m ->
                    capitalizeLike(
                        m.group(), m.group(1) == null ? "reviewed code" : "the reviewed code"));
    s = UNSHOWN_MATERIAL.matcher(s).replaceAll(m -> capitalizeLike(m.group(), "code not shown"));
    s = NOTHING_IN_THE_MATERIAL.matcher(s).replaceAll(PromptLabelScrubber::reviewedCode);
    s = THE_MATERIAL_SHOWS_NOTHING.matcher(s).replaceAll(PromptLabelScrubber::reviewedCode);
    s = JUDGED_FROM_THE_MATERIAL.matcher(s).replaceAll(PromptLabelScrubber::reviewedCode);
    s = COMPUTED_FINDINGS.matcher(s).replaceAll("the review's findings");
    var labeled = s;
    s = G_LABELED.matcher(labeled).replaceAll(m -> earlier(labeled, m));
    s = WITHHELD_NOTE.matcher(s).replaceAll("");
    s = SUPPLIED_FROM.matcher(s).replaceAll("(in ");
    // "the criterion, as supplied to this review, says" loses both commas; one comma alone stays
    // only when it closes the clause the note ended.
    s = PROVIDED_WITH_REVIEW_PARENTHETICAL.matcher(s).replaceAll("");
    s = PROVIDED_WITH_REVIEW_PARENTHETICAL_LEAD.matcher(s).replaceAll("(");
    var opened = s;
    s =
        PROVIDED_WITH_REVIEW_OPENING
            .matcher(opened)
            .replaceAll(
                m ->
                    Matcher.quoteReplacement(
                        opensNote(opened, m)
                            ? m.group(1) + noteFollower(m.group(2), m.group(3))
                            : m.group()));
    var noted = s;
    s =
        PROVIDED_WITH_REVIEW
            .matcher(noted)
            .replaceAll(
                m ->
                    m.group(1) == null && m.group(2) != null && !followsNoteOpener(noted, m.start())
                        ? ","
                        : "");
    var defined = s;
    s =
        CONFIG_KEY_DEFINITION_FOR
            .matcher(defined)
            .replaceAll(
                m -> {
                  var phrase = m.group(1).toLowerCase(Locale.ROOT) + " of";
                  return opensSentence(defined, m.start(), 0) ? capitalize(phrase) : phrase;
                });
    s = removeScratchText(removeSelfRatedConfidence(s), followsCode);
    return removeRoutingNotes(rewriteWithheldTerms(s));
  }

  /**
   * Rewrites the prompt's withheld-file vocabulary and the response keys a sentence cites, and
   * drops the injection rule's echoed imperative (#1195). Ordinary "withheld" ("the token is
   * withheld from logs") and "verify" stay.
   */
  private static String rewriteWithheldTerms(String text) {
    var s =
        WITHHELD_LIST_ONLY
            .matcher(text)
            .replaceAll(
                m ->
                    capitalizeLike(
                        m.group(),
                        pluralObject(text, m.end())
                            ? "the only files not shown are "
                            : "the only file not shown is "));
    s =
        WITHHELD_TERM
            .matcher(s)
            .replaceAll(
                m -> {
                  var noun = m.group(2).toLowerCase(Locale.ROOT);
                  var phrase =
                      switch (noun) {
                        case "list" -> "list of files not shown";
                        case "path" -> "file not shown";
                        default -> "files not shown";
                      };
                  return capitalizeLike(m.group(1), phrase);
                });
    s =
        WITHHELD_OR_OMITTED_LIST
            .matcher(s)
            .replaceAll(m -> capitalizeLike(m.group(1), "list of files not shown"));
    s = WITHHELD_FROM.matcher(s).replaceAll(m -> capitalizeLike(m.group(1), "left out of "));
    s =
        WITHHELD_BY_THE_REVIEW
            .matcher(s)
            .replaceAll(m -> capitalizeLike(m.group(1), "not shown to "));
    s = WAS_WITHHELD_SO_UNVERIFIED.matcher(s).replaceAll("not shown");
    var keyed = s;
    s =
        CITED_KEY
            .matcher(keyed)
            .replaceAll(
                m ->
                    Matcher.quoteReplacement(
                        citesKey(keyed, m.end())
                            ? m.group(1) + " " + keyPhrase(m.group(2))
                            : m.group()));
    var named = s;
    return NAME_THE_LAYER
        .matcher(named)
        .replaceAll(
            m ->
                Matcher.quoteReplacement(
                    opensSentence(named, m.start(), 0) ? upperOrEmpty(m.group(1)) : m.group()));
  }

  /** A match with its "the material" ({@link #THE_MATERIAL}) read as the reviewed code. */
  private static String reviewedCode(MatchResult m) {
    int from = m.start("np") >= 0 ? m.start("np") : m.start("np2");
    int to = m.start("np") >= 0 ? m.end("np") : m.end("np2");
    var whole = m.group();
    var phrase = capitalizeLike(whole.substring(from - m.start()), "the reviewed code");
    return Matcher.quoteReplacement(
        whole.substring(0, from - m.start()) + phrase + whole.substring(to - m.start()));
  }

  /** "G-labeled" as "earlier", with the article that word takes and a capital where it opens. */
  private static String earlier(String text, MatchResult m) {
    if (m.group(1) != null) {
      return capitalizeLike(m.group(1), "an earlier");
    }
    return opensSentence(text, m.start(), 0) ? "Earlier" : "earlier";
  }

  private static String upperOrEmpty(String text) {
    return text == null ? "" : text.toUpperCase(Locale.ROOT);
  }

  /**
   * Whether the object starting at {@code from} is plural: it opens with a count above one ("3
   * renames", "two files"), or its head noun — the last word before a stop or a preposition — ends
   * in a plural "s" ("renamed files in this PR"). "the README rename", "this" and a file name
   * ("main.rs") read singular.
   */
  private static boolean pluralObject(String text, int from) {
    var words = OBJECT_WORD.matcher(text.substring(from));
    String head = null;
    boolean first = true;
    // The object ends at a stop or a closing parenthesis after a word, or at a preposition.
    boolean open = true;
    while (open && words.find()) {
      var word = words.group().toLowerCase(Locale.ROOT);
      if (first && (PLURAL_COUNTS.contains(word) || (word.matches("\\d+") && !"1".equals(word)))) {
        return true;
      }
      if (!first && OBJECT_ENDS.contains(word)) {
        break;
      }
      first = false;
      head = word;
      open =
          words.end() >= text.length() - from
              || ".,;:)\n".indexOf(text.charAt(from + words.end())) < 0;
    }
    // A dotted head is a file name ("main.rs"), never a plural noun.
    return head != null
        && head.indexOf('.') < 0
        && head.length() > 2
        && head.endsWith("s")
        && !head.endsWith("ss")
        && !head.endsWith("is")
        && !head.endsWith("us");
  }

  /** A word of the object after "contains only": letters, digits, and inner dots or hyphens. */
  private static final Pattern OBJECT_WORD = Pattern.compile("[\\w']++(?:[.-][\\w']++)*+");

  /** The words that end an object's noun phrase: a preposition or a relative pronoun after it. */
  private static final Set<String> OBJECT_ENDS =
      Set.of(
          "in", "from", "of", "for", "on", "at", "with", "under", "that", "which", "and", "or",
          "so", "but", "to", "by", "is", "are", "was", "were");

  /** Count words that open a plural object. */
  private static final Set<String> PLURAL_COUNTS =
      Set.of("two", "three", "four", "five", "several", "many", "some", "both", "few");

  /** What a reader calls the place a response key names. */
  private static String keyPhrase(String key) {
    return switch (key) {
      case "description_gaps" -> "Description vs. Implementation";
      case "addressed_gaps" -> "the gaps already addressed";
      default -> "the status of earlier findings";
    };
  }

  /**
   * Whether the key ending at {@code end} is cited as a place rather than discussed as code: not
   * followed by a member access ("description_gaps.size()") or a noun naming the key itself.
   */
  private static boolean citesKey(String text, int end) {
    if (end + 1 < text.length()
        && text.charAt(end) == '.'
        && Character.isLetterOrDigit(text.charAt(end + 1))) {
      return false;
    }
    int next = skipBlanks(text, end);
    var word = wordAt(text, next);
    if (KEY_NOUNS.contains(word)) {
      return false;
    }
    // "description_gaps in ReviewResponse": the key named by the code that owns it.
    return !(OWNER_LEADS.contains(word)
        && identifierAt(text, skipBlanks(text, next + word.length())));
  }

  /** Words that lead from a key to the code that owns it: "in ReviewResponse", "of Summary". */
  private static final Set<String> OWNER_LEADS = Set.of("in", "of", "on", "from");

  /**
   * Whether a code identifier starts at {@code start}: a word with a capital, an underscore, or a
   * dot or parenthesis inside it ("Summary", "ReviewResponse", "pr_purpose",
   * "Summary.descriptionGaps", "parse()"). "in the summary" names no code.
   */
  private static boolean identifierAt(String text, int start) {
    int end = start;
    while (end < text.length()
        && (Character.isLetterOrDigit(text.charAt(end)) || "_.()".indexOf(text.charAt(end)) >= 0)) {
      end++;
    }
    var token = text.substring(start, end);
    while (!token.isEmpty() && token.charAt(token.length() - 1) == '.') {
      token = token.substring(0, token.length() - 1);
    }
    if (token.isEmpty()) {
      return false;
    }
    if (token.chars().anyMatch(c -> "_.(".indexOf(c) >= 0)) {
      return true;
    }
    return token.chars().anyMatch(Character::isUpperCase);
  }

  private static boolean isRoutingNote(Matcher m) {
    return ROUTING_MODALS.contains(m.group(1))
        && ROUTING_VERBS.contains(m.group(2))
        && (m.group(3) == null || ROUTING_ARTICLES.contains(m.group(3)));
  }

  /** Drops each {@link #SUMMARY_ROUTING} clause where {@link #removeClause} lets it go. */
  private static String removeRoutingNotes(String text) {
    var m = SUMMARY_ROUTING.matcher(text);
    var out = new StringBuilder(text.length());
    int at = 0;
    while (m.find()) {
      if (isRoutingNote(m)) {
        at = removeClause(text, m.start(), m.end(), at, out, true);
      }
    }
    return out.append(text, at, text.length()).toString();
  }

  /**
   * Drops the model's working notes (#964): a self-correction ("— wait,", "… rather,") keeps the
   * correction and loses what it corrected, and the verifier's and the batch planner's vocabulary
   * ("confirmed findings", "no findings in this batch", "among the three verified above",
   * "confirmed rather than counted") goes, since neither stage is visible to a reader.
   */
  private static String removeScratchText(String text, boolean followsCode) {
    var s = PARENTHETICAL_SELF_CORRECTION.matcher(text).replaceAll("(");
    s = DASH_SELF_CORRECTION.matcher(s).replaceAll(" $1 ");
    var corrected = s;
    s =
        RESTARTED_SENTENCE
            .matcher(corrected)
            .replaceAll(m -> Matcher.quoteReplacement(restartedSentence(corrected, m)));
    var counted = s;
    s =
        AMONG_THE_VERIFIED_OPENING
            .matcher(counted)
            .replaceAll(
                m ->
                    Matcher.quoteReplacement(
                        countsFindings(m.group(2)) && opensCountSentence(counted, m.end(1))
                            ? openingWithoutCount(m)
                            : m.group()));
    s =
        AMONG_THE_VERIFIED
            .matcher(s)
            .replaceAll(m -> countsFindings(m.group(1)) ? "" : Matcher.quoteReplacement(m.group()));
    var verdicts = s;
    s =
        CONFIRMED_FINDINGS
            .matcher(verdicts)
            .replaceAll(
                m ->
                    Matcher.quoteReplacement(
                        adjectiveConfirmed(verdicts, m.start(), followsCode)
                            ? capitalizeLike(m.group(1), m.group(2))
                            : m.group()));
    s = removeNoFindingsAsides(s);
    s = NOT_COUNTED.matcher(s).replaceAll("$1");
    return FINDINGS_IN_BATCH.matcher(s).replaceAll("$1");
  }

  /**
   * Whether "among the [count] verified above" names a count: the summary call counting the list
   * its prompt gave it. Without one the phrase may point at the findings the summary itself lists,
   * and stays.
   */
  private static boolean countsFindings(String count) {
    return count != null
        && (COUNT_WORDS.contains(count.toLowerCase(Locale.ROOT))
            || (count.length() <= 3 && count.chars().allMatch(Character::isDigit)));
  }

  /**
   * Whether the count at {@code token} opens a sentence: {@link #opensRestart}, except that a line
   * break after a word or a comma is the model wrapping its sentence ("which no finding\namong the
   * three verified above explains"), not a new one; after a list marker it always opens one.
   */
  private static boolean opensCountSentence(String text, int token) {
    if (!opensRestart(text, token)) {
      return false;
    }
    int at = skipBlanksBack(text, token, 0);
    if (at == 0 || text.charAt(at - 1) != '\n') {
      return true;
    }
    int before = skipBlanksBack(text, at - 1, 0);
    char last = before == 0 ? '\n' : text.charAt(before - 1);
    return !Character.isLetterOrDigit(last) && last != ',';
  }

  /** An {@link #AMONG_THE_VERIFIED_OPENING} match without the count: what follows opens it. */
  private static String openingWithoutCount(MatchResult m) {
    String next = m.group(3);
    return next == null ? m.group(1) : m.group(1) + capitalize(next);
  }

  /**
   * A restart {@code m} found by {@link #RESTARTED_SENTENCE} or {@link #RESTARTED_AFTER_CODE_SPAN}
   * without its broken-off start: the marker and restart (prose capitalized, identifier case kept),
   * or the match unchanged when its connector is not a restart word.
   */
  private static String restarted(String text, MatchResult m) {
    if (!RESTART_CONNECTORS.contains(m.group(2).toLowerCase(Locale.ROOT))) {
      return m.group();
    }
    return m.group(1) + (identifierCaseAt(text, m.start(3)) ? m.group(3) : capitalize(m.group(3)));
  }

  /**
   * {@link #restarted} for a {@link #RESTARTED_SENTENCE} match in {@code text} when its broken-off
   * start opens the text, a line or a sentence, after blanks and at most one list or quote marker
   * ({@code -}, {@code *}, {@code +}, {@code >}) followed by a blank, which stays; anywhere else
   * the start is part of a clause and the match stays. Decided here rather than by a lookbehind,
   * which kept the pattern over the regex complexity budget.
   */
  private static String restartedSentence(String text, MatchResult m) {
    return opensRestart(text, m.end(1)) ? restarted(text, m) : m.group();
  }

  /**
   * Whether only blanks and at most one marker followed by a blank stand between {@code token} and
   * the start of the text or a {@code .}, {@code !}, {@code ?} or line break before it.
   */
  private static boolean opensRestart(String text, int token) {
    int at = skipBlanksBack(text, token, 0);
    if (at > 0 && at < token && "-*+>".indexOf(text.charAt(at - 1)) >= 0) {
      at = skipBlanksBack(text, at - 1, 0);
    }
    return at == 0 || ".!?\n".indexOf(text.charAt(at - 1)) >= 0;
  }

  /** Drops each {@link #RESTARTED_AFTER_CODE_SPAN} outside a fenced block. */
  private static String removeRestartsAfterCodeSpans(String text) {
    if (!text.contains("`")) {
      return text;
    }
    var out = new StringBuilder(text.length());
    int from = 0;
    for (var span : MarkdownFences.spans(text)) {
      out.append(restartsOutsideFences(text.substring(from, span[0])));
      out.append(text, span[0], span[1]);
      from = span[1];
    }
    return out.append(restartsOutsideFences(text.substring(from))).toString();
  }

  private static String restartsOutsideFences(String text) {
    return RESTARTED_AFTER_CODE_SPAN
        .matcher(text)
        .replaceAll(m -> Matcher.quoteReplacement(restarted(text, m)));
  }

  /** A recovered code identifier keeps its case; ordinary prose still opens with a capital. */
  private static boolean identifierCaseAt(String text, int start) {
    for (int i = start + 1; i < text.length(); i++) {
      char c = text.charAt(i);
      if (!Character.isLetterOrDigit(c) && c != '_') {
        break;
      }
      if (Character.isUpperCase(c) || Character.isDigit(c) || c == '_') {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether "confirmed" labels the findings rather than being a sentence's verb. A definite
   * article, count, holding verb or preposition introduces the adjective; an ambiguous pronoun or
   * ordinary subject does not. Code immediately before this prose segment is a possible subject, so
   * a leading lowercase "confirmed findings" there is not assumed to be a standalone label.
   */
  private static boolean adjectiveConfirmed(String text, int at, boolean followsCode) {
    int end = at;
    int labelAt = at;
    while (end > 0
        && (Character.isWhitespace(text.charAt(end - 1)) || text.charAt(end - 1) == '*')) {
      if (text.charAt(end - 1) == '*') {
        labelAt = end - 1;
      }
      end--;
    }
    int start = end;
    while (start > 0 && Character.isLetterOrDigit(text.charAt(start - 1))) {
      start--;
    }
    var previous = text.substring(start, end).toLowerCase(Locale.ROOT);
    if (previous.isEmpty()) {
      boolean arrowLabel =
          end > 0 && text.charAt(end - 1) == '→' && opensSentence(text, end - 1, 0);
      return !(followsCode && end == 0 && text.substring(0, at).indexOf('\n') < 0)
          && (opensSentence(text, labelAt, 0) || arrowLabel);
    }
    return CONFIRMED_ADJECTIVE_LEADS.contains(previous)
        || COUNT_WORDS.contains(previous)
        || previous.chars().allMatch(Character::isDigit);
  }

  private static final Set<String> CONFIRMED_ADJECTIVE_LEADS =
      Set.of(
          "a",
          "an",
          "the",
          "no",
          "of",
          "with",
          "without",
          "for",
          "by",
          "among",
          "hosts",
          "holds",
          "contains",
          "lists");

  /**
   * Drops each "no findings in this batch" aside; one that started a line takes the blanks after
   * it, so the line does not start with one.
   */
  private static String removeNoFindingsAsides(String text) {
    var m = NO_FINDINGS_IN_BATCH.matcher(text);
    var out = new StringBuilder(text.length());
    int at = 0;
    while (m.find()) {
      int[] aside = asideBounds(text, m.start(), m.end(), at);
      if (aside.length == 0) {
        continue;
      }
      out.append(text, at, aside[0]);
      at = aside[1];
    }
    return out.append(text, at, text.length()).toString();
  }

  /**
   * Where the aside around "no findings in this batch" at {@code start}..{@code end} begins and
   * where the text after it resumes, or an empty array when its context makes it part of a sentence
   * (left to {@link #FINDINGS_IN_BATCH}): inside a parenthetical, after a semicolon, comma or dash
   * (with the separator), or as a sentence or line of its own (with its full stop). Nothing before
   * {@code floor}, which is already written, is taken.
   */
  private static int[] asideBounds(String text, int start, int end, int floor) {
    int blank = skipBlanksBack(text, start, floor);
    boolean opensText = blank == 0;
    char before = blank > floor ? text.charAt(blank - 1) : ' ';
    int from;
    int to = end;
    if (before == '(' && to < text.length() && text.charAt(to) == ')') {
      from = skipBlanksBack(text, blank - 1, floor);
      to++;
    } else if (followsClauseSeparator(text, blank, floor)) {
      from = skipBlanksBack(text, blank - 1, floor);
    } else if (opensText || ".!?\n".indexOf(before) >= 0) {
      from = blank;
      if (to < text.length() && ".!?:".indexOf(text.charAt(to)) >= 0) {
        to++;
      } else if (to < text.length() && text.charAt(to) != '\n') {
        return new int[0];
      }
    } else {
      return new int[0];
    }
    return new int[] {from, lineStartTailEnd(text, from, to)};
  }

  /**
   * Whether a semicolon, comma or dash ends at {@code blank}: an em or en dash, or a hyphen
   * standing alone after other text on its line — one that opens a line is a list marker, not a
   * separator.
   */
  private static boolean followsClauseSeparator(String text, int blank, int floor) {
    if (blank <= floor) {
      return false;
    }
    char separator = text.charAt(blank - 1);
    if (";,—–".indexOf(separator) >= 0) {
      return true;
    }
    return separator == '-'
        && blank - 1 > floor
        && isBlank(text.charAt(blank - 2))
        && !opensLine(text, blank - 1);
  }

  /**
   * Where the text after an aside spanning {@code from}..{@code to} resumes: an aside that starts a
   * line takes the punctuation and blanks after it, so the line does not start with either.
   */
  private static int lineStartTailEnd(String text, int from, int to) {
    if (from > 0 && text.charAt(from - 1) != '\n') {
      // After a sentence end the aside was a sentence of its own, so its full stop goes too.
      boolean ownSentence = ".!?".indexOf(text.charAt(from - 1)) >= 0;
      return ownSentence && to < text.length() && text.charAt(to) == '.' ? to + 1 : to;
    }
    int end = to < text.length() && ".,;".indexOf(text.charAt(to)) >= 0 ? to + 1 : to;
    return skipBlanks(text, end);
  }

  /**
   * Whether the clause starting at {@code clause} hangs from a separator ending at {@code blank}: a
   * semicolon, comma, em or en dash, or a plain hyphen that stands alone between spaces after other
   * text on the same line — a hyphen joined to a word ("well-") is part of that word, and one that
   * opens the text or a line, after any indentation, is a list marker, not a separator (#987).
   */
  private static boolean hangsFromSeparator(String text, int blank, int clause, int floor) {
    char separator = text.charAt(blank - 1);
    if (";,—–".indexOf(separator) >= 0) {
      return true;
    }
    return separator == '-'
        && blank < clause
        && blank - 1 > floor
        && (text.charAt(blank - 2) == ' ' || text.charAt(blank - 2) == '\t')
        && !opensLine(text, blank - 1);
  }

  /**
   * Whether the opening note {@code m} found is one: a capitalized "As" anywhere the pattern
   * allows, a lower-case "as" only at the start of the text or after a colon or dash (#986). After
   * a sentence end or a line break a lower-case "as" continues the sentence before it, so the
   * mid-line rule takes it with the blanks before it.
   */
  private static boolean opensNote(String text, MatchResult m) {
    return "A".equals(m.group(2))
        || m.start() == 0
        || ".!?\n".indexOf(text.charAt(m.start() - 1)) < 0;
  }

  /**
   * The letter after an opening note, capitalized when the note's "As" was: a lower-case "as" opens
   * a clause after a colon or dash, or a text that already started in lower case (#986).
   */
  private static String noteFollower(String noteInitial, String follower) {
    if (follower == null) {
      return "";
    }
    return "A".equals(noteInitial) ? follower.toUpperCase(Locale.ROOT) : follower;
  }

  /**
   * Whether the mid-line note matched at {@code start} opens the text or follows a colon, dash or
   * open parenthesis, where a comma in its place would dangle ("Note:, the parser") (#986).
   */
  private static boolean followsNoteOpener(String text, int start) {
    return start == 0 || NOTE_OPENERS.indexOf(text.charAt(start - 1)) >= 0;
  }

  /**
   * Where the rating clause {@code m} found ends, or -1 when it is not one: the verb and qualifier
   * must be a rating's, and "confidence" must follow within 80 characters of the same clause. The
   * clause ends at the sentence's end, a comma, semicolon, colon or em/en dash within 200
   * characters, or it is not one.
   */
  private static int ratingClauseEnd(String text, Matcher m) {
    if (!RATING_VERBS.contains(m.group(1).toLowerCase(Locale.ROOT))
        || !RATING_QUALIFIERS.contains(m.group(2).toLowerCase(Locale.ROOT))) {
      return -1;
    }
    int word = text.indexOf("confidence", m.end());
    if (word < 0 || word - m.end() > 80 || hasStop(text, m.end(), word, ".!?\n,;")) {
      return -1;
    }
    int end = word + "confidence".length();
    if (end < text.length() && Character.isLetterOrDigit(text.charAt(end))) {
      return -1;
    }
    int limit = Math.min(text.length(), end + 200);
    while (end < limit && ".!?\n,;:—–".indexOf(text.charAt(end)) < 0) {
      end++;
    }
    // A clause that runs on past the window without ending is not the short narration: leave it.
    return end == limit && end < text.length() ? -1 : end;
  }

  /** Whether {@code text} holds one of {@code stops} between {@code from} and {@code to}. */
  private static boolean hasStop(String text, int from, int to, String stops) {
    for (int i = from; i < to; i++) {
      if (stops.indexOf(text.charAt(i)) >= 0) {
        return true;
      }
    }
    return false;
  }

  /**
   * Drops the model's account of the confidence rule it applied (#975). After a semicolon, comma or
   * dash (an em or en dash, or a hyphen standing alone between blanks) the clause goes with that
   * separator and the sentence keeps its end ("…, so the suite will confirm; I am rating this claim
   * at the required … confidence." reads "…, so the suite will confirm."); a sentence that is only
   * the rating goes whole with the blanks after it, while one that goes on past a comma or
   * semicolon carries more than the narration and stays. Anywhere else the sentence leans on it,
   * and it stays.
   */
  private static String removeSelfRatedConfidence(String text) {
    var m = SELF_RATED_CONFIDENCE.matcher(text);
    var out = new StringBuilder(text.length());
    int at = 0;
    while (m.find()) {
      int clauseEnd = ratingClauseEnd(text, m);
      if (clauseEnd >= 0) {
        at = removeClause(text, m.start(), clauseEnd, at, out, endsWithoutGoingOn(text, clauseEnd));
      }
    }
    return out.append(text, at, text.length()).toString();
  }

  /**
   * Appends to {@code out} the text from {@code at} up to the clause {@code start}..{@code
   * clauseEnd} without it where it can go, and returns where the text resumes; {@code at} itself
   * when it stays. After a semicolon, comma or dash it goes with that separator and the sentence
   * keeps its end; a sentence that is only the clause ({@code ends}) goes whole with the blanks
   * after it. Anywhere else the sentence leans on it.
   */
  private static int removeClause(
      String text, int start, int clauseEnd, int at, StringBuilder out, boolean ends) {
    int blank = skipBlanksBack(text, start, at);
    if (blank > at && hangsFromSeparator(text, blank, start, at)) {
      out.append(text, at, skipBlanksBack(text, blank - 1, at));
      return clauseEnd;
    }
    if (opensSentence(text, start, at) && ends) {
      int end = ratingSentenceEnd(text, clauseEnd);
      // The last sentence of a line takes the blanks before it, so the line does not end in one.
      out.append(text, at, endsLine(text, end) ? blank : start);
      return end;
    }
    return at;
  }

  /**
   * Whether a rating clause ending at {@code clauseEnd} ends there rather than going on past a
   * comma or semicolon: a rating sentence that goes on carries more than the narration, and stays.
   */
  private static boolean endsWithoutGoingOn(String text, int clauseEnd) {
    return clauseEnd == text.length() || ",;".indexOf(text.charAt(clauseEnd)) < 0;
  }

  /** Where a rating sentence whose clause ends at {@code clauseEnd} ends, with the blanks after. */
  private static int ratingSentenceEnd(String text, int clauseEnd) {
    int end = clauseEnd;
    if (end < text.length() && ".!?".indexOf(text.charAt(end)) >= 0) {
      end++;
    }
    return skipBlanks(text, end);
  }

  /** Whether {@code at} is the end of {@code text} or of one of its lines. */
  private static boolean endsLine(String text, int at) {
    return at == text.length() || text.charAt(at) == '\n';
  }

  /**
   * The config-key block's heading, cited by name, as "the repository's configuration code" — or as
   * "configuration code" alone when a determiner already stands before it ("the repository's
   * \"Config key definitions from the repository\" block"), so the determiner is not doubled.
   */
  private static String rewriteConfigKeyHeading(String text) {
    return CONFIG_KEY_HEADING
        .matcher(text)
        .replaceAll(
            m -> {
              if (m.group(1) != null) {
                return capitalizeLike(m.group(1), CONFIG_KEY_CODE);
              }
              if (DETERMINER_BEFORE.matcher(text.substring(0, m.start())).find()) {
                return "configuration code";
              }
              // The heading prints "Config" in capitals, so its case says nothing about the
              // sentence: a quoted or bare heading is capitalized only where a sentence opens.
              return opensSentence(text, m.start(), 0)
                  ? capitalize(CONFIG_KEY_CODE)
                  : CONFIG_KEY_CODE;
            });
  }

  /** {@code phrase}, capitalized when {@code original} starts with a capital. */
  private static String capitalizeLike(String original, String phrase) {
    return Character.isUpperCase(original.charAt(0)) ? capitalize(phrase) : phrase;
  }

  private static String capitalize(String phrase) {
    return Character.toUpperCase(phrase.charAt(0)) + phrase.substring(1);
  }

  /**
   * Rewrites learning ids — {@code [L51]}, or {@code [L51]/[L52]/[L53]} together — to plain words
   * (#950): the id is the prompt's handle for a stored decision and means nothing to a reader. A
   * parenthetical holding nothing but ids, or ids after a citing lead ("see", "e.g."), goes with
   * the blanks before it; ids right after "decision" or "learning" go alone ("the decision [L12]"
   * reads "the decision"); any other becomes "a maintainer's earlier decision", or "maintainers'
   * earlier decisions" for several, taking the place of an article before it, or "earlier
   * maintainer decision(s)" after another determiner ("its", "this"), which stays. It is
   * capitalized when it opens a sentence or its article was capitalized; a clause after a colon,
   * semicolon or dash stays lower-case.
   */
  private static String rewriteLearningIds(String text) {
    if (!text.contains("[L")) {
      return text;
    }
    var s =
        LEARNING_ID_PARENTHETICAL
            .matcher(text)
            .replaceAll(
                m ->
                    CITING_LEADS.contains(m.group(1).strip().toLowerCase(Locale.ROOT))
                        ? ""
                        : Matcher.quoteReplacement(m.group()));
    s = NAMED_LEARNING_IDS.matcher(s).replaceAll("$1");
    var m = LEARNING_IDS.matcher(s);
    var out = new StringBuilder(s.length());
    int at = 0;
    while (m.find()) {
      int start = m.start();
      boolean plural = m.group().indexOf("[L", 1) > 0;
      var article = ARTICLE_BEFORE.matcher(s.substring(at, start));
      String phrase;
      if (article.find()) {
        start = at + article.start();
        phrase = afterArticle(article.group(1), plural);
      } else {
        phrase = withoutArticle(s, start, at, plural);
      }
      out.append(s, at, start).append(phrase);
      at = m.end();
    }
    return out.append(s, at, s.length()).toString();
  }

  /**
   * A learning id's phrase at {@code start} when no article stands before it: after another
   * determiner, which stays; otherwise with an article of its own, capitalized where it opens a
   * sentence.
   */
  private static String withoutArticle(String s, int start, int at, boolean plural) {
    if (DETERMINER_BEFORE.matcher(s.substring(at, start)).find()) {
      // "its [L12]", "this [L12]", "the decision's [L12]": the determiner stays, so no article.
      return plural ? "earlier maintainer decisions" : "earlier maintainer decision";
    }
    var phrase = plural ? "maintainers' earlier decisions" : "a maintainer's earlier decision";
    return opensSentence(s, start, at) ? capitalize(phrase) : phrase;
  }

  /** A learning id's phrase in place of the article before it, in that article's case. */
  private static String afterArticle(String article, boolean plural) {
    String phrase;
    if (plural) {
      phrase = "maintainers' earlier decisions";
    } else if ("the".equalsIgnoreCase(article)) {
      phrase = "the maintainer's earlier decision";
    } else {
      phrase = "a maintainer's earlier decision";
    }
    return capitalizeLike(article, phrase);
  }

  /**
   * Drops "(dimension 4)", "(heuristic section)" and the like with the space before them — or, when
   * one opens a line, with the space after it, so the line does not start with a blank.
   */
  private static String removeLabelParentheticals(String s) {
    var m = PARENTHETICAL.matcher(s);
    var out = new StringBuilder(s.length());
    int at = 0;
    while (m.find()) {
      if (!isLabel(m.group(1))) {
        continue;
      }
      int start = m.start();
      int end = m.end();
      int blank = skipBlanksBack(s, start, at);
      if (opensLine(s, blank)) {
        end = skipBlanks(s, end);
      } else {
        start = blank;
      }
      out.append(s, at, start);
      at = end;
    }
    return out.append(s, at, s.length()).toString();
  }

  /** Whether a parenthetical's content is one of the prompt's labels. */
  private static boolean isLabel(String content) {
    if (HEADING_NAMES.contains(content.strip())) {
      return true;
    }
    var c = content.strip().toLowerCase(Locale.ROOT);
    for (var lead : List.of("see ", "per ", "under ")) {
      if (c.startsWith(lead)) {
        c = c.substring(lead.length()).strip();
        break;
      }
    }
    if (c.startsWith("review ")) {
      c = c.substring("review ".length()).strip();
    }
    if (SECTION_NAMES.contains(c)) {
      return true;
    }
    String numbers;
    if (c.startsWith("dimensions ")) {
      numbers = c.substring("dimensions ".length());
    } else if (c.startsWith("dimension ")) {
      numbers = c.substring("dimension ".length());
    } else {
      return false;
    }
    for (var number : NUMBER_SEPARATOR.split(numbers.strip(), -1)) {
      if (!isPromptNumber(number)) {
        return false;
      }
    }
    return true;
  }

  /** 1 through 10: the numbers the prompt gave its dimensions. */
  private static boolean isPromptNumber(String s) {
    if (s.isEmpty() || s.length() > 2 || !s.chars().allMatch(Character::isDigit)) {
      return false;
    }
    int n = Integer.parseInt(s);
    return n >= 1 && n <= 10;
  }

  /**
   * Drops "dimension N" where its context makes it the prompt's label: opening a text, a line, a
   * sentence, a clause after a colon or dash, or a table cell (the next word is capitalized); after
   * a citing verb ("this is dimension 5, class (c)"); or after "under"/"per", which go with it.
   * Followed by a word that reads it as an axis ("dimension 1 of the output"), it stays.
   */
  private static String removeNumberedLabels(String s) {
    var m = NUMBERED.matcher(s);
    var out = new StringBuilder(s.length());
    int at = 0;
    while (m.find()) {
      at = removeNumberedLabel(s, m, at, out);
    }
    return out.append(s, at, s.length()).toString();
  }

  /**
   * Appends to {@code out} the text from {@code at} up to the citation {@code m} found, without the
   * citation when its context makes it a label (see {@link #removeNumberedLabels}), and returns
   * where the text after it resumes; {@code at} itself when the citation stays.
   */
  private static int removeNumberedLabel(String s, Matcher m, int at, StringBuilder out) {
    int start = m.start();
    int end = m.end();
    if (!isPromptNumber(m.group(1)) || AXIS_WORDS.contains(wordAt(s, skipBlanks(s, end)))) {
      return at;
    }
    var before = s.substring(Math.max(at, start - 40), start).toLowerCase(Locale.ROOT).strip();
    int after = skipBlanks(s, end);
    if (after < s.length() && ":,—–-".indexOf(s.charAt(after)) >= 0) {
      after = skipBlanks(s, after + 1);
    }
    if (opensClause(s, start, at)) {
      if (!LABEL_WORDS.contains(wordAt(s, after))) {
        return at;
      }
      out.append(s, at, start).append(Character.toUpperCase(s.charAt(after)));
      return after + 1;
    }
    if (endingWord(before, CITING_VERBS) != null) {
      out.append(s, at, start);
      return after;
    }
    var preposition = endingWord(before, CITING_PREPOSITIONS);
    if (preposition == null) {
      return at;
    }
    int cut = skipBlanksBack(s, skipBlanksBack(s, start, at) - preposition.length(), at);
    if (cut > at && s.charAt(cut - 1) == ',') {
      cut--;
    }
    out.append(s, at, cut);
    return end;
  }

  /** The one of {@code words} that {@code before} ends with as a whole word, else null. */
  private static String endingWord(String before, List<String> words) {
    for (var word : words) {
      if (before.endsWith(word)
          && (before.length() == word.length()
              || !Character.isLetter(before.charAt(before.length() - word.length() - 1)))) {
        return word;
      }
    }
    return null;
  }

  /** The lower-cased word starting at {@code i}, empty when none does. */
  private static String wordAt(String s, int i) {
    int end = i;
    while (end < s.length() && Character.isLetter(s.charAt(end))) {
      end++;
    }
    return s.substring(i, end).toLowerCase(Locale.ROOT);
  }

  /**
   * Whether {@code start} opens a line or a sentence: after ".", "!" or "?", but not after "e.g.",
   * "i.e." or "cf.". A clause after a colon, semicolon or dash stays lower-case.
   */
  private static boolean opensSentence(String s, int start, int floor) {
    int blank = skipBlanksBack(s, start, floor);
    if (opensLine(s, blank)) {
      return true;
    }
    if (blank == start || ".!?".indexOf(s.charAt(blank - 1)) < 0) {
      return false;
    }
    var before = s.substring(floor, blank).toLowerCase(Locale.ROOT);
    return !before.endsWith("e.g.") && !before.endsWith("i.e.") && !before.endsWith("cf.");
  }

  /** Whether {@code start} opens a line, or a clause after a sentence end, colon, dash or pipe. */
  private static boolean opensClause(String s, int start, int floor) {
    int blank = skipBlanksBack(s, start, floor);
    if (opensLine(s, blank)) {
      return true;
    }
    return blank < start && CLAUSE_OPENERS.indexOf(s.charAt(blank - 1)) >= 0;
  }

  /** Whether only blanks and at most one list or quote marker precede {@code i} on its line. */
  private static boolean opensLine(String s, int i) {
    var prefix = s.substring(s.lastIndexOf('\n', i - 1) + 1, i).strip();
    return prefix.isEmpty() || "-".equals(prefix) || "*".equals(prefix) || ">".equals(prefix);
  }

  private static int skipBlanks(String s, int i) {
    int j = i;
    while (j < s.length() && isBlank(s.charAt(j))) {
      j++;
    }
    return j;
  }

  private static int skipBlanksBack(String s, int i, int floor) {
    int j = i;
    while (j > floor && isBlank(s.charAt(j - 1))) {
      j--;
    }
    return j;
  }

  private static boolean isBlank(char c) {
    return c == ' ' || c == '\t';
  }

  private static String replaceExamplePaths(String text, Collection<String> realPaths) {
    if (!text.contains(EXAMPLE_PATH) || realPaths.contains(EXAMPLE_PATH)) {
      return text;
    }
    return EXAMPLE_LOCATOR
        .matcher(text)
        .replaceAll(m -> m.group(1) == null ? "<path>" : "<path>:<line>");
  }
}
