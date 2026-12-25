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
 * What the overview screens cut from one summary's purpose paragraph (#1626): whether its first
 * sentence went, so that the paragraph is given a lead that stands alone ({@link PurposeLead}), and
 * whether each cut is logged. Each screen reports a cut by the sentence's place in the paragraph as
 * that screen read it, so a cut at place 0 always took the sentence the paragraph then opened with.
 *
 * <p>The summary call's answer is screened with a {@link #logged()} instance: every cut it makes is
 * logged by the screen that made it, with the place and never the text. A text screened only to be
 * judged, the purpose an earlier round wrote and this one carries, is screened with a {@link
 * #quiet()} one. One instance serves one screening, on one thread.
 */
final class PurposeCuts {

  /** Where a screen reports a cut: the sentence's place, from 0, and the sentences it read. */
  @FunctionalInterface
  interface Sink {

    /** A sink that is told of no cut. */
    Sink NONE = (at, of) -> {};

    void cut(int at, int of);
  }

  private final boolean logs;
  private boolean leadCut;
  private boolean emptied;

  private PurposeCuts(boolean logs) {
    this.logs = logs;
  }

  /** Cuts that are logged by the screen that makes them: the summary call's own answer. */
  static PurposeCuts logged() {
    return new PurposeCuts(true);
  }

  /** Cuts that are only recorded: a text screened to judge it, not to post it. */
  static PurposeCuts quiet() {
    return new PurposeCuts(false);
  }

  /**
   * Records that a screen cut the sentence at place {@code at}, from 0, of the paragraph as it read
   * it; whether the screen is to log the cut.
   */
  boolean cut(int at) {
    if (at == 0) {
      leadCut = true;
    }
    return logs;
  }

  /**
   * Records that a screen cut only the closing clause of a sentence, which stays, and so does a
   * lead it opens; whether the screen is to log the cut.
   */
  boolean clauseCut() {
    return logs;
  }

  /** Whether a screen cut the sentence the paragraph opened with when that screen read it. */
  boolean leadCut() {
    return leadCut;
  }

  /** Records that a screen cut a whole purpose for which a lead is to stand alone. */
  void empty() {
    emptied = true;
  }

  /** Whether {@link #empty} was called: a purpose emptied by counts alone stays empty. */
  boolean emptied() {
    return emptied;
  }
}
