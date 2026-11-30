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

import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.finding;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A new finding rated HIGH or CRITICAL is dropped as a repeat only by identity: the same title
 * within a re-raise's drift, or the same quoted code. Two blocking defects whose titles differ by
 * one noun are two findings, on every path that drops a repeat: the open-thread guard, a
 * maintainer's "resolved" or decline on the first one's thread, and a clear from the pull request
 * conversation.
 */
class BlockingRepeatIdentityTest {

  private static final List<String> PATHS = List.of("guard", "resolved", "declined", "cleared");

  /** Eleven pairs of different defects, two lines apart, under titles that read alike. */
  static Stream<Arguments> parallelPairs() {
    return Stream.of(
        Arguments.of(
            "src/api/handler.js",
            10,
            "Missing null check on request body",
            "createOrder reads req.body.items with no check that req.body is set; a POST without"
                + " JSON throws a TypeError and returns 500.",
            "Missing null check on response body",
            "createOrder reads upstream.body.total with no check that the inventory service"
                + " returned a body; a 204 from upstream throws a TypeError and returns 500."),
        Arguments.of(
            "app/models/user.py",
            40,
            "SQL injection in the name filter of find_users",
            "find_users interpolates the name argument into the WHERE clause with an f-string, so"
                + " a quote in name rewrites the query.",
            "SQL injection in the email filter of find_users",
            "find_users interpolates the email argument into the WHERE clause with an f-string,"
                + " so a quote in email rewrites the query."),
        Arguments.of(
            "internal/store/cache.go",
            88,
            "Data race on the hits counter in Get",
            "Get increments c.hits without holding c.mu while Stats reads it under the lock, so"
                + " concurrent readers race on the counter.",
            "Data race on the misses counter in Get",
            "Get increments c.misses without holding c.mu while Stats reads it under the lock, so"
                + " concurrent readers race on the counter."),
        Arguments.of(
            "src/main/java/shop/CartService.java",
            57,
            "Unchecked Optional.get() on the cart lookup",
            "cartRepository.findById(cartId).get() throws NoSuchElementException for an unknown"
                + " cart id, which surfaces as a 500.",
            "Unchecked Optional.get() on the product lookup",
            "productRepository.findById(productId).get() throws NoSuchElementException for an"
                + " unknown product id, which surfaces as a 500."),
        Arguments.of(
            "src/lib.rs",
            120,
            "Integer overflow when computing the buffer length",
            "len = header.count * header.size wraps in release builds for a crafted header, so"
                + " the allocation is smaller than the copy that follows.",
            "Integer overflow when computing the buffer offset",
            "offset = header.index * header.size wraps in release builds for a crafted header, so"
                + " the slice starts inside another record."),
        Arguments.of(
            "lib/payments/refund.rb",
            21,
            "Missing authorization check before issuing the refund",
            "RefundsController#create calls Refund.issue without checking that current_user owns"
                + " the order, so any signed-in user can refund any order.",
            "Missing idempotency check before issuing the refund",
            "RefundsController#create calls Refund.issue without looking up the idempotency key,"
                + " so a retried request refunds the order twice."),
        Arguments.of(
            "src/Controllers/UploadController.cs",
            33,
            "Path traversal through the fileName parameter",
            "Upload combines the storage root with fileName unchecked, so ../../web.config"
                + " overwrites files outside the upload directory.",
            "Path traversal through the folder parameter",
            "Upload combines the storage root with folder unchecked, so ../../ in folder writes"
                + " the file outside the upload directory."),
        Arguments.of(
            "src/net/client.ts",
            71,
            "Unhandled promise rejection in the retry loop",
            "fetchWithRetry calls sleep() without await inside the catch, so a rejection from the"
                + " second attempt is never caught and crashes the worker.",
            "Unhandled promise rejection in the timeout handler",
            "The timeout handler calls controller.abort() and then rejects a promise nobody"
                + " awaits, so the rejection crashes the worker under Node 20."),
        Arguments.of(
            "kernel/drivers/foo.c",
            210,
            "Buffer overflow in the copy of the device name",
            "strcpy(dev->name, req->name) copies a user-controlled string into a 32-byte field"
                + " with no bound.",
            "Buffer overflow in the copy of the device serial",
            "strcpy(dev->serial, req->serial) copies a user-controlled string into a 16-byte"
                + " field with no bound."),
        Arguments.of(
            "app/Http/Controllers/InvoiceController.php",
            48,
            "Missing tenant scope on the invoice query",
            "Invoice::find($id) is not scoped to the current tenant, so a user can read another"
                + " tenant's invoice by id.",
            "Missing tenant scope on the payment query",
            "Payment::where('invoice_id', $id) is not scoped to the current tenant, so a user can"
                + " list another tenant's payments."),
        Arguments.of(
            "Sources/App/Auth.swift",
            15,
            "Token expiry is never checked",
            "validate(token:) verifies the signature and returns the claims without comparing exp"
                + " to the current time, so expired tokens are accepted.",
            "Token audience is never checked",
            "validate(token:) verifies the signature and returns the claims without comparing aud"
                + " to this service, so tokens minted for another service are accepted."));
  }

