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

/**
 * Findings the bot posted on ThrillhouseBot-test in corpus round 20, each as its review thread
 * holds it: the title, and the description up to the suggestion block.
 */
final class Round20Findings {

  private Round20Findings() {}

  /** Go #304, thread 4340894273. */
  static final Finding SQL_INJECTION =
      new Finding(
          RiskLevel.CRITICAL,
          Confidence.HIGH,
          "go/store.go",
          13,
          "SQL injection: plate query parameter is concatenated into SQL",
          "handleBookings in go/handler.go takes the caller-controlled query"
              + " parameter with `plate := r.URL.Query().Get(\"plate\")` and passes it"
              + " straight into BookingsForPlate, which builds the SQL by string"
              + " concatenation: `q := \"SELECT sailing_id, lane_id FROM bookings WHERE"
              + " plate = '\" + plate + \"'\"` then `return s.db.Query(q)`. No"
              + " parameterization, escaping or validation of plate is visible anywhere"
              + " in the diff (the only comment, 'plate is validated by the gateway"
              + " before requests reach this service', asserts an external control the"
              + " code cannot rely on and the adjacent lane parameter gets a regex while"
              + " plate gets nothing). A request to /bookings?plate=' OR '1'='1 reaches"
              + " the sink directly — the handlers in this service have no"
              + " authentication — so caller-authored input reaches a string-built SQL"
              + " query un-sanitized. Use a placeholder and pass plate as a query"
              + " argument.",
          null,
          null);

  /** Go #304, thread 4340897536, on the line of the audit finding. */
  static final Finding VEHICLE_LENGTH =
      new Finding(
          RiskLevel.MEDIUM,
          Confidence.MEDIUM,
          "go/handler.go",
          44,
          "Vehicle length from the request body is never validated",
          "handleAllocate decodes caller-authored JSON with"
              + " `json.NewDecoder(r.Body).Decode(&v)` and passes the result straight to"
              + " `s.alloc.Allocate(v)`; no guard on LengthCM exists between the decode"
              + " and the allocator, and none exists inside Allocate (its only check is"
              + " the capacity comparison at allocator.go line 29). A request with"
              + " `length_cm: -500` passes the check (0 + -500 >= 12000 is false),"
              + " allocates onto a lane, and its hold drives `l.usedCM -= h.LengthCM` on"
              + " sweep, INCREASING the lane's free capacity by 500cm; a zero-length"
              + " vehicle occupies capacity accounting without consuming any. The"
              + " allocator's arithmetic trusts a number an unauthenticated caller can"
              + " author. Reject non-positive lengths at the handler boundary.",
          null,
          null);

  /** Go #304, thread 4575065947. */
  static final Finding AUDIT_LOG =
      new Finding(
          RiskLevel.HIGH,
          Confidence.HIGH,
          "go/handler.go",
          44,
          "PR description claims per-allocation audit logging that no changed" + " line implements",
          "The pull request description states: 'Every allocation decision is"
              + " written to the audit log as a structured JSON entry'. No changed file"
              + " writes any audit entry. In handleAllocate, the allocation result is"
              + " handled at 'lane, err := s.alloc.Allocate(v)' and the only logging"
              + " anywhere on the path is 'log.Printf(\"notify failed: %v\", err)' at"
              + " go/handler.go line 50 — a free-text log of notification failures, not"
              + " an audit record and not structured JSON. The success path writes only"
              + " the JSON HTTP response body, and the ErrNoCapacity path returns an"
              + " error with no audit record either. No other changed file"
              + " (allocator.go, store.go, notify.go, main.go) contains any"
              + " audit-logging code, so the end-to-end behavior of this PR contradicts"
              + " its stated intent on this claim.",
          null,
          null);

  /** Angular #301, thread 4336440234. */
  static final Finding FETCH_ALL =
      new Finding(
          RiskLevel.HIGH,
          Confidence.HIGH,
          "angular/src/app/reminder-client.ts",
          37,
          "fetchAll ignores nextPage and returns only page one, dropping all" + " later reminders",
          "The method's own doc comment says `/** Loads every reminder for the"
              + " clinic. */`, but the body is `const first = await"
              + " this.fetchPage(clinicId, 1); return first.items;` — a single-page"
              + " fetch. The payload type models.ts defines `/** Next page number, or"
              + " null on the last page. */ nextPage: number | null;`, and the feed test"
              + " itself stubs a page carrying `nextPage: null`, so pagination is a real"
              + " part of the API contract. BoardService.load feeds fetchAll's result"
              + " straight into buildBoard, so any reminder past the first page silently"
              + " disappears from the board — no error, no partial-set warning."
              + " Reminders dropped this way are exactly the ones the board is built to"
              + " display.",
          null,
          null);

  /** Python #305, thread 4340891916. */
  static final Finding POSITION =
      new Finding(
          RiskLevel.HIGH,
          Confidence.MEDIUM,
          "python/toollib/waitlist.py",
          34,
          "position() returns a 0-based index although it documents and promises"
              + " 1-based positions",
          "The docstring says 'Return the 1-based place of the member in the"
              + " queue, or None.' but the implementation iterates with 'for idx, entry"
              + " in enumerate(entries):' (which starts at 0) and returns idx unchanged"
              + " at line 34. The first member in line therefore gets position 0, not 1"
              + " — the opposite of the documented and user-facing contract. Linked"
              + " issue #289's acceptance criterion is explicit: 'A member can see their"
              + " 1-based position in the queue for a tool.' The in-diff test"
              + " test_position_is_one_based asserts"
              + " self.assertEqual(svc.position(\"m-1\", \"drill\"), 1) for the first"
              + " joiner, so CI will surface this mismatch on this commit.",
          null,
          null);

  /** Python #305, thread 4575066450. */
  static final Finding EMAILS =
      new Finding(
          RiskLevel.HIGH,
          Confidence.MEDIUM,
          "python/toollib/waitlist.py",
          47,
          "promote_next emails member ids, but the real Mailer only accepts"
              + " addresses containing '@'",
          "promote_next passes the chosen member's id straight to the mailer:"
              + " `self.mailer.send(chosen.member_id, ...)`"
              + " (python/toollib/waitlist.py:46-47). The real collaborator in this same"
              + " pull request, python/toollib/mailer.py:17-18, rejects anything without"
              + " an at sign: `if \"@\" not in to:` / `raise MailerError(\"invalid"
              + " recipient: \" + to)`. Nothing in the diff maps a member id to an email"
              + " address — join() accepts any string as member_id (the test's own"
              + " members are \"m-1\", \"m-2\", \"bob\"), and there is no member/email table"
              + " anywhere in the material. So joining \"bob\" and returning the tool"
              + " traces to: join() -> repo.add -> promote_next -> mailer.send(\"bob\","
              + " ...) -> MailerError, and the exception propagates before"
              + " `self.repo.set_status(chosen.id, \"offered\")` runs, leaving the entry"
              + " waiting and the notification unsent. The green test"
              + " test_promote_next_notifies_first_in_line does not cover this"
              + " production path because FakeMailer.send"
              + " (python/tests/test_waitlist.py:13-15) records \"bob\" unconditionally"
              + " and never applies the at-sign check the real Mailer performs; a mock"
              + " that contradicts the real collaborator cannot disprove the failure. If"
              + " member ids are expected to be email addresses, document that contract"
              + " on join(); otherwise a member-to-address lookup is needed before"
              + " send().",
          null,
          null);
}
