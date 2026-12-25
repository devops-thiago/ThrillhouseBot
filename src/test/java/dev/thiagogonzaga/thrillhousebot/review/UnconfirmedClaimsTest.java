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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.text.Normalizer;
import java.time.Duration;
import java.util.List;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What {@link UnconfirmedClaims} cuts from a purpose and what it leaves (#1703). */
class UnconfirmedClaimsTest {

  /** Whole sentences the summary call posted on ThrillhouseBot-test, rounds 19 to 21. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description's claim that the fridge monitor retries a failed probe read three"
            + " times is not shown by the changed files' declared names; treat it as the author's"
            + " stated intent only.",
        "Note that the description's claimed retry with exponential backoff is unconfirmed by"
            + " the declared code, which only declares a send path on the sink.",
        "Per the description, it is meant to send codes to riders by SMS, limit codes per"
            + " rider, sweep expired codes, load dock inventory from a fleet API, and support a"
            + " --dry-run flag — though much of that is unconfirmed by the implementation.",
        "The author also claims a JSON audit file of denied scans, which the changed files'"
            + " declared names do not show.",
        "The author also claims every decision is written to an audit log; no changed file"
            + " declares code that writes one.",
        "The author states the service sends codes to riders by SMS and supports a --dry-run"
            + " flag; the changed files do not show argument parsing, and the review found the"
            + " notification path only prints to stdout, so those claims are unconfirmed.",
        "The description additionally claims browser-side caching of reminders for five"
            + " minutes on refresh; the changed code declares no such cache.",
        "The description additionally claims failed alert deliveries are retried up to three"
            + " times with exponential backoff, though no changed file declares anything that"
            + " performs such retries.",
        "The description also claims a structured JSON audit log of allocation decisions; no"
            + " changed file declares any audit logging, so that remains unconfirmed.",
        "The description also claims members receive a weekly digest of their queue positions;"
            + " no changed file declares anything that builds or sends such a digest, so that email"
            + " behavior is unconfirmed.",
        "The description further states a weekly digest email and describes a retry behaviour,"
            + " but no changed file in the list of changed files declares code that builds or sends"
            + " a weekly digest.",
        "The description's claim that failed payment lookups are retried with backoff before a"
            + " household is skipped is the author's statement; no changed file declares such a"
            + " retry.",
        "The description's claim that failed payment lookups are retried with backoff is"
            + " unsupported by any added code.",
        "The description's claims about texting owners are not borne out by the change:"
            + " nothing in the shipped application constructs SmsReminderSender or calls"
            + " notifyOwners.",
        "The linked issue #282 also asks for a 10-minute dock lock after failed codentries,"
            + " which no changed file declares."
      })
  void aPostedSentenceThatOnlyHedgesAClaimIsCutWhole(String sentence) {
    assertEquals("Adds a queue.", left("Adds a queue. " + sentence));
  }

  /** The other shapes of a sentence that says nothing but that a claim is not backed. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The issue asks for a page, but the page is not shown in the changed files.",
        "The description claims a retry; but (the retry is unconfirmed by the files listed).",
        "The described retry is unconfirmed, and the described backoff is unconfirmed.",
        "The described retry is unconfirmed, and no changed file declares one.",
        "The description says the service retries, but it could not be verified.",
        "Per issue #12, the service retries; this cannot be confirmed.",
        "According to the description, the service retries, but this can not be confirmed.",
        "The description's retry is not shown in the changed files.",
        "The changed files do not show the author's retry.",
        "The description's claim that it polls, retries and logs is unconfirmed.",
        "The issue asks for a page, and the claimed retry is unconfirmed.",
        "Still (the described retry is unconfirmed).",
        "The described retry is unconfirmed as noted in the gaps.",
        "The description claims a retry that is not shown in the changed files.",
        "The findings show the queue leaks, but the retry is unconfirmed by the files listed.",
        "The description claims a retry — it also promises a digest — but no changed file"
            + " declares one.",
        "The description's claims about retries aren't borne out by the changed files.",
        "The issue asks for a digest, but it cannot be verified.",
        "The reviewed evidence does not show the retry the description claims.",
        "Although the description mentions a retry, it is not shown by the changed files.",
        "The description claims a retry that is not shown by the changed files.",
        "The description claims a retry not shown by the changed files.",
        "The description mentions a --dry-run flag that the changed files do not show.",
        "The pull request description says the service retries; this can't be confirmed.",
        "Whether the retry the description claims is implemented cannot be confirmed from the"
            + " changed files.",
        "It cannot be confirmed whether the retry the description claims exists.",
        "The retry is only the author's stated intent.",
        "The retry is the author's stated intent only.",
        "The linked issue's acceptance criterion on retries is not confirmed by the changed"
            + " files.",
        "What the description says about retries isn’t shown by the changed files.",
        "As the description says, the service retries, but the retry is unconfirmed by the"
            + " files listed.",
        "The claims in issue #12 about held seats cannot be confirmed.",
        "The PR description's promise of a retry remains unverified.",
        "The description’s claim of a retry is not borne out by the scan-decision code.",
        "The described retry is **not confirmed** by the changed files here.",
        "The described retry is unconfirmed by the files listed and is reported as a gap.",
        "The description says the service retries; treat it as unconfirmed.",
        "The description says the service retries, but this should be treated as unconfirmed"
            + " in the code.",
        "The described retry is unconfirmed, as noted in the gaps."
      })
  void aSentenceThatOnlyHedgesAClaimIsCutWhole(String sentence) {
    assertEquals("Adds a queue.", left("Adds a queue. " + sentence));
  }

  /** The clause that closes the sentence goes, and what the change does stays as written. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '\0',
      value = {
        "The description claims a retry but the worker sends once, and the retry is"
            + " unconfirmed by the files listed.|The description claims a retry but the worker"
            + " sends once.",
        "Adds a queue (in memory) with send(rows), but the described retry is"
            + " unconfirmed.|Adds a queue (in memory) with send(rows).",
        "The description claims a retry — the worker sends once – but the retry is"
            + " unconfirmed by the files listed.|The description claims a retry — the worker sends"
            + " once.",
        "The description's claim of a queue is met, but the described retry is"
            + " unconfirmed.|The description's claim of a queue is met.",
        "Adds a non‑blocking queue, but the author‘s stated retry is unconfirmed.|Adds a"
            + " non‑blocking queue.",
        "Adds a  queue -- the _described_ retry can't be confirmed.|Adds a  queue.",
        "Adds an SMS notifier and a CLI; the described retry is unconfirmed.|Adds an SMS"
            + " notifier and a CLI.",
        "Adds an SMS notifier and a CLI (the described backoff is unconfirmed).|Adds an SMS"
            + " notifier and a CLI.",
        "Adds a queue, although the described retry is not shown in the changed files.|Adds a"
            + " queue.",
        "Adds a queue but the described retry is unconfirmed|Adds a queue",
        "Adds a queue, but the described retry is unconfirmed by the files listed, and the"
            + " described backoff is not shown by the changed files.|Adds a queue.",
        "Adds a queue, but the retry is not shown by the changed files; it is the author's"
            + " stated intent only.|Adds a queue.",
        "Adds a queue; the retry should be read as the author's claim only.|Adds a queue.",
        "While the changed code adds a queue, the described retry is unconfirmed by the files"
            + " listed.|The changed code adds a queue.",
        "Adds **a queue**, but the described retry is **unconfirmed** by the files"
            + " listed.|Adds **a queue**.",
        "Adds a `queue`, but the `--dry-run` flag is unconfirmed by the files listed!|Adds a"
            + " `queue`!",
        "Adds a queue - the described retry is unconfirmed.|Adds a queue.",
        "Adds 1,000 rows at 10:30, but the described retry is unconfirmed.|Adds 1,000 rows at"
            + " 10:30.",
        "The author's stated intent matches this scope, though several claimed behaviors are"
            + " unconfirmed by the code (see description gaps).|The author's stated intent matches"
            + " this scope.",
        "The description also claims a retry, but the client is not wired into the service;"
            + " that claim is unconfirmed.|The description also claims a retry, but the client is"
            + " not wired into the service.",
        "Per the description, the service retries, and the change adds a queue, but the retry"
            + " is unconfirmed by the files listed.|Per the description, the service retries, and"
            + " the change adds a queue."
      })
  void aClosingHedgeIsCutFromAFact(String sentence, String facts) {
    assertEquals(facts, left(sentence));
  }

  /** The author's own subject, a claim reported without a hedge, quoted text and code. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The page is not shown in the changed files.",
        "The page is not shown in the code.",
        "The description's claim is the author's statement for tax.",
        "The description's claim that drafts are not shown by the list is met.",
        "Adds these parts:",
        "The described retry can be confirmed by the changed files.",
        "The described retry is shown by the changed files.",
        "The described retry is no longer unconfirmed.",
        "The description's claims are not unconfirmed.",
        "The description says rows expire, and this could be verified in the changed files.",
        "Sends one mail per issue; this cannot be confirmed.",
        "Shows the orders, and it lists the late ones; it cannot be verified.",
        "Adds a badge; the author's email is unverified.",
        "Shows the author's email, but it cannot be verified.",
        "As the issue asks, lists orders, which are unconfirmed.",
        "Treat retries as errors.",
        "Read one page at a time for a much lower load.",
        "Take care, as the described case is new.",
        "Treat it as the author's claim for tax.",
        "Treat it as unconfirmed.",
        "The description says guests pay later; treat it as unconfirmed until they do.",
        "No changed file has tests, as the issue asks.",
        "The issue asks for a field that is not shown in the code.",
        "The issue asks for a field that is not shown by default.",
        "The description's claim about a page that is not shown by the changed files holds.",
        "The description's claim that the queue works is met, and the booking is unconfirmed.",
        "The description's claim about retries is not confirmed by the worker that sends"
            + " them.",
        "The description's claim about retries is not confirmed by one of the nine workers"
            + " in the pool today.",
        "The description's claim is met.",
        "The author's claims page is not shown by the changed files panel.",
        "The label is only the author's claim for tax.",
        "The described rows are treated as drafts.",
        "The booking is treated as unconfirmed.",
        "The described signature is not verified.",
        "As the issue asks, the payment is not confirmed by the changed code.",
        "As the issue asks, that page is unconfirmed.",
        "The rows are not shown by the server.",
        "A page that the described job hides is unconfirmed.",
        "The page (a draft) is not shown by the changed files.",
        "Adds a note, which the issue asks for.",
        "Adds an SMS notifier and a command-line entry point.",
        "Marks unconfirmed bookings as expired after 15 minutes.",
        "The description says send now retries.",
        "Shows a warning that is not shown by default.",
        "Shows a banner for drafts, which are not shown by default.",
        "The page lists bookings that are unconfirmed.",
        "A booking is unconfirmed until the guest pays.",
        "The booking is unconfirmed.",
        "The claimed voucher cannot be confirmed twice.",
        "Adds a page for insurance claims; the claim is unconfirmed until a clerk signs it.",
        "Adds the tool library waitlist from issue ThrillhouseBot-test#289 with a cap of 20.",
        "Adds a screen that cuts a purpose sentence saying that a described claim is not shown"
            + " by the changed files.",
        "The new screen cuts sentences which say the described claim is unconfirmed.",
        "The screen cuts a claim that is not shown by the changed files.",
        "The tool warns the version bump is not shown by the changed files.",
        "Collapsed hunks are not shown by the diff viewer, as issue #12 asks.",
        "Renames are not shown in the list of changed files, as issue #12 asks.",
        "The issue asks for a view of files that are not shown in the list of changed files.",
        "The description field is not shown on mobile.",
        "Adds a product card; the description is not shown on small screens.",
        "Adds a product card, as the issue asks, but the title is not shown on small screens.",
        "The issue asks for a retry when a payment cannot be confirmed.",
        "Adds a retry for payments that cannot be confirmed.",
        "The description's claim that drafts are not shown is met by the new filter.",
        "The description's claim that drafts are not shown, as the issue asks, is met.",
        "The issue's request that drafts are not shown in the list drives the new filter.",
        "Shows \"The described retry is unconfirmed by the files listed\" as a banner.",
        "Adds the message “the claim is unconfirmed by the changed files” to the report.",
        "Prints `the described retry is unconfirmed by the files listed` on start.",
        "When the payment fails, the booking is not confirmed.",
        "If a row has no evidence, the described claim is unconfirmed.",
        "The author's stated intent is to speed up reads.",
        "Speeds up reads, which is the author's stated intent.",
        "Treats a tap as the user's intent.",
        "Records the label as the author's claim only.",
        "The description says X is slow, and the change adds a cache.",
        "The changed code does not show a warning for drafts, as issue #12 asks.",
        "The changed code does not verify the signature the issue asks for.",
        "No changed file has tests.",
        "The issue asks to hold the seat, so that booking is unconfirmed.",
        "The issue asks to hide drafts, but it is not shown.",
        "The issue states that guests cancel a booking, but it is unconfirmed.",
        "Adds `flag`, but `flag` is unconfirmed.",
        "Adds a verifier so the reported claim is confirmed by the diff.",
        "Treat it as a hint.",
        "The settings page says a device is unverified.",
        "The payment is not verified by the changed code, as issue #3 asks.",
        "Reads the user's description, and the described image is not shown to guests.",
        "The email address is unverified until the user clicks the link, as the issue asks.",
        "The issue asks that the account be locked while the email is unverified.",
        "As issue #4 asks, sends a reminder while the address is not verified.",
        "As issue #4 asks, sends a reminder, since the address is not verified.",
        "The issue describes a gate that is not confirmed, so the change adds a retry.",
        "A file listed in the manifest is not shown.",
        "Shows a badge; the requested booking is unconfirmed.",
        "The claims in the request's body are not verified by the gateway.",
        "The ticket's claims about roles are not verified by the gateway.",
        "The author's claim is not verified by the server.",
        "The request's claims about roles are not verified by the gateway, as issue #3 asks.",
        "The changed code shows no warning for drafts, as issue #12 asks.",
        "The changed code does not back up old rows, as the issue asks.",
        "Adds a diff view; the diff shows no whitespace changes, as issue #12 asks.",
        "The claimed voucher is not verified in the code.",
        "Reads the token's claims; those claims are not verified.",
        "Checks the token, whose claims are unverified.",
        "As issue #3 asks, reads the token, and these claims are unverified until the gateway"
            + " answers.",
        "The described retry (three attempts) runs in a worker."
      })
  void aSentenceThatHedgesNoClaimIsKept(String sentence) {
    var summary = answer(sentence);

    assertSame(summary, screened(summary, ReviewLanguage.ENGLISH));
    assertSame(summary, screened(summary, ReviewLanguage.PT_BR));
  }

  /**
   * Left as written though they hold a hedge: a fact follows it, only part of the claim is hedged,
   * or a cut would leave a parenthesis open.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The described retry is unconfirmed by the files listed, since the change adds a"
            + " button.",
        "The described retry is unconfirmed by the files listed, so failures are resent by hand.",
        "The described retry is unconfirmed by the files listed, but the change adds a queue"
            + " and a worker.",
        "The described retry is unconfirmed by the files listed; the change adds a queue.",
        "The described retry is unconfirmed by the files listed, so the change adds a resend"
            + " button.",
        "The author's claims about paging are not borne out by the declared code, and several"
            + " settings are never applied.",
        "The author's claims about polling are only partly borne out by the changed files.",
        "Adds rows (with a seed, but the described retry is unconfirmed).",
        "Adds **a queue, but the described retry is unconfirmed**.",
        "When the queue is empty, the described retry is unconfirmed by the files listed."
      })
  void aHedgeThatCannotBeCutCleanlyIsKept(String sentence) {
    var summary = answer(sentence);

    assertSame(summary, screened(summary, ReviewLanguage.ENGLISH));
  }

  /** A pt-BR review is read in Portuguese, an accent composed or not; an English one is not. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '\0',
      value = {
        "A alegação da descrição de que o monitor tenta três vezes não é mostrada pelos"
            + " arquivos alterados; trate-a apenas como a intenção declarada do autor.|",
        "Adiciona um notificador por SMS, mas a flag em si não é confirmada pelos arquivos"
            + " listados.|Adiciona um notificador por SMS.",
        "A descrição diz que o serviço envia SMS e aceita --dry-run; o código alterado mostra"
            + " um módulo de notificação, mas a flag em si não é confirmada pelos arquivos"
            + " listados.|A descrição diz que o serviço envia SMS e aceita --dry-run; o código"
            + " alterado mostra um módulo de notificação.",
        "Adiciona uma fila; a nova tentativa descrita não está confirmada.|Adiciona uma fila.",
        "A descrição também promete um resumo semanal, que nenhum arquivo alterado declara.|",
        "A descrição promete um resumo semanal; nenhum arquivo alterado declara nada que o"
            + " envie.|",
        "A descrição pede um limite, mas isso não pode ser confirmado.|",
        "Não é possível confirmar pelos arquivos alterados que a nova tentativa descrita"
            + " existe.|"
      })
  void aPortugueseHedgeIsCut(String sentence, String facts) {
    var kept = facts == null ? "" : " " + facts;
    for (var form : List.of(Normalizer.Form.NFC, Normalizer.Form.NFD)) {
      var summary = answer(Normalizer.normalize("Adiciona um cache. " + sentence, form));

      assertEquals(
          Normalizer.normalize("Adiciona um cache." + kept, form),
          screened(summary, ReviewLanguage.PT_BR).prPurpose());
      assertSame(summary, screened(summary, ReviewLanguage.ENGLISH));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Embora o código adicione uma fila, a nova tentativa descrita não é confirmada pelos"
            + " arquivos listados.",
        "Marca reservas não confirmadas como expiradas após 15 minutos.",
        "A reserva não está confirmada.",
        "Mostra um aviso que não é mostrado por padrão.",
        "A descrição diz que o envio agora tenta de novo.",
        "Adiciona a lista de espera da issue #289.",
        "Mostra a descrição do produto, que não aparece no celular.",
        "A issue pede uma nova tentativa quando o pagamento não pode ser confirmado.",
        "Adiciona uma página de alegações; a alegação não é confirmada até a assinatura.",
        "As telas não são mostradas pelo código, como a issue pede."
      })
  void aPortugueseSentenceThatHedgesNoClaimIsKept(String sentence) {
    for (var form : List.of(Normalizer.Form.NFC, Normalizer.Form.NFD)) {
      var summary = answer(Normalizer.normalize(sentence, form));

      assertSame(summary, screened(summary, ReviewLanguage.PT_BR));
    }
  }

  /** A period inside a code span or a quote ends no sentence, and neither is read. */
  @Test
  void codeAndQuotesAreNotRead() {
    for (var purpose :
        List.of(
            "Prints `ok. The described retry is unconfirmed by the files listed.` on start.",
            "Adds a page.\n```\nThe described retry is unconfirmed by the files listed.\n```\nDone.",
            "```\nrun\n\n- The described retry is unconfirmed\n```",
            "Shows \"Hold on. The described retry is unconfirmed by the files listed.\" once.")) {
      var summary = answer(purpose);

      assertSame(summary, screened(summary, ReviewLanguage.ENGLISH), purpose);
    }
  }

  /** The breaks around a cut stay, and a list item is read without the lines around it. */
  @Test
  void aCutKeepsParagraphsAndListItems() {
    assertEquals(
        "Adds a queue.\n\nAdds a worker.",
        left(
            "Adds a queue. The described retry is unconfirmed by the files listed.\n\nAdds a"
                + " worker."));
    assertEquals(
        "- Adds a queue\n- Adds a worker",
        left(
            "- Adds a queue\n- The described retry is unconfirmed by the files listed\n- Adds a"
                + " worker"));
    assertEquals(
        "Adds a queue.\n\n- Adds a worker",
        left(
            "Adds a queue.\n\n- The described retry is unconfirmed by the files listed\n\n- Adds"
                + " a worker"));
    assertEquals(
        "- Adds a queue\r\n- Adds a worker",
        left(
            "- Adds a queue\r\n- The described retry is unconfirmed by the files listed\r\n- Adds"
                + " a worker"));
    assertEquals(
        "Adds a queue\r\nand a worker.",
        left("Adds a queue\r\nand a worker, but the described retry\r\nis unconfirmed."));
    assertEquals(
        "Adds a queue.",
        left("Adds a queue. \n- The described retry is unconfirmed by the files listed"));
    assertEquals(
        "1. Adds a queue.",
        left("1. Adds a queue.\n2. The described retry is unconfirmed by the files listed."));
    assertEquals(
        "Adds a queue\nand a worker.",
        left(" Adds a queue\nand a worker, but the described retry is unconfirmed. "));
  }

  /** A purpose cut whole is blank, which the round shows as a purpose any screen emptied. */
  @Test
  void aPurposeOfHedgesAloneIsEmptied() {
    var cuts = PurposeCuts.quiet();
    var summary = answer("The described retry is unconfirmed by the files listed.");

    assertEquals("", UnconfirmedClaims.screen(summary, cuts, "").prPurpose());
    assertTrue(cuts.leadCut());
  }

  @Test
  void nothingToReadIsReturnedAsItIs() {
    assertNull(screened(null, ""));
    for (var purpose : new String[] {null, "", " ", " Adds a queue. \n"}) {
      var summary = answer(purpose);
      assertSame(summary, screened(summary, ""));
    }
  }

  /** Only the purpose is read: the gap asks for the very wording the purpose loses. */
  @Test
  void theOtherFieldsAreNotRead() {
    var hedge = "The described retry is unconfirmed by the files listed.";
    var summary =
        answer("Adds a queue. " + hedge).toBuilder()
            .overallAssessment(hedge)
            .descriptionGaps(List.of(hedge))
            .build();

    var screened = screened(summary, "");

    assertEquals("Adds a queue.", screened.prPurpose());
    assertEquals(hedge, screened.overallAssessment());
    assertEquals(List.of(hedge), screened.descriptionGaps());
  }

  /** A cut is logged by its place, and a lead that lost only its closing clause still leads. */
  @Test
  void aCutIsLoggedByItsPlaceAndNeverByItsText() {
    try (var log = CapturedLog.of(UnconfirmedClaims.class)) {
      var cuts = PurposeCuts.logged();
      var summary =
          answer(
              "Adds a queue, but the described retry is unconfirmed. The described backoff is"
                  + " unconfirmed.");

      assertEquals("Adds a queue.", UnconfirmedClaims.screen(summary, cuts, "").prPurpose());

      assertFalse(cuts.leadCut());
      assertEquals(
          List.of(
              "Claim screen cut purpose the closing clause of sentence 1 of 2: UnconfirmedClaims",
              "Claim screen cut purpose sentence 2 of 2: UnconfirmedClaims"),
          log.at(Level.INFO));
      UnconfirmedClaims.screen(summary, PurposeCuts.quiet(), "");
      assertEquals(2, log.at(Level.INFO).size());
    }
  }

  /** Sentences of tens of thousands of words, each shaped to make a reader start over. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "the described retry, ",
        "the description's claim that ",
        "the description's claim, ",
        "which no changed file declares, ",
        "the description says that ",
        "is not shown by the changed files and ",
        "the described retry is unconfirmed, ",
        "; the described retry is unconfirmed (",
        "\"",
        "((((",
        "\n- "
      })
  void aVeryLongSentenceIsReadInTime(String part) {
    var summary = answer("Adds a queue, " + part.repeat(4_000) + "and a worker.");

    assertTimeoutPreemptively(
        Duration.ofSeconds(10), () -> screened(summary, ReviewLanguage.PT_BR));
  }

  private static String left(String purpose) {
    return screened(answer(purpose), ReviewLanguage.ENGLISH).prPurpose();
  }

  private static ReviewResponse.Summary screened(ReviewResponse.Summary summary, String language) {
    return UnconfirmedClaims.screen(summary, PurposeCuts.quiet(), language);
  }

  private static ReviewResponse.Summary answer(String purpose) {
    return ReviewResponse.Summary.builder().prPurpose(purpose).build();
  }
}