  /**
   * Whether {@code later} is posted in the round after {@code first} got its thread and, on the
   * path named, a maintainer's answer.
   */
  private static boolean posted(
      ReviewResponse.Finding first, ReviewResponse.Finding later, String path) {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(first));
    switch (path) {
      case "resolved" -> rounds.reply(first, "@thrillhousebot resolved");
      case "declined" -> rounds.reply(first, "Declining: this is intended, see the README.");
      case "cleared" ->
          rounds.say(
              "@thrillhousebot resolved `"
                  + first.file()
                  + ":"
                  + first.line()
                  + "` — "
                  + first.title());
      default -> assertEquals("guard", path);
    }
    var raised = List.of(later);
    return rounds.guarded(rounds.context(raised), raised).findings().contains(later);
  }

  /**
   * The second defect of each pair is posted at a blocking grade, two lines from the first and
   * farther, on all four paths. The first defect raised again under its own title two lines away is
   * dropped on each of them, so the paths are the ones that drop a repeat.
   */
  @ParameterizedTest
  @MethodSource("parallelPairs")
  void anotherBlockingDefectUnderAParallelTitleIsPosted(
      String file, int line, String title, String description, String other, String otherText) {
    for (var risk : List.of("high", "critical")) {
      var first = finding(risk, "high", file, line, title, description);
      for (var path : PATHS) {
        for (var distance : List.of(2, 5, 12, 40)) {
          var later = finding(risk, "high", file, line + distance, other, otherText);

          assertTrue(posted(first, later, path), risk + " " + path + " +" + distance);
        }
        var again = finding(risk, "high", file, line + 2, title, description);
        assertFalse(posted(first, again, path), risk + " " + path + " raised again");
      }
    }
  }

  /**
   * Known and left as it is: at MEDIUM the same pair, two lines apart, is still taken for one
   * finding. A MEDIUM or LOW copy is matched on resemblance inside the window, which is what stops
   * a non-blocking finding the model keeps rewording from getting a thread per wording.
   */
  @Test
  void aMediumPairThatReadsAlikeInsideTheWindowIsStillTakenForOne() {
    var first =
        finding(
            "medium",
            "high",
            "lib/payments/refund.rb",
            21,
            "Missing authorization check before issuing the refund",
            "RefundsController#create calls Refund.issue without checking that current_user owns"
                + " the order, so any signed-in user can refund any order.");
    var later =
        finding(
            "medium",
            "high",
            first.file(),
            23,
            "Missing idempotency check before issuing the refund",
            "RefundsController#create calls Refund.issue without looking up the idempotency key,"
                + " so a retried request refunds the order twice.");

    assertFalse(posted(first, later, "guard"));
  }

  /**
   * The title arm at its edge. The same words, whatever the case and punctuation, are a repeat up
   * to the tolerance and another finding one line beyond it.
   */
  @ParameterizedTest
  @ValueSource(strings = {"high", "critical"})
  void theSameTitleIsARepeatUpToTheToleranceAndNotBeyond(String risk) {
    var tolerance = FollowUpAnalyzer.DUPLICATE_LINE_TOLERANCE;
    var first = finding(risk, "high", "src/A.java", 40, "Race on `counter.hits` in get()", "One.");

    for (var distance : List.of(-tolerance - 1, -tolerance, 0, tolerance, tolerance + 1)) {
      var again =
          finding(
              risk, "high", "src/A.java", 40 + distance, "race on counter.hits, in GET", "Other.");

      assertEquals(
          Math.abs(distance) <= tolerance,
          FollowUpAnalyzer.isRepeat(again, first),
          "at " + distance);
    }
    var oneWordMore =
        finding(risk, "high", "src/A.java", 40, "Race on `counter.hits` in get() path", "One.");
    assertFalse(FollowUpAnalyzer.isRepeat(oneWordMore, first));
    var otherFile = finding(risk, "high", "src/B.java", 40, first.title(), "One.");
    assertFalse(FollowUpAnalyzer.isRepeat(otherFile, first));
  }

  /** A title with no word in it names nothing, and a finding with no file is on no file. */
  @Test
  void aTitleWithoutWordsOrAFindingWithoutAFileIsNoIdentity() {
    var dashes = finding("high", "high", "src/A.java", 40, "—", "One.");
    var noTitle = finding("high", "high", "src/A.java", 40, null, "One.");
    var noFile = finding("high", "high", null, 40, "Race on the counter", "One.");

    assertFalse(FollowUpAnalyzer.isSameByIdentity(dashes, dashes));
    assertFalse(FollowUpAnalyzer.isSameByIdentity(noTitle, noTitle));
    assertFalse(FollowUpAnalyzer.isSameByIdentity(noFile, noFile));
    var onAFile = finding("high", "high", "src/A.java", 40, "Race on the counter", "One.");
    assertFalse(FollowUpAnalyzer.isSameByIdentity(onAFile, noFile));
    assertFalse(FollowUpAnalyzer.isSameByIdentity(noFile, onAFile));
    assertTrue(FollowUpAnalyzer.isSameByIdentity(onAFile, onAFile));
  }

  /**
   * A blocking finding needs identity even when both tolerant tests take the pair for one finding:
   * a title one word longer on the same line is a repeat at MEDIUM and another finding at HIGH.
   */
  @Test
  void aBlockingFindingNeedsIdentityWhereAMediumOneNeedsResemblance() {
    var first = finding("medium", "high", "src/B.java", 5, "Missing null check", "d");
    var medium = finding("medium", "high", "src/B.java", 5, "Missing null check on input", "d");
    var high = finding("high", "high", "src/B.java", 5, "Missing null check on input", "d");

    assertTrue(FollowUpAnalyzer.isSameFinding(high, first));
    assertTrue(DefectIdentity.sameDefect(high, first));
    assertTrue(FollowUpAnalyzer.isRepeat(medium, first));
    assertFalse(FollowUpAnalyzer.isRepeat(high, first));
  }

  private static ReviewResponse.Finding quoting(int line, String title, String quoted) {
    return new ReviewResponse.Finding(
        "high", "high", "lib/payments/refund.rb", line, title, "d", quoted, null);
  }

  /**
   * The quoted-code arm: a blocking finding raised again in other words, forty lines down after a
   * push, is the same finding when both quote the same line of code and their titles agree. A quote
   * too short to identify code, or titles that share nothing, is no identity.
   */
  @Test
  void theSameQuotedCodeUnderAgreeingTitlesIsARepeatAtAnyDistance() {
    var code = "    Refund.issue(order, params[:amount])";
    var first = quoting(21, "Missing authorization check before issuing the refund", code);
    var moved =
        quoting(61, "Refund is issued with no authorization check", "Refund.issue(order,   x)");
    var movedSameCode =
        quoting(
            61,
            "Refund is issued with no authorization check",
            "\tRefund.issue(order, params[:amount])\n");
    var shortQuote = quoting(21, first.title() + " call", "end");
    var unrelated = quoting(61, "Amount is logged in clear text", code);

    assertTrue(FollowUpAnalyzer.isRepeat(movedSameCode, first));
    assertFalse(FollowUpAnalyzer.isRepeat(moved, first), "another line of code");
    assertFalse(
        FollowUpAnalyzer.isRepeat(shortQuote, quoting(21, first.title(), "end")),
        "three characters identify no code");
    assertFalse(FollowUpAnalyzer.isRepeat(unrelated, first), "titles that share nothing");
  }

  /**
   * Known reach of the quoted-code arm: two blocking defects that quote the same line under titles
   * that agree are taken for one, as {@link DefectIdentity#sameDefect} has taken them since the arm
   * exists. The second is then listed with the first's thread, not posted.
   */
  @Test
  void twoBlockingDefectsQuotingTheSameLineAreTakenForOne() {
    var code = "    Refund.issue(order, params[:amount])";
    var first = quoting(21, "Missing authorization check before issuing the refund", code);
    var later = quoting(21, "Missing idempotency check before issuing the refund", code);

    assertTrue(FollowUpAnalyzer.isRepeat(later, first));
  }

  /**
   * The tolerant test's title arm at its edge, which the MEDIUM and LOW rule and the verifier's
   * rejection memory read: a similar title is the same finding up to the tolerance.
   */
  @Test
  void aSimilarTitleIsTheSameFindingUpToTheTolerance() {
    var tolerance = FollowUpAnalyzer.DUPLICATE_LINE_TOLERANCE;
    var first =
        finding("medium", "high", "src/B.java", 50, "Missing null check on the input", "Alpha.");

    for (var distance : List.of(tolerance, tolerance + 1)) {
      var again =
          finding(
              "medium",
              "high",
              "src/B.java",
              50 + distance,
              "Missing null check on input",
              "Unrelated words entirely.");

      assertEquals(
          distance <= tolerance, FollowUpAnalyzer.isSameFinding(again, first), "at " + distance);
    }
  }
}
