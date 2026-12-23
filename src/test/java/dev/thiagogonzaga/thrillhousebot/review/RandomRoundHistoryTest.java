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

import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.key;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Random review histories with lost writes (#1437): findings raised, closed and raised again at the
 * same line or another, on new heads, heads reviewed twice and heads a force-push brings back, with
 * up to two writes lost on the way (a round's rows, its response, the resolve of a thread, the read
 * of the rows). Whatever the order, a finding the pull request was told is open is counted until a
 * round closes it with a status, no round approves over it or resolves its thread, and a row is
 * open exactly while its finding is counted ({@link FollowUpRounds} checks the last after every
 * round that writes its rows).
 *
 * <p>The oracle is what each round told the pull request, never what was stored. The one thing it
 * lets go is a finding whose round lost both its rows and its response: nothing stored knows it was
 * raised.
 *
 * <p>A failure names its seed. {@code -Dround.histories=N} runs more of them.
 */
class RandomRoundHistoryTest {

  private static final int HISTORIES = Integer.getInteger("round.histories", 1000);
  private static final int MAX_ROUNDS = 8;

  private static final String FILE = "src/Orders.java";
  private static final String COUNTER = "The order counter is never reset";

  private static final List<ReviewResponse.Finding> DEFECTS =
      List.of(
          finding("high", "high", FILE, 10, "Two threads race on the order map", "map.put(id);"),
          finding("high", "high", FILE, 60, "Two threads race on the order map", "map.put(key);"),
          finding("medium", "low", FILE, 30, COUNTER, "count = count + 1;"),
          finding("medium", "high", FILE, 31, COUNTER, "count = count + 2;"),
          finding("low", "high", FILE, 32, COUNTER, "count = count + 3;"),
          finding("high", "high", "src/Pool.java", 40, "The connection stays open", "open();"));

  private static ReviewResponse.Finding finding(
      String risk, String confidence, String file, int line, String title, String quote) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file(file)
        .line(line)
        .title(title)
        .description("What goes wrong at line " + line + ".")
        .suggestionOld(quote)
        .build();
  }

  @Test
  void noPresentFindingIsClosedOrApprovedOverWhateverWritesAreLost() {
    for (var seed = Integer.getInteger("round.seed", 0); seed < HISTORIES; seed++) {
      new History(seed).run();
    }
  }

  /** The writes a round can lose. */
  private enum Loss {
    ROWS,
    RESPONSE,
    THREADS,
    READ
  }

  /** One random history, and what the pull request was told is open. */
  private static final class History {

    private final Random random;
    private final FollowUpRounds pr = new FollowUpRounds(BlockingStrictness.BALANCED);
    private final Set<String> told = new TreeSet<>();
    private final Set<String> everRaised = new HashSet<>();
    private final List<String> heads = new ArrayList<>();
    private final StringBuilder script = new StringBuilder();
    private final List<ReviewResponse.Finding> defects;
    private int lossesLeft;
    private int losses;

    History(long seed) {
      random = new Random(seed);
      // Most histories lose two writes and turn on few findings: that is where an order is lost.
      lossesLeft = Math.min(2, random.nextInt(5));
      var shuffled = new ArrayList<>(DEFECTS);
      Collections.shuffle(shuffled, random);
      defects = List.copyOf(shuffled.subList(0, 1 + random.nextInt(3)));
      script.append("seed ").append(seed).append(", losing ").append(lossesLeft);
      pr.checksRounds = false;
      for (var file : List.of(FILE, "src/Pool.java")) {
        var patch = new StringBuilder();
        DEFECTS.stream()
            .filter(defect -> file.equals(defect.file()))
            .forEach(
                defect ->
                    patch
                        .append("@@ -0,0 +")
                        .append(defect.line())
                        .append(",1 @@\n+")
                        .append(defect.suggestionOld())
                        .append('\n'));
        pr.patches.put(file, patch.toString().stripTrailing());
      }
    }

    void run() {
      var rounds = 3 + random.nextInt(MAX_ROUNDS - 2);
      try {
        for (var i = 0; i < rounds; i++) {
          round();
        }
      } catch (AssertionError | RuntimeException e) {
        fail(script.toString(), e);
      }
    }

    private boolean chance(double probability) {
      return random.nextDouble() < probability;
    }

    private void round() {
      script.append("\n  ");
      moveHead();
      // A copy each time: a stored round is parsed anew, and copies are told apart by identity.
      var raised =
          defects.stream()
              .filter(defect -> chance(0.4))
              .map(defect -> defect.toBuilder().build())
              .toList();
      var fixes = random.nextDouble();
      pr.answer =
          statuses ->
              statuses.stream()
                  .filter(status -> !chance(0.1))
                  .map(
                      status ->
                          new ReviewResponse.PreviousFindingStatus(
                              status.id(),
                              chance(fixes) ? "resolved" : "unresolved",
                              "n",
                              status.key()))
                  .toList();
      if (chance(0.15)) {
        var cleared = defects.get(random.nextInt(defects.size()));
        script.append("clears ").append(name(cleared)).append("; ");
        pr.say(
            "@thrillhousebot resolved "
                + cleared.file()
                + ":"
                + cleared.line()
                + " — "
                + cleared.title());
      }
      if (chance(0.1)) {
        // The rows of a database the round was not kept in yet.
        script.append("rows forget their round; ");
        losses++;
        pr.states.forgetRounds();
      }
      var lost = new TreeSet<Loss>();
      if (chance(0.1) && lossesLeft > 0) {
        lost.add(Loss.READ);
        lossesLeft--;
      }
      pr.losesReads = lost.contains(Loss.READ);
      pr.beforeWrites = result -> loseWrites(result, lost);

      var result = pr.round(raised);

      pr.forgetConversation();
      heads.add(pr.lastHead);
      script
          .append("raises ")
          .append(result.findings().stream().map(f -> f.line() + "").toList())
          .append(", loses ")
          .append(lost)
          .append(" -> ")
          .append(result.reviewState());
      check(result, lost);
    }

    private static String name(ReviewResponse.Finding defect) {
      return defect.line() + "";
    }

    private void moveHead() {
      if (!heads.isEmpty() && chance(0.3)) {
        var head = heads.get(random.nextInt(heads.size()));
        pr.checkOut(head);
        script.append("back to ").append(head).append("; ");
      } else if (!heads.isEmpty() && chance(0.3)) {
        pr.checkOut(heads.getLast());
        script.append("same head; ");
      } else if (chance(0.8)) {
        pr.push(chance(0.7) ? FILE : "src/Pool.java");
        script.append("push; ");
      }
    }

    /**
     * Takes the round's losses out of the ones left. A close loses its rows and a finding raised
     * again its response more often than chance: those are the writes that tell which came last.
     */
    private void loseWrites(ReviewResult result, Set<Loss> lost) {
      var closes =
          result.previousStatuses().stream()
              .anyMatch(status -> !"unresolved".equals(status.status()));
      var raisesAgain =
          result.findings().stream()
              .map(f -> OpenSetInvariants.key(f.file(), f.line(), f.title()))
              .anyMatch(key -> everRaised.contains(key) && !told.contains(key));
      lose(Loss.ROWS, closes ? 0.4 : 0.05, lost);
      lose(Loss.RESPONSE, raisesAgain ? 0.6 : 0.1, lost);
      lose(Loss.THREADS, 0.1, lost);
      losses += lost.size();
      pr.states.losesWrites = lost.contains(Loss.ROWS);
      pr.losesResponses = lost.contains(Loss.RESPONSE);
      pr.unresolvedThreads =
          lost.contains(Loss.THREADS)
              ? new HashSet<>(DEFECTS.stream().map(FollowUpRounds::key).toList())
              : Set.of();
    }

    private void lose(Loss loss, double probability, Set<Loss> lost) {
      if (lossesLeft > 0 && chance(probability)) {
        lost.add(loss);
        lossesLeft--;
      }
    }

    /** Reads {@code result} against what the pull request was told, then takes in what it says. */
    private void check(ReviewResult result, Set<Loss> lost) {
      var counted = OpenSetInvariants.openSet(result, BlockingStrictness.BALANCED).keySet();
      var closed = new HashSet<String>();
      var replaced = new HashSet<String>();
      for (var status : result.previousStatuses()) {
        var finding =
            status.fromEarlierRound()
                ? status.earlierRound().finding()
                : pr.lastPrevious.get(status.id() - 1);
        if (FollowUpAnalyzer.REPLACED_NOTE.equals(status.note())) {
          replaced.add(key(finding));
        } else if (!"unresolved".equals(status.status())) {
          closed.add(key(finding));
        }
      }
      var stillTold = new TreeSet<>(told);
      stillTold.removeAll(closed);
      stillTold.removeAll(replaced);
      if (!lost.contains(Loss.READ)) {
        assertTrue(
            counted.containsAll(stillTold), "told open " + stillTold + ", counted " + counted);
      }
      if (losses == 0) {
        var known = new TreeSet<>(stillTold);
        result
            .findings()
            .forEach(f -> known.add(OpenSetInvariants.key(f.file(), f.line(), f.title())));
        assertTrue(known.containsAll(counted), "nothing was lost, yet " + counted + " is counted");
      }
      if (!stillTold.isEmpty()) {
        assertNotEquals(ReviewState.APPROVE, result.reviewState(), "approved over " + stillTold);
      }
      var raised =
          result.findings().stream()
              .map(f -> OpenSetInvariants.key(f.file(), f.line(), f.title()))
              .toList();
      if (lost.contains(Loss.ROWS) && lost.contains(Loss.RESPONSE)) {
        // Nothing stored knows of this round: not what it raised, nor what that replaced.
        stillTold.addAll(replaced.stream().filter(told::contains).toList());
      } else {
        stillTold.addAll(raised);
      }
      everRaised.addAll(raised);
      told.clear();
      told.addAll(stillTold);
      for (var left : pr.lastThreads) {
        assertFalse(told.contains(left.key()), "hands on the live thread of " + left.key());
      }
    }
  }
}
