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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans.Span;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Holds what a finding or a Description vs. Implementation bullet says about the linked issue to
 * the issue the review actually read (#1073). Three deterministic rules, applied only when the
 * linked-issue context was resolved for the review; with no linked issue nothing changes:
 *
 * <ul>
 *   <li><b>The issue is named.</b> With exactly one issue linked, "the linked issue" in a finding
 *       or a bullet reads "the linked issue #N". With two or more the phrase is ambiguous and
 *       stays.
 *   <li><b>A cited criterion must be in the issue.</b> A passage quoted as the linked issue's, or
 *       an acceptance criterion named by its subject ("the acceptance criterion for declined
 *       handling"), is checked against the issue text, case-, whitespace- and punctuation-blind as
 *       {@link DescriptionGapScreen} checks the PR description (#946). An explicit issue number
 *       scopes the check to that issue's body, or the named bodies for a plural attribution
 *       (#1109). An unnamed attribution reads the full linked-issue section. A citation that
 *       matches nothing is taken out of the text: its clause when the sentence makes another claim,
 *       else the sentence. A finding whose title or description is then empty is dropped, since the
 *       criterion was its only claim; so is a bullet. A {@code Linked issue #N: <criterion>} bullet
 *       is shortened by design, so its criterion is matched on content words instead.
 *   <li><b>A finding reporting an unmet criterion is a threaded finding.</b> One that cites a
 *       criterion the issue holds, other than to say the code matches it, is raised to at least
 *       medium risk and medium confidence, so it is not only a "Things to double-check" item. One
 *       finding is the exception: a carried finding no review call read, listed as not confirmed,
 *       has its risk raised here and keeps its low confidence ({@code
 *       SupersededFindingsCarryover.NotGot.unconfirmedKeptLow}), since its own words do not confirm
 *       it. The verifier is not given the issue, so a criterion it could not see is established
 *       evidence here, as a failing CI check is for {@code floorEstablishedConfidence} (#926).
 * </ul>
 *
 * <p>The patterns are one per shape, each well under the regex complexity bound. With {@code
 * review.language: pt-BR} the finding's prose is Portuguese (#1653), so the Portuguese cues ("a
 * issue vinculada", "o critério de aceitação") are searched for too, and a citation that is
 * Portuguese, by its cue or its sentence ({@link ProseLanguage}), is cut and read with the
 * Portuguese joiners, clause ends, affirmations and violations, and its words compared with their
 * accents folded. An English citation keeps the English rules, since a carried finding may be
 * English, except that "as" joins nothing in a pt-BR review, where it is also the article (#1677).
 * A criterion whose language differs from the issue's is not judged: a faithful translation cannot
 * be told from an invented criterion. Its language is its own words', else its sentence's, else its
 * cue's ("Acceptance criterion 'x' unmet." is English, #1676), else Portuguese; an issue's is
 * {@link ProseLanguage#ofIssue}, the language whose markers it holds more of, however few. A
 * citation is judged only when no issue it is attributed to is in another language, read as a set,
 * so the issues' numbering cannot change the result (#1678). With the default English setting none
 * of this applies. The Portuguese patterns read letters and word boundaries as Unicode does.
 */
final class LinkedIssueCitations {

  private LinkedIssueCitations() {}

  /** Content words a named criterion needs before it is judged. */
  static final int MIN_NAMED_WORDS = 2;

  /** Characters between a cue and the quote it introduces, at most. */
  static final int MAX_CUE_TO_QUOTE = 60;

  /** "The linked issue", singular, not already followed by an issue number. */
  private static final Pattern THE_LINKED_ISSUE =
      Pattern.compile("(?i)\\blinked\\s++issue\\b(?!\\s*+\\(?#\\d)");

  /**
   * The participles Portuguese links an issue with: "vinculada", "linkada", "relacionada",
   * "associada", "referenciada" or "ligada", and only when no complement follows. "a issue
   * vinculada ao cache" is an issue about the cache, not the linked one. "em", "no" and "na"
   * introduce one too ("ligada no cache"), as do the article contractions "num", "numa", "dum" and
   * "duma" ("ligada num bug"), the colloquial "para" contractions "pra" and "pro" ("ligada pro
   * parser"), and a demonstrative fused with them ("ligada naquele bug", "àquele", "nesse",
   * "neste") or "de" and "da" ("associada da fila"). Plain "para" stays the linked issue: "ligada
   * para" is also the verb. "de novo", "de que" and "de forma" name nothing else, so they stay the
   * linked issue too. A word such as "novamente" is not a complement: matching these by prefix
   * would take it for one.
   */
  private static final String PT_COMPLEMENT =
      "aos?+|às?+|com|em|num|numa|nuns|numas|pra|pro|pras|pros|nas?+|nos?+|a"
          + "|àquel[ea]s?+|àquilo"
          + "|naquel[ea]s?+|naquilo"
          + "|nest[ea]s?+|nisto"
          + "|ness[ea]s?+|nisso"
          + "|daquel[ea]s?+|daquilo"
          + "|dest[ea]s?+|disto"
          + "|dess[ea]s?+|disso"
          + "|d[oa]s?+|dum|duma|duns|dumas"
          + "|de(?!\\s++(?:novo|que|forma|perto|fato)\\b)";

  private static final String PT_LINKED_SINGULAR =
      "(?:(?:vincul|link)|(?:relacion|associ|referenci|lig))ad[ao]\\b"
          + "(?!\\s++(?:"
          + PT_COMPLEMENT
          + ")\\b)";

  /** {@link #PT_LINKED_SINGULAR}, singular or plural. */
  private static final String PT_LINKED = PT_LINKED_SINGULAR.replace("[ao]\\b", "[ao]s?+\\b");

  /**
   * A Portuguese pattern. Canonical equivalence is on, so a decomposed accent is the letter the
   * pattern names: "e" plus a combining acute is "é".
   */
  private static Pattern portuguese(String regex) {
    return Pattern.compile(regex, Pattern.CANON_EQ);
  }

  /** "A issue vinculada", singular, not already followed by an issue number. */
  private static final Pattern PT_THE_LINKED_ISSUE =
      portuguese("(?iU)\\bissue\\s++" + PT_LINKED_SINGULAR + "(?!\\s*+\\(?#\\d)");

  /**
   * The linked issue or issues named as a source: what a quote after it is attributed to. The
   * plural is a citation too ("the linked issues state '…'"); it is only never renamed.
   */
  private static final Pattern LINKED_ISSUE = Pattern.compile("(?i)\\blinked\\s++issues?+\\b");

  /** "A issue vinculada", "as issues relacionadas". */
  private static final Pattern PT_LINKED_ISSUE = portuguese("(?iU)\\bissues?+\\s++" + PT_LINKED);

  /** An acceptance criterion or an issue's criterion named: "acceptance criterion", … */
  private static final Pattern ACCEPTANCE_CRITERION =
      Pattern.compile("(?i)\\bacceptance\\s++criteri(?:on|a)\\b");

  /** …"issue criterion", "issue's criteria". */
  private static final Pattern ISSUE_CRITERION =
      Pattern.compile("(?i)\\bissue(?:['’]s)?\\s++criteri(?:on|a)\\b");

  /** "Critério de aceitação", "critérios de aceite". */
  private static final Pattern PT_ACCEPTANCE_CRITERION =
      portuguese("(?iU)\\bcrit[eé]rios?+\\s++de\\s++aceit(?:a[cç][aã]o|e)\\b");

  /** "Critério da issue", "critérios das issues". */
  private static final Pattern PT_ISSUE_CRITERION =
      portuguese("(?iU)\\bcrit[eé]rios?+\\s++d[ao]s?+\\s++issues?+\\b");

  /** An issue named by number: "issue #227", "issues #228 and #231" (the first number). */
  private static final Pattern ISSUE_NUMBER = Pattern.compile("(?i)\\bissues?+\\s*+(#\\d++)\\b");

  /**
   * {@link #ISSUE_NUMBER}, or the number after a Portuguese participle: "a issue vinculada #231",
   * "as issues relacionadas #228 e #231". What a pt-BR review's citation is attributed to.
   */
  private static final Pattern PT_ISSUE_NUMBER =
      Pattern.compile("(?i)\\bissues?+\\s*+(?:" + PT_LINKED + "\\s*+)?(#\\d++)\\b");

  /** The cues that name a criterion by its noun, after which unquoted words name its subject. */
  private static final List<Pattern> CRITERION_NOUNS =
      List.of(ACCEPTANCE_CRITERION, ISSUE_CRITERION, PT_ACCEPTANCE_CRITERION, PT_ISSUE_CRITERION);

  /** Every cue but an issue number, which only counts for a linked issue. */
  private static final List<Pattern> CUES =
      List.of(LINKED_ISSUE, ACCEPTANCE_CRITERION, ISSUE_CRITERION);

  /** The cues worded in Portuguese, searched for only in a pt-BR review. */
  private static final List<Pattern> PT_CUES =
      List.of(PT_LINKED_ISSUE, PT_ACCEPTANCE_CRITERION, PT_ISSUE_CRITERION);

  /** An eligible single-quote opener, including a quote closed only by a truncated region end. */
  private static final Pattern SINGLE_QUOTE_OPEN = Pattern.compile("(?<![\\p{L}\\p{N}])'");

  private static final Pattern SINGLE_QUOTE_CLOSE = Pattern.compile("'(?![\\p{L}\\p{N}])");
  private static final Pattern DOUBLE_QUOTE = Pattern.compile("\"");

  private static final Pattern LINE_BREAK = Pattern.compile("\n");

  /** What ends a sentence: a full stop, semicolon or mark before a blank or the end, or a break. */
  private static final Pattern SENTENCE_END = Pattern.compile("[.;!?](?=\\s|$)|\n");

  /**
   * What ends the clause naming a criterion's subject. A parenthesis or a colon does not: "the
   * criterion for duplicates (same meter serial and timestamp)" and "the criterion for the future
   * reason: readings …" go on naming it.
   */
  private static final Pattern CLAUSE_END =
      Pattern.compile("(?i)[,;!?\u2014\u2013]|\\.(?=\\s|$)|\\b(?:but|while|whereas|so)\\b|\n");

  /** The Portuguese conjunctions that end such a clause: "mas", "enquanto", "portanto". */
  private static final Pattern PT_CLAUSE_END =
      portuguese("(?iU)\\b(?:mas|por[eé]m|contudo|entretanto|enquanto|portanto|ent[aã]o)\\b");

  /**
   * A comma, conjunction or subordinator that joins a citation to an earlier claim in its sentence:
   * "…twice per period because the linked issue's '…' was never implemented".
   */
  private static final Pattern JOINER =
      Pattern.compile(
          "(?i),\\s|\\s(?:and|or|because|since|as|although|though|while|whereas|despite)\\s");

  /**
   * {@link #JOINER} in a pt-BR review, without "as": there it is also the Portuguese article ("O
   * handler descarta as exceções"), and a cut from it would leave the verb without its object. So
   * it joins no citation in a pt-BR review, whatever the citation's language, as reading the
   * sentence's language cannot tell the two apart: "O job processa as cobranças e the linked
   * issue's '…' criterion is unmet" reads as English by its markers (#1677).
   */
  private static final Pattern PT_REVIEW_JOINER =
      Pattern.compile(
          "(?i),\\s|\\s(?:and|or|because|since|although|though|while|whereas|despite)\\s");

  /**
   * The Portuguese joiners: "e", "ou", "porque", "pois", "já que", "embora", "apesar", with the
   * comma before one, so ", embora …" goes with the clause and leaves no comma behind.
   */
  private static final Pattern PT_JOINER =
      portuguese(
          "(?iU),?+\\s(?:e|ou|porque|pois|j[aá]\\s++que|visto\\s++que|como|embora|enquanto|apesar)"
              + "\\s");

  /** What separates clauses before a cue, for {@link #AFFIRMS}. */
  private static final Pattern CLAUSE_BREAK = Pattern.compile("[,;:\u2014\u2013]");

  /**
   * A clause around a cue saying the change agrees with the criterion, one pattern per shape: the
   * verbs in any form ("matches", "satisfying", "met"), then the phrases ("consistent with").
   */
  private static final List<Pattern> AFFIRMS =
      List.of(
          Pattern.compile("(?i)\\b(?:match|implement)(?:e?s|ed|ing)?\\b"),
          Pattern.compile("(?i)\\b(?:satisf(?:y|ies|ied|ying)|meets?|meeting|met)\\b"),
          Pattern.compile("(?i)\\b(?:consistent|agrees?|agreeing|in\\s++line)\\s++with\\b"));

  /** {@link #AFFIRMS} in Portuguese: "atende", "implementa", "de acordo com". */
  private static final List<Pattern> PT_AFFIRMS =
      List.of(
          Pattern.compile(
              "(?iU)\\b(?:atende|atendem|atendeu|atendid[ao]s?+|atendendo"
                  + "|cumpre|cumprem|cumpriu|cumprid[ao]s?+|cumprindo)\\b"),
          Pattern.compile(
              "(?iU)\\b(?:implementa|implementam|implementou|implementad[ao]s?+|implementando"
                  + "|satisfaz|satisfazem|satisfez|satisfeit[ao]s?+"
                  + "|corresponde|correspondem|correspondeu)\\b"),
          Pattern.compile(
              "(?iU)\\b(?:conforme|de\\s++acordo\\s++com|em\\s++linha\\s++com"
                  + "|(?:alinhad|coerent|consistent)[aoe]s?+\\s++com)\\b"));

  /**
   * Words of a named criterion that say it is a criterion, not what it is about, as {@link
   * SummarySurfaceDeduplicator#claim} stems them ("requires" and "require" both read "requir").
   */
  private static final Set<String> CITATION_WORDS =
      Set.of(
          "acceptanc",
          "criterion",
          "criteria",
          "link",
          "issu",
          "requir",
          "requirement",
          "say",
          "sai",
          "stat",
          "ask",
          "expect");

  /** A clause opening as a relative one about the code: "which the linked issue's '…' requires". */
  private static final Pattern RELATIVE = Pattern.compile("(?i)^\\s*+(?:which|as)\\b");

  /** …"o que a issue vinculada '…' exige", "como a issue vinculada exige". */
  private static final Pattern PT_RELATIVE =
      Pattern.compile("(?iU)^\\s*+(?:o\\s++que|que|como)\\b");

  /** What says the code goes against a criterion: violating, contradicting, breaking it… */
  private static final List<Pattern> VIOLATIONS =
      List.of(
          Pattern.compile("(?i)\\b(?:violat|contradict|break|invert|ignor|omit|fail)\\w*"),
          Pattern.compile("(?i)\\b(?:not|never|missing|opposite|instead|without|lacks?)\\b"),
          Pattern.compile("(?i)\\b(?:nothing|nowhere|unimplemented|unmet|undone)\\b"),
          Pattern.compile("(?i)n['’]t\\b"));

  /** {@link #VIOLATIONS} in Portuguese: "viola", "não", "falta", "em vez de". */
  private static final List<Pattern> PT_VIOLATIONS =
      List.of(
          Pattern.compile(
              "(?iU)\\b(?:viol|contradi|quebr|ignor|omit|omiss|falh|descumpr|desrespeit)\\w*+"),
          portuguese("(?iU)\\b(?:n[aã]o|nunca|jamais|sem|nada|nenhuma?+)\\b"),
          Pattern.compile("(?iU)\\b(?:faltam?+|faltando|ausentes?+|opost[ao])\\b"),
          portuguese("(?iU)\\b(?:em\\s++vez|ao\\s++inv[eé]s)\\b"));

  /**
   * Portuguese words of a named criterion that carry no subject, as {@link
   * SummarySurfaceDeduplicator#claim} leaves them once their accents are folded: articles,
   * prepositions and the words that say it is a criterion ("de", "critério", "exige").
   */
  private static final Set<String> PT_CITATION_WORDS =
      Set.of(
          "de",
          "da",
          "do",
          "das",
          "para",
          "por",
          "com",
          "em",
          "na",
          "nas",
          "nos",
          "um",
          "uma",
          "uns",
          "umas",
          "ao",
          "aos",
          "que",
          "ou",
          "nao",
          "foi",
          "ser",
          "sao",
          "esta",
          "criterio",
          "aceitacao",
          "aceit",
          "vinculada",
          "vinculado",
          "requisito",
          "exig",
          "exigem",
          "requer",
          "diz",
          "dizem",
          "ped",
          "pedem",
          "espera",
          "esperam");

  /** The combining marks an accented letter decomposes into. */
  private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}++");

  /**
   * One citation found in a text: where it runs, what the issue makes of it, and whether it is read
   * with the Portuguese rules (a pt-BR review's citation that is Portuguese by its cue or its
   * sentence).
   */
  record Citation(int start, int end, Verdict verdict, boolean portuguese) {}

  /** Whether a citation holds against the issue, or could not be judged. */
  enum Verdict {
    MATCHED,
    UNMATCHED,
    UNJUDGED
  }

  /**
   * An issue's text as a citation is held to: normalized for quotes, its content words, the same
   * with accents folded, and the language each issue it reads is judged in ({@link
   * ProseLanguage#ofIssue}). The last two are read only in a pt-BR review; an English review's
   * sources carry no language. {@code whole} marks the whole section an unnamed citation reads.
   */
  private record Source(
      String normalized,
      Set<String> words,
      Set<String> foldedWords,
      Set<ProseLanguage> languages,
      boolean whole) {
    static Source of(String text, boolean portuguese, Set<ProseLanguage> languages, boolean whole) {
      var words = SummarySurfaceDeduplicator.claim(text).wordSet();
      return portuguese
          ? new Source(
              DescriptionGapScreen.normalize(text),
              words,
              LinkedIssueCitations.foldedWords(text),
              languages,
              whole)
          : new Source(DescriptionGapScreen.normalize(text), words, words, Set.of(), whole);
    }

    /** The content words a citation is compared with, folded for a Portuguese one. */
    Set<String> wordsFor(boolean portugueseCitation) {
      return portugueseCitation ? foldedWords : words;
    }

    /**
     * Whether a criterion in the {@code cited} language is judged against this source: no issue it
     * reads is judged in another language (#1678; an issue judged {@link ProseLanguage#UNKNOWN}
     * judges either). A set, so which issue is numbered first cannot matter. Always, in an English
     * review.
     */
    boolean judges(ProseLanguage cited) {
      return languages.stream().noneMatch(cited::differsFrom);
    }
  }

  /**
   * A numbered attribution reads only that issue; an unnamed one reads the whole section. {@code
   * portuguese} is whether the review is in pt-BR, which turns on the Portuguese rules.
   */
  private record Sources(Source all, Map<String, Source> numbered, boolean portuguese) {
    static Sources of(String linkedIssues, List<String> keys, boolean portuguese) {
      var numbered = new LinkedHashMap<String, Source>();
      var languages = EnumSet.noneOf(ProseLanguage.class);
      for (var key : keys) {
        var section = DescriptionGapCarryover.issueSection(key, linkedIssues);
        var language =
            portuguese ? Set.of(ProseLanguage.ofIssue(section)) : Set.<ProseLanguage>of();
        languages.addAll(language);
        numbered.put(key, Source.of(section, portuguese, language, false));
      }
      return new Sources(
          Source.of(linkedIssues, portuguese, Set.copyOf(languages), true), numbered, portuguese);
    }

    /** The named issues, read together; none when no issue the pull request links is named. */
    Source forKeys(Set<String> keys) {
      var named = new ArrayList<Source>();
      for (var key : keys) {
        var source = numbered.get(key);
        if (source != null) {
          named.add(source);
        }
      }
      return named.isEmpty() ? new Source("", Set.of(), Set.of(), Set.of(), false) : merged(named);
    }

    private static Source merged(List<Source> sources) {
      var normalized = new StringBuilder();
      var words = new LinkedHashSet<String>();
      var folded = new LinkedHashSet<String>();
      var languages = EnumSet.noneOf(ProseLanguage.class);
      for (var source : sources) {
        normalized.append(source.normalized()).append(' ');
        words.addAll(source.words());
        folded.addAll(source.foldedWords());
        languages.addAll(source.languages());
      }
      return new Source(normalized.toString(), words, folded, Set.copyOf(languages), false);
    }
  }

  /**
   * {@code response} with every finding held to {@code linkedIssues}, the unfenced linked-issue
   * section, in the review's {@code language}; returned as it is when no issue is linked or nothing
   * changes.
   */
  static ReviewResponse apply(ReviewResponse response, String linkedIssues, String language) {
    var keys = TicketContextResolver.linkedKeys(linkedIssues);
    if (keys.isEmpty() || response.findings().isEmpty()) {
      return response;
    }
    var sources = Sources.of(linkedIssues, keys, ReviewLanguage.isPortuguese(language));
    var kept = new ArrayList<ReviewResponse.Finding>(response.findings().size());
    var changed = false;
    for (var finding : response.findings()) {
      var held = held(finding, keys, sources);
      changed |= held != finding;
      if (held != null) {
        kept.add(held);
      }
    }
    return changed
        ? new ReviewResponse(
            kept,
            response.previousFindingsStatus(),
            response.summary(),
            response.closedEarlierRound())
        : response;
  }

  /** {@code finding} held to the issue; {@code null} when its only claim was a criterion. */
  private static ReviewResponse.Finding held(
      ReviewResponse.Finding finding, List<String> keys, Sources sources) {
    var title = nullToEmpty(finding.title());
    var description = nullToEmpty(finding.description());
    var titleCitations = citations(title, keys, sources, Posted.INLINE);
    var descriptionCitations = citations(description, keys, sources, Posted.PROSE);
    var newTitle = withoutUnmatched(title, keys, sources, Posted.INLINE);
    var newDescription = withoutUnmatched(description, keys, sources, Posted.PROSE);
    if (emptied(title, newTitle) || emptied(description, newDescription)) {
      Log.infof(
          "Dropped finding '%s': the acceptance criterion it rests on is not in the linked issue",
          LogSafe.oneLine(finding.title()));
      return null;
    }
    var reportsCriterion =
        reportsUnmetCriterion(title, titleCitations, Posted.INLINE)
            || reportsUnmetCriterion(description, descriptionCitations, Posted.PROSE);
    var risk = reportsCriterion ? atLeastMedium(finding.risk()) : finding.risk();
    var confidence = reportsCriterion ? atLeastMedium(finding.confidence()) : finding.confidence();
    newTitle = named(newTitle, keys, sources.portuguese(), Posted.INLINE);
    newDescription = named(newDescription, keys, sources.portuguese(), Posted.PROSE);
    if (newTitle.equals(title)
        && newDescription.equals(description)
        && Objects.equals(risk, finding.risk())
        && Objects.equals(confidence, finding.confidence())) {
      return finding;
    }
    if (reportsCriterion) {
      Log.infof(
          "Finding '%s' reports an unmet acceptance criterion of the linked issue: %s risk, %s"
              + " confidence",
          LogSafe.oneLine(newTitle), LogSafe.oneLine(risk), LogSafe.oneLine(confidence));
    }
    return finding.with(
        risk,
        confidence,
        finding.file(),
        finding.line(),
        restored(finding.title(), newTitle),
        restored(finding.description(), newDescription),
        finding.suggestionOld(),
        finding.suggestionNew());
  }

  /** Whether a cut left {@code held} empty where {@code text} said something. */
  private static boolean emptied(String text, String held) {
    return !text.isBlank() && held.isBlank();
  }

  /** {@code held}, or {@code original} itself ({@code null} included) when nothing changed. */
  private static String restored(String original, String held) {
    return held.equals(nullToEmpty(original)) ? original : held;
  }

  /**
   * {@code gaps} held to {@code linkedIssues}: a bullet citing a criterion the issue does not hold
   * loses that citation, or is dropped when it was all the bullet said, and "the linked issue"
   * names its number when one issue is linked, in the review's {@code language}. As it is with no
   * issue linked.
   */
  static List<String> screenGaps(List<String> gaps, String linkedIssues, String language) {
    var keys = TicketContextResolver.linkedKeys(linkedIssues);
    if (keys.isEmpty() || gaps.isEmpty()) {
      return gaps;
    }
    var sources = Sources.of(linkedIssues, keys, ReviewLanguage.isPortuguese(language));
    var kept = new ArrayList<String>(gaps.size());
    for (var gap : gaps) {
      var held = heldGap(gap, keys, linkedIssues, sources);
      if (held != null) {
        kept.add(held);
      } else {
        Log.infof(
            "Dropped a description gap citing an acceptance criterion the linked issue does not"
                + " hold: %s",
            LogSafe.oneLine(gap));
      }
    }
    return kept.equals(gaps) ? gaps : kept;
  }

  private static String heldGap(
      String gap, List<String> keys, String linkedIssues, Sources sources) {
    var linked = DescriptionGapCarryover.linkedIssueGap(gap);
    if (linked != null) {
      return criterionHeld(linked, keys, linkedIssues, sources) ? gap : null;
    }
    var held = withoutUnmatched(gap, keys, sources, Posted.PROSE_LINE);
    return held.isBlank() ? null : named(held, keys, sources.portuguese(), Posted.PROSE_LINE);
  }

  /**
   * Whether the criterion of a {@code Linked issue #N: <criterion> — <evidence>} bullet is in the
   * issue it names, or in the whole linked-issue section when it names no issue the pull request
   * links (a number the model echoed, which {@link DescriptionGapCarryover#withLinkedIssueNumbers}
   * rewrites only on fresh bullets): a quoted passage in it must appear there, and otherwise at
   * least half of its content words must, since the summary call is told to shorten the criterion.
   * A criterion of too few words to judge is kept. In a pt-BR review, so is one whose language
   * differs from every issue it names (the criterion's own, else the bullet's, else Portuguese),
   * each issue read as {@link ProseLanguage#ofIssue} reads it. A bullet that names issues in its
   * own language is judged against those alone, so a Portuguese issue listed beside an English one
   * cannot keep an English criterion from being read. A bullet that names no linked issue is judged
   * against the whole section only when no linked issue is in another language (#1678).
   */
  private static boolean criterionHeld(
      Matcher linked, List<String> keys, String linkedIssues, Sources sources) {
    var named = DescriptionGapCarryover.issuesNamed(linked.group(1));
    var criterion = DescriptionGapCarryover.criterionOf(linked.group(2));
    var folded = foldQuotes(criterion);
    var quotes = QuotedPassages.in(folded);
    var cited = quotes.isEmpty() ? criterion : quotes.getFirst().body(folded);
    var citedLanguage =
        ProseLanguage.of(cited).or(ProseLanguage.of(linked.group(2))).or(ProseLanguage.PORTUGUESE);
    var sections = new StringBuilder();
    var namedOne = false;
    for (var key : named) {
      if (keys.contains(key)) {
        namedOne = true;
        if (sources.numbered().get(key).judges(citedLanguage)) {
          sections.append(DescriptionGapCarryover.issueSection(key, linkedIssues)).append('\n');
        }
      }
    }
    if (namedOne && sections.isEmpty()) {
      // Every issue the bullet names is in another language (only ever in a pt-BR review).
      return true;
    }
    if (!namedOne && !sources.all().judges(citedLanguage)) {
      // A criterion in another language than an issue cannot be told from an invented one.
      return true;
    }
    var issue = sections.isEmpty() ? linkedIssues : sections.toString();
    if (!quotes.isEmpty()) {
      return DescriptionGapScreen.appearsIn(cited, DescriptionGapScreen.normalize(issue));
    }
    var portuguese = sources.portuguese();
    var issueWords =
        portuguese ? foldedWords(issue) : SummarySurfaceDeduplicator.claim(issue).wordSet();
    return judgeWords(criterion, issueWords, portuguese) != Verdict.UNMATCHED;
  }

  /**
   * Whether {@code finding} quotes or names an acceptance criterion that {@code linkedIssues} holds
   * in the review's {@code language}, for inline provenance cues (#1586). A citation that could not
   * be judged does not count.
   */
  static boolean citesLinkedIssue(Finding finding, String linkedIssues, String language) {
    if (finding == null || linkedIssues == null || linkedIssues.isBlank()) {
      return false;
    }
    var keys = TicketContextResolver.linkedKeys(linkedIssues);
    if (keys.isEmpty()) {
      return false;
    }
    var sources = Sources.of(linkedIssues, keys, ReviewLanguage.isPortuguese(language));
    return hasGroundedCitation(finding.title(), keys, sources, Posted.INLINE)
        || hasGroundedCitation(finding.description(), keys, sources, Posted.PROSE);
  }

  private static boolean hasGroundedCitation(
      String text, List<String> keys, Sources sources, Posted posted) {
    if (text == null || text.isBlank()) {
      return false;
    }
    // Only a citation the issue holds: one that could not be judged grounds nothing.
    return citations(text, keys, sources, posted).stream()
        .anyMatch(c -> c.verdict() == Verdict.MATCHED);
  }

  /**
   * Every criterion {@code text} cites, in order: a quote after a cue naming the linked issue or a
   * criterion, or, after a criterion noun, the words naming its subject. Cues inside a citation
   * already found are part of it.
   */
  private static List<Citation> citations(
      String text, List<String> keys, Sources sources, Posted posted) {
    return new CitationScan(foldQuotes(text), keys, sources, posted).all();
  }

  /** Quote-folded text, with a CharSequence seam for checking the amount of parser input read. */
  static List<Citation> citationsInFoldedText(
      CharSequence text, String linkedIssues, String language) {
    var keys = TicketContextResolver.linkedKeys(linkedIssues);
    return new CitationScan(
            text,
            keys,
            Sources.of(linkedIssues, keys, ReviewLanguage.isPortuguese(language)),
            Posted.PROSE_LINE)
        .all();
  }

  /**
   * How a text is posted, which decides the code spans it is read with (#1667): each text is read
   * with the spans of the form it is posted in.
   */
  enum Posted {
    /** A gap, flattened to one line ({@code MarkdownSafe.proseLine}): spans pair over the text. */
    PROSE_LINE,
    /**
     * A finding's description, posted as a block ({@code MarkdownSafe.prose}), which keeps only a
     * span that opens and closes on one line: spans never cross a line break.
     */
    PROSE,
    /** A finding's title, posted with every backtick escaped ({@code MarkdownSafe.inline}). */
    INLINE;

    /** The code spans of {@code text} as it is posted in this form. */
    List<Span> spans(String text) {
      return switch (this) {
        case PROSE_LINE -> CodeSpans.spans(text);
        case PROSE -> CodeSpans.spansByLine(text);
        case INLINE -> List.of();
      };
    }
  }

  /**
   * One left-to-right pass. A missing cue or quote is searched for once, not again for every
   * intervening citation; sentence and source boundaries advance with the citations too. A new pass
   * after a cut deliberately reads the changed text, since its attribution may have changed.
   */
  private static final class CitationScan {
    private final CharSequence text;
    private final Sources sources;
    private final List<CueSearch> cues = new ArrayList<>();
    private final QuotePositions quotes;
    private final Search sentences;
    private final Search precedingSentences;
    private final Search numbers;
    private final Search clauseEnds;
    private final Search portugueseClauseEnds;
    private final List<Span> spans;
    private int previousSentenceEnd;
    private int previousNumberStart = -1;
    private int languageSentenceStart = -1;
    private ProseLanguage sentenceLanguage = ProseLanguage.UNKNOWN;

    CitationScan(CharSequence text, List<String> keys, Sources sources, Posted posted) {
      this.text = text;
      this.sources = sources;
      for (var pattern : CUES) {
        cues.add(new CueSearch(pattern, CRITERION_NOUNS.contains(pattern), keys));
      }
      if (sources.portuguese()) {
        for (var pattern : PT_CUES) {
          cues.add(new CueSearch(pattern, CRITERION_NOUNS.contains(pattern), keys));
        }
      }
      cues.add(new CueSearch(ISSUE_NUMBER, false, keys));
      quotes = new QuotePositions(text);
      sentences = new Search(SENTENCE_END, text);
      precedingSentences = new Search(SENTENCE_END, text);
      numbers = new Search(sources.portuguese() ? PT_ISSUE_NUMBER : ISSUE_NUMBER, text);
      // Forward-only, as the citations come in order: a text with no clause end is read once.
      clauseEnds = new Search(CLAUSE_END, text);
      portugueseClauseEnds = sources.portuguese() ? new Search(PT_CLAUSE_END, text) : null;
      // Read once for the pass, as the text is posted: a cue inside a code span is code, not a
      // citation (#1667).
      spans = posted.spans(text.toString());
    }

    List<Citation> all() {
      var found = new ArrayList<Citation>();
      var from = 0;
      while (true) {
        var cue = nextCue(from);
        if (cue == null) {
          return found;
        }
        var citation = citationAt(cue);
        found.add(citation);
        from = Math.max(citation.end(), cue.end());
      }
    }

    Citation firstUnmatched() {
      var from = 0;
      while (true) {
        var cue = nextCue(from);
        if (cue == null) {
          return null;
        }
        var citation = citationAt(cue);
        if (citation.verdict() == Verdict.UNMATCHED) {
          return citation;
        }
        from = Math.max(citation.end(), cue.end());
      }
    }

    private Cue nextCue(int from) {
      Cue earliest = null;
      for (var search : cues) {
        var cue = search.atOrAfter(from);
        if (cue != null && (earliest == null || cue.start() < earliest.start())) {
          earliest = cue;
        }
      }
      return earliest;
    }

    private final class CueSearch {
      private final Search search;
      private final boolean noun;
      private final List<String> keys;
      private final boolean numbered;

      /** The language the cue is worded in; none for an issue number. */
      private final ProseLanguage language;

      CueSearch(Pattern pattern, boolean noun, List<String> keys) {
        search = new Search(pattern, text);
        this.noun = noun;
        this.keys = keys;
        numbered = pattern == ISSUE_NUMBER;
        if (PT_CUES.contains(pattern)) {
          language = ProseLanguage.PORTUGUESE;
        } else {
          language = numbered ? ProseLanguage.UNKNOWN : ProseLanguage.ENGLISH;
        }
      }

      Cue atOrAfter(int from) {
        var found = search.atOrAfter(from);
        // Only an issue the pull request links is a citation of it, and only in prose: a cue
        // inside a code span is code, so nothing is cut, dropped or raised for it (#1667).
        while (found && (unlinked() || CodeSpans.inside(search.matcher.start(), spans))) {
          found = search.advance();
        }
        return found ? new Cue(search.matcher.start(), search.matcher.end(), noun, language) : null;
      }

      /** Whether the issue number found names no issue the pull request links. */
      private boolean unlinked() {
        return numbered && !keys.contains(search.matcher.group(1));
      }
    }

    private Citation citationAt(Cue cue) {
      var start = cue.start();
      var quote = quotes.atOrAfter(cue.end());
      var after = cue.end();
      var sentenceEnd = sentenceEnd(after);
      var prose = proseLanguage(cue, sentenceEnd);
      var portuguese = prose == ProseLanguage.PORTUGUESE;
      if (quote != null
          && quote.start() - after <= MAX_CUE_TO_QUOTE
          && quote.start() < sentenceEnd) {
        var body = text.subSequence(quote.start() + 1, quote.end() - 1).toString();
        var source = sourceFor(cue, quote.start());
        var verdict =
            DescriptionGapScreen.appearsIn(body, source.normalized())
                ? Verdict.MATCHED
                : Verdict.UNMATCHED;
        return new Citation(
            start, quote.end(), inLanguage(verdict, body, prose, source), portuguese);
      }
      if (!cue.noun()) {
        return new Citation(start, after, Verdict.UNJUDGED, portuguese);
      }
      var end = clauseEnd(after, portuguese);
      var words = text.subSequence(after, end).toString();
      var source = sourceFor(cue, end);
      var verdict = judgeWords(words, source.wordsFor(portuguese), portuguese);
      return new Citation(start, end, inLanguage(verdict, words, prose, source), portuguese);
    }

    /**
     * The language of the prose around a citation in a pt-BR review: Portuguese for a Portuguese
     * cue, else its sentence's ({@link ProseLanguage}), else, in a sentence too short to tell,
     * English for an English cue ("Acceptance criterion 'instant refunds' unmet.", #1676); English,
     * with nothing read, in an English review. An issue number is worded in no language. The
     * sentence runs between two {@link #SENTENCE_END} marks and is keyed by the first, so each is
     * read once however its cues are spaced: a cue right after a "?" with no blank opens no
     * sentence of its own here.
     */
    private ProseLanguage proseLanguage(Cue cue, int sentenceEnd) {
      if (!sources.portuguese()) {
        return ProseLanguage.ENGLISH;
      }
      if (cue.language() == ProseLanguage.PORTUGUESE) {
        return ProseLanguage.PORTUGUESE;
      }
      sentenceStart(cue.start());
      if (previousSentenceEnd != languageSentenceStart) {
        languageSentenceStart = previousSentenceEnd;
        sentenceLanguage = ProseLanguage.of(text.subSequence(previousSentenceEnd, sentenceEnd));
      }
      return sentenceLanguage.or(cue.language());
    }

    /**
     * The language {@link #inLanguage} holds a criterion to: its own words, else the prose around
     * it, else Portuguese.
     */
    private ProseLanguage citedLanguage(String criterion, ProseLanguage prose) {
      return ProseLanguage.of(criterion).or(prose).or(ProseLanguage.PORTUGUESE);
    }

    /**
     * {@code verdict}, except that in a pt-BR review a criterion is judged only when no issue it is
     * held to is judged in another language ({@link Source#judges}, a set, so the issues' numbering
     * cannot matter, #1678): a faithful translation shares too few words with an issue in the other
     * language to be told from an invented criterion, so it is left as it is written. The one
     * exception is an unnamed citation that a linked issue holds, which stays matched whatever the
     * issues' languages: it is held to the issues written in its language (#1653), and the one that
     * holds it is the one it cites. The criterion's language is {@link #citedLanguage}.
     */
    private Verdict inLanguage(
        Verdict verdict, String criterion, ProseLanguage prose, Source source) {
      if (verdict == Verdict.UNJUDGED
          || !sources.portuguese()
          || source.judges(citedLanguage(criterion, prose))) {
        return verdict;
      }
      return verdict == Verdict.MATCHED && source.whole() ? verdict : Verdict.UNJUDGED;
    }

    /**
     * Where the clause running at {@code from} ends: {@link #CLAUSE_END}, or for a Portuguese
     * citation a {@link #PT_CLAUSE_END} conjunction before it; the text's end without one. Both
     * searches only move forward.
     */
    private int clauseEnd(int from, boolean portuguese) {
      var end = clauseEnds.atOrAfter(from) ? clauseEnds.matcher.start() : text.length();
      if (portuguese
          && portugueseClauseEnds.atOrAfter(from)
          && portugueseClauseEnds.matcher.start() < end) {
        return portugueseClauseEnds.matcher.start();
      }
      return end;
    }

    /**
     * The nearest numbered attribution before this citation, outside an earlier quoted passage; the
     * whole section for an unnamed citation, which names no issue. In a pt-BR review a number after
     * a Portuguese participle names an issue too ("a issue vinculada #231").
     */
    private Source sourceFor(Cue cue, int end) {
      var from = Math.max(sentenceStart(cue.start()), quotes.endBefore(cue.start()));
      while (numbers.found && numbers.matcher.end() <= end) {
        previousNumberStart = numbers.matcher.start();
        numbers.advance();
      }
      return previousNumberStart < from
          ? sources.all()
          : sources.forKeys(
              DescriptionGapCarryover.issuesNamed(
                  text.subSequence(previousNumberStart, end).toString()));
    }

    private int sentenceStart(int at) {
      while (precedingSentences.found && precedingSentences.matcher.end() <= at) {
        previousSentenceEnd = precedingSentences.matcher.end();
        precedingSentences.advance();
      }
      var from = previousSentenceEnd;
      if (at > 0 && ".;!?".indexOf(text.charAt(at - 1)) >= 0) {
        from = at;
      }
      while (from < at && Character.isWhitespace(text.charAt(from))) {
        from++;
      }
      return from;
    }

    private int sentenceEnd(int from) {
      while (sentences.found && sentences.matcher.start() < from) {
        sentences.advance();
      }
      return sentences.found ? sentences.matcher.start() : text.length();
    }

    /**
     * Quote matching by positions, preserving {@link QuotedPassages}' nonempty bodies, Unicode
     * guards and newline boundary. Incomplete openers do not repeatedly search the same tail.
     * Prefix queries activate complete matches by end position; an earlier newly completed quote
     * absorbs the matches inside it, just as a fresh matcher over that longer prefix would. Each
     * position is added/removed once.
     */
    private static final class QuotePositions {
      private record Quote(int start, int end) {}

      private final CharSequence text;
      private final TreeMap<Integer, Quote> byStart = new TreeMap<>();
      private final List<Quote> byEnd;
      private final TreeMap<Integer, Quote> prefix = new TreeMap<>();
      private final TreeSet<Integer> unusedSingleOpeners;
      private final TreeSet<Integer> newlines;
      private int activated;

      QuotePositions(CharSequence text) {
        this.text = text;
        var doubles = positions(DOUBLE_QUOTE, text);
        unusedSingleOpeners = positions(SINGLE_QUOTE_OPEN, text);
        var singleClosers = positions(SINGLE_QUOTE_CLOSE, text);
        newlines = positions(LINE_BREAK, text);
        for (var start : doubles) {
          add(start, doubles.higher(start));
        }
        for (var start : unusedSingleOpeners) {
          add(start, singleClosers.ceiling(start + 2));
        }
        byEnd = new ArrayList<>(byStart.values());
        byEnd.sort(Comparator.comparingInt(Quote::end).thenComparingInt(Quote::start));
      }

      private void add(int start, Integer closing) {
        var newline = newlines.higher(start);
        if (closing != null && closing > start + 1 && (newline == null || closing < newline)) {
          byStart.put(start, new Quote(start, closing + 1));
        }
      }

      Quote atOrAfter(int from) {
        var entry = byStart.ceilingEntry(from);
        return entry == null ? null : entry.getValue();
      }

      int endBefore(int at) {
        while (activated < byEnd.size() && byEnd.get(activated).end() <= at) {
          var quote = byEnd.get(activated++);
          var enclosing = prefix.floorEntry(quote.start());
          if (enclosing == null || enclosing.getValue().end() <= quote.start()) {
            prefix.tailMap(quote.start()).clear();
            prefix.put(quote.start(), quote);
            unusedSingleOpeners.subSet(quote.start(), true, quote.end(), false).clear();
          }
        }
        // A single quote at the prefix's end has no following letter in that region. This closure
        // is local: extending the prefix can make it an apostrophe again. An unconsumed opener may
        // precede a completed inner quote, which this temporary outer quote would absorb.
        if (at > 0 && text.charAt(at - 1) == '\'') {
          var newline = newlines.lower(at);
          var opener = unusedSingleOpeners.ceiling(newline == null ? 0 : newline + 1);
          if (opener != null && opener + 1 < at - 1) {
            return at;
          }
        }
        return prefix.isEmpty() ? 0 : prefix.lastEntry().getValue().end();
      }

      private static TreeSet<Integer> positions(Pattern pattern, CharSequence text) {
        var found = new TreeSet<Integer>();
        var matcher = pattern.matcher(text);
        while (matcher.find()) {
          found.add(matcher.start());
        }
        return found;
      }
    }

    /**
     * A cue naming an issue, or a criterion noun followed by words naming its subject, and the
     * language it is worded in ({@link ProseLanguage#UNKNOWN} for an issue number).
     */
    private record Cue(int start, int end, boolean noun, ProseLanguage language) {}

    /** A monotonically searched pattern, including a cached exhausted suffix. */
    private static final class Search {
      private final Matcher matcher;
      private boolean found;

      Search(Pattern pattern, CharSequence text) {
        matcher = pattern.matcher(text);
        found = matcher.find();
      }

      boolean atOrAfter(int from) {
        if (found && matcher.start() < from) {
          found = matcher.find(from);
        }
        return found;
      }

      boolean advance() {
        found = matcher.find();
        return found;
      }
    }
  }

  /**
   * Whether the content words naming a criterion are, at least half of them, the issue's. A
   * Portuguese citation's words are read with their accents folded and its Portuguese citation
   * words left out too.
   */
  private static Verdict judgeWords(String words, Set<String> issueWords, boolean portuguese) {
    var named = portuguese ? foldedWords(words) : SummarySurfaceDeduplicator.claim(words).wordSet();
    var content =
        named.stream()
            .filter(word -> !CITATION_WORDS.contains(word))
            .filter(word -> !portuguese || !PT_CITATION_WORDS.contains(word))
            .toList();
    if (content.size() < MIN_NAMED_WORDS) {
      return Verdict.UNJUDGED;
    }
    var shared = content.stream().filter(issueWords::contains).count();
    return shared * 2 >= content.size() ? Verdict.MATCHED : Verdict.UNMATCHED;
  }

  /** The words {@code text} asserts, its accents folded: "anúncios" and "anuncios" are one. */
  private static Set<String> foldedWords(String text) {
    var folded =
        COMBINING_MARKS.matcher(Normalizer.normalize(text, Normalizer.Form.NFD)).replaceAll("");
    return SummarySurfaceDeduplicator.claim(folded).wordSet();
  }

  /**
   * Where the clause running at {@code from} ends ({@link #CLAUSE_END}, or for a Portuguese
   * citation a {@link #PT_CLAUSE_END} conjunction before it); the text's end without one. Used once
   * per cut; the scan keeps its own forward-only searches.
   */
  private static int clauseEnd(String text, int from, boolean portuguese, List<Span> spans) {
    var clause = firstOutside(CLAUSE_END.matcher(text), from, spans);
    var end = clause < 0 ? text.length() : clause;
    if (!portuguese) {
      return end;
    }
    var conjunction = firstOutside(PT_CLAUSE_END.matcher(text), from, spans);
    return conjunction >= 0 && conjunction < end ? conjunction : end;
  }

  /**
   * Where the first match of {@code matcher} from {@code from} on starts outside every one of
   * {@code spans}, or -1: a mark or a word inside a code span is code, and a cut there would leave
   * half the span to pair with a later one (#1667). Each match is non-empty, so the search only
   * moves forward.
   */
  private static int firstOutside(Matcher matcher, int from, List<Span> spans) {
    var at = from;
    while (matcher.find(at)) {
      if (!CodeSpans.inside(matcher.start(), spans)) {
        return matcher.start();
      }
      at = matcher.end();
    }
    return -1;
  }

  /**
   * {@code text} without its unmatched citations: the clause from the joiner before a citation to
   * its end when the sentence says something before it, otherwise the whole sentence. One cut at a
   * time, each on the citations of the text as the previous cut left it: a sentence cut moves or
   * removes the citations before it, so offsets taken on the original text would not hold. Every
   * cut shortens the text, so the loop ends.
   */
  private static String withoutUnmatched(
      String text, List<String> keys, Sources sources, Posted posted) {
    var out = text;
    var unmatched = firstUnmatched(out, keys, sources, posted);
    while (unmatched != null) {
      out = cut(out, unmatched, posted, sources.portuguese());
      unmatched = firstUnmatched(out, keys, sources, posted);
    }
    return out;
  }

  private static Citation firstUnmatched(
      String text, List<String> keys, Sources sources, Posted posted) {
    return new CitationScan(foldQuotes(text), keys, sources, posted).firstUnmatched();
  }

  /**
   * {@code text} without {@code citation}: its clause from the joiner before it, or its sentence.
   * Every bound is read outside the code spans of {@code text} as it is {@code posted}, read once
   * per cut, so a span goes whole with the cut or stays whole (#1667). {@code portugueseReview} is
   * whether the review is in pt-BR, where "as" joins nothing ({@link #PT_REVIEW_JOINER}).
   */
  private static String cut(
      String text, Citation citation, Posted posted, boolean portugueseReview) {
    var spans = posted.spans(text);
    var sentenceStart = sentenceStart(text, citation.start(), spans);
    var joiner =
        lastJoiner(
            text, sentenceStart, citation.start(), citation.portuguese(), portugueseReview, spans);
    if (joiner >= 0) {
      // The citation's clause goes with it: "…'refunds are instant' criterion was never met".
      var rest = text.substring(clauseEnd(text, citation.end(), citation.portuguese(), spans));
      // A clause ending at a conjunction ("but", "mas") keeps one space before it.
      var space = !rest.isEmpty() && Character.isLetterOrDigit(rest.charAt(0)) ? " " : "";
      return text.substring(0, joiner) + space + rest;
    }
    var end = sentenceEnd(text, citation.end(), spans);
    var next = end < text.length() ? end + 1 : end;
    return (text.substring(0, sentenceStart) + text.substring(next).stripLeading()).strip();
  }

  /**
   * Where the last joiner between {@code from} and {@code to} starts, a Portuguese one too for a
   * Portuguese citation; -1 without one. In a pt-BR review "as" is no joiner, whatever the
   * citation's language (#1677).
   */
  private static int lastJoiner(
      String text,
      int from,
      int to,
      boolean portuguese,
      boolean portugueseReview,
      List<Span> spans) {
    var region = text.substring(from, to);
    // A joiner inside a quote is part of the quote, not of the sentence.
    var quotes = QuotedPassages.in(foldQuotes(region));
    var after = from + (quotes.isEmpty() ? 0 : quotes.getLast().end());
    var joiner = portugueseReview ? PT_REVIEW_JOINER : JOINER;
    var at = lastMatch(joiner.matcher(region), from, after, spans);
    if (portuguese) {
      at = Math.max(at, lastMatch(PT_JOINER.matcher(region), from, after, spans));
    }
    return at;
  }

  /**
   * Where the last match of {@code matcher}, over the text from {@code offset} on, starts at or
   * after {@code after} and outside every one of {@code spans}, a joiner inside a code span being
   * code (#1667); or -1. Positions are in the whole text.
   */
  private static int lastMatch(Matcher matcher, int offset, int after, List<Span> spans) {
    var at = -1;
    var from = after - offset;
    while (matcher.find(from)) {
      if (!CodeSpans.inside(offset + matcher.start(), spans)) {
        at = offset + matcher.start();
      }
      from = matcher.end();
    }
    return at;
  }

  /** Where the sentence holding {@code at} starts, read outside {@code spans}. */
  private static int sentenceStart(String text, int at, List<Span> spans) {
    var ends = SENTENCE_END.matcher(text).region(0, at);
    var start = 0;
    while (ends.find()) {
      if (!CodeSpans.inside(ends.start(), spans)) {
        start = ends.end();
      }
    }
    // The blanks after the previous sentence's mark stay with it.
    while (start < at && Character.isWhitespace(text.charAt(start))) {
      start++;
    }
    return start;
  }

  /**
   * Where the sentence running at {@code from} ends: its mark outside {@code spans}, or the text's
   * end.
   */
  private static int sentenceEnd(String text, int from, List<Span> spans) {
    var end = firstOutside(SENTENCE_END.matcher(text), from, spans);
    return end < 0 ? text.length() : end;
  }

  /**
   * Whether {@code text} reports an unmet criterion: it cites one the issue holds, other than to
   * say the code meets it. The citation's clause is read on both sides of it, so "which matches the
   * linked issue's '…'" and "which the linked issue's '…' requires" are both the code meeting the
   * criterion, while "which violates the linked issue's '…'" is not.
   */
  private static boolean reportsUnmetCriterion(
      String text, List<Citation> citations, Posted posted) {
    // Read once for the text, so its citations share one reading of its spans.
    var spans = citations.isEmpty() ? List.<Span>of() : posted.spans(text);
    for (var citation : citations) {
      if (citation.verdict() == Verdict.MATCHED && !affirmed(text, citation, spans)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the clause holding {@code citation} says the code meets the criterion: an affirming
   * verb in any form, or a relative clause about the code, and no word saying the code goes against
   * it ("does not match", "fails to meet").
   */
  private static boolean affirmed(String text, Citation citation, List<Span> spans) {
    var leadStart = sentenceStart(text, citation.start(), spans);
    // A comma or a semicolon inside a code span is code: it breaks no clause (#1667).
    var breaks = CLAUSE_BREAK.matcher(text).region(leadStart, citation.start());
    var clauseStart = leadStart;
    while (breaks.find()) {
      if (!CodeSpans.inside(breaks.start(), spans)) {
        clauseStart = breaks.end();
      }
    }
    var lead = text.substring(clauseStart, citation.start());
    var restEnd = sentenceEnd(text, citation.end(), spans);
    var tailEnd = firstBreak(text, citation.end(), restEnd, spans);
    var portuguese = citation.portuguese();
    var relative =
        RELATIVE.matcher(lead).find() || (portuguese && PT_RELATIVE.matcher(lead).find());
    // A relative clause hangs off the clause before it, so a negation there is about the same code:
    // "the code does not expire listings, which the linked issue's '…' requires". A word inside a
    // code span is code, as a clause break inside one is, so it affirms and violates nothing.
    var regionStart = relative ? leadStart : clauseStart;
    var affirms =
        findsOutside(AFFIRMS, text, regionStart, citation.start(), spans)
            || findsOutside(AFFIRMS, text, citation.end(), tailEnd, spans)
            || (portuguese
                && (findsOutside(PT_AFFIRMS, text, regionStart, citation.start(), spans)
                    || findsOutside(PT_AFFIRMS, text, citation.end(), tailEnd, spans)));
    var violates =
        findsOutside(VIOLATIONS, text, regionStart, citation.start(), spans)
            || findsOutside(VIOLATIONS, text, citation.end(), tailEnd, spans)
            || (portuguese
                && (findsOutside(PT_VIOLATIONS, text, regionStart, citation.start(), spans)
                    || findsOutside(PT_VIOLATIONS, text, citation.end(), tailEnd, spans)));
    return (relative || affirms) && !violates;
  }

  /** Whether one of {@code patterns} matches {@code text} in {@code [from, to)} outside a span. */
  private static boolean findsOutside(
      List<Pattern> patterns, String text, int from, int to, List<Span> spans) {
    if (from >= to) {
      return false;
    }
    for (var pattern : patterns) {
      var matcher = pattern.matcher(text).region(from, to);
      while (matcher.find()) {
        if (!CodeSpans.inside(matcher.start(), spans)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Where the first {@link #CLAUSE_BREAK} between {@code from} and {@code to} outside every one of
   * {@code spans} stands; {@code to} without one.
   */
  private static int firstBreak(String text, int from, int to, List<Span> spans) {
    var breaks = CLAUSE_BREAK.matcher(text).region(from, to);
    while (breaks.find()) {
      if (!CodeSpans.inside(breaks.start(), spans)) {
        return breaks.start();
      }
    }
    return to;
  }

  /**
   * {@code text} with "the linked issue" naming its number, when exactly one issue is linked; "a
   * issue vinculada" too in a pt-BR review, but inside a code span of the text as it is {@code
   * posted}.
   */
  static String named(String text, List<String> keys, boolean portuguese, Posted posted) {
    if (keys.size() != 1) {
      return text;
    }
    var english = numbered(THE_LINKED_ISSUE, text, keys.getFirst(), posted);
    return portuguese ? numbered(PT_THE_LINKED_ISSUE, english, keys.getFirst(), posted) : english;
  }

  /**
   * {@code text} with each match of {@code pattern} outside its code spans, read as the text is
   * {@code posted}, followed by {@code key}: one inside a span is code, and stays as written
   * (#1667).
   */
  private static String numbered(Pattern pattern, String text, String key, Posted posted) {
    var spans = posted.spans(text);
    return pattern
        .matcher(text)
        .replaceAll(
            found ->
                Matcher.quoteReplacement(
                    found.group() + (CodeSpans.inside(found.start(), spans) ? "" : " " + key)));
  }

  /** {@code level} raised to medium when it is low; as it is otherwise, {@code null} included. */
  private static String atLeastMedium(String level) {
    return "low".equalsIgnoreCase(nullToEmpty(level).strip()) ? "medium" : level;
  }

  private static String foldQuotes(String text) {
    return text.replace('“', '"').replace('”', '"').replace('‘', '\'').replace('’', '\'');
  }

  private static String nullToEmpty(String text) {
    return text == null ? "" : text;
  }
}
