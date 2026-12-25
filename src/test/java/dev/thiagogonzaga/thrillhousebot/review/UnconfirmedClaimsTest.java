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
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.text.Normalizer;
import java.time.Duration;
import java.util.List;
import java.util.logging.Level;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What {@link UnconfirmedClaims} cuts from a purpose and what it leaves (#1703). */
class UnconfirmedClaimsTest {

  /** Sentences the summary call posted on ThrillhouseBot-test in rounds 19 to 21, then others. */
  private static final String WHOLE =
      """
      The description's claim that the fridge monitor retries a failed probe read three times is not shown by the changed files' declared names; treat it as the author's stated intent only.
      Note that the description's claimed retry with exponential backoff is unconfirmed by the declared code, which only declares a send path on the sink.
      Per the description, it is meant to send codes to riders by SMS, limit codes per rider, sweep expired codes, load dock inventory from a fleet API, and support a --dry-run flag — though much of that is unconfirmed by the implementation.
      The author also claims a JSON audit file of denied scans, which the changed files' declared names do not show.
      The author also claims every decision is written to an audit log; no changed file declares code that writes one.
      The description additionally claims browser-side caching of reminders for five minutes on refresh; the changed code declares no such cache.
      The description additionally claims failed alert deliveries are retried up to three times with exponential backoff, though no changed file declares anything that performs such retries.
      The description also claims a structured JSON audit log of allocation decisions; no changed file declares any audit logging, so that remains unconfirmed.
      The description also claims that payment lookups retry with backoff, which no changed file evidences.
      The linked issue #282 also asks for a 10-minute dock lock after failed codentries, which no changed file declares.
      The description's claimed three-attempt retry behavior with exponential backoff and jitter is unconfirmed by the declared code.
      Based on the changed files, the description's claim that the monitor retries is not shown.
      Judging by the changed files, the description's claim about the monitor is not confirmed.
      From the changed files alone, the described retry cannot be confirmed.
      In addition, the described retry is unconfirmed by the files listed.
      However, the described retry is **unconfirmed** by the files listed.
      The described retry is not borne out by the diff (see description gaps).
      The description says it polls; those claims are unconfirmed.
      The issue’s claim of a retry is not confirmed by the changed files, and the retry is only the author’s stated intent.
      The retry is the author's stated intent only.
      The author's claims about polling and once-per-excursion alerts by mail are not confirmed by the changed files.
      The author's claimed three-attempt retry behavior with exponential backoff and jitter is unconfirmed by the declared code.
      The issue's claim that every denied scan is appended to a log is unconfirmed.
      The issue's claimed three-attempt retry behavior with exponential backoff and jitter is unconfirmed by the diff.
      The description's claims of webhook retry and of delivery to every guest are not borne out by the changed files.
      The described retries are not shown by the changed files.
      The described retry is not shown in the changed files.
      The described retry cannot be confirmed from the changed files.
      The retry is not shown by the changed files.
      The author states that it retries, which no changed file declares.
      The description says it retries; no changed file declares it.
      The description says reminders are sent before a booking; no changed file declares anything that sends them.
      The description claims a retry, and no changed file declares it.
      The description claims a retry, though that claim is unconfirmed.
      The description claims a retry and a digest, so those claims remain unconfirmed.
      The description claims a retry, but this cannot be confirmed.
      The description claims a retry, but it is not shown by the changed files.
      The description claims a retry, but much of that is unconfirmed.
      Per the description, the service retries, but that is unconfirmed.
      The description claims a retry, but the retry is not shown by the changed files' declared names, so treat it as the author's stated intent.
      """;

  /** A sentence and what is left of it, parted by "=>". */
  private static final String CLOSING =
      """
      The description says the service sends codes to riders by SMS and supports a --dry-run flag; the changed code shows a notification module and a command-line entry point, but the flag itself is unconfirmed by the files listed. => The description says the service sends codes to riders by SMS and supports a --dry-run flag; the changed code shows a notification module and a command-line entry point.
      Per the author's description, the board shows upcoming reminders; the code layout bears out the feed-backed board structure, though several described behaviours are not evidenced in the diff (see description gaps). => Per the author's description, the board shows upcoming reminders; the code layout bears out the feed-backed board structure.
      Adds a queue, but based on the files listed, the described retry is unconfirmed. => Adds a queue.
      Adds a queue; in addition, the described retry is unconfirmed by the files listed. => Adds a queue.
      As issue #12 asks, adds an SMS notifier and a CLI, but the described retry is unconfirmed. => As issue #12 asks, adds an SMS notifier and a CLI.
      Per issue #12, adds a queue; the described retry is unconfirmed by the files listed. => Per issue #12, adds a queue.
      As described in issue #12, adds a queue, but the described retry is unconfirmed. => As described in issue #12, adds a queue.
      According to the description, this change adds a queue, but the described retry is unconfirmed. => According to the description, this change adds a queue.
      The issue asks for a queue, which this change adds, but the described retry is unconfirmed. => The issue asks for a queue, which this change adds.
      The issue asks for a queue, and this change adds it, but the described retry is unconfirmed. => The issue asks for a queue, and this change adds it.
      Adds a queue, but the described retry is unconfirmed, and the described backoff is not shown by the changed files. => Adds a queue.
      Adds a CLI (in memory) that polls, sorts, and sends rows (the described backoff is unconfirmed). => Adds a CLI (in memory) that polls, sorts, and sends rows.
      Adds a queue but the described retry is unconfirmed => Adds a queue
      Adds a queue -- but the described retry is unconfirmed. => Adds a queue.
      Adds a queue – though the described retry is unconfirmed. => Adds a queue.
      Adds **a queue**, but the described retry is **unconfirmed** by the files listed. => Adds **a queue**.
      Adds a `queue, but` type, but the `--dry-run` flag is unconfirmed by the files listed! => Adds a `queue, but` type!
      The author's stated intent is broad; this change adds a queue, although several claimed behaviors are unconfirmed. => The author's stated intent is broad; this change adds a queue.
      As the description says, adds a queue, but the described retry is unconfirmed. => As the description says, adds a queue.
      Per the description, adds a queue, but the described retry is unconfirmed. => Per the description, adds a queue.
      The pull request holds a queue, but the described retry is unconfirmed. => The pull request holds a queue.
      The changed files hold a queue, but the described retry is unconfirmed. => The changed files hold a queue.
      Introduces a queue, but the described retry is unconfirmed. => Introduces a queue.
      Implements a queue, but the described retry is unconfirmed. => Implements a queue.
      Removes a queue, but the described retry is unconfirmed. => Removes a queue.
      Replaces a queue, but the described retry is unconfirmed. => Replaces a queue.
      Updates a queue, but the described retry is unconfirmed. => Updates a queue.
      Fixes a queue, but the described retry is unconfirmed. => Fixes a queue.
      Refactors a queue, but the described retry is unconfirmed. => Refactors a queue.
      Moves a queue, but the described retry is unconfirmed. => Moves a queue.
      """;

  /** What the review of the first version found cut or broken, and a hedge no rule reads. */
  private static final String DOUBTFUL =
      """
      Since the change adds a queue, the described retry is unconfirmed by the files listed.
      Although the change adds a queue, the described retry is unconfirmed.
      Although the change adds a queue; the described retry is unconfirmed.
      Adds a queue, a worker and docs; the described retry, the described backoff and the described digest are unconfirmed.
      Adds a queue; the worker, but the described retry is unconfirmed.
      Adds a queue; it is fast; the described retry is unconfirmed.
      Adds a queue, a worker, and the described retry is unconfirmed by the files listed.
      Adds a queue and (the described retry is unconfirmed).
      Adds a queue, — but the described retry is unconfirmed.
      Adds a queue, and (as noted) the described retry is unconfirmed.
      Adds _a queue, but the described retry is unconfirmed_.
      Adds __a queue, but the described retry is unconfirmed__.
      Adds ~~a queue, but the described retry is unconfirmed~~.
      Adds [a queue, but the described retry is unconfirmed](https://x.y).
      Adds <b>a queue, but the described retry is unconfirmed</b>.
      Adds 'a queue, but the described retry is unconfirmed'.
      Adds rows (with a seed, but the described retry is unconfirmed).
      **The described retry is unconfirmed by the files listed; it stays.
      _The described retry is unconfirmed by the files listed.
      The described retry is unconfirmed by the files listed, but the change adds a queue.
      The described retry is unconfirmed by the files listed, so failures are resent by hand.
      The described retry is unconfirmed by the files listed; the change adds a queue.
      The description says it adds a queue, the diff adds the worker, but the retry is unconfirmed by the files listed.
      The issue asks for a queue and the change adds one, but the described retry is unconfirmed.
      The issue asks for a queue, and the worker now sends mail through it, but the described retry is unconfirmed.
      The author's claims about polling are only partly borne out by the changed files.
      As the issue asks, removes the singletons; the new code declares no static state.
      The description says the change is documentation only; the changed files show no code changes.
      As issue #4 asks, holds an order while the promised date is unconfirmed.
      As issue #4 asks, holds an order; the promised date is unconfirmed.
      The described parcel is unconfirmed and stays in the depot.
      The issue asks for a screen that cuts a claim not shown by the changed files.
      The issue asks for a linter that reports an import, which no changed file declares.
      Adds a warning shown when, after the scan, the described claim is unconfirmed.
      Adds a claim checker: a described behaviour is unconfirmed when no changed file declares it.
      Adds a warning — the described claim is unconfirmed — to the summary.
      Stops the summary from saying that, for example, the described retry is unconfirmed by the files listed.
      As the issue asks, lists insurance claims, and those claims are unconfirmed.
      As the issue asks, hides generated files, which are not shown in the diff.
      As issue #9 asks, collapses lock files, so that the lock files are not shown by the code.
      As the issue asks, the check fails unless a file is changed, and no changed file declares it.
      That remains unconfirmed.
      No changed file declares a queue; that remains unconfirmed.
      Adds a queue - the described retry is unconfirmed by the files listed.
      No changed file declares it.
      Treat it as the author's stated intent only.
      See the described retry.
      """;

  /** Ordinary purposes on confirmation, claims, issues, descriptions, visibility and listings. */
  private static final String ORDINARY =
      """
      Adds an SMS notifier and a command-line entry point.
      Marks unconfirmed bookings as expired after 15 minutes.
      The description says send now retries.
      Shows a warning that is not shown by default.
      Shows a banner for drafts, which are not shown by default.
      The page lists bookings that are unconfirmed.
      A booking is unconfirmed until the guest pays.
      The booking is unconfirmed.
      Sends a reminder when a booking cannot be confirmed.
      Adds a retry for payments that cannot be confirmed.
      Adds a confirmation page; an order is not confirmed until the bank answers.
      Adds a queue, but orders are not confirmed until the bank answers.
      The payment is not confirmed by the bank.
      The email address is unconfirmed until the user clicks the link, as the issue asks.
      Confirms a booking in one step, but the deposit is unconfirmed.
      Adds a badge for guests whose email is unconfirmed.
      The described retry can be confirmed by the changed files.
      The described retry is shown by the changed files.
      The described retry is no longer unconfirmed.
      The description says rows expire, and this could be confirmed in the changed files.
      Adds OAuth support; the token's claims are not verified.
      Validates the ID token, whose claims are not confirmed by the server until the user signs in.
      The claims in the request's body are not verified by the gateway.
      The ticket's claims about roles are not verified by the gateway.
      Adds a claims page for insurance; the claim is unconfirmed until a clerk signs it.
      Adds a claims page for insurance, and the author's claims are not shown by default.
      The description's claims table shows which claims are unconfirmed.
      The issue's claim form is not confirmed by the adjuster.
      The claimed voucher cannot be confirmed twice.
      Releases the claimed seat, but the claimed seat is unconfirmed.
      The description's claim is met.
      The description's claim that drafts are not shown is met by the new filter.
      The description's claim that drafts are not shown, as the issue asks, is met.
      The description's claim that the queue works is met, and the booking is unconfirmed.
      Adds the tool library waitlist from issue ThrillhouseBot-test#289 with a cap of 20.
      Closes issue #12 by adding a queue.
      The issue asks for a retry when a payment cannot be confirmed.
      The issue asks to hold the seat, so that booking is unconfirmed.
      The issue states that guests cancel a booking, but it is unconfirmed.
      The issue asks for a cap, but the cap is not declared.
      As issue #12 asks, the claims page shows new claims as pending while those claims are unconfirmed.
      As the issue asks, flags a claim when it cannot be confirmed.
      As the issue asks, adds a linter that reports a name which no changed file declares.
      As the issue asks, warns on an undeclared name, since the changed files do not declare it.
      As the issue asks, only the docs change; no changed file declares new behaviour.
      Fixes issue #12; the changed files declare no new public API.
      Implements issue #12 with the existing client, and the change declares no new dependency.
      Drops the unsafe block the issue describes, and no changed file declares unsafe code.
      The description says X is slow, and the change adds a cache.
      The description lists three fixes, and the changed files show no other changes.
      Per the description, this is a pure refactor; the changed files show no behaviour change.
      The description field is not shown on mobile.
      Adds a product card; the description is not shown on small screens.
      Adds a product card, as the issue asks, but the title is not shown on small screens.
      Reads the user's description, and the described image is not shown to guests.
      Renders the item as described.
      Adds a queue (see the docs).
      Adds a parcel form where the described parcel is unconfirmed.
      Collapsed hunks are not shown by the diff viewer, as issue #12 asks.
      The diff viewer now hides renames, and those renames are not shown in the diff.
      Renames are not shown in the list of changed files, as issue #12 asks.
      Adds a panel for the changed files, but the panel is not shown on small screens.
      The issue asks for a view of files that are not shown in the list of changed files.
      Adds a lint rule; the names are not declared in the changed files.
      Lists the changed files, the declared names and the diff.
      Lists the files changed by a commit, and no changed file is skipped.
      Hides the panel, although the toolbar is not shown either.
      The listing is not shown to guests.
      Adds a listing page, but sold items are not shown.
      No changed file has tests, as the issue asks.
      The author's stated intent is to speed up reads.
      Speeds up reads, which is the author's stated intent.
      Records the label as the author's claim only.
      Reads the PR description as the author's stated intent only.
      Adds a prompt rule: treat the description as the author's stated intent only.
      Treat it as a hint.
      The summary no longer says that a claim is unconfirmed; the claim is listed as a gap.
      A described behaviour that is not shown by the changed files is now left to the gaps section.
      Shows "The described retry is unconfirmed by the files listed" as a banner.
      Adds a queue and the message “but the described retry is unconfirmed by the files listed”.
      Prints `the described retry is unconfirmed by the files listed` on start.
      The tool warns the version bump is not shown by the changed files.
      The tool warns a version bump is not shown by the changed files.
      The described job hides orders that are unconfirmed.
      The described job greets guests who are unconfirmed.
      The described job greets guests whose seats are unconfirmed.
      The described job stops when payment is unconfirmed.
      The described job lists shops where stock is unconfirmed.
      The described job stops if payment is unconfirmed.
      The described job waits while payment is unconfirmed.
      """;

  private static final String PORTUGUESE_WHOLE =
      """
      A alegação da descrição de que o monitor tenta três vezes não é mostrada pelos arquivos alterados; trate-a apenas como a intenção declarada do autor.
      A descrição também promete um resumo semanal, que nenhum arquivo alterado declara.
      A descrição promete um resumo semanal; nenhum arquivo alterado declara nada que o envie.
      A descrição pede um limite, mas isso não pode ser confirmado.
      Com base nos arquivos alterados, a nova tentativa descrita não está confirmada.
      No entanto, a nova tentativa descrita não é confirmada pelos arquivos listados.
      Além disso, o resumo descrito não está confirmado.
      A descrição diz que o envio tenta de novo, mas isso não pode ser confirmado.
      A issue pede um limite, que nenhum arquivo alterado declara.
      A nova tentativa é apenas a intenção declarada do autor.
      A descrição pede um resumo, e nenhum arquivo alterado declara algo que o envie.
      A nova tentativa descrita não está confirmada, e a espera descrita não está confirmada (ver lacunas).
      """;

  private static final String PORTUGUESE_CLOSING =
      """
      A descrição diz que o serviço envia SMS e aceita --dry-run; o código alterado mostra um módulo de notificação, mas a flag em si não é confirmada pelos arquivos listados. => A descrição diz que o serviço envia SMS e aceita --dry-run; o código alterado mostra um módulo de notificação.
      Adiciona uma fila; no entanto, a nova tentativa descrita não está confirmada. => Adiciona uma fila.
      Como a issue pede, adiciona uma fila, mas a nova tentativa descrita não está confirmada. => Como a issue pede, adiciona uma fila.
      A mudança traz uma fila, mas a nova tentativa descrita não está confirmada. => A mudança traz uma fila.
      Implementa uma fila, mas a nova tentativa descrita não está confirmada. => Implementa uma fila.
      Remove uma fila, mas a nova tentativa descrita não está confirmada. => Remove uma fila.
      Corrige uma fila, mas a nova tentativa descrita não está confirmada. => Corrige uma fila.
      """;

  private static final String PORTUGUESE_KEPT =
      """
      Embora o código adicione uma fila, a nova tentativa descrita não é confirmada pelos arquivos listados.
      Marca reservas não confirmadas como expiradas após 15 minutos.
      A reserva não está confirmada.
      Mostra um aviso que não é mostrado por padrão.
      A descrição diz que o envio agora tenta de novo.
      Adiciona a lista de espera da issue #289.
      Mostra a descrição do produto, que não aparece no celular.
      A issue pede uma nova tentativa quando o pagamento não pode ser confirmado.
      A alegação do autor não está confirmada.
      Como a issue pede, segura a reserva enquanto essa reserva não está confirmada.
      Envia um lembrete quando, após um dia, a data descrita não está confirmada.
      Remove o cache como a issue pede; o código alterado não declara estado global.
      A rotina avisa a versão não é confirmada pelos arquivos listados.
      A rotina descrita oculta pedido que não está confirmado.
      A rotina descrita para quando pagamento não está confirmado.
      A rotina descrita para se pagamento não está confirmado.
      """;

  static Stream<String> whole() {
    return WHOLE.lines();
  }

  static Stream<String> closing() {
    return CLOSING.lines();
  }

  static Stream<String> kept() {
    return Stream.of(DOUBTFUL, ORDINARY).flatMap(String::lines);
  }

  static Stream<String> portugueseWhole() {
    return PORTUGUESE_WHOLE.lines();
  }

  static Stream<String> portugueseClosing() {
    return PORTUGUESE_CLOSING.lines();
  }

  static Stream<String> portugueseKept() {
    return PORTUGUESE_KEPT.lines();
  }

  static Stream<String> everySentence() {
    return Stream.of(
            WHOLE,
            CLOSING,
            DOUBTFUL,
            ORDINARY,
            PORTUGUESE_WHOLE,
            PORTUGUESE_CLOSING,
            PORTUGUESE_KEPT)
        .flatMap(String::lines)
        .map(line -> line.split(" => ")[0]);
  }

  @ParameterizedTest
  @MethodSource("whole")
  void aSentenceThatOnlyHedgesAClaimIsCutWhole(String sentence) {
    assertEquals("Adds a queue.", left("Adds a queue. " + sentence));
  }

  @ParameterizedTest
  @MethodSource("closing")
  void aClosingHedgeIsCutFromAStatementOnTheChange(String line) {
    var parts = line.split(" => ");

    assertEquals(parts[1], left(parts[0]));
  }

  @ParameterizedTest
  @MethodSource("kept")
  void everyOtherSentenceIsKeptWhole(String sentence) {
    var summary = answer(sentence);

    assertSame(summary, screened(summary, ReviewLanguage.ENGLISH));
    assertSame(summary, screened(summary, ReviewLanguage.PT_BR));
  }

  @ParameterizedTest
  @MethodSource("portugueseWhole")
  void aPortugueseSentenceThatOnlyHedgesAClaimIsCutWhole(String sentence) {
    assertPortuguese("Adiciona um cache. " + sentence, "Adiciona um cache.");
  }

  @ParameterizedTest
  @MethodSource("portugueseClosing")
  void aPortugueseClosingHedgeIsCut(String line) {
    var parts = line.split(" => ");

    assertPortuguese(parts[0], parts[1]);
  }

  @ParameterizedTest
  @MethodSource("portugueseKept")
  void everyOtherPortugueseSentenceIsKeptWhole(String sentence) {
    assertPortuguese(sentence, sentence);
  }

  /**
   * In a pt-BR review {@code left} stays, an accent composed or not; in an English one all does.
   */
  private static void assertPortuguese(String purpose, String left) {
    for (var form : List.of(Normalizer.Form.NFC, Normalizer.Form.NFD)) {
      var summary = answer(Normalizer.normalize(purpose, form));

      assertEquals(
          Normalizer.normalize(left, form), screened(summary, ReviewLanguage.PT_BR).prPurpose());
      assertSame(summary, screened(summary, ReviewLanguage.ENGLISH));
    }
  }

  /** What no text ends with: a joining word, an introductory phrase, or an open mark. */
  private static final Pattern HALF =
      Pattern.compile(
          "(?i)(?:[,;:—–(-]|(?:^|[\\s,;])(?:and|but|or|so|which|that|when|while|since|as|though"
              + "|although|however|in addition|files|files listed|e|mas|que|no entanto))[.!?]?$");

  /** Whatever is left of any sentence of this test can be posted: nothing in it is half there. */
  @ParameterizedTest
  @MethodSource("everySentence")
  void whatIsLeftIsNeverHalfASentence(String sentence) {
    var purpose = "Adds a cache. " + sentence + " It adds docs.";

    for (var language : List.of(ReviewLanguage.ENGLISH, ReviewLanguage.PT_BR)) {
      var left = screened(answer(purpose), language).prPurpose();
      if (left.equals(purpose)) {
        continue;
      }
      assertTrue(left.startsWith("Adds a cache. ") && left.endsWith("It adds docs."), left);
      assertTrue(
          OverviewScreen.sentences(left).stream().noneMatch(s -> HALF.matcher(s).find()), left);
      assertEquals(CodeSpans.selfContained(left), left);
      for (var pair : List.of("()", "[]")) {
        assertEquals(count(left, pair.charAt(0)), count(left, pair.charAt(1)), left);
      }
      assertEquals(0, count(left, '*') % 2, left);
      assertEquals(0, count(left, '_') % 2, left);
    }
  }

  private static long count(String text, char mark) {
    return text.chars().filter(c -> c == mark).count();
  }

  /** A period inside a code span or a quote ends no sentence, and neither is read. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Prints `ok. The described retry is unconfirmed by the files listed.` on start.",
        "Shows \"Hold on. The described retry is unconfirmed by the files listed.\" once.",
        "Shows “Hold on. The described retry is unconfirmed by the files listed.” once."
      })
  void codeAndQuotesAreNotRead(String purpose) {
    var summary = answer(purpose);

    assertSame(summary, screened(summary, ReviewLanguage.ENGLISH));
  }

  /** A purpose is a paragraph of a few sentences: one laid out as blocks is left as it is. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "- The described retry is unconfirmed by the files listed.",
        "Adds:\n1. The described retry is unconfirmed by the files listed.",
        "# Purpose\nThe described retry is unconfirmed by the files listed.",
        "Adds a page.\n```\nThe described retry is unconfirmed by the files listed.\n```"
      })
  void aPurposeLaidOutAsBlocksIsKept(String purpose) {
    var summary = answer(purpose);

    assertSame(summary, screened(summary, ReviewLanguage.ENGLISH));
  }

  @Test
  void aCutKeepsTheParagraphsAroundIt() {
    var purpose =
        """
        Adds a queue. The described retry is unconfirmed
        by the files listed.

        Adds a worker.""";

    assertEquals("Adds a queue.\n\nAdds a worker.", left(purpose));
  }

  /** A purpose cut whole is reported as one, so a lead takes its place ({@link PurposeLead}). */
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
    for (var purpose : new String[] {null, "", " ", "...", " Adds a queue. \n"}) {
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

  /** Purposes of 32,000 characters, each shaped to make a reader start over. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        ",",
        "but, ",
        "1.\n",
        "the description's claim, one is unconfirmed now, ",
        "the description's claim that ",
        "the described retry is unconfirmed, and ",
        "the description says that, ",
        "; the described retry is unconfirmed (",
        "which no changed file declares, ",
        "; in addition, ",
        "in addition, ",
        "!",
        "“",
        "\"",
        "'",
        "a\u0301"
      })
  void aVeryLongPurposeIsReadInTime(String part) {
    var summary = answer("Adds a queue; " + part.repeat(32_000 / part.length()) + "and a worker.");

    assertTimeoutPreemptively(Duration.ofSeconds(2), () -> screened(summary, ReviewLanguage.PT_BR));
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
