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

import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Removes the sentences of the overview's prose that state a count of findings or a size of the
 * change (#1323).
 *
 * <p>The summary call sees only this round's findings, not the open total the summary renders, so
 * on #1315 round 4 its purpose paragraph said "One medium finding remains" over a risk table of 17.
 * Sizes have the same problem: the Changes Overview prints the file and line totals from the diff,
 * and a figure the call copied or rounded can only disagree with them. Every number the summary
 * posts is computed (the risk table, the Changes Overview, {@link CiFailureOverview}), so a
 * sentence of the call's that states one is cut, and the rest of the paragraph is kept.
 *
 * <p>A sentence states a count when a number, in digits or in words, comes at most three words
 * before "findings", or before a "finding" that ends its phrase ("One medium finding remains", "17
 * findings were raised"; "one finding stage" names a part of the code). It states a size when it
 * holds a signed figure framed as a size ("+555 lines", "+40/-20", "shrinks by -20"; "sets the
 * offset to -5" is a value), a compound such as "555-line", or a number followed by lines, files,
 * directories, folders or modules in a sentence that frames it as the change's size: after a verb
 * such as "touches", "adds" or "across", inside an opening parenthesis, or before "changed",
 * "added" or "across". "Caps the table at 50 files" and "Java 17" are not sizes.
 *
 * <p>With {@code review.language: pt-BR} the overview is Portuguese (#1653), so the same shapes are
 * read in Portuguese too (and only then; an English review reads as before): spelled numbers
 * ("dois", "três"), thousands grouped by a dot ("1.204"), "achados" counted ("17 achados foram
 * levantados") unless a preposition comes first ("duas colunas de achados"), a singular "achado"
 * when a word saying it stays follows ("Um achado médio permanece"), and the units, participles and
 * verbs of a size ("altera 6 arquivos", "555 linhas alteradas"). "Um" and "uma" are also the
 * indefinite article, so they count findings only and never size a change: "Adiciona um arquivo" is
 * not a size.
 */
final class CountStatements {

  private CountStatements() {}

  /**
   * A word, or a number standing on its own with an optional sign. A grouped number ("1,204") reads
   * as its digit groups, the last of which still sits before the unit it counts. A number joined to
   * a letter, a digit, a dot, an underscore, a "#" or a "+" is part of a name, a reference or a
   * version ("#1315", "P1", "v0.9.2", "C++17"), not a count.
   */
  private static final Pattern TOKEN =
      Pattern.compile(
          "(?<![#+.\\w-])[+−-]?\\d++(?!\\.?\\w)|(?:\\p{L}\\p{M}*+)++",
          Pattern.UNICODE_CHARACTER_CLASS);

  /**
   * Combining marks, stripped after {@link Normalizer.Form#NFD} so a decomposed accent compares as
   * the precomposed letter: "direto\u0301rios" and "diretórios" are one word.
   */
  private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}++");

  /**
   * A number grouped in thousands the Portuguese way, "1.204", as one token. It is tried before
   * {@link #TOKEN}, which would otherwise read the leading "1" on its own.
   */
  private static final Pattern PT_GROUPED_NUMBER =
      Pattern.compile(
          "(?<![#+.\\w-])[+−-]?\\d{1,3}+(?:\\.\\d{3})++(?![.\\w])",
          Pattern.UNICODE_CHARACTER_CLASS);

  /** The dots of a number grouped in thousands the Portuguese way: "1.204". */
  private static final Pattern THOUSANDS_DOT = Pattern.compile("\\.(?=\\d)");

  /** Punctuation that ends a phrase, so a count does not reach across it: "a new one, findings". */
  private static final Pattern PHRASE_BREAK = Pattern.compile("[,;:()–—]|\\s-\\s");

  /**
   * Punctuation after a singular "finding" that ends its phrase with nothing for it to name: "One
   * medium finding: the cap is never enforced". It is a colon, a semicolon, an em dash, a double
   * hyphen, or a hyphen or an en dash with a space on each side. A hyphen or an en dash with no
   * space around it joins a compound ("one finding-level filter") and ends nothing.
   */
  private static final Pattern PHRASE_END = Pattern.compile("[;:—]|--|\\s[-–]\\s");

  /** The words a count of findings ends on. */
  private static final String FINDING = "finding";

  private static final String FINDINGS = "findings";

  /** The Portuguese words for a finding: "achado", "apontamento", "constatação". */
  private static final Set<String> PT_FINDING = words("achado", "apontamento", "constatação");

  private static final Set<String> PT_FINDINGS = words("achados", "apontamentos", "constatações");

  /** The indefinite article, which reads as "one" too. */
  private static final Set<String> PT_ARTICLE = words("um", "uma");

  /** Spelled Portuguese numbers, the article included: units, teens, tens and hundreds. */
  private static final Set<String> PT_NUMBER_WORDS =
      words(
          "um",
          "uma",
          "dois",
          "duas",
          "três",
          "quatro",
          "cinco",
          "seis",
          "sete",
          "oito",
          "nove",
          "dez",
          "onze",
          "doze",
          "treze",
          "catorze",
          "quatorze",
          "quinze",
          "dezesseis",
          "dezessete",
          "dezoito",
          "dezenove",
          "vinte",
          "trinta",
          "quarenta",
          "cinquenta",
          "sessenta",
          "setenta",
          "oitenta",
          "noventa",
          "cem",
          "cento",
          "centenas",
          "duzentos",
          "duzentas",
          "trezentos",
          "trezentas",
          "quatrocentos",
          "quatrocentas",
          "quinhentos",
          "quinhentas",
          "mil",
          "milhares",
          "dezena",
          "dezenas");

  /** What joins the words of a spelled Portuguese number: "vinte e três". */
  private static final String PT_NUMBER_JOINER = "e";

  /**
   * Prepositions after which a Portuguese count is of something else: "duas colunas de achados",
   * "três etapas com achados".
   */
  private static final Set<String> PT_PREPOSITIONS =
      words(
          "de", "da", "do", "das", "dos", "com", "sem", "para", "por", "pelos", "pelas", "em", "no",
          "na", "nos", "nas", "sobre", "entre");

  /**
   * Verbs saying a singular finding stays, which make "um achado" a count rather than the article:
   * "Um achado médio permanece", "uma constatação continua aberta". The adjectives "aberto" and
   * "pendente" are not ones: a past-tense sentence uses them for a finding that no longer stays
   * ("corrigimos um achado aberto"). A bare "é" or "foi" is not one either: "achado" is also the
   * participle "found" ("um erro achado no parser foi corrigido").
   */
  private static final Set<String> PT_STATES =
      words(
          "permanece",
          "permanecem",
          "continua",
          "continuam",
          "resta",
          "restam",
          "fica",
          "ficam",
          "segue",
          "seguem");

  /** How many words after a singular finding the word saying it stays may come. */
  private static final int PT_STATE_REACH = 4;

  /** How many words a count may come before the finding word: "17 open high-severity findings". */
  private static final int COUNT_REACH = 3;

  /**
   * Words after a singular "finding" that end its phrase, so the count is of findings ("One medium
   * finding remains", "One medium finding holds") rather than of something a finding names ("one
   * finding stage").
   */
  private static final Set<String> SINGULAR_ENDERS =
      Set.of(
          "is",
          "was",
          "remains",
          "remained",
          "remaining",
          "unresolved",
          "unaddressed",
          "outstanding",
          "pending",
          "stays",
          "stayed",
          "left",
          "holds",
          "held",
          "stands",
          "stood",
          "survives",
          "persists",
          "applies",
          "open",
          "still",
          "from",
          "in",
          "on",
          "at",
          "for",
          "of",
          "to",
          "with",
          "by",
          "about",
          "that",
          "which",
          "and",
          "or",
          "but",
          "needs",
          "requires");

  /**
   * Nouns a plural "findings" can modify, so the number counts them rather than findings: "the two
   * findings columns".
   */
  private static final Set<String> FINDINGS_HEADS =
      Set.of(
          "column",
          "columns",
          "table",
          "tables",
          "stage",
          "stages",
          "section",
          "sections",
          "row",
          "rows",
          "page",
          "pages",
          "panel",
          "panels",
          "query",
          "queries",
          "field",
          "fields",
          "view",
          "views",
          "tab",
          "tabs",
          "screen",
          "screens",
          "pass",
          "passes",
          "list",
          "lists",
          "check",
          "checks",
          "filter",
          "filters",
          "note",
          "notes");

  /** The units a size is counted in. */
  private static final Set<String> SIZE_UNITS =
      Set.of(
          "line",
          "lines",
          "file",
          "files",
          "directory",
          "directories",
          "folder",
          "folders",
          "module",
          "modules");

  /** {@link #SIZE_UNITS} in Portuguese. */
  private static final Set<String> PT_SIZE_UNITS =
      words(
          "linha",
          "linhas",
          "arquivo",
          "arquivos",
          "diretório",
          "diretórios",
          "pasta",
          "pastas",
          "módulo",
          "módulos");

  /** The past participles of editing: "40 changed lines", "555 lines added", "files touched". */
  private static final Set<String> EDITED =
      Set.of("changed", "modified", "added", "removed", "deleted", "touched");

  /** {@link #EDITED} in Portuguese: "arquivos alterados", "linhas adicionadas". */
  private static final Set<String> PT_EDITED =
      participles("alterad", "modificad", "adicionad", "removid", "excluíd", "apagad", "tocad");

  private static final String ACROSS = "across";

  /**
   * How many words may sit between a number and its unit: "two new files", "4 config files", "3 new
   * migration files".
   */
  private static final int UNIT_REACH = 2;

  /** Words that hedge a number and may sit between it and the verb framing it: "about 600". */
  private static final Set<String> APPROXIMATIONS =
      Set.of("about", "roughly", "around", "nearly", "approximately", "almost", "some", "over");

  /** {@link #APPROXIMATIONS} in Portuguese: "cerca de 600", "mais de 600". */
  private static final Set<String> PT_APPROXIMATIONS =
      words("cerca", "de", "aproximadamente", "quase", "uns", "umas", "mais");

  /** Words before a number that frame it as the size of the change: "touches 6 files". */
  private static final Set<String> SIZE_CUES_BEFORE =
      union(
          EDITED,
          Set.of(
              ACROSS,
              "spanning",
              "spans",
              "span",
              "touches",
              "touching",
              "changes",
              "changing",
              "modifies",
              "adds",
              "adding",
              "removes",
              "removing",
              "deletes",
              "deleting"));

  /** {@link #SIZE_CUES_BEFORE} in Portuguese: "altera 6 arquivos". */
  private static final Set<String> PT_SIZE_CUES_BEFORE =
      union(
          PT_EDITED,
          words(
              "adiciona",
              "adicionando",
              "altera",
              "alterando",
              "modifica",
              "modificando",
              // Not "remove": it is the English infinitive too ("lets the job remove 3 files").
              "removendo",
              "exclui",
              "excluindo",
              "abrange",
              "abrangendo",
              "toca",
              "tocando",
              "muda",
              "mudando"));

  /** Words after a unit that frame the number as the size of the change: "555 lines across". */
  private static final Set<String> SIZE_CUES_AFTER = union(EDITED, Set.of(ACROSS));

  /**
   * The words a sentence is read with: the English ones, and in a pt-BR review the Portuguese ones
   * too, which leaves an English review read exactly as before #1653.
   */
  private record Lexicon(
      boolean portuguese,
      Set<String> units,
      Set<String> edited,
      Set<String> approximations,
      Set<String> cuesBefore,
      Set<String> cuesAfter) {}

  private static final Lexicon ENGLISH =
      new Lexicon(false, SIZE_UNITS, EDITED, APPROXIMATIONS, SIZE_CUES_BEFORE, SIZE_CUES_AFTER);

  private static final Lexicon PORTUGUESE =
      new Lexicon(
          true,
          union(SIZE_UNITS, PT_SIZE_UNITS),
          union(EDITED, PT_EDITED),
          union(APPROXIMATIONS, PT_APPROXIMATIONS),
          union(SIZE_CUES_BEFORE, PT_SIZE_CUES_BEFORE),
          union(SIZE_CUES_AFTER, PT_EDITED));

  private static Lexicon lexicon(String language) {
    return ReviewLanguage.isPortuguese(language) ? PORTUGUESE : ENGLISH;
  }

  /** The four forms of a Portuguese participle stem: "alterad" gives "alterado" … "alteradas". */
  private static Set<String> participles(String... stems) {
    return Stream.of(stems)
        .flatMap(stem -> Stream.of("o", "a", "os", "as").map(ending -> fold(stem + ending)))
        .collect(Collectors.toUnmodifiableSet());
  }

  /**
   * {@code values} folded the way a pt-BR token is, so a decomposed accent matches the precomposed
   * word the list was written with.
   */
  private static Set<String> words(String... values) {
    return Stream.of(values).map(CountStatements::fold).collect(Collectors.toUnmodifiableSet());
  }

  /** {@code word} in lower case with combining marks removed. */
  private static String fold(String word) {
    return COMBINING_MARKS
        .matcher(Normalizer.normalize(word, Normalizer.Form.NFD))
        .replaceAll("")
        .toLowerCase(Locale.ROOT);
  }

  /** The words of both sets, as one unmodifiable set. */
  private static Set<String> union(Set<String> first, Set<String> second) {
    return Stream.concat(first.stream(), second.stream()).collect(Collectors.toUnmodifiableSet());
  }

  /** One word of a sentence and where it sits. */
  private record Token(String word, int start, int end) {}

  /**
   * {@code summary} with the sentences stating a count or a size cut from its purpose paragraph and
   * its overall assessment; the same instance when there was none, and {@code null} for {@code
   * null}. Each purpose sentence it cuts is recorded on {@code cuts}, and logged by its place when
   * {@code cuts} logs (#1626). Read in the review's {@code language}.
   */
  static ReviewResponse.Summary screen(
      ReviewResponse.Summary summary, PurposeCuts cuts, String language) {
    if (summary == null) {
      return null;
    }
    var purpose =
        withoutCounts(
            summary.prPurpose(),
            language,
            (at, of) -> {
              if (cuts.cut(at)) {
                Log.infof(
                    "Count screen cut purpose sentence %d of %d: CountStatements", at + 1, of);
              }
            });
    var assessment = withoutCounts(summary.overallAssessment(), language, PurposeCuts.Sink.NONE);
    if (Objects.equals(purpose, summary.prPurpose())
        && Objects.equals(assessment, summary.overallAssessment())) {
      return summary;
    }
    Log.info("Cut the summary sentences that state a finding count or a change size");
    return summary.toBuilder().overallAssessment(assessment).prPurpose(purpose).build();
  }

  /**
   * {@code text} without its sentences that state a count of findings or a size of the change, read
   * in the review's {@code language}; {@code text} itself when it has none. The computed sentence
   * on a failing CI check ({@link CiFailureOverview}) is never cut. {@code onCut} is told the place
   * of each sentence it cuts.
   */
  static String withoutCounts(String text, String language, PurposeCuts.Sink onCut) {
    var lexicon = lexicon(language);
    if (text == null || text.isBlank()) {
      return text;
    }
    var sentences = OverviewScreen.sentences(text);
    var kept = new ArrayList<String>(sentences.size());
    for (var at = 0; at < sentences.size(); at++) {
      var sentence = sentences.get(at);
      if (sentence.startsWith(CiFailureCitations.SENTENCE_OPENING)
          || !statesCount(sentence, lexicon)) {
        kept.add(sentence);
      } else {
        onCut.cut(at, sentences.size());
      }
    }
    return kept.size() == sentences.size() ? text : String.join(" ", kept);
  }

  /** Whether {@code sentence}, in English, states a count of findings or a size of the change. */
  static boolean statesCount(String sentence) {
    return statesCount(sentence, ENGLISH);
  }

  private static boolean statesCount(String sentence, Lexicon lexicon) {
    var tokens = tokens(sentence, lexicon);
    for (var i = 0; i < tokens.size(); i++) {
      var word = tokens.get(i).word();
      if (signedFigure(word) && signedSize(sentence, tokens, i, lexicon)) {
        return true;
      }
      if (isNumber(word, lexicon)
          && (countsFindings(sentence, tokens, i)
              || (lexicon.portuguese() && countsPortugueseFindings(sentence, tokens, i))
              || (!PT_ARTICLE.contains(word) && statesSize(sentence, tokens, i, lexicon)))) {
        return true;
      }
    }
    return false;
  }

  private static List<Token> tokens(String sentence, Lexicon lexicon) {
    var tokens = new ArrayList<Token>();
    var plain = TOKEN.matcher(sentence);
    var grouped = lexicon.portuguese() ? PT_GROUPED_NUMBER.matcher(sentence) : null;
    var plainAt = nextMatch(plain);
    var groupedAt = grouped == null ? null : nextMatch(grouped);
    // The two patterns never match the same span: a grouped number is not a plain token, because
    // the plain number stops before a dot that a digit follows. Each step takes the earlier match
    // and advances only that matcher.
    while (plainAt != null || groupedAt != null) {
      var takeGrouped =
          groupedAt != null && (plainAt == null || groupedAt.start() <= plainAt.start());
      var taken = takeGrouped ? groupedAt : plainAt;
      var word =
          lexicon.portuguese() ? THOUSANDS_DOT.matcher(taken.word()).replaceAll("") : taken.word();
      tokens.add(
          new Token(
              lexicon.portuguese() ? fold(word) : word.toLowerCase(Locale.ROOT),
              taken.start(),
              taken.end()));
      if (takeGrouped) {
        groupedAt = nextMatch(grouped);
      } else {
        plainAt = nextMatch(plain);
      }
    }
    return tokens;
  }

  /** The matcher's next match, or null when the sentence has no more. */
  private static Token nextMatch(Matcher matcher) {
    return matcher.find() ? new Token(matcher.group(), matcher.start(), matcher.end()) : null;
  }

  /**
   * Whether {@code word} is a number with a sign, as a diff's "+555" is. A sign joined to a name
   * ("C++17") never starts a token ({@link #TOKEN}).
   */
  private static boolean signedFigure(String word) {
    var sign = word.charAt(0);
    return sign == '+' || sign == '−' || sign == '-';
  }

  /**
   * Whether the signed figure at {@code at} is a size of the change rather than a value the code
   * uses ("sets the offset to -5"): a unit follows it ("+555 lines"), it is paired with another
   * signed figure that follows it ("+40/-20"; the first of a pair is always read first), or "by" or
   * a {@link #SIZE_CUES_BEFORE} word comes before it ("shrinks by -20").
   */
  private static boolean signedSize(String sentence, List<Token> tokens, int at, Lexicon lexicon) {
    if (unitAfter(sentence, tokens, at, lexicon) >= 0
        || pairedSigned(sentence, tokens, at, at + 1)) {
      return true;
    }
    var before = at > 0 ? tokens.get(at - 1).word() : "";
    return before.equals("by") || lexicon.cuesBefore().contains(before);
  }

  /**
   * Whether the token at {@code right} is a signed figure split by a slash from the signed figure
   * at {@code left}.
   */
  private static boolean pairedSigned(String sentence, List<Token> tokens, int left, int right) {
    return right < tokens.size()
        && signedFigure(tokens.get(right).word())
        && sentence.substring(tokens.get(left).end(), tokens.get(right).start()).equals("/");
  }

  /** Whether {@code word} is a number in digits or in words. */
  private static boolean isNumber(String word, Lexicon lexicon) {
    return OverviewScreen.isCount(word) || (lexicon.portuguese() && PT_NUMBER_WORDS.contains(word));
  }

  /**
   * Whether the number at {@code at} counts findings in Portuguese: "achados" comes within {@link
   * #COUNT_REACH} words after it in the same phrase with no preposition before it ("duas colunas de
   * achados" counts columns), or a singular "achado" does and a word saying it stays ({@link
   * #PT_STATES}) follows it within {@link #PT_STATE_REACH} words.
   */
  private static boolean countsPortugueseFindings(String sentence, List<Token> tokens, int at) {
    var last = lastWithin(sentence, tokens, at, COUNT_REACH);
    for (var j = at + 1; j <= last && joined(sentence, tokens.get(at), tokens.get(j)); j++) {
      var word = tokens.get(j).word();
      if (PT_PREPOSITIONS.contains(word)) {
        return false;
      }
      if (PT_FINDINGS.contains(word)) {
        return true;
      }
      if (PT_FINDING.contains(word)) {
        return statedToStay(sentence, tokens, j);
      }
    }
    return false;
  }

  /** Whether a {@link #PT_STATES} word follows the finding at {@code at} in the same phrase. */
  private static boolean statedToStay(String sentence, List<Token> tokens, int at) {
    var last = Math.min(tokens.size() - 1, at + PT_STATE_REACH);
    for (var j = at + 1; j <= last && joined(sentence, tokens.get(at), tokens.get(j)); j++) {
      if (PT_STATES.contains(tokens.get(j).word())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the number at {@code at} counts findings: "findings" comes within {@link #COUNT_REACH}
   * words after it in the same phrase ({@link #joined}) and does not modify a noun ({@link
   * #FINDINGS_HEADS}), or a "finding" that ends its phrase does: the sentence ends on it, a {@link
   * #PHRASE_END} follows it, or the next word is one of the {@link #SINGULAR_ENDERS}.
   */
  private static boolean countsFindings(String sentence, List<Token> tokens, int at) {
    var last = lastWithin(sentence, tokens, at, COUNT_REACH);
    for (var j = at + 1; j <= last && joined(sentence, tokens.get(at), tokens.get(j)); j++) {
      var word = tokens.get(j).word();
      if (word.equals(FINDINGS)) {
        return j + 1 == tokens.size() || !FINDINGS_HEADS.contains(tokens.get(j + 1).word());
      }
      if (word.equals(FINDING)) {
        return j + 1 == tokens.size()
            || PHRASE_END
                .matcher(sentence.substring(tokens.get(j).end(), tokens.get(j + 1).start()))
                .find()
            || SINGULAR_ENDERS.contains(tokens.get(j + 1).word());
      }
    }
    return false;
  }

  /**
   * The index of the last token at most {@code reach} words after {@code at}, counting a hyphenated
   * compound ("high-severity", "555-line") as one word.
   */
  private static int lastWithin(String sentence, List<Token> tokens, int at, int reach) {
    var words = 0;
    var last = at;
    while (last + 1 < tokens.size()) {
      if (!hyphenJoined(sentence, tokens.get(last), tokens.get(last + 1)) && ++words > reach) {
        break;
      }
      last++;
    }
    return last;
  }

  /** Whether the token before {@code at} is the "e" of a spelled number: "vinte e três". */
  private static boolean numberJoiner(List<Token> tokens, int at, Lexicon lexicon) {
    return lexicon.portuguese()
        && at > 1
        && tokens.get(at - 1).word().equals(PT_NUMBER_JOINER)
        && isNumber(tokens.get(at - 2).word(), lexicon);
  }

  /** Whether an {@link #EDITED} word sits between the number and its unit: "40 changed lines". */
  private static boolean editedBetween(List<Token> tokens, int at, int unit, Lexicon lexicon) {
    for (var k = at + 1; k < unit; k++) {
      if (lexicon.edited().contains(tokens.get(k).word())) {
        return true;
      }
    }
    return false;
  }

  /** Whether only a hyphen stands between {@code from} and {@code to}. */
  private static boolean hyphenJoined(String sentence, Token from, Token to) {
    return sentence.substring(from.end(), to.start()).equals("-");
  }

  /** Whether no {@link #PHRASE_BREAK} stands between {@code from} and {@code to}. */
  private static boolean joined(String sentence, Token from, Token to) {
    return !PHRASE_BREAK.matcher(sentence.substring(from.end(), to.start())).find();
  }

  /**
   * Whether the number at {@code at} is a size of the change: a unit ({@link #SIZE_UNITS}) follows
   * it within {@link #UNIT_REACH} words in the same phrase, and the number is in digits and joined
   * to it by a hyphen ("555-line", where "one-line" is an ordinary adjective) or framed as a size
   * ({@link #framedAsSize}).
   */
  private static boolean statesSize(String sentence, List<Token> tokens, int at, Lexicon lexicon) {
    var unit = unitAfter(sentence, tokens, at, lexicon);
    if (unit < 0) {
      return false;
    }
    var number = tokens.get(at).word();
    var hyphenated =
        unit == at + 1
            && Character.isDigit(number.charAt(number.length() - 1))
            && hyphenJoined(sentence, tokens.get(at), tokens.get(unit));
    return hyphenated || framedAsSize(sentence, tokens, at, unit, lexicon);
  }

  /** The index of the first unit within {@link #UNIT_REACH} words after {@code at}, or -1. */
  private static int unitAfter(String sentence, List<Token> tokens, int at, Lexicon lexicon) {
    var last = lastWithin(sentence, tokens, at, 1 + UNIT_REACH);
    for (var j = at + 1; j <= last && joined(sentence, tokens.get(at), tokens.get(j)); j++) {
      if (lexicon.units().contains(tokens.get(j).word())) {
        return j;
      }
    }
    return -1;
  }

  /**
   * Whether the number at {@code at}, counted in the unit at {@code unit}, is framed as the
   * change's size: a {@link #SIZE_CUES_BEFORE} word comes before it (past hedges such as "about"
   * and the other words of a spelled number), an opening parenthesis does, an {@link #EDITED} word
   * sits between the number and the unit, or a {@link #SIZE_CUES_AFTER} word follows the unit.
   */
  private static boolean framedAsSize(
      String sentence, List<Token> tokens, int at, int unit, Lexicon lexicon) {
    if (editedBetween(tokens, at, unit, lexicon)
        || unit + 1 < tokens.size() && lexicon.cuesAfter().contains(tokens.get(unit + 1).word())) {
      return true;
    }
    var first = at;
    while (first > 0
        && (isNumber(tokens.get(first - 1).word(), lexicon)
            || numberJoiner(tokens, first, lexicon))) {
      first--;
    }
    var before = sentence.substring(0, tokens.get(first).start()).stripTrailing();
    if (before.endsWith("(")) {
      return true;
    }
    var cue = first - 1;
    while (cue >= 0 && lexicon.approximations().contains(tokens.get(cue).word())) {
      cue--;
    }
    return cue >= 0 && lexicon.cuesBefore().contains(tokens.get(cue).word());
  }
}
