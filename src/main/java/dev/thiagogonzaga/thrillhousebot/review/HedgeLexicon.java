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

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The words with which a purpose hedges a claim of the PR description or a linked issue, in one
 * language, by the part they play in the sentence ({@link HedgedSentence}, #1703). Every list is
 * closed: a wording it does not hold keeps its sentence. The Portuguese words are written without
 * accents, as {@link PlainWords} reads them.
 */
record HedgeLexicon(Map<Role, Phrases> phrases) {

  /** The part a phrase plays in a hedge. */
  enum Role {
    /** What may stand before a clause's subject: "note that", "but", "although". */
    OPENER,
    /** A word that opens a clause with no comma before it: "but", "though". */
    CONTRAST,
    /** A word that ends the clause before it: {@link #CONTRAST}, "and", "so", "which". */
    JOINER,
    /** What opens a sentence whose first clause states a condition: "when". */
    CONDITION,
    /** A {@link #CONTRAST} word a first clause stands without: "while", "although". */
    CONCESSION,
    /** One it does not stand without: Portuguese "embora", which takes a subjunctive. */
    BOUND_CONCESSION,
    /** What opens a short subject: an article, a demonstrative, "several". */
    DETERMINER,
    /** A pronoun that is a subject on its own. */
    PRONOUN,
    /** A demonstrative, which points back at a claim the sentence reports. */
    ANAPHOR,
    /** A word a short subject never holds: it opens another clause. */
    SUBORDINATE,
    /** An article or demonstrative inside a subject, which only a preposition may lead to. */
    ARTICLE,
    PREPOSITION,
    RELATIVE,
    /** A source and a verb of stating: "the description says", "per the issue". */
    REPORT,
    /** The same with the source named before: "it also says". */
    REPORT_ON,
    /** A source's claim as a noun: "the author's claims". */
    CLAIM,
    /** What a claim noun leads into its content with: "that", "about". */
    CLAIM_LINK,
    /** A claim as a noun with no source: "those claims". */
    CLAIM_NOUN,
    /** A word that says a source holds a noun, once the sentence names one: "claimed". */
    CLAIMED,
    /** A source in the possessive: "the description's". */
    OWNER,
    /** The {@link #CLAIMED} word that needs no source in the sentence: "described". */
    DESCRIBED,
    /** "whether", and "what the description says". */
    OPEN_CLAIM,
    /**
     * The predicate "is unconfirmed", "cannot be confirmed". Not "is not verified", which can also
     * say that the code skips a check.
     */
    UNCONFIRMED,
    /** The part of it that no booking or payment takes: "cannot be confirmed". */
    UNCONFIRMABLE,
    /** The predicate "is not shown", which says something only of what the review read. */
    UNSHOWN,
    /** The participle alone, "not shown", which restricts a noun. */
    UNSHOWN_PARTICIPLE,
    BY,
    IN,
    /** The changed files, as the summary call names them. */
    FILES,
    /** Their list, which a page of the author's product can show too. */
    FILE_LIST,
    /** The change's code or diff, which the author's product can hold too. */
    CODE,
    /** What may follow either: "in this pull request". */
    PLACE,
    /** "no changed file", "nothing in the changed files". */
    NO_FILE,
    SHOWS,
    /** What {@link #FILES} do when they show nothing: "do not show", "declare no". */
    FILES_DENY,
    /** The same for {@link #CODE}, without what code itself does ("does not show"). */
    CODE_DENIES,
    /** "treat", as an instruction to the reader. */
    TREAT,
    TREATED,
    AS,
    COPULA,
    /** "only", which makes an intent no more than that. */
    ONLY,
    INTENT,
    /** "unconfirmed" as what a claim is to be treated as. */
    UNCONFIRMED_WORD,
    /** "it cannot be confirmed whether". */
    IMPERSONAL,
    /**
     * What leads into the reason for a hedge that names what was read: "which", "since". Not "so",
     * which leads into a consequence, often a fact.
     */
    REASON,
    /** A second predicate of the hedge's own subject: "and is listed". */
    SECOND_PREDICATE,
    /** A pointer to the summary's gaps: "see". */
    SEE,
    /** The change as a subject. */
    CHANGE,
    /** The review as a subject: "the review found". */
    REVIEW
  }

  private static final String EN_DET = "?the|its|this|that|these|those|any|all ";
  private static final String EN_SOURCE_NOUN = "description|title|body|issue|ticket|author|#";
  private static final String EN_SOURCE = EN_DET + "?linked ?pr|pr's " + EN_SOURCE_NOUN + " ?# ";
  private static final String EN_PULL_REQUEST =
      EN_DET + "pull request|request's ?description|title|body ";

  /** No body, title or ticket: a request or a token holds claims of its own. */
  private static final String EN_CLAIM_SOURCE =
      EN_DET + "?linked ?pr|pr's description|issue|author|# ?#";

  private static final String EN_ALSO = "?also|additionally|further|itself ";
  private static final String EN_STATES =
      EN_ALSO
          + "says|said|say|states|stated|state|claims|claim|describes|describe|mentions|promises|asks"
          + "|requests|requires|wants|lists ?for";
  private static final String EN_OWNERS = "description's|issue's|author's|pr's|#'s|submitter's";
  private static final String EN_BE = "is|are|was|were|remains|remain|stays|stay|goes|go";
  private static final String EN_SHOWN =
      "shown|confirmed|verified|evidenced|demonstrated|backed|supported|declared|visible|evident"
          + "|proven|corroborated|substantiated";
  private static final String EN_SHOW =
      "show|shows|declare|declares|confirm|confirms|evidence|evidences|demonstrate|demonstrates"
          + "|bear|bears";
  private static final String EN_READ =
      "changed|listed|modified|declared|added|reviewed|shown|current|provided|new";

  private static final Set<String> EN_FILLERS =
      Set.of(
          "still",
          "also",
          "currently",
          "itself",
          "themselves",
          "therefore",
          "thus",
          "yet",
          "actually",
          "directly",
          "explicitly",
          "clearly",
          "independently");

  static final HedgeLexicon ENGLISH = new HedgeLexicon(english());

  private static Map<Role, Phrases> english() {
    var words = new Words(EN_FILLERS);
    words.put(
        Role.OPENER,
        "?please note|notice ?that",
        "but|and|yet|so|as|since|because|though|although|while|whereas|however|still|also|notably",
        "at|in the|other same|words time",
        ",");
    words.put(Role.CONTRAST, "but|though|although|whereas|while|yet");
    words.put(Role.JOINER, "but|though|although|whereas|while|yet|and|so|since|because|which");
    words.put(Role.CONDITION, "when|whenever|if|unless|once|until|where|after|before");
    words.put(Role.CONCESSION, "though|although|while|whereas");
    words.put(
        Role.DETERMINER,
        "the|its|this|that|these|those|any|such|each|both|a|an|several|some|many|most|much|other");
    words.put(Role.PRONOUN, "it|they|which|this|that|these|those");
    words.put(Role.ANAPHOR, "this|that|these|those");
    words.put(
        Role.SUBORDINATE,
        "that|which|who|whose|when|whenever|if|unless|until|whether|where|what|because|while"
            + "|although|though|before|after|once|is|are|was|were");
    words.put(Role.ARTICLE, "the|its|this|that|these|those|a|an");
    words.put(
        Role.PREPOSITION, "of|in|for|with|to|on|from|by|at|per|about|and|or|nor|between|across");
    words.put(Role.RELATIVE, "which|that");
    words.put(
        Role.REPORT,
        EN_SOURCE + EN_STATES,
        EN_DET + "pr " + EN_STATES,
        EN_PULL_REQUEST + EN_STATES,
        "per|according ?to ?the|its " + EN_OWNERS + "|linked|pr|pull ?" + EN_SOURCE_NOUN,
        "per|according ?to the|its " + EN_SOURCE_NOUN,
        "per|according ?to ?linked ?issue|ticket #");
    words.put(Role.REPORT_ON, "it|they " + EN_STATES);
    words.put(
        Role.CLAIM,
        EN_DET
            + "?linked ?pr|pull|issue "
            + EN_OWNERS
            + " ?stated|operational|other claim|claims|statement|statements|assertion|promise",
        EN_DET + "claim|claims ?made in|from|of|by " + EN_CLAIM_SOURCE,
        EN_DET + "?linked ?issue's acceptance criterion|criteria");
    words.put(Role.CLAIM_LINK, "that|of|to|about|for|on|regarding|in|,");
    words.put(Role.CLAIM_NOUN, "claim|claims|promise|promises");
    words.put(Role.CLAIMED, "described|claimed|stated|promised|advertised|mentioned");
    words.put(Role.OWNER, EN_OWNERS);
    words.put(Role.DESCRIBED, "described");
    words.put(
        Role.OPEN_CLAIM,
        "whether|what|whatever|everything ?the|its ?pr|linked description|issue|author "
            + EN_STATES,
        "whether");
    words.put(
        Role.UNCONFIRMED,
        EN_BE + " ?left unconfirmed|unverified|unproven|unsubstantiated",
        EN_BE + " not confirmed",
        EN_BE + " an unconfirmed|unverified claim|claims",
        EN_BE + " unconfirmed|unverified claims",
        "cannot be confirmed|verified",
        "can|could not be confirmed|verified");
    words.put(
        Role.UNCONFIRMABLE, "cannot be confirmed|verified", "can|could not be confirmed|verified");
    words.put(
        Role.UNSHOWN,
        EN_BE + " not " + EN_SHOWN,
        EN_BE + " not borne out",
        EN_BE + " unsupported|unevidenced|unbacked",
        "cannot be " + EN_SHOWN,
        "can|could not be " + EN_SHOWN);
    words.put(Role.UNSHOWN_PARTICIPLE, "not " + EN_SHOWN, "unconfirmed|unverified");
    words.put(Role.BY, "by");
    words.put(Role.IN, "in|from|within|among|against|across", "anywhere in|within");
    var files = "changed|listed|modified|declared|added|reviewed ";
    words.put(
        Role.FILES,
        "?any|none ?of " + EN_DET + files + "file|files|names",
        EN_DET + files + "file|files' ?own ?declared|changed names",
        EN_DET + "file|files|names listed|declared",
        EN_DET + "declared names of|in|from ?the " + files + "files",
        EN_DET + "?changed-file|changed-files list ?of ?changed ?files",
        EN_DET + "reviewed|review|shown material|evidence");
    words.put(
        Role.FILE_LIST,
        EN_DET + "list of ?the changed files",
        EN_DET + "changed-file|changed list");
    words.put(
        Role.CODE,
        "?any " + EN_DET + "?" + EN_READ + " code|sources|source|implementation|wiring|diff|change",
        EN_DET + "code|sources shown|reviewed",
        "this|the pr|pull ?request");
    words.put(
        Role.PLACE,
        "here|alone|themselves|above|below|so ?far",
        "in this|the ?pull pr|request|change|diff");
    words.put(
        Role.NO_FILE,
        "no " + EN_READ + " file|files|line|lines|code|name|names",
        "none|neither|nothing of|in|among ?the changed|listed|modified|declared|added files|names",
        "nothing in the files listed");
    words.put(Role.SHOWS, EN_SHOW + "|implement|implements");
    words.put(
        Role.FILES_DENY,
        "do|does|did not " + EN_SHOW,
        "show|shows|declare|declares no|nothing|neither");
    words.put(
        Role.CODE_DENIES,
        "do|does|did not declare|evidence|bear",
        "declare|declares no|nothing|neither");
    words.put(Role.TREAT, "treat|read|take|regard|consider|view");
    words.put(
        Role.TREATED,
        "is|are|should|must|can|may|to ?only ?best ?be treated|read|taken|regarded|considered|viewed");
    words.put(Role.AS, "as");
    words.put(Role.COPULA, EN_BE + "|be");
    words.put(Role.ONLY, "only|just|merely|solely|purely|simply|alone");
    var only = "?only|just|merely|solely|purely|simply ";
    var intents = "intent|intention|intentions|claim|claims|statement|word";
    words.put(
        Role.INTENT,
        only + "?the|an " + EN_OWNERS + " ?stated|declared|own " + intents + " ?only|alone",
        only + "?the|an ?" + EN_OWNERS + " stated|declared intent|intention ?only|alone");
    words.put(Role.UNCONFIRMED_WORD, "unconfirmed|unverified");
    words.put(
        Role.IMPERSONAL,
        "it is|remains unconfirmed|unverified whether|that|if|how",
        "it is|was not shown|confirmed|verified|evident whether|that|if|how",
        "it cannot be confirmed|verified|shown ?from ?the ?changed ?files whether|that|if|how");
    words.put(Role.REASON, "which|since|because|as|:");
    words.put(
        Role.SECOND_PREDICATE,
        "?, and is|are|should|must|remains|remain|stays|so|therefore ?is|are|listed|reported");
    words.put(
        Role.SEE,
        "see ?the ?linked-issue|linked|description|description_gaps|gaps",
        "as noted|listed|reported in|under|below",
        "per ?the ?description gaps");
    words.put(
        Role.CHANGE,
        "the|this change|pull|pr|patch|code|implementation|diff",
        "the|this changed|new|added|shipped code|sources|implementation");
    words.put(
        Role.REVIEW,
        "the ?verified|computed|earlier|prior|shown|reviewed review|findings|finding|material"
            + "|evidence");
    return words.phrases;
  }

  private static final String PT_DET = "?a|o|as|os|essa|esse|esta|este ";
  private static final String PT_SOURCE_NOUN =
      "descricao|titulo|corpo|issue|ticket|autor|autora|pr";
  private static final String PT_OF_PR = " ?do|da ?pr|pull ?request ?# ";
  private static final String PT_ALSO = "?tambem|ainda ";
  private static final String PT_STATES =
      "diz|dizem|afirma|afirmam|declara|descreve|menciona|promete|pede|exige|solicita|alega|lista"
          + "|cita";
  private static final String PT_BE = "e|sao|esta|estao|foi|foram|fica|ficam|ficou";
  private static final String PT_CONFIRMED = endings("confirmad");
  private static final String PT_PROVEN = "|" + endings("verificad", "comprovad");
  private static final String PT_SHOWN =
      PT_CONFIRMED
          + PT_PROVEN
          + "|"
          + endings("mostrad", "demonstrad", "evidenciad", "respaldad", "sustentad", "declarad");
  private static final String PT_SHOW =
      "mostra|mostram|declara|declaram|confirma|confirmam|evidencia|evidenciam|comprova|comprovam"
          + "|indica|indicam";

  /** The Portuguese words, read in a pt-BR review beside the English ones. */
  static final HedgeLexicon PORTUGUESE = new HedgeLexicon(portuguese());

  private static Map<Role, Phrases> portuguese() {
    var words = new Words(Set.of("ainda", "tambem", "diretamente", "explicitamente", "claramente"));
    words.put(
        Role.OPENER,
        "note|observe que",
        "vale notar|observar que",
        "ja|so|sendo que",
        "mas|porem|contudo|entretanto|e|embora|enquanto|pois|porque|como|entao",
        ",");
    words.put(Role.CONTRAST, "mas|porem|embora|enquanto");
    words.put(
        Role.JOINER, "mas|porem|contudo|embora|enquanto|e|pois|porque|ja|so|que|entretanto|entao");
    words.put(Role.CONDITION, "quando|se|caso|apos|depois|antes");
    words.put(Role.BOUND_CONCESSION, "embora|enquanto|como|ja|pois|porque");
    words.put(
        Role.DETERMINER,
        "a|o|as|os|essa|esse|essas|esses|esta|este|estas|estes|tal|tais|cada|sua|seu|suas|seus|um"
            + "|uma|varios|varias|outros|outras");
    words.put(Role.PRONOUN, "isso|isto|ela|ele|elas|eles|que");
    words.put(Role.ANAPHOR, "isso|isto|essa|esse|essas|esses|esta|este|estas|estes");
    words.put(
        Role.SUBORDINATE,
        "que|quando|se|caso|onde|cujo|cuja|enquanto|embora|porque|antes|depois|sao|foi|foram");
    words.put(Role.ARTICLE, "o|os|essa|esse|essas|esses|um|uma");
    words.put(
        Role.PREPOSITION, "de|da|do|das|dos|em|no|na|nos|nas|com|para|por|pelo|pela|e|ou|sobre");
    words.put(Role.RELATIVE, "que");
    words.put(
        Role.REPORT,
        PT_DET + PT_SOURCE_NOUN + PT_OF_PR + PT_ALSO + PT_STATES,
        "segundo|conforme a|o " + PT_SOURCE_NOUN,
        "de acordo com a|o " + PT_SOURCE_NOUN);
    words.put(Role.REPORT_ON, "ela|ele " + PT_ALSO + PT_STATES);
    words.put(
        Role.CLAIM,
        PT_DET
            + "alegacao|alegacoes|afirmacao|afirmacoes|promessa|promessas da|do|na|no "
            + "descricao|issue|autor|autora|pr ?do|da ?pr|pull ?request ?#");
    words.put(Role.CLAIM_LINK, "de|que|sobre|,");
    words.put(Role.CLAIM_NOUN, "alegacao|alegacoes|afirmacao|afirmacoes|promessa|promessas");
    words.put(Role.CLAIMED, endings("descrit", "alegad", "afirmad", "prometid", "mencionad"));
    words.put(Role.DESCRIBED, endings("descrit"));
    words.put(
        Role.UNCONFIRMED,
        "nao " + PT_BE + " " + PT_CONFIRMED,
        "nao pode|podem|pode ser " + PT_CONFIRMED + PT_PROVEN,
        "segue|seguem|permanece|permanecem|continua|continuam|fica|ficam|esta|estao nao "
            + PT_CONFIRMED,
        PT_BE + "|segue|permanece|continua sem confirmacao");
    words.put(Role.UNCONFIRMABLE, "nao pode|podem ser " + PT_CONFIRMED + PT_PROVEN);
    words.put(
        Role.UNSHOWN,
        "nao " + PT_BE + " " + PT_SHOWN,
        "nao aparece|aparecem|consta|constam",
        "nao pode|podem ser " + PT_SHOWN);
    words.put(Role.UNSHOWN_PARTICIPLE, "nao " + PT_SHOWN);
    words.put(Role.BY, "pelo|pelos|pela|pelas");
    words.put(Role.IN, "no|nos|na|nas|entre", "a partir do|dos|da|das", "com base no|nos|na|nas");
    var files = endings("alterad", "modificad", "listad", "declarad", "adicionad", "revisad");
    words.put(
        Role.FILES,
        "?os|as|dos|nos ?proprios arquivos|nomes " + files,
        "?os ?nomes declarados ?dos|nos|pelos arquivos " + files,
        "?a lista de|dos arquivos " + files);
    words.put(Role.FILE_LIST, "?a lista de|dos arquivos " + files);
    words.put(
        Role.CODE,
        "?o|a ?proprio codigo|diff|implementacao ?" + files + "|" + endings("mostrad"),
        "?a|as|esta mudanca|mudancas|alteracao|alteracoes",
        "?o|este pr|pull ?request");
    words.put(Role.PLACE, "aqui|acima|abaixo", "neste|nesta|no|na pr|pull|mudanca|diff ?request");
    words.put(
        Role.NO_FILE,
        "nenhum ?dos arquivo|arquivos|nome|nomes " + files,
        "nada em|nos ?os arquivos " + files);
    words.put(Role.SHOWS, PT_SHOW + "|implementa|implementam");
    words.put(Role.FILES_DENY, "nao " + PT_SHOW);
    words.put(Role.CODE_DENIES, "nao declara|evidencia|comprova");
    words.put(
        Role.TREAT,
        "trate|trate-a|trate-o|trate-as|trate-os|considere|considere-a|considere-o|leia-a|leia-o"
            + "|leia");
    words.put(
        Role.TREATED,
        "e|sao|deve|devem|pode ?ser " + endings("tratad", "considerad", "lid", "entendid"));
    words.put(Role.AS, "como");
    words.put(Role.COPULA, PT_BE);
    words.put(Role.ONLY, "apenas|somente|so|meramente");
    var only = "?apenas|somente|so|meramente ";
    words.put(
        Role.INTENT,
        only
            + "?a|uma|o intencao|alegacao|afirmacao|proposta ?declarada|expressa do|da"
            + " autor|autora|descricao|pr ?apenas|somente",
        only + "?a|uma intencao declarada ?apenas|somente");
    words.put(Role.UNCONFIRMED_WORD, "nao " + PT_CONFIRMED + PT_PROVEN);
    words.put(
        Role.IMPERSONAL,
        "nao e|foi possivel confirmar|verificar|comprovar ?pelos|nos ?arquivos ?alterados que|se");
    words.put(Role.REASON, "que|pois|porque|ja|:");
    words.put(
        Role.SECOND_PREDICATE, "?, e deve|devem|permanece|permanecem|segue|seguem|consta|constam");
    words.put(Role.SEE, "ver|veja|conforme ?as lacunas");
    words.put(
        Role.CHANGE,
        "a|o|esta|este mudanca|alteracao|pr|pull|codigo|implementacao",
        "o codigo alterado");
    words.put(Role.REVIEW, "a|os revisao|achados|material|evidencia");
    return words.phrases;
  }

  /** Where the longest phrase of {@code role} starting at word {@code at} ends; -1 for none. */
  int end(Role role, PlainWords words, int at) {
    var known = phrases.get(role);
    return known == null || at < 0 || at >= words.size() ? -1 : known.end(words, at);
  }

  /** The four forms of each Portuguese participle, as alternatives: "mostrado|mostrada|…". */
  private static String endings(String... stems) {
    return Stream.of(stems)
        .flatMap(stem -> Stream.of("o", "a", "os", "as").map(stem::concat))
        .collect(Collectors.joining("|"));
  }

  /** The phrases of one language as they are listed. */
  private record Words(Set<String> fillers, Map<Role, Phrases> phrases) {

    Words(Set<String> fillers) {
      this(fillers, new EnumMap<>(Role.class));
    }

    void put(Role role, String... shapes) {
      phrases.put(role, Phrases.of(fillers, shapes));
    }
  }
}
