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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import java.util.ArrayList;

/**
 * How the reasoning step-down went for one review's calls, as the posted summary discloses it. A
 * call that stopped at its length cap with no content is repeated once at a lower effort (#839); on
 * a model that writes its deliberation into the response instead, that repeat is stopped with no
 * answer begun (#893). A review makes several calls — batches, the summary — on up to two models,
 * so both can happen in one review and each is stated.
 *
 * @param ranWithReasoningDisabled a repeat at a lower effort ran to its end: with reasoning
 *     disabled, or at the lane's effort where none was sent and the provider default reasoned the
 *     cap away (#1169); the review, or part of it, was produced with less reasoning
 * @param repeatStopped a repeat was stopped because the model wrote its deliberation into the
 *     response with no answer begun, so the call it repeated delivered nothing
 */
public record ReasoningStepDown(boolean ranWithReasoningDisabled, boolean repeatStopped) {

  /** No call stepped down. */
  public static final ReasoningStepDown NONE = new ReasoningStepDown(false, false);

  /**
   * The summary's review-scope note for a review whose model call had to be repeated at a lower
   * reasoning effort (#839, #1169), in the voice of the other scope notes: a length stop with no
   * content is the reasoning tail spending the whole output allowance, and the repeat that produced
   * the review reasoned less than the first call was set to, which a maintainer weighing the
   * review's findings should know.
   */
  public static final String REASONING_STEP_DOWN_NOTE =
      "this review ran at a lower reasoning effort after the model spent its whole output"
          + " allowance reasoning and produced no answer on its first attempt";

  /**
   * The review-scope note for a step-down repeat that was stopped (#893): the model wrote its
   * deliberation into the response once reasoning was disabled, so the repeat was ended with no
   * answer begun rather than billed the cap a second time, and the call it repeated delivered
   * nothing. What that call would have covered is disclosed by the batch or summary disclosure the
   * failed call already produces; this note says why the step-down did not recover it.
   */
  public static final String REASONING_REPEAT_STOPPED_NOTE =
      "a model call spent its whole output allowance reasoning and produced no answer, and its"
          + " repeat with reasoning disabled was stopped because the model wrote its deliberation"
          + " into the response instead; that call delivered nothing, and it was not billed the"
          + " output cap a second time";

  /**
   * This step-down's review-scope note: the repeat that ran, the repeat that was stopped, or both
   * as separate paragraphs when the review's calls went both ways (a batch and the summary run on
   * different models). Empty when no call stepped down.
   */
  public String scopeNote() {
    var notes = new ArrayList<String>(2);
    if (ranWithReasoningDisabled) {
      notes.add(REASONING_STEP_DOWN_NOTE);
    }
    if (repeatStopped) {
      notes.add(REASONING_REPEAT_STOPPED_NOTE);
    }
    return String.join("\n>\n> ", notes);
  }
}
