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
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Random review histories with lost writes (#1437): findings raised, closed and raised again at the
 * same line or another, on new heads, heads reviewed twice and heads a force-push brings back, with
 * code that leaves the diff and comes back, files listed without a patch, files that move, trade
 * names or leave another file at theirs, a new file at the name one moved from, force-pushes,
 * maintainers who answer on a thread or on the conversation, findings with no file, and up to two
 * failures on the way (a round's rows or its response not written, both when it is killed once it
 * has posted, a thread not resolved, the rows not read, a row a reply did not close). Whatever the
 * order:
 *
 * <ul>
 *   <li>a finding the pull request was told is open is counted until a round closes it with a
 *       status, and no round approves over it;
 *   <li>a round closes one only when a maintainer answered it or its file changed since it was
 *       raised, by its name changing alone never;
 *   <li>one a maintainer answered on its thread is not posted again, nor one a maintainer cleared
 *       on the conversation while its file is as it was raised and closed on and the comment
 *       stands; and one a stored round closed is not counted again unless it is raised again;
 *   <li>a finding the model raises is posted, unless the round counts it or one it repeats as open,
 *       or a maintainer answered one of those (#1890): on its thread, declined on the conversation,
 *       or cleared there while its file is as it was. One that repeats two defects needs an answer
 *       to both, unless what replaced it was answered;
 *   <li>no round is handed a live thread to resolve: one of a finding told open, or opened since
 *       the close by a round nothing stored knows of;
 *   <li>no round approves over a finding with no file whose round was not stored, until a push
 *       after a review held for it;
 *   <li>none closes one as gone from the diff while its code is in its file; on a file listed
 *       without a patch that holds it, or cannot be read, only a maintainer closes it;
 *   <li>a row is open exactly while its finding is counted ({@link FollowUpRounds} checks it after
 *       every round that writes its rows).
 * </ul>
 *
 * <p>The oracle is what each round told the pull request, never what was stored. The one thing it
 * lets go is a finding whose round lost both its rows and its response: nothing stored knows it was
 * raised, and only its thread is watched.
 *
 * <p>A failure names its seed. {@code -Dround.histories=N} runs more of them.
 */
class RandomRoundHistoryTest {

  private static final int HISTORIES = Integer.getInteger("round.histories", 1000);
  private static final int MAX_ROUNDS = 8;

  private static final String FILE = "src/Orders.java";
  private static final String POOL = "src/Pool.java";
  private static final String CLIENT = "src/Client.java";
  private static final List<String> FILES = List.of(FILE, POOL, CLIENT);

  /** What the diff shows of a file no defect is on. */
  private static final String OTHER_CODE = "@@ -0,0 +1,1 @@\n+package other;";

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
    for (var seed = Integer.getInteger("round.seed", 0); seed < HISTORIES; seed++) {
      new History(seed).run();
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

    /**
     * Those whose rows were not written by the round that raised them: a later one writes a row
     * that names no head, so no comparison can tell what their file was renamed to since.
     */
    private final Set<String> raisedAtNoKnownHead = new HashSet<>();

    /** The findings the stored rounds hold open. */
    private final Set<String> storedOpen = new HashSet<>();

    /** The content of each file at the head under review, and at every head reviewed. */
    private Map<String, Integer> content = new HashMap<>();

    private final Map<String, Map<String, Integer>> contentAt = new HashMap<>();

    /** The defects whose code left the diff, at the head under review and at every one reviewed. */
    private Set<ReviewResponse.Finding> gone = Set.of();

    private final Map<String, Set<ReviewResponse.Finding>> goneAt = new HashMap<>();
    private int pushes;

    /** The files listed without a patch, and whether each can be read at that head. */
    private Map<String, Boolean> withoutPatch = Map.of();

    private final Map<String, Map<String, Boolean>> withoutPatchAt = new HashMap<>();

    /** The name of each file that moved, at the head under review and at every one reviewed. */
    private Map<String, String> names = Map.of();

    private final Map<String, Map<String, String>> namesAt = new HashMap<>();

    /** How often each file was written anew, at the head under review and at every one reviewed. */
    private Map<String, Integer> written = Map.of();

    private final Map<String, Map<String, Integer>> writtenAt = new HashMap<>();

    /** The names another file has since the one first called so moved, at each head likewise. */
    private Set<String> taken = Set.of();

    private final Map<String, Set<String>> takenAt = new HashMap<>();

    /** The line of history of the head under review and of every one reviewed. */
    private int line;

    private final Map<String, Integer> lineAt = new HashMap<>();

    /** What tells where the file of a finding went since the stored round that raised it. */
    private final Map<String, Raise> raises = new HashMap<>();

    /**
     * One raise of a finding.
     *
     * @param blobKept whether the round's response and row were both written, so that the row tells
     *     what its file held
     */
    private record Raise(int content, int written, int line, boolean blobKept) {}

    /** A raise after which nothing says which of two copies the stored rounds know. */
    private static final Raise LOST = new Raise(-1, -1, -1, false);

    /** The files that ever moved. */
    private final Set<String> everMoved = new HashSet<>();

    /** Draws how a push leaves its file listed and what moves, apart from {@link #random}. */
    private final Random listing;

    /** The findings a comment still on the conversation clears. */
    private final Set<String> cleared = new HashSet<>();

    /** Those of them the comment was written about: told open then, and not raised since. */
    private final Set<String> clearedSinceRaised = new HashSet<>();

    /** Those a stored round closed for that on the file they were raised on, with its content. */
    private final Map<String, Integer> clearedOn = new HashMap<>();

    /**
     * The contents of its file that a comment still on the conversation clears a finding for. The
     * verdict clears a copy raised after the comment was written too, so that one is let go here.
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
      listing = new Random(~seed);
      pr.headFiles = path -> headFile(pr.idOf(path));
      for (var file : FILES) {
        if (listing.nextBoolean()) {
          pr.inBase.add(file);
        } else if (listing.nextBoolean()) {
          var other = pr.movedAwayBefore(file, file.replace("src/", "kept/"));
          pr.patches.put(other, OTHER_CODE);
        }
        pr.push(file);
      }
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
      pr.tooLarge.clear();
      pr.binary.clear();
      (listing.nextBoolean() ? pr.tooLarge : pr.binary).addAll(withoutPatch.keySet());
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

    /** The code of {@code file} at the head under review, for one listed without a patch. */
    private Optional<List<String>> headFile(String file) {
      return Boolean.TRUE.equals(withoutPatch.get(file))
          ? Optional.of(
              DEFECTS.stream()
                  .filter(defect -> file.equals(defect.file()) && !isGone(defect))
                  .map(ReviewResponse.Finding::suggestionOld)
                  .toList())
          : Optional.empty();
    }

    /** Whether the code of {@code finding} left its file. */
    private boolean isGone(ReviewResponse.Finding finding) {
      return gone.stream().anyMatch(left -> key(left).equals(key(finding)));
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
              // Raised on a file that moved, it would be another finding: its file is in its key.
              .filter(defect -> defect.file() == null || !names.containsKey(defect.file()))
              .map(defect -> defect.toBuilder().build())
              .toList();
      maintainerAnswers();
      var fixes = random.nextDouble();
      pr.answer =
          statuses ->
              statuses.stream()
                  .filter(status -> !chance(0.1))
                  .map(status -> withStatus(status, chance(fixes) ? "resolved" : "unresolved"))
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

      var result = pr.round(raised);

      heads.add(pr.lastHead);
      contentAt.put(pr.lastHead, content);
      withoutPatchAt.put(pr.lastHead, withoutPatch);
      namesAt.put(pr.lastHead, names);
      writtenAt.put(pr.lastHead, written);
      takenAt.put(pr.lastHead, taken);
      lineAt.put(pr.lastHead, line);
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
                || repeats.stream().anyMatch(this::movesUncounted)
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

    /**
     * Whether the file is listed with no line counted and had another name once. The comparison of
     * two heads that name it differently counts none either, so this test, which knows its content
     * by version, does not judge what a clear covers there.
     */
    private boolean movesUncounted(ReviewResponse.Finding finding) {
      return pr.binary.contains(finding.file()) && everMoved.contains(finding.file());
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
      if (heads.isEmpty()) {
        return;
      }
      if (listing.nextDouble() < 0.2) {
        moveAFile();
      }
      if (listing.nextDouble() < 0.05) {
        tradeNames();
      }
      if (listing.nextDouble() < 0.08) {
        pr.forcePush();
        line = ++pushes;
        script.append("force-push; ");
      }
    }

    /**
     * Moves a file and changes nothing in it: to a new name, or back to the one it had first. One
     * in four moves leaves another file at the old name.
     */
    private void moveAFile() {
      var file = FILES.get(listing.nextInt(3));
      var old = names.getOrDefault(file, file);
      var back = names.containsKey(file) && !taken.contains(file) && listing.nextBoolean();
      // Not a path the old one is the end of: those two would read as one file.
      var name = back ? file : file.replace("src/", "moved" + ++pushes + "/");
      pr.move(old, name);
      rename(file, name);
      if (old.equals(file) && listing.nextInt(4) == 0) {
        pr.patches.put(pr.create(old), OTHER_CODE);
        taken = new HashSet<>(taken);
        taken.add(old);
        script.append("leaves another at ").append(old).append("; ");
      }
    }

    /** Two files that have their first names trade them. */
    private void tradeNames() {
      if (names.containsKey(FILE) || names.containsKey(POOL)) {
        return;
      }
      pr.swap(FILE, POOL);
      rename(FILE, POOL);
      rename(POOL, FILE);
      taken = new HashSet<>(taken);
      taken.addAll(List.of(FILE, POOL));
    }

    private void rename(String file, String name) {
      everMoved.add(file);
      names = new HashMap<>(names);
      if (file.equals(name)) {
        names.remove(file);
      } else {
        names.put(file, name);
      }
      script.append("moves ").append(file).append(" to ").append(name).append("; ");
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
      withoutPatch = withoutPatchAt.get(head);
      names = namesAt.get(head);
      written = writtenAt.get(head);
      taken = takenAt.get(head);
      line = lineAt.get(head);
      showCode();
    }

    /** A push to {@code file}, which may take the code of some of its defects out of the diff. */
    private void push(String file) {
      if (listing.nextInt(8) == 0) {
        pr.rewrite(names.getOrDefault(file, file));
        written = new HashMap<>(written);
        written.merge(file, 1, Integer::sum);
        script.append("writes anew by ");
      } else {
        pr.push(names.getOrDefault(file, file));
      }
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
      withoutPatch = new HashMap<>(withoutPatch);
      withoutPatch.remove(file);
      if (listing.nextDouble() < 0.2) {
        withoutPatch.put(file, listing.nextBoolean());
        script.append("no patch, readable ").append(withoutPatch).append("; ");
      }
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
        say("resolved", defect);
      } else if (chance(0.08)) {
        script.append("refuses ").append(name(defect)).append("; ");
        refused.add(key(defect));
        say("declined", defect);
      } else if (chance(0.25) && told.contains(key(defect)) && !pr.threadsOf(defect).isEmpty()) {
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
      pr.say(
          "@thrillhousebot "
              + directive
              + " "
              + defect.file()
              + ":"
              + defect.line()
              + " — "
              + defect.title());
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
      pr.losesResponses = lost.contains(Loss.RESPONSE);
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
          assertTrue(
              mayClose(finding, status.status()), "closes " + key(finding) + " as " + status);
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
        var known = new TreeSet<>(stillTold);
        known.addAll(raised);
        known.addAll(declined);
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
      takeIn(lost, closed, replaced, raised, stillTold);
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

    private static boolean isThread(ReviewResponse.Finding finding) {
      return Finding.fromAiResponse(finding).postsInline();
    }

    private String fileOf(String key) {
      return defects.stream()
          .filter(defect -> key.equals(key(defect)))
          .map(ReviewResponse.Finding::file)
          .findFirst()
          .orElseThrow();
    }

    /** The content, at the head under review, of the file the finding under {@code key} is on. */
    private Integer contentOf(String key) {
      return defects.stream()
          .filter(defect -> key.equals(key(defect)))
          .map(defect -> content.getOrDefault(defect.file(), 0))
          .findFirst()
          .orElseThrow();
    }

    /**
     * Whether something tells where the moved file of {@code finding} is now: its blob, when it
     * holds what it did and the row that says so was written and read, or the comparison, when the
     * head is on the line of the one it was raised at, git takes the file for the same and no other
     * has its old name.
     */
    private boolean isTraced(ReviewResponse.Finding finding) {
      var file = finding.file();
      var raise = raises.get(key(finding));
      if (raise == null || raisedAtNoKnownHead.contains(key(finding))) {
        return false;
      }
      return (raise.blobKept()
              && !pr.losesReads
              && raise.content() == content.getOrDefault(file, 0))
          || (raise.line() == line
              && raise.written() == written.getOrDefault(file, 0)
              && !taken.contains(file));
    }

    /** Whether something shows that {@code finding} may be closed in this round. */
    private boolean mayClose(ReviewResponse.Finding finding, String status) {
      var key = key(finding);
      if (cleared.contains(key) || refused.contains(key) || answered.contains(key)) {
        return true;
      }
      if (names.containsKey(finding.file()) && !isTraced(finding)) {
        return true;
      }
      var readable = withoutPatch.get(finding.file());
      if (Boolean.FALSE.equals(readable)
          || (!isGone(finding)
              && (readable != null || ClosedFindingNames.SUPERSEDED.equals(status)))) {
        return false;
      }
      // While no write was lost the model's word closes nothing on a file that is as it was. After
      // one the stored rounds may know an older copy of the finding, which its file changed since.
      return !raisedOn.getOrDefault(key, 0).equals(content.getOrDefault(finding.file(), 0))
          || (losses > 0 && !ClosedFindingNames.SUPERSEDED.equals(status));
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
        var raise = raises.getOrDefault(key, LOST);
        if (raise.blobKept() && (losses == 0 || (line == 0 && everMoved.isEmpty()))) {
          // Else nothing tells that the file is as it was cleared.
          assertNotEquals(
              content.getOrDefault(finding.file(), 0), clearedOn.get(key), again + "clear");
        }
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
      assertEquals(Set.of(), back, "posted again though declined");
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
        var file = fileOf(key);
        var raise =
            new Raise(
                contentOf(key),
                written.getOrDefault(file, 0),
                line,
                !lost.contains(Loss.ROWS) && !lost.contains(Loss.RESPONSE));
        raises.merge(key, raise, (known, now) -> known.equals(now) || now.blobKept() ? now : LOST);
      }
      raisedAtNoKnownHead.removeAll(raised);
      if (lost.contains(Loss.ROWS)) {
        raisedAtNoKnownHead.addAll(raised);
      }
      for (var key : raised) {
        if (!lost.contains(Loss.RESPONSE)) {
          storedOpen.add(key);
          knownRaisedOn.put(key, contentOf(key));
        } else if (!storedOpen.contains(key)) {
          knownRaisedOn.put(key, contentOf(key));
        }
      }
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
          var threads = pr.threadsOf(defect);
          if (!threads.isEmpty()) {
            live.put(key(defect), threads.getLast());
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
