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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Random review histories with lost writes (#1437): findings raised, closed and raised again at the
 * same line or another, on new heads, heads reviewed twice and heads a force-push brings back, with
 * code that leaves the diff and comes back, maintainers who answer on a thread or on the
 * conversation, findings with no file, and up to two failures on the way (a round's rows or its
 * response not written, or written so that no later one can read it, both when it is killed once it
 * has posted, a thread not resolved, the rows not read, a row a reply did not close). A maintainer
 * may also write while a round runs, in time for it to read or not. A round may fail to list the
 * reviews, get a listing or a read of the comments that was cut, or a review with no readable time;
 * GitHub may refuse its review, it may post its threads one by one, and someone may delete a
 * thread. Whatever the order:
 *
 * <ul>
 *   <li>a finding the pull request was told is open is counted until a round closes it with a
 *       status, and no round approves over it;
 *   <li>a round closes one only when the model said resolved in that round, a maintainer answered
 *       it or its file changed since it was raised. A comment that clears one answers the copies
 *       that were on the pull request when it was written (#1897), and those are counted no more;
 *   <li>one a maintainer answered on its thread is not posted again, nor one a maintainer cleared
 *       on the conversation while its file is as it was raised and closed on and the comment
 *       stands; and one a stored round closed is not counted again unless it is raised again;
 *   <li>a finding the model raises is posted, unless the round counts it or one it repeats as open,
 *       or a maintainer answered one of those (#1890): on its thread, declined on the conversation,
 *       or cleared there while its file is as it was. One that repeats two defects needs an answer
 *       to both, unless what replaced it was answered;
 *   <li>no round is handed a live thread to resolve: one of a finding told open, or opened since
 *       the close by a round nothing stored knows of;
 *   <li>the newest thread of a finding told open is not resolved, and while no write was lost a
 *       finding that is not counted has no open thread (#1761);
 *   <li>no round approves over a finding with no file whose round was not stored, until a push
 *       after a review held for it;
 *   <li>a row is open exactly while its finding is counted ({@link FollowUpRounds} checks it after
 *       every round that writes its rows).
 * </ul>
 *
 * <p>The oracle is what each round told the pull request, never what was stored. The one thing it
 * lets go is a finding whose round lost both its rows and its response: nothing stored knows it was
 * raised, and only its thread is watched.
 *
 * <p>A failure names its seed. {@code -Dround.histories=N} runs N of them, from {@code
 * -Dround.seed=S} on (0 by default): the seeds S to S + N - 1.
 */
class RandomRoundHistoryTest {

  private static final int HISTORIES = Integer.getInteger("round.histories", 1000);
  private static final int FIRST_SEED = Integer.getInteger("round.seed", 0);
  private static final int MAX_ROUNDS = 8;

  private static final String FILE = "src/Orders.java";
  private static final String POOL = "src/Pool.java";
  private static final String CLIENT = "src/Client.java";
  private static final String COUNTER = "The order counter is never reset";

  private static final List<ReviewResponse.Finding> DEFECTS =
      List.of(
          finding("high", "high", FILE, 10, "Two threads race on the order map", "map.put(id);"),
          finding("high", "high", FILE, 60, "Two threads race on the order map", "map.put(key);"),
          finding("medium", "low", FILE, 30, COUNTER, "count = count + 1;"),
          finding("medium", "high", FILE, 31, COUNTER, "count = count + 2;"),
          finding("low", "high", FILE, 32, COUNTER, "count = count + 3;"),
          finding("high", "high", POOL, 40, "The connection stays open", "open();"),
          finding("high", "high", null, 0, "The change has no tests", null),
          finding("medium", "low", FILE, 70, "syncSensors drops the last page", "sync(page);"),
          finding("medium", "low", POOL, 90, "parseSensors drops the last row", "parse(row);"),
          finding(
              "medium",
              "high",
              CLIENT,
              80,
              "syncSensors and parseSensors drop the last page and row",
              "drop(last);"));

  /** Two different defects and, last, the finding that reports both. */
  private static final List<ReviewResponse.Finding> TWO_AND_BOTH =
      DEFECTS.subList(DEFECTS.size() - 3, DEFECTS.size());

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
    assertTrue(HISTORIES > 0, "round.histories is how many histories to run");
    for (var i = 0; i < HISTORIES; i++) {
      new History((long) FIRST_SEED + i).run();
    }
  }

  /** The key of the finding with no file. */
  private static final String NO_FILE = key(DEFECTS.get(DEFECTS.size() - 4));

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

    /** The findings a stored round closed and none raised since. */
    private final Set<String> settled = new HashSet<>();

    /** Those a round reported declined: the model may still call one of them unresolved later. */
    private final Set<String> declined = new HashSet<>();

    /**
     * Those whose decline the round being run weighed for a finding it was not asked about: weighed
     * anew every round, so the stored rounds hold the finding open.
     */
    private final Set<String> weighedAnew = new HashSet<>();

    /** The findings whose newest thread a maintainer answered. */
    private final Set<String> answered = new HashSet<>();

    /**
     * Those of them the rows can tell: a close from before the round was kept names no round, so
     * nothing shows that the round that made it was not stored.
     */
    private final Set<String> knownAnswered = new HashSet<>();

    /** The newest thread of each finding told open, or raised by a round nothing knows of. */
    private final Map<String, Long> live = new HashMap<>();

    /** The files' content when each finding was last raised, or first told open. */
    private final Map<String, Integer> raisedOn = new HashMap<>();

    /**
     * The same as the stored rounds tell it. While they hold a finding open, raising it again in a
     * round that is not stored leaves them with the copy they have, on the file as it was then.
     */
    private final Map<String, Integer> knownRaisedOn = new HashMap<>();

    /** The findings the stored rounds hold open. */
    private final Set<String> storedOpen = new HashSet<>();

    /** The content of each file at the head under review, and at every head reviewed. */
    private Map<String, Integer> content = new HashMap<>();

    private final Map<String, Map<String, Integer>> contentAt = new HashMap<>();

    /** The defects whose code left the diff, at the head under review and at every one reviewed. */
    private Set<ReviewResponse.Finding> gone = Set.of();

    private final Map<String, Set<ReviewResponse.Finding>> goneAt = new HashMap<>();
    private int pushes;

    /**
     * The findings only whose thread tells when they appeared: posted alone, or by a round that
     * lost its rows and its response.
     */
    private final Set<String> onlyThread = new HashSet<>();

    /** The findings with a thread on the pull request, of this copy or an earlier one. */
    private final Set<String> hadThread = new HashSet<>();

    /**
     * The items a finding replaced whose thread is not on the pull request, refused or deleted: a
     * thread stands for an item only while it is there.
     */
    private final Set<String> listedAgain = new HashSet<>();

    /** Whether the round being run could not read all there is on the pull request. */
    private boolean misread;

    /** What the model called resolved in the round being run. */
    private final Set<String> modelResolved = new HashSet<>();

    /**
     * The findings a comment still on the conversation clears: one written after the copy the
     * rounds know of was raised. A copy raised later needs a comment of its own (#1897).
     */
    private final Set<String> cleared = new HashSet<>();

    /** Those of them the comment was written about: told open then, and not raised since. */
    private final Set<String> clearedSinceRaised = new HashSet<>();

    /** Those cleared once they were on the pull request and before a review of the same head. */
    private final Set<String> clearedBeforeReview = new HashSet<>();

    /** Those a stored round closed for that on the file they were raised on, with its content. */
    private final Map<String, Integer> clearedOn = new HashMap<>();

    /**
     * The contents of its file that a comment still on the conversation clears a finding for: what
     * it was raised or closed on before the comment, and what the comment closed it on.
     */
    private final Map<String, Set<Integer>> clearedFor = new HashMap<>();

    /**
     * Every content of its file that a finding was raised or closed on: the round that closed it
     * stands in for the one that raised it when that one is not stored.
     */
    private final Map<String, Set<Integer>> seenOn = new HashMap<>();

    /** The findings a maintainer ever replied to on a thread of their own. */
    private final Set<String> replied = new HashSet<>();

    /** The findings each item was replaced by, and the items replaced in the round being run. */
    private final Map<String, Set<ReviewResponse.Finding>> replacedBy = new HashMap<>();

    private final Set<String> replacedNow = new HashSet<>();

    /** Whether a round could not read the rows, so it knew less than the pull request was told. */
    private boolean lostARead;

    /** The findings a comment still on the conversation declines. */
    private final Set<String> refused = new HashSet<>();

    /** Whether the finding with no file is known by its row alone, and the heads held for it. */
    private boolean unplaced;

    private final Set<String> heldAt = new HashSet<>();

    private final Set<String> everRaised = new HashSet<>();

    /** Those a stored round raised: nothing tells of the others what a thread replaced. */
    private final Set<String> everStored = new HashSet<>();

    private final List<String> heads = new ArrayList<>();
    private final StringBuilder script = new StringBuilder();
    private final List<ReviewResponse.Finding> defects;

    /** Whether they are {@link #TWO_AND_BOTH}, each at a grade of its own. */
    private final boolean twoAndBoth;

    /** Whether the rows were ever written by a release that did not keep the round. */
    private boolean forgot;

    private int lossesLeft;
    private int losses;

    History(long seed) {
      random = new Random(seed);
      // Most histories lose two writes and turn on few findings: that is where an order is lost.
      lossesLeft = Math.min(2, random.nextInt(5));
      var shuffled = new ArrayList<>(DEFECTS);
      Collections.shuffle(shuffled, random);
      twoAndBoth = chance(0.25);
      defects =
          twoAndBoth
              ? TWO_AND_BOTH.stream().map(this::graded).toList()
              : List.copyOf(shuffled.subList(0, 1 + random.nextInt(3)));
      script.append("seed ").append(seed).append(", losing ").append(lossesLeft);
      pr.checksRounds = false;
      pr.postsSummary = chance(0.5);
      script.append(pr.postsSummary ? ", with a summary" : "");
      showCode();
    }

    /** {@code finding} as an item or with a thread, the first of the three low now and then. */
    private ReviewResponse.Finding graded(ReviewResponse.Finding finding) {
      var low = finding == TWO_AND_BOTH.getFirst() && chance(0.3);
      return finding.toBuilder()
          .risk(low ? "low" : finding.risk())
          .confidence(chance(0.5) ? "low" : "high")
          .build();
    }

    /** The patches of the head under review: each defect's code, unless it left the diff. */
    private void showCode() {
      for (var file : List.of(FILE, POOL, CLIENT)) {
        var patch = new StringBuilder("@@ -0,0 +1,1 @@\n+package orders;\n");
        DEFECTS.stream()
            .filter(defect -> file.equals(defect.file()))
            .filter(defect -> gone.stream().noneMatch(left -> key(left).equals(key(defect))))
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
              .filter(defect -> !gone.contains(defect) && chance(0.4))
              .map(defect -> defect.toBuilder().build())
              .toList();
      maintainerAnswers();
      var fixes = random.nextDouble();
      modelResolved.clear();
      pr.answer =
          statuses ->
              statuses.stream()
                  .filter(status -> !chance(0.1))
                  .map(
                      status ->
                          withStatus(
                              status,
                              chance(fixes) && modelResolved.add(status.key())
                                  ? "resolved"
                                  : "unresolved"))
                  .toList();
      if (chance(0.1)) {
        // The rows of a database the round was not kept in yet.
        script.append("rows forget their round; ");
        losses++;
        pr.states.forgetRounds();
        settled.clear();
        knownAnswered.clear();
        unplaced = false;
        forgot = true;
      }
      var lost = new TreeSet<Loss>();
      if (chance(0.1) && lossesLeft > 0) {
        lost.add(Loss.READ);
        lossesLeft--;
      }
      pr.losesReads = lost.contains(Loss.READ);
      pr.beforeWrites = result -> loseWrites(result, lost);

      var seen = new HashMap<String, Set<Integer>>();
      seenOn.forEach((key, contents) -> seen.put(key, Set.copyOf(contents)));

      misreads();
      postsOddly();

      var result = pr.round(raised);

      heads.add(pr.lastHead);
      contentAt.put(pr.lastHead, content);
      goneAt.put(pr.lastHead, gone);
      script
          .append("raises ")
          .append(result.findings().stream().map(f -> f.line() + "").toList())
          .append(", loses ")
          .append(lost)
          .append(" -> ")
          .append(result.reviewState())
          .append(", ")
          .append(result.previousStatuses().stream().map(this::told).toList());
      check(result, lost);
      checkDropped(raised, result);
      readsAgain();
      if (chance(0.1)) {
        clearsWhileItRan(defects.get(random.nextInt(defects.size())), keysOf(result), seen, lost);
      }
      if (chance(0.3)) {
        // A comment that was deleted answers nothing from then on.
        script.append(", then the conversation is deleted");
        pr.forgetConversation();
        cleared.clear();
        clearedSinceRaised.clear();
        clearedOn.clear();
        clearedFor.clear();
        refused.clear();
      }
      if (chance(0.1)) {
        deletesThread(defects.get(random.nextInt(defects.size())), lost);
      }
    }

    /** One round in six does not read all there is on the pull request. */
    private void misreads() {
      misread = chance(0.17);
      if (misread) {
        var what = random.nextInt(4);
        pr.readsReviews = what != 0;
        pr.cutsReviews = what == 1;
        pr.readsAllComments = what != 2;
        pr.losesReviewTime = what == 3;
        script.append("misread ").append(what).append("; ");
      }
    }

    private void readsAgain() {
      pr.readsReviews = true;
      pr.cutsReviews = false;
      pr.readsAllComments = true;
      pr.losesReviewTime = false;
    }

    /** GitHub refuses one review in ten, and one round in seven posts its threads one by one. */
    private void postsOddly() {
      pr.refusesReview = chance(0.1);
      pr.postsOneByOne = !pr.refusesReview && chance(0.15);
      script.append(pr.refusesReview ? "its review refused; " : "");
      script.append(pr.postsOneByOne ? "its threads one by one; " : "");
    }

    /**
     * Someone deletes the threads of an open finding nobody answered there. One posted alone, or by
     * a round nothing else tells of, leaves nothing to say when it appeared, so it stays.
     */
    private void deletesThread(ReviewResponse.Finding defect, Set<Loss> lost) {
      var key = key(defect);
      if (lost.contains(Loss.ROWS) && lost.contains(Loss.RESPONSE)
          || !live.containsKey(key)
          || onlyThread.contains(key)
          || answered.contains(key)
          || replied.contains(key)) {
        return;
      }
      script.append(", then the threads of ").append(name(defect)).append(" are deleted");
      pr.deleteThreads(defect);
      defects.stream()
          .map(FollowUpRounds::key)
          .filter(item -> replacedBy.getOrDefault(item, Set.of()).contains(defect))
          .forEach(listedAgain::add);
      live.remove(key);
      hadThread.remove(key);
    }

    /**
     * Each finding the model raised and the round did not post is one the pull request can still
     * see: counted as open, by itself or as the finding it repeats, or answered by a maintainer.
     */
    private void checkDropped(List<ReviewResponse.Finding> raised, ReviewResult result) {
      var posted = keysOf(result);
      var counted = OpenSetInvariants.openSet(result, BlockingStrictness.BALANCED).keySet();
      for (var finding : raised) {
        if (finding.file() == null || posted.contains(key(finding))) {
          continue;
        }
        var repeats =
            DEFECTS.stream()
                .filter(
                    defect -> defect.file() != null && DefectIdentity.sameDefect(finding, defect))
                .toList();
        assertTrue(
            repeats.stream().map(FollowUpRounds::key).anyMatch(counted::contains)
                || repeats.stream().map(FollowUpRounds::key).anyMatch(replacedNow::contains)
                || replacedBy.getOrDefault(key(finding), Set.of()).stream()
                    .anyMatch(this::isAnswered)
                || repeats.stream().anyMatch(prior -> isAnswered(prior) && covers(prior, repeats))
                || areAnswered(
                    repeats.stream()
                        .filter(prior -> !key(prior).equals(key(finding)))
                        .filter(prior -> everRaised.contains(key(prior)))
                        .toList()),
            "drops " + finding.title() + ":" + finding.line() + " and counts nothing for it");
      }
    }

    /** Whether a maintainer answered {@code parts}, the findings one repeats: each stored one. */
    private boolean areAnswered(List<ReviewResponse.Finding> parts) {
      return parts.stream().anyMatch(this::isAnswered)
          && parts.stream()
              .filter(part -> everStored.contains(key(part)))
              .allMatch(this::isAnswered);
    }

    /** Whether {@code prior} is the defect of each of {@code repeats}, not of a part of them. */
    private static boolean covers(
        ReviewResponse.Finding prior, List<ReviewResponse.Finding> repeats) {
      return repeats.stream().allMatch(other -> DefectIdentity.sameDefect(prior, other));
    }

    /** Whether a maintainer's answer still settles {@code prior}, on its file as it is now. */
    private boolean isAnswered(ReviewResponse.Finding prior) {
      var key = key(prior);
      return replied.contains(key)
          || refused.contains(key)
          || declined.contains(key)
          || clearedFor.getOrDefault(key, Set.of()).contains(content.getOrDefault(prior.file(), 0));
    }

    /** What {@code status} says of which finding. */
    private String told(ReviewResult.PreviousFindingStatus status) {
      return name(subjectOf(status)) + " " + status.status();
    }

    private ReviewResponse.Finding subjectOf(ReviewResult.PreviousFindingStatus status) {
      return status.fromEarlierRound()
          ? status.earlierRound().finding()
          : pr.lastPrevious.get(status.id() - 1);
    }

    private static String name(ReviewResponse.Finding defect) {
      return defect.line() + "";
    }

    private static ReviewResponse.PreviousFindingStatus withStatus(
        ReviewResponse.PreviousFindingStatus status, String value) {
      return new ReviewResponse.PreviousFindingStatus(status.id(), value, "n", status.key());
    }

    private void moveHead() {
      // Three in ten go back to a head, two more stay on one, and four fifths of the rest push.
      // With
      // no head yet there is only the rest.
      var move = random.nextDouble(heads.isEmpty() ? 0.51 : 0, 1);
      if (move < 0.3) {
        checkOut(heads.get(random.nextInt(heads.size())));
      } else if (move < 0.51) {
        checkOut(heads.getLast());
        script.append("same head; ");
      } else if (move < 0.902) {
        push(aFile());
      }
    }

    /** The file a push changes: any of the three when one finding reports two defects. */
    private String aFile() {
      if (twoAndBoth) {
        return defects.get(random.nextInt(defects.size())).file();
      }
      return chance(0.7) ? FILE : POOL;
    }

    private void checkOut(String head) {
      pr.checkOut(head);
      script.append("on ").append(head).append("; ");
      content = contentAt.get(head);
      gone = goneAt.get(head);
      showCode();
    }

    /** A push to {@code file}, which may take the code of some of its defects out of the diff. */
    private void push(String file) {
      pr.push(file);
      content = new HashMap<>(content);
      content.put(file, ++pushes);
      var left = new HashSet<>(gone);
      for (var defect : defects) {
        if (file.equals(defect.file())) {
          left.remove(defect);
          if (chance(0.1)) {
            left.add(defect);
          }
        }
      }
      gone = left;
      showCode();
      script.append("push ").append(file).append(", without ");
      script.append(gone.stream().map(History::name).toList()).append("; ");
    }

    /** What a maintainer says before the round: on the conversation, or on a finding's thread. */
    private void maintainerAnswers() {
      var defect = defects.get(random.nextInt(defects.size()));
      if (defect.file() == null) {
        return;
      }
      if (chance(0.15)) {
        script.append("clears ").append(name(defect)).append("; ");
        cleared.add(key(defect));
        clearedFor
            .computeIfAbsent(key(defect), k -> new HashSet<>())
            .addAll(seenOn.getOrDefault(key(defect), Set.of()));
        if (told.contains(key(defect))) {
          clearedSinceRaised.add(key(defect));
        }
        clearedBeforeReview.remove(key(defect));
        if (chance(0.3)) {
          script.append("while the round starts; ");
          pr.sayAsTheNextStarts(naming("resolved", defect));
        } else if (pr.postsSummary && heads.size() == 1 && chance(0.5)) {
          // The summary lists the finding already, though the review is not submitted.
          script.append("before the review; ");
          clearedBeforeReview.add(key(defect));
          pr.sayBeforeItWasSubmitted(naming("resolved", defect));
        } else {
          say("resolved", defect);
        }
      } else if (chance(0.08)) {
        script.append("refuses ").append(name(defect)).append("; ");
        refused.add(key(defect));
        say("declined", defect);
      } else if (chance(0.25) && told.contains(key(defect)) && live.containsKey(key(defect))) {
        answered.add(key(defect));
        replied.add(key(defect));
        knownAnswered.add(key(defect));
        if (chance(0.3)) {
          script.append("declines ").append(name(defect)).append("; ");
          pr.replyOnNewest(defect, "This is intended, we will not change it.");
          return;
        }
        var loses = lossesLeft > 0 && chance(0.1);
        script.append(loses ? "answers unrecorded " : "answers ").append(name(defect)).append("; ");
        if (loses) {
          losses++;
          lossesLeft--;
        }
        pr.states.losesWrites = loses;
        pr.resolvedByReply(defect);
        pr.states.losesWrites = false;
      }
    }

    private void say(String directive, ReviewResponse.Finding defect) {
      pr.say(naming(directive, defect));
    }

    private static String naming(String directive, ReviewResponse.Finding defect) {
      return "@thrillhousebot "
          + directive
          + " "
          + defect.file()
          + ":"
          + defect.line()
          + " — "
          + defect.title();
    }

    /**
     * A maintainer clears {@code defect} while the round just run was running, too late for it to
     * read. That says nothing of what the round {@code raised}, only of the copies before it, on
     * the contents of its file {@code seen} by then.
     */
    private void clearsWhileItRan(
        ReviewResponse.Finding defect,
        Set<String> raised,
        Map<String, Set<Integer>> seen,
        Set<Loss> lost) {
      if (defect.file() == null) {
        return;
      }
      var key = key(defect);
      script.append(", cleared ").append(name(defect)).append(" while it ran");
      if (pr.postsOneByOne || (pr.postsSummary && heads.size() == 1) || chance(0.5)) {
        pr.sayWhileItRan(naming("resolved", defect));
      } else {
        // The thread is attached to the round's review, which nobody can see yet.
        pr.sayBeforeItWasSubmitted(naming("resolved", defect));
      }
      var isNew = raised.contains(key);
      if (!isNew || !isTold(defect, lost)) {
        cleared.add(key);
      }
      if (!isNew && told.contains(key)) {
        clearedSinceRaised.add(key);
        if (Collections.frequency(heads, pr.lastHead) > 1) {
          clearedBeforeReview.add(key);
        }
      }
      clearedFor
          .computeIfAbsent(key, k -> new HashSet<>())
          .addAll((isNew ? seen : seenOn).getOrDefault(key, Set.of()));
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
      if (lossesLeft > 0 && chance(raisesAgain ? 0.3 : 0.02)) {
        // Killed once it had posted: one failure, and neither write.
        lost.add(Loss.ROWS);
        lost.add(Loss.RESPONSE);
        lossesLeft--;
      }
      lose(Loss.ROWS, closes ? 0.4 : 0.05, lost);
      lose(Loss.RESPONSE, raisesAgain ? 0.6 : 0.1, lost);
      lose(Loss.THREADS, closes ? 0.2 : 0.05, lost);
      losses += lost.size();
      pr.states.losesWrites = lost.contains(Loss.ROWS);
      pr.storesUnreadable = lost.contains(Loss.RESPONSE) && chance(0.3);
      pr.losesResponses = lost.contains(Loss.RESPONSE) && !pr.storesUnreadable;
      script.append(pr.storesUnreadable ? "stored unreadable; " : "");
      pr.unresolvedThreads =
          lost.contains(Loss.THREADS)
              ? new HashSet<>(DEFECTS.stream().map(FollowUpRounds::key).toList())
              : Set.of();
    }

    private void lose(Loss loss, double probability, Set<Loss> lost) {
      if (lossesLeft > 0 && !lost.contains(loss) && chance(probability)) {
        lost.add(loss);
        lossesLeft--;
      }
    }

    /** Reads {@code result} against what the pull request was told, then takes in what it says. */
    private void check(ReviewResult result, Set<Loss> lost) {
      var counted =
          new TreeSet<>(OpenSetInvariants.openSet(result, BlockingStrictness.BALANCED).keySet());
      checkUnplaced(result, lost, counted);
      counted.remove(NO_FILE);
      var closed = new HashSet<String>();
      var replaced = new HashSet<String>();
      weighedAnew.clear();
      for (var status : result.previousStatuses()) {
        var finding = subjectOf(status);
        if (finding.file() == null) {
          continue;
        }
        if (FollowUpAnalyzer.REPLACED_NOTE.equals(status.note())) {
          replaced.add(key(finding));
        } else if (!"unresolved".equals(status.status())) {
          assertTrue(mayClose(finding), "closes " + key(finding) + " as " + status);
          closed.add(key(finding));
          if (FindingLedger.JUSTIFIED.equals(status.status())) {
            declined.add(key(finding));
            if (status.fromEarlierRound()) {
              weighedAnew.add(key(finding));
            }
          }
        }
      }
      var stillTold = new TreeSet<>(told);
      stillTold.removeAll(closed);
      stillTold.removeAll(replaced);
      noteReplacements(replaced, keysOf(result));
      if (pr.refusesReview) {
        listedAgain.addAll(replaced);
      }
      lostARead |= lost.contains(Loss.READ);
      if (lostARead) {
        stillTold.removeIf(key -> !counted.contains(key) && isCarried(key, counted));
      }
      var raised = keysOf(result);
      raised.remove(NO_FILE);
      if (!lost.contains(Loss.READ)) {
        assertTrue(
            counted.containsAll(stillTold), "told open " + stillTold + ", counted " + counted);
      }
      if (losses == 0) {
        assertEquals(
            result.previousStatuses().stream()
                .filter(status -> FindingLedger.JUSTIFIED.equals(status.status()))
                .filter(status -> told.contains(key(subjectOf(status))))
                .count(),
            result.justifiedPreviousCount(),
            "a decline is displayed once, by the round it closes the finding in (#1410): "
                + result.previousStatuses());
        var known = new TreeSet<>(stillTold);
        known.addAll(raised);
        known.addAll(declined);
        known.addAll(listedAgain);
        assertTrue(known.containsAll(counted), "nothing was lost, yet " + counted + " is counted");
      }
      var again = new TreeSet<>(settled);
      again.removeAll(raised);
      again.retainAll(counted);
      assertEquals(Set.of(), again, "closed by a stored round and counted again");
      if (!stillTold.isEmpty()) {
        assertNotEquals(ReviewState.APPROVE, result.reviewState(), "approved over " + stillTold);
      }
      checkThreads(result, closed, lost);
      checkDeclined(raised);
      if (!forgot && !misread && !lost.contains(Loss.READ)) {
        checkCleared(raised, counted);
      }
      takeIn(lost, closed, replaced, raised, stillTold);
      checkOpenThreads(counted);
    }

    /**
     * No thread is open for a finding the round does not count, and one the pull request was told
     * open has its newest thread open (#1761). An older round's finding declined on the
     * conversation is let go: its status names no thread, so that thread stays open.
     */
    private void checkOpenThreads(Set<String> counted) {
      for (var defect : defects) {
        if (defect.file() == null) {
          continue;
        }
        var open = pr.openThreadsOf(defect);
        var newest = live.get(key(defect));
        if (told.contains(key(defect))) {
          assertTrue(newest == null || open.contains(newest), "resolved the live " + newest);
        }
        if (losses == 0 && !counted.contains(key(defect))) {
          assertEquals(Set.of(), open, "open threads of the closed " + name(defect));
        }
      }
    }

    /** The items the round's findings replace, those the round closes as it does among them. */
    private void noteReplacements(Set<String> replaced, Set<String> raised) {
      replacedNow.clear();
      replacedNow.addAll(replaced);
      for (var item : defects) {
        if (!isThread(item) && everRaised.contains(key(item))) {
          defects.stream()
              .filter(by -> !by.equals(item) && raised.contains(key(by)))
              .filter(by -> DefectIdentity.sameDefect(item, by))
              .forEach(by -> replacedBy.computeIfAbsent(key(item), k -> new HashSet<>()).add(by));
        }
      }
    }

    /**
     * Whether an open thread counts for the item under {@code key}, which it replaced: a round that
     * could not read the rows raises the thread without knowing of the item, so no status says so.
     */
    private boolean isCarried(String key, Set<String> counted) {
      return replacedBy.getOrDefault(key, Set.of()).stream()
          .anyMatch(by -> isThread(by) && counted.contains(key(by)));
    }

    /**
     * Whether anything tells that the round raised {@code finding}: nothing stored knows of a round
     * that lost its rows and its response, and only a thread is left of what it raised. The copy
     * before an item it raised again is then the one read.
     */
    private boolean isTold(ReviewResponse.Finding finding, Set<Loss> lost) {
      return (isThread(finding) && !pr.refusesReview)
          || !lost.contains(Loss.ROWS)
          || !lost.contains(Loss.RESPONSE);
    }

    private static boolean isThread(ReviewResponse.Finding finding) {
      return Finding.fromAiResponse(finding).postsInline();
    }

    /** The content, at the head under review, of the file the finding under {@code key} is on. */
    private Integer contentOf(String key) {
      return defects.stream()
          .filter(defect -> key.equals(key(defect)))
          .map(defect -> content.getOrDefault(defect.file(), 0))
          .findFirst()
          .orElseThrow();
    }

    /** Whether something shows that {@code finding} may be closed in this round. */
    private boolean mayClose(ReviewResponse.Finding finding) {
      var key = key(finding);
      return modelResolved.contains(key)
          || cleared.contains(key)
          || refused.contains(key)
          || answered.contains(key)
          || !raisedOn.getOrDefault(key, 0).equals(content.getOrDefault(finding.file(), 0));
    }

    /**
     * No thread handed on is live, and no finding a maintainer answered is posted again, unless the
     * round could not read the rows that may be all there is to know it by.
     */
    private void checkThreads(ReviewResult result, Set<String> closed, Set<Loss> lost) {
      var open = new HashMap<>(live);
      open.keySet().removeAll(closed);
      for (var left : pr.lastThreads) {
        assertTrue(
            Collections.disjoint(left.rootIds(), open.values()),
            "hands on the live thread of " + left.key());
      }
      for (var finding : result.findings()) {
        var key = OpenSetInvariants.key(finding.file(), finding.line(), finding.title());
        var again = "posts " + finding.title() + ":" + finding.line() + " again after its ";
        assertFalse(
            !lost.contains(Loss.READ) && knownAnswered.contains(key), again + "answered thread");
        assertTrue(
            misread
                || lost.contains(Loss.READ)
                || !content.getOrDefault(finding.file(), 0).equals(clearedOn.get(key)),
            again + "clear");
      }
    }

    /**
     * One a maintainer declined by name on the conversation is not posted again while the comment
     * stands and the stored rounds hold it open, whatever replaced it and was closed since. Once a
     * round recorded its decline nothing remembers it, and it may come back.
     */
    private void checkDeclined(Set<String> raised) {
      var back = new TreeSet<>(raised);
      back.retainAll(refused);
      back.retainAll(storedOpen);
      // One rated for a thread that never got one is posted, so that it gets it.
      defects.stream()
          .filter(defect -> isThread(defect) && !hadThread.contains(key(defect)))
          .forEach(defect -> back.remove(key(defect)));
      assertEquals(Set.of(), back, "posted again though declined");
    }

    /**
     * One a maintainer cleared by name on the conversation since it was last raised is counted no
     * more, however many rounds ago that was. A row that lost its round no longer tells when, and a
     * round that could not read all there is waits for one that can. Where a write was lost the row
     * tells of the finding by its head, and the last output there can be later than the comment.
     */
    private void checkCleared(Set<String> raised, Set<String> counted) {
      var kept = new TreeSet<>(counted);
      kept.retainAll(clearedSinceRaised);
      kept.removeAll(raised);
      if (losses > 0) {
        kept.removeAll(clearedBeforeReview);
      }
      assertEquals(Set.of(), kept, "counted though cleared");
    }

    private void takeIn(
        Set<Loss> lost,
        Set<String> closed,
        Set<String> replaced,
        Set<String> raised,
        Set<String> stillTold) {
      live.keySet().removeAll(closed);
      for (var key : closed) {
        seenOn.computeIfAbsent(key, k -> new HashSet<>()).add(contentOf(key));
        if (cleared.contains(key)) {
          clearedFor.computeIfAbsent(key, k -> new HashSet<>()).add(contentOf(key));
        }
      }
      if (!lost.contains(Loss.RESPONSE)) {
        closed.stream()
            .filter(clearedSinceRaised::contains)
            .filter(key -> knownRaisedOn.get(key).equals(contentOf(key)))
            .forEach(key -> clearedOn.put(key, contentOf(key)));
        storedOpen.removeAll(
            closed.stream().filter(key -> !weighedAnew.contains(key)).collect(Collectors.toSet()));
      }
      for (var key : raised) {
        if (!lost.contains(Loss.RESPONSE)) {
          storedOpen.add(key);
          knownRaisedOn.put(key, contentOf(key));
        } else if (!storedOpen.contains(key)) {
          knownRaisedOn.put(key, contentOf(key));
        }
      }
      defects.stream()
          .filter(defect -> raised.contains(key(defect)) && isTold(defect, lost))
          .forEach(defect -> cleared.remove(key(defect)));
      clearedSinceRaised.removeAll(raised);
      clearedOn.keySet().removeAll(raised);
      answered.removeAll(raised);
      knownAnswered.removeAll(raised);
      settled.removeAll(raised);
      // A row whose round is not known reads as open again when the close did not reach it.
      if (!lost.contains(Loss.RESPONSE) && !(forgot && lost.contains(Loss.ROWS))) {
        settled.addAll(closed);
        settled.removeAll(declined);
        settled.removeAll(raised);
      }
      for (var defect : defects) {
        if (raised.contains(key(defect))) {
          raisedOn.put(key(defect), content.getOrDefault(defect.file(), 0));
          seenOn.computeIfAbsent(key(defect), k -> new HashSet<>()).add(contentOf(key(defect)));
          onlyThread.remove(key(defect));
          live.remove(key(defect));
          if (isThread(defect) && !pr.refusesReview) {
            live.put(key(defect), pr.threadsOf(defect).getLast());
            hadThread.add(key(defect));
            if (pr.postsOneByOne || lost.contains(Loss.ROWS) && lost.contains(Loss.RESPONSE)) {
              onlyThread.add(key(defect));
            }
          }
        }
      }
      if (lost.contains(Loss.ROWS) && lost.contains(Loss.RESPONSE)) {
        // Nothing stored knows of this round: not what it raised, nor what that replaced.
        stillTold.addAll(replaced.stream().filter(told::contains).toList());
      } else {
        stillTold.addAll(raised);
      }
      everRaised.addAll(raised);
      if (!lost.contains(Loss.RESPONSE)) {
        everStored.addAll(raised);
      }
      told.clear();
      told.addAll(stillTold);
    }

    /**
     * A finding with no file whose round was not stored is known by its row alone. No review can
     * check it, so each holds its approval, until one of another head than a review that did.
     */
    private void checkUnplaced(ReviewResult result, Set<Loss> lost, Set<String> counted) {
      if (keysOf(result).contains(NO_FILE)) {
        // Nothing stored knows of a round that lost both, so it neither starts nor renews a hold.
        if (!lost.contains(Loss.ROWS) || !lost.contains(Loss.RESPONSE)) {
          unplaced = lost.contains(Loss.RESPONSE);
          heldAt.clear();
        }
        return;
      }
      if (!unplaced) {
        return;
      }
      if (heldAt.stream().anyMatch(head -> !head.equals(pr.lastHead))) {
        unplaced = counted.contains(NO_FILE);
        return;
      }
      assertNotEquals(
          ReviewState.APPROVE, result.reviewState(), "approved over the finding with no file");
      if (result.priorRoundsUnreadable() && !lost.contains(Loss.RESPONSE)) {
        heldAt.add(pr.lastHead);
      }
    }

    private static Set<String> keysOf(ReviewResult result) {
      var keys = new TreeSet<String>();
      result
          .findings()
          .forEach(f -> keys.add(OpenSetInvariants.key(f.file(), f.line(), f.title())));
      return keys;
    }
  }
}
