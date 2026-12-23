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

import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Collapses one observation published on several surfaces of the same summary comment down to its
 * most specific surface. A model routinely raises the same claim as an inline finding, again as a
 * "Description vs. Implementation" bullet, and again inside a Changed Files walkthrough row; a
 * reader infers severity from that repetition, so a low-value note ends up outranking the severest
 * finding in the same comment.
 *
 * <p>Precedence is inline finding &gt; description-gap bullet &gt; walkthrough row, so:
 *
 * <ul>
 *   <li>a description gap that restates a finding published inline and named in the Description vs.
 *       Implementation section, or an earlier gap's claim, is dropped;
 *   <li>a walkthrough row keeps its <em>first</em> clause always — a row summarising a file that
 *       also carries an inline finding is normal and useful — and drops only the clauses appended
 *       after it that restate an already-published claim.
 * </ul>
 *
 * <p>A fourth surface, the collapsed "Things to double-check" list, carries findings that never
 * opened an inline thread. It is cross-referenced rather than collapsed ({@link #restatedBy}): a
 * bullet there is a finding's only rendered surface, so annotating it says "this is the finding
 * above, not a second defect" without risking the deletion of a claim on a mistaken match.
 *
 * <p>Two <em>inline</em> findings stating one defect from different angles are deliberately left
 * alone. Nothing here may edit the finding list: it drives the risk counts, the review verdict, the
 * inline threads and the resolution backstop, and a finding removed from it is removed from all of
 * them. That duplicate is the reader's to judge.
 *
 * <p>Two texts state the same claim when they share a contiguous run of {@value #PHRASE_TOKENS}
 * content words, or when their content words overlap by {@value #OVERLAP_THRESHOLD} of the shorter
 * side. Polarity does not gate that test in general: it holds a pair back only when the two say the
 * same things with opposite polarity — one negates, and every content word of one side is present
 * in the other, containment in either direction — because such a pair scores as a perfect match
 * while asserting opposite things. Two texts that disagree on polarity but each name something the
 * other leaves out are still judged on their content. The overlap arm needs {@value
 * #MIN_OVERLAP_TOKENS} content words on the shorter side: below that the coefficient is noise, and
 * keeping both copies is the safe direction.
 */
final class SummarySurfaceDeduplicator {

  private SummarySurfaceDeduplicator() {}

  /** Fraction of the shorter side's content words that must be shared to call it a restatement. */
  static final double OVERLAP_THRESHOLD = 0.5;

  /** Content words the shorter side needs before the overlap coefficient means anything. */
  static final int MIN_OVERLAP_TOKENS = 5;

  /** Length of the contiguous content-word run that on its own proves a shared claim. */
  static final int PHRASE_TOKENS = 3;

  /**
   * Function words carrying no claim content. Dropping them keeps "the PR says X" from looking like
   * "the docs say Y", and keeps the phrase runs aligned across two paraphrases of one claim.
   */
  static final Set<String> STOPWORDS =
      Set.of(
          "all", "also", "an", "and", "any", "are", "as", "at", "be", "been", "but", "by", "can",
          "could", "did", "do", "does", "each", "for", "from", "has", "have", "if", "in", "into",
          "is", "it", "its", "just", "more", "of", "on", "only", "or", "other", "per", "should",
          "so", "still", "than", "that", "the", "their", "them", "then", "there", "these", "this",
          "to", "was", "were", "when", "which", "while", "with", "would");

  /**
   * Portuguese function words, the counterparts of {@link #STOPWORDS} for a finding written in
   * Portuguese (#1774): articles, prepositions, pronouns and the forms of "be", "have" and "do".
   * Spelled unaccented, as {@link #claim} matches them: an accented letter splits a word, so "não"
   * never reaches this list whole.
   */
  private static final Set<String> PORTUGUESE_FUNCTION_WORDS =
      Set.of(
          "ao", "aos", "ate", "apos", "com", "como", "contra", "da", "das", "de", "desde", "do",
          "dos", "em", "entre", "na", "nas", "no", "nos", "num", "numa", "os", "pela", "pelas",
          "pelo", "pelos", "para", "por", "sem", "sob", "sobre", "um", "uma", "uns", "umas", "que",
          "quem", "onde", "quando", "porque", "pois", "mas", "ou", "se", "nem", "nao", "nunca",
          "ainda", "mais", "muito", "isso", "isto", "aquilo", "ele", "ela", "eles", "elas", "este",
          "esta", "estes", "estas", "esse", "essa", "esses", "essas", "aquele", "aquela", "seu",
          "sua", "seus", "suas", "dele", "dela", "deles", "delas", "faz", "fazem", "ser", "seja",
          "sejam", "sao", "era", "eram", "foi", "foram", "estava", "estavam", "estao", "estar",
          "tem", "tinha", "tinham", "havia", "haviam", "ha", "ja", "sera", "fui", "fosse", "pode",
          "podem", "deve", "devem", "sou", "somos", "sido", "sendo", "tenho", "temos", "tendo",
          "teve", "tiveram", "fez", "fizeram", "estou", "estamos", "estando", "esteve", "houve",
          "aqueles", "aquelas", "ter", "tenha", "tenham", "haver", "haja", "hajam", "esteja",
          "estejam");

  /**
   * {@link #STOPWORDS} with {@link #PORTUGUESE_FUNCTION_WORDS} added: the function words a finding
   * written in Portuguese drops, so "com" and "para" stop being shared content in a pt-BR review.
   */
  static final Set<String> PORTUGUESE_STOPWORDS =
      Stream.concat(STOPWORDS.stream(), PORTUGUESE_FUNCTION_WORDS.stream())
          .collect(Collectors.toUnmodifiableSet());

  /**
   * Syntactic negators. A negator flips what a sentence asserts while contributing a single token,
   * so no similarity score can separate "the value is sanitized" from "the value is not sanitized"
   * — several of these read as function words and would otherwise be dropped, leaving the two
   * tokenized identically. They are kept out of the content words and tracked as polarity instead.
   */
  private static final Set<String> NEGATIONS =
      Set.of("cannot", "neither", "never", "no", "non", "none", "nor", "not", "nothing", "without");

  private static final String NEGATING_PREFIX = "un";

  /**
   * Endings of a word read as an "un" prefix on a participle or adjective: "unnotified",
   * "unreadable". "units", "unions" and "unless" start with "un" and are none of these.
   */
  private static final List<String> PREFIXED_ENDINGS = List.of("ed", "able", "ible");

  /** How many content words before an "un" word and its plain word name what they are said of. */
  private static final int SUBJECT_WORDS = 2;

  /**
   * A negation contracted onto its auxiliary, with the irregular stems of "can't", "won't",
   * "shan't" and "ain't" folded in. Content words are split on non-alphanumeric runs, which would
   * tear "isn't" into "isn" and "t" — neither a negator — leaving a negated sentence reading as
   * affirmative and its opposite deletable as a duplicate. Rewriting the contraction to a bare
   * "not" before the split restores the polarity, and swallowing the irregular stems keeps "wo" and
   * "ca" from becoming content words of their own.
   */
  private static final Pattern CONTRACTED_NEGATION =
      Pattern.compile("(?:ca|wo|sha|ai)?n['\u2019]t\\b");

  /**
   * One text reduced to what it asserts: its content words in order, and whether it negates. {@code
   * phraseOnly} marks a claim only the contiguous-run arm may match — the shape used for a
   * finding's description, which is long prose where the overlap coefficient would happily fire on
   * two different observations that merely discuss the same code (#639). The word set and phrase
   * set are derived once here and reused across every comparison the claim takes part in (#678).
   * {@code forms} are those content words exactly as written, lowercased and in the same order, so
   * {@code forms.get(i)} is the word {@code words.get(i)} stems. {@link #contradicts} reads them to
   * tell an "un" word from the plain word it negates (#1773). A stop word or a negator is no form,
   * so "units" is never read as "un" plus the stop word "its". {@code negatedAt} holds the indexes
   * of the words a negator comes directly before, stop words aside: "are not notified" negates
   * "notified", while "locked while not locking the lobby" leaves "locked" unnegated.
   */
  record Claim(
      List<String> words,
      boolean negated,
      boolean phraseOnly,
      Set<String> wordSet,
      Set<String> phrases,
      List<String> forms,
      Set<Integer> negatedAt) {

    Claim(
        List<String> words,
        boolean negated,
        boolean phraseOnly,
        List<String> forms,
        Set<Integer> negatedAt) {
      this(
          words,
          negated,
          phraseOnly,
          Set.copyOf(words),
          SummarySurfaceDeduplicator.phrases(words),
          forms,
          negatedAt);
    }

    /** A claim judged on both arms — a bullet, a walkthrough clause, or a finding title. */
    Claim(List<String> words, boolean negated, List<String> forms, Set<Integer> negatedAt) {
      this(words, negated, false, forms, negatedAt);
    }
  }

  /**
   * The description-gap bullets and per-path walkthrough notes left after collapsing, and the
   * findings the collapsed gaps restated, once each in the order of the gaps they took (#964), so
   * the Description vs. Implementation section can name them instead of saying they exist. Every
   * one of them is a finding the section names (#1205).
   */
  record Surfaces(
      List<String> descriptionGaps, Map<String, String> fileSummaries, List<Finding> gapFindings) {}

  /**
   * What one finding publishes, as claims to match other surfaces against: its title on both arms,
   * and its description on the contiguous-run arm only.
   *
   * <p>The title alone was too thin a target. A finding title is a terse label ("nextToken is
   * ignored after the first request") while the surface restating it quotes the PR description at
   * length, so the overlap coefficient — measured over the shorter side, the title — divided a
   * handful of shared words by the title's own length and fell short, leaving the duplicate
   * standing (#639). The wording the two genuinely share usually sits in the finding's description,
   * which states the same defect in the same terms the restatement uses.
   *
   * <p>Only the phrase arm reads it. A run of {@value #PHRASE_TOKENS} adjacent content words
   * surviving stop-word removal in both texts is specific evidence; letting a long description into
   * the overlap arm as well would collapse claims that are merely about the same function, and a
   * false collapse deletes a claim outright where a surviving duplicate only repeats one.
   */
  private static List<Claim> claimsOf(Finding finding) {
    return claimsOf(finding.title(), finding.description());
  }

  private static List<Claim> claimsOf(String title, String findingDescription) {
    // #885: the unverified note is shared verbatim by every finding a fail-open round kept, so it
    // is a phrase-arm match between any two of them; it says nothing about either defect.
    var description = claim(FindingVerificationService.withoutUnverifiedNote(findingDescription));
    return List.of(
        claim(title),
        new Claim(
            description.words(),
            description.negated(),
            true,
            description.wordSet(),
            description.phrases(),
            description.forms(),
            description.negatedAt()));
  }

  /**
   * The published finding {@code candidate} restates, if any — the finding-to-finding comparison
   * {@link #collapse} never makes, since it only ever weighs another surface against the findings.
   *
   * <p>Used to cross-reference a "Things to double-check" bullet that says what an inline finding
   * already says (#639). The bullet is annotated rather than dropped: unlike a gap bullet, it is a
   * finding's only rendered surface — the one place its {@code path:line} locator is printed, which
   * is what a maintainer needs to clear it from the PR conversation (#548) — so deleting it on a
   * mistaken match would take the claim away entirely.
   */
  static Optional<Finding> restatedBy(Finding candidate, List<Finding> published) {
    // The pairing is DefectIdentity's, the one replacement and the open-thread guard use (#972),
    // so the summary never calls two findings one issue while the counts hold both. A title-only
    // overlap of common words is not enough there (#964), and a bullet about one config key is
    // never "the same issue as" a finding about another (#961).
    return published.stream()
        .filter(finding -> DefectIdentity.sameDefect(finding, candidate))
        .findFirst();
  }

  /**
   * Whether {@code title} shares a contiguous run of {@value #PHRASE_TOKENS} content words with
   * {@code description}, the arm {@link #claimsOf} weighs a finding's description on. {@link
   * DefectIdentity} applies it only to findings a few lines apart (#951): a description names far
   * more than its own defect — the config keys a Dockerfile finding lists while explaining a token,
   * the table a scheduler finding mentions on its way to the poll loop — so matching a title
   * against it anywhere linked bullets to unrelated findings.
   */
  static boolean titleSharesPhraseWith(String title, String description) {
    var titleClaim = claim(title);
    var descriptionClaim = claimsOf(title, description).get(1);
    return !contradicts(titleClaim, descriptionClaim)
        && sharesPhrase(titleClaim.phrases(), descriptionClaim.phrases());
  }

  /**
   * Whether two titles state one claim on both arms of {@link #restates}: a shared run of {@value
   * #PHRASE_TOKENS} content words, or the {@value #OVERLAP_THRESHOLD} overlap. {@link
   * DefectIdentity} applies it only to findings a few lines apart, where the old "Same issue as"
   * note applied it (#639), and away from them asks {@link #titlesRestate} instead.
   */
  static boolean titlesStateOneClaim(String title, String otherTitle) {
    return restates(claim(title), List.of(claim(otherTitle)));
  }

  /**
   * Whether two titles restate one claim: a shared run of {@value #PHRASE_TOKENS} content words and
   * at least {@value #RESTATEMENT_OVERLAP} of the shorter title's content words. Stricter than the
   * overlap arm alone, whose 0.5 three common words reach on a six-word title ("job", "list",
   * "every") without the two naming one defect (#964). The arm has no line bound, so the bar is
   * three quarters: two titles that open alike and name different places ("Auth rejects valid
   * tokens on the login page", "… on the token refresh endpoint") share two thirds and stay apart.
   */
  static boolean titlesRestate(String title, String otherTitle) {
    var claim = claim(title);
    var other = claim(otherTitle);
    return !contradicts(claim, other)
        && sharesPhrase(claim.phrases(), other.phrases())
        && overlap(claim.wordSet(), other.wordSet()) >= RESTATEMENT_OVERLAP;
  }

  /**
   * Whether {@code text} states a claim one of {@code findings} states, on the arms {@link
   * #collapse} weighs a gap on, demoted findings included: a gap that credits its claim to the
   * review stands while some open finding says it, threaded or listed (#1127).
   */
  static boolean restatesAny(String text, List<Claim> findingClaims) {
    return restates(claim(text), findingClaims);
  }

  /** The claims of every one of {@code findings}, built once for {@link #restatesAny}. */
  static List<Claim> claimsOf(List<Finding> findings) {
    return findings.stream().flatMap(finding -> claimsOf(finding).stream()).toList();
  }

  /** Fraction of the shorter title's content words two restating titles share. */
  static final double RESTATEMENT_OVERLAP = 0.75;

  /**
   * The words the gap template names its source and its evidence in: "the description says",
   * "linked issue #N", "no changed file declares any", "no changed file or finding shows", "is not
   * shown by any changed file". Taken from the gap shapes the summary prompt teaches and from the
   * runs of {@value #PHRASE_TOKENS} content words two gaps of one round 19 review shared, every one
   * of them template wording (#1205). Stemmed as {@link #claim} stems a content word.
   */
  private static final Set<String> FRAME_WORDS =
      Stream.of(
              "anything",
              "change",
              "changed",
              "declares",
              "description",
              "file",
              "finding",
              "issue",
              "linked",
              "says",
              "shown",
              "shows",
              "states")
          .map(SummarySurfaceDeduplicator::stem)
          .collect(Collectors.toUnmodifiableSet());

  /** Adjacent frame words that make template wording; one alone may be the claim's own. */
  static final int MIN_FRAME_RUN = 2;

  /**
   * {@link #collapse(List, Map, List, Predicate)} with every finding named in the Description vs.
   * Implementation section, as when no claim text is known to judge them by.
   */
  static Surfaces collapse(
      List<String> descriptionGaps, Map<String, String> fileSummaries, List<Finding> findings) {
    return collapse(descriptionGaps, fileSummaries, findings, finding -> true);
  }

  /**
   * Collapses {@code descriptionGaps} and {@code fileSummaries} against the findings already
   * published as their own items, and against each other in precedence order.
   *
   * <p>Only findings that {@linkplain Finding#postsInline post inline} outrank a gap bullet. A
   * finding the verifier demoted is published as a hedged bullet inside the collapsed "Things to
   * double-check" block and opens no review thread, so it is a <em>weaker</em> surface than the gap
   * — hedged, folded away by default, never on the diff — and collapsing onto it leaves the ⚠️
   * heading asserting a mismatch that nothing below states outright (#718). The gap was stated
   * without hedging, so when every finding it matches was demoted it stays a bullet and reaches the
   * reader that way. Demoted findings still outrank a walkthrough clause, which carries neither the
   * claim's own wording nor the {@code path:line} the double-check bullet prints, so they keep
   * trimming those.
   *
   * <p>The first inline finding a gap restates takes it only when {@code named} holds for that
   * finding: the Description vs. Implementation section names it in the gap's place. Collapsing
   * onto one the section does not name left the claim out of the section altogether; on round 19
   * that took six real gaps with it, four of them a linked issue's unmet criterion (#1205). A later
   * finding the section names does not take the gap either. React #300's weekly booking criterion
   * restated the unnamed SLOT_HOLD_TIMEOUT finding first and, through that key alone, a named
   * finding about the config table next; falling through to the second would have named an
   * unrelated finding and still lost the criterion.
   */
  static Surfaces collapse(
      List<String> descriptionGaps,
      Map<String, String> fileSummaries,
      List<Finding> findings,
      Predicate<Finding> named) {
    // What a gap may collapse onto, and the finding each of those claims states.
    var claims = new ArrayList<Claim>(2 * findings.size());
    var owners = new ArrayList<Finding>(2 * findings.size());
    // What a walkthrough clause may restate: every finding, and every gap kept.
    var published = new ArrayList<Claim>(2 * findings.size() + descriptionGaps.size());
    for (Finding finding : findings) {
      var own = claimsOf(finding);
      published.addAll(own);
      if (finding.postsInline()) {
        claims.addAll(own);
        own.forEach(c -> owners.add(finding));
      }
    }
    var keptGaps = new ArrayList<String>(descriptionGaps.size());
    var keptClaims = new ArrayList<Claim>(descriptionGaps.size());
    var gapFindings = new LinkedHashSet<Finding>();
    for (String gap : descriptionGaps) {
      var candidate = claim(gap);
      var at = restatedAt(candidate, claims);
      var withoutFrame = gapClaim(candidate);
      if (at >= 0 && named.test(owners.get(at))) {
        gapFindings.add(owners.get(at));
      } else if (!restates(withoutFrame, keptClaims)) {
        keptGaps.add(gap);
        keptClaims.add(withoutFrame);
        published.add(candidate);
      }
    }
    var trimmed = HashMap.<String, String>newHashMap(fileSummaries.size());
    for (var entry : fileSummaries.entrySet()) {
      trimmed.put(entry.getKey(), trimRestatedClauses(entry.getValue(), published));
    }
    return new Surfaces(keptGaps, trimmed, List.copyOf(gapFindings));
  }

  /**
   * A gap's claim as weighed against another gap: with the gap template's wording taken out. Gap
   * bullets share a template — "the description says …", "linked issue #N: …", "no changed file
   * declares any …" — so two gaps about different claims share a run of {@value #PHRASE_TOKENS}
   * content words through the template alone. On round 19 that run removed three real gaps: the
   * #290 413 limit for the payment retry, the description's audit log for the #288
   * conflict-of-interest check, and the browser cache for the #284 snooze range (#1205).
   *
   * <p>A run of {@value #MIN_FRAME_RUN} or more {@link #FRAME_WORDS} is template wording and splits
   * the claim there: its words leave the word set, and no phrase spans the hole it leaves, so
   * taking it out can only part two gaps, never join them. A frame word on its own stays, since it
   * is often the claim's own ("the JSON audit file"). The polarity is the whole gap's.
   */
  private static Claim gapClaim(Claim gap) {
    var all = gap.words();
    var words = new ArrayList<String>(all.size());
    var forms = new ArrayList<String>(all.size());
    var negatedAt = new HashSet<Integer>();
    var phrases = new HashSet<String>();
    var segment = new ArrayList<String>();
    var i = 0;
    while (i < all.size()) {
      var end = i;
      while (end < all.size() && FRAME_WORDS.contains(all.get(end))) {
        end++;
      }
      if (end - i >= MIN_FRAME_RUN) {
        phrases.addAll(phrases(segment));
        segment.clear();
        i = end;
      } else {
        segment.add(all.get(i));
        if (gap.negatedAt().contains(i)) {
          negatedAt.add(words.size());
        }
        words.add(all.get(i));
        forms.add(gap.forms().get(i));
        i++;
      }
    }
    phrases.addAll(phrases(segment));
    return new Claim(words, gap.negated(), false, Set.copyOf(words), phrases, forms, negatedAt);
  }

  /**
   * The walkthrough note with every restating clause after the first removed. The first clause is
   * the row's file summary and is never touched, so a row always keeps a real description of the
   * file even when everything appended to it was already published elsewhere.
   */
  static String trimRestatedClauses(String summary, List<Claim> claims) {
    int firstBreak = summary.indexOf(';');
    if (firstBreak < 0) {
      return summary;
    }
    var kept = new StringBuilder(summary.substring(0, firstBreak).strip());
    var dropped = false;
    for (String clause : clauses(summary.substring(firstBreak + 1))) {
      if (restates(claim(clause), claims)) {
        dropped = true;
      } else {
        kept.append("; ").append(clause);
      }
    }
    return dropped ? kept.toString() : summary;
  }

  private static List<String> clauses(String tail) {
    return Arrays.stream(tail.split(";")).map(String::strip).filter(c -> !c.isEmpty()).toList();
  }

  /**
   * True when {@code candidate} states a claim one of {@code claims} already states. Each side's
   * phrase and word sets were derived once at construction and are reused across every pair.
   */
  private static boolean restates(Claim candidate, List<Claim> claims) {
    return restatedAt(candidate, claims) >= 0;
  }

  /** The position of the first of {@code claims} that {@code candidate} restates, or -1. */
  private static int restatedAt(Claim candidate, List<Claim> claims) {
    for (var i = 0; i < claims.size(); i++) {
      var claim = claims.get(i);
      if (contradicts(candidate, claim)) {
        continue;
      }
      if (sharesPhrase(candidate.phrases(), claim.phrases())
          || (!claim.phraseOnly() && overlaps(candidate.wordSet(), claim.wordSet()))) {
        return i;
      }
    }
    return -1;
  }

  /**
   * True when the two make the same statement with opposite polarity: one negates and the other
   * does not, and every content word of one side is present in the other. Containment in either
   * direction counts, so a short negated claim lying wholly inside a longer affirmative one — "user
   * input is not sanitized" against "user input is sanitized before it reaches the SQL query" — is
   * caught as well; requiring the two word sets to match exactly would let that pair through and
   * delete the shorter copy. Such a pair scores as a perfect match on every similarity arm — the
   * negator is not a content word, so it cannot move the score — while asserting the opposite of
   * each other, which is a contradiction to surface, never a duplicate to delete. Polarity is only
   * decisive here: two texts that each name something the other leaves out are still judged on
   * their content, so "the PR claims X, but the code cannot X" continues to collapse onto the
   * finding that reports X missing.
   */
  private static boolean contradicts(Claim candidate, Claim claim) {
    if (candidate.negated() == claim.negated()) {
      return false;
    }
    var oneIsTheOther =
        candidate.wordSet().containsAll(claim.wordSet())
            || claim.wordSet().containsAll(candidate.wordSet());
    return oneIsTheOther
        && !(candidate.negated()
            ? statesTheNegationWithAPrefix(claim, candidate)
            : statesTheNegationWithAPrefix(candidate, claim));
  }

  /**
   * True when {@code plain} says with an "un" word what {@code negated} says with "not" and the
   * plain word: "other speakers stay unnotified" against "other speakers are not notified" (#1773).
   * Which word a "not" negates cannot be read from the words, so the pair counts as one claim only
   * where the plain side never uses the plain word itself and the negated side never uses the "un"
   * word. "Staff accounts are locked and guest accounts are unlocked" holds "locked" beside
   * "unlocked", and "the job locks staff accounts, leaving guest accounts unlocked" holds "locks",
   * so "staff accounts are not locked" is one of their clauses turned around, not a second wording.
   * The plain side's other inflections count by stem unless both sides write them, since a verb
   * both gaps share ("notifies" in each) is context, not a claim about the plain word. The negated
   * side's "un" word counts by stem, so "does not unlock" holds "unlocked".
   *
   * <p>The negated side must write the plain word itself, not only another inflection of it, so
   * "stay unnotified" against "never notifies" finds no base, and so does "units" against "its unit
   * is not". The "un" word must also read as a participle or adjective, so "unions" against "ions
   * are not" finds none either. The "un" word and the plain word must also follow the same words
   * ({@link #sameSubject}): "guest accounts are unlocked" is no restatement of "staff accounts are
   * not locked". A pair this does not clear stays a contradiction, which keeps both copies, the
   * safe direction.
   */
  private static boolean statesTheNegationWithAPrefix(Claim plain, Claim negated) {
    var negatedForms = Set.copyOf(negated.forms());
    var prefixed =
        plain.forms().stream()
            .filter(
                form ->
                    form.startsWith(NEGATING_PREFIX)
                        && PREFIXED_ENDINGS.stream().anyMatch(form::endsWith)
                        && negatedForms.contains(withoutPrefix(form)))
            .toList();
    return !prefixed.isEmpty()
        && prefixed.stream()
            .allMatch(
                form ->
                    !writesThePlainWord(plain, negatedForms, form)
                        && !negated.wordSet().contains(stem(form))
                        && sameSubject(plain, negated, form));
  }

  /**
   * True when the "un" word and the plain word it stands for follow the same {@value
   * #SUBJECT_WORDS} content words on both sides, at every place each is written as it is, so a verb
   * both sides share ("notifies") is not one of the places. "Other speakers of an accepted track
   * unnotified" and "other speakers of an accepted track are not notified" say it of one subject;
   * "guest accounts are unlocked" and "staff accounts are not locked" say it of two, and the pair
   * is no restatement even though every other word lines up. The negated side's "not" must also sit
   * directly on the plain word wherever it is written, so "the gate stays locked while the lobby
   * locks without a key" never reads as "the gate stays not locked".
   */
  private static boolean sameSubject(Claim plain, Claim negated, String prefixedForm) {
    var base = withoutPrefix(prefixedForm);
    var before = precedingWords(plain, prefixedForm);
    return before.equals(precedingWords(negated, base))
        && IntStream.range(0, negated.forms().size())
            .filter(at -> negated.forms().get(at).equals(base))
            .allMatch(negated.negatedAt()::contains);
  }

  private static Set<List<String>> precedingWords(Claim claim, String writtenWord) {
    return IntStream.range(0, claim.forms().size())
        .filter(at -> claim.forms().get(at).equals(writtenWord))
        .mapToObj(at -> claim.words().subList(Math.max(0, at - SUBJECT_WORDS), at))
        .collect(Collectors.toUnmodifiableSet());
  }

  private static boolean writesThePlainWord(
      Claim plain, Set<String> negatedForms, String prefixedForm) {
    var base = withoutPrefix(prefixedForm);
    return plain.forms().stream()
        .anyMatch(
            form ->
                stem(form).equals(stem(base))
                    && (form.equals(base) || !negatedForms.contains(form)));
  }

  private static String withoutPrefix(String prefixedForm) {
    return prefixedForm.substring(NEGATING_PREFIX.length());
  }

  /** True when the claim contains one of the candidate's {@value #PHRASE_TOKENS}-word runs. */
  private static boolean sharesPhrase(Set<String> candidatePhrases, Set<String> claimPhrases) {
    return claimPhrases.stream().anyMatch(candidatePhrases::contains);
  }

  private static Set<String> phrases(List<String> tokens) {
    var phrases = new HashSet<String>();
    for (int i = 0; i + PHRASE_TOKENS <= tokens.size(); i++) {
      phrases.add(String.join(" ", tokens.subList(i, i + PHRASE_TOKENS)));
    }
    return phrases;
  }

  /** Overlap coefficient — shared content words over the shorter side — against the threshold. */
  private static boolean overlaps(Set<String> candidateWords, Set<String> claimWords) {
    return Math.min(candidateWords.size(), claimWords.size()) >= MIN_OVERLAP_TOKENS
        && overlap(candidateWords, claimWords) >= OVERLAP_THRESHOLD;
  }

  /**
   * Shared content words over the shorter side's count. Both callers have checked the shorter side
   * holds words first (a shared phrase, or {@value #MIN_OVERLAP_TOKENS} words).
   */
  private static double overlap(Set<String> words, Set<String> otherWords) {
    int shorter = Math.min(words.size(), otherWords.size());
    long shared = otherWords.stream().filter(words::contains).count();
    return (double) shared / shorter;
  }

  /**
   * What {@code text} asserts. The content words are its lowercased alphanumeric runs minus stop
   * words, negators, numbers and single characters (line numbers and list markers match
   * everything), each reduced to a crude stem so "hardcodes" and "hardcoded" are one word; the
   * negators it dropped set the polarity instead of vanishing.
   */
  static Claim claim(String text) {
    return claim(text, STOPWORDS);
  }

  /** {@link #claim(String)} with {@code stopwords} as the function words its content words drop. */
  static Claim claim(String text, Set<String> stopwords) {
    if (text == null) {
      return new Claim(List.of(), false, List.of(), Set.of());
    }
    var words = new ArrayList<String>();
    var forms = new ArrayList<String>();
    var negatedAt = new HashSet<Integer>();
    var negated = false;
    var negatorBefore = false;
    var expanded = CONTRACTED_NEGATION.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" not ");
    for (String word : expanded.split("[^a-z0-9]+")) {
      if (NEGATIONS.contains(word)) {
        negated = true;
        negatorBefore = true;
      } else if (word.length() > 1
          && !stopwords.contains(word)
          && !Character.isDigit(word.charAt(0))) {
        if (negatorBefore) {
          negatedAt.add(words.size());
        }
        negatorBefore = false;
        words.add(stem(word));
        forms.add(word);
      } else if (!stopwords.contains(word)) {
        negatorBefore = false;
      }
    }
    return new Claim(words, negated, forms, negatedAt);
  }

  /**
   * Strips trailing {@code s}, {@code e} and {@code d} until a three-character floor stops the
   * erosion, so a word of three characters or fewer is never touched. Deliberately cruder than a
   * real stemmer: it collides the {@code -s}, {@code -es} and {@code -ed} forms of one word along
   * with the silent {@code -e} they leave behind — "failure"/"failures", "hardcoded"/"hardcodes",
   * "return"/"returned"/"returns".
   *
   * <p>Inflections that rewrite the stem itself are not caught. The y→i of "verify"/"verifies"
   * strips to "verify" and "verifi", which read as two unrelated words, and the same goes for
   * "modifies", "identifies" and "applies". That costs a collapse those texts might otherwise have
   * earned, which is the direction this class prefers: a surviving duplicate is the behaviour being
   * improved on, while a wider stem would merge more words and risk deleting a claim.
   */
  private static String stem(String word) {
    int end = word.length();
    while (end > 3 && "sed".indexOf(word.charAt(end - 1)) >= 0) {
      end--;
    }
    return word.substring(0, end);
  }
}
