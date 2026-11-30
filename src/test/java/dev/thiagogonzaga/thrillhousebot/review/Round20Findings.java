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
}
