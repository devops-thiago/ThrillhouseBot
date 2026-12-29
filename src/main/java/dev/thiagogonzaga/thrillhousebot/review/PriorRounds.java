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
import java.time.Instant;
import java.util.List;

/**
 * The earlier rounds a follow-up reads, newest first, and what is known of each. The lists are read
 * one by one, so a list that does not hold one entry per round says nothing about any of them.
 *
 * @param responses what each round answered, with its final statuses
 * @param heads the head each round reviewed
 * @param starts when each round started; {@code null} for a finding only a row holds and whose
 *     round is not known
 * @param ends when each round ended, after it posted its review; {@code null} when not known
 * @param ids the review session each round ran as, which is the order they ran in
 */
record PriorRounds(
    List<ReviewResponse> responses,
    List<String> heads,
    List<Instant> starts,
    List<Instant> ends,
    List<Long> ids) {

  /** What {@code known} says of the round at {@code index}; {@code null} when it is not known. */
  <T> T of(List<T> known, int index) {
    return known.size() == responses.size() ? known.get(index) : null;
  }

  /** These rounds with the findings only a stored row holds put before them, as the newest. */
  PriorRounds behind(UnrecordedFindings unrecorded) {
    return new PriorRounds(
        unrecorded.before(responses, UnrecordedFindings.Round::response),
        unrecorded.before(heads, UnrecordedFindings.Round::head),
        unrecorded.before(starts, UnrecordedFindings.Round::start),
        unrecorded.before(ends, unknown -> null),
        unrecorded.before(ids, UnrecordedFindings.Round::id));
  }
}
