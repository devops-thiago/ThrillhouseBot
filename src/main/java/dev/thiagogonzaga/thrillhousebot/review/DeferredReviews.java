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

import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * The automatic reviews a limit held back and that still have to run: one per pull request, for the
 * latest head a limit held. A push inside the rate window ({@link AutoReviewRateLimiter}) or past a
 * full repository queue ({@link AutoReviewSlots}) is kept here instead of dropped, within the
 * bounds below, and {@link DeferredReviewRelease} hands it back to {@link ReviewDispatcher} once it
 * is due. Without this a head pushed inside the window was never reviewed, and an approval of the
 * previous head stayed on code nobody read.
 *
 * <p>Bounds. A pull request has one entry, and a newer request replaces it, so a burst of pushes
 * costs one review. A request that comes back from the dispatcher ({@link #requeue}) is not a newer
 * one: it leaves another head an event put here since in place, and is dropped in its favour. At
 * most {@link #MAX_PENDING} pull requests have an entry; past that a request for a pull request
 * that has none is refused and the caller records the skip, as it did before. At most {@link
 * #MAX_PENDING_PER_REPOSITORY} of them are pull requests of one repository, refused the same way,
 * so one repository cannot take the places of the others. An entry leaves when the pull request is
 * closed or merged, when a newer event for the pull request is dispatched, filtered out or skipped
 * because its head is already reviewed, when a review of its head is posted ({@link #reviewed}),
 * when {@link DeferredReviewRelease} finds the pull request paused or has its hand-back refused by
 * the executor, when the dispatcher finds the pull request a draft that is skipped as the review is
 * about to start, and at shutdown. Handing an entry out does not remove it, and neither does its
 * review starting: unless one of those removes it or a request for another head replaces it, it
 * stays, counted towards the limit, until {@link #GIVE_UP_AFTER} has passed since it was first
 * handed out. A request for the same head that comes back after that long (a repository queue that
 * stays full) is refused and its entry removed, instead of retried without end.
 *
 * <p>Memory. An entry keeps what names the review ({@link Held}) and not the pull request's
 * description, which GitHub allows to be 65,536 characters long and whoever opens the pull request
 * writes: the review reads the description again, with the title and the base, when it starts
 * ({@link ReviewContextLoader#resolveMissingPrDetails}). The text an entry keeps is at most {@link
 * #MAX_HELD_CHARS} characters, and a request with more is refused like one the store has no place
 * for. That is at most 4 KiB of text for an entry (two bytes a character), 4 MiB for the {@link
 * #MAX_PENDING_PER_REPOSITORY} entries of one repository and 40 MiB for all {@link #MAX_PENDING},
 * beside a few hundred bytes of fixed size for each.
 *
 * <p>A request handed out is still the pull request's only while its entry is the one {@link
 * #takeDue} left. An event that arrives before the request is handed back replaces or removes that
 * entry, so {@link DeferredReviewRelease} goes through {@link #handBack}, {@link #dropHandedOut}
 * and {@link #waitAgain}, which act on that entry alone and report {@link HandedOut#SUPERSEDED} or
 * {@link HandedOut#GONE} otherwise: the request then gives way and nothing is put back, removed or
 * counted for it. The dispatcher does the same for a handed-out request a limit turns away again
 * ({@link #waitUntil}).
 *
 * <p>State is in memory, like the limits it serves: a restart forgets the reviews still waiting.
 */
@ApplicationScoped
public class DeferredReviews {

  /** Most pull requests with a review waiting, or handed out less than an hour ago. */
  static final int MAX_PENDING = 10_000;

  /**
   * Most pull requests of one repository with an entry. The repository queue holds {@code
   * auto-review-max-queued-per-repo} reviews (50 by default) and sends the rest here, so without a
   * limit of its own one repository with many open pull requests could take every place.
   */
  static final int MAX_PENDING_PER_REPOSITORY = 1_000;

  /**
   * Most characters of text one entry keeps ({@link Held#chars}). GitHub's own limits (a login of
   * 39, a repository name of 100, a title of 256, a branch name of 255, a commit id of 64) add up
   * to less than half of it.
   */
  static final int MAX_HELD_CHARS = 2_048;

  /** How long after its first hand-out the same head may be deferred again. */
  static final Duration GIVE_UP_AFTER = Duration.ofHours(1);

  private static final long NEVER = -1;

  /** A pull request as the signed webhook payload names it. */
  record Key(long installationId, long repositoryId, int prNumber) {}

  /**
   * What an entry keeps of the review to run: enough to name the pull request and its head. The
   * description is not kept, and neither are the base commit and branch, which the review reads
   * with it when it starts. Every component that holds text is counted by {@link #chars}.
   */
  record Held(
      String owner,
      String repo,
      int prNumber,
      String commitSha,
      String prTitle,
      String defaultBranch,
      long installationId,
      long repositoryId,
      String rerunOf) {

    static Held of(ReviewOrchestrator.ReviewRequest request) {
      return new Held(
          request.owner(),
          request.repo(),
          request.prNumber(),
          request.commitSha(),
          request.prTitle(),
          request.defaultBranch(),
          request.installationId(),
          request.repositoryId(),
          request.rerunOf());
    }

    /** How many characters of text this keeps. */
    int chars() {
      return length(owner)
          + length(repo)
          + length(commitSha)
          + length(prTitle)
          + length(defaultBranch)
          + length(rerunOf);
    }

    private static int length(String text) {
      return text == null ? 0 : text.length();
    }

    /**
     * The automatic review to hand out. It carries no description, which tells the review to read
     * the pull request's title, description and base when it starts.
     */
    ReviewOrchestrator.ReviewRequest request() {
      return ReviewOrchestrator.ReviewRequest.builder(owner, repo, prNumber)
          .commitSha(commitSha)
          .prTitle(prTitle)
          .defaultBranch(defaultBranch)
          .installationId(installationId)
          .repositoryId(repositoryId)
          .rerunOf(rerunOf)
          .build();
    }
  }

  /**
   * One pull request's entry.
   *
   * @param held the review to run, for the latest head a limit held back
   * @param dueAt epoch millis from which the review may be handed out
   * @param released whether it was handed out and has not come back
   * @param firstReleasedAt epoch millis this head was first handed out, or {@link #NEVER}
   * @param fromEvent whether an event put this head here, rather than a request coming back
   * @param handedBack whether the dispatcher took it after it was handed out; until then it is on
   *     its way there, and removing the entry is enough to keep its review from running
   */
  record Pending(
      Held held,
      long dueAt,
      boolean released,
      long firstReleasedAt,
      boolean fromEvent,
      boolean handedBack) {}

  /**
   * An entry an event removed.
   *
   * @param request the review it kept, as it was or would have been handed out
   * @param handedBack whether the dispatcher had taken that review, so that only the dispatcher can
   *     say whether it still waits to start; {@code false} for one that still waited here or was on
   *     its way to the dispatcher, which the removal keeps from running
   */
  public record Forgotten(ReviewOrchestrator.ReviewRequest request, boolean handedBack) {}

  /** What became of a request {@link #takeDue} handed out, when it came back to its entry. */
  public enum HandedOut {
    /** The dispatcher took it. Its entry stays, marked as handed out. */
    HANDED_BACK,
    /** It waits to be handed out again. */
    WAITS_AGAIN,
    /** Its entry was removed and no review waits for the pull request: the caller counts a skip. */
    DROPPED,
    /**
     * The entry is no longer this request's: an event replaced it with a newer request. Nothing was
     * changed, and the request is not to be reviewed or counted.
     */
    SUPERSEDED,
    /**
     * The pull request has no entry: an event removed it, or it was given up an hour after its
     * first hand-out. Nothing was changed. {@link DeferredReviewRelease} treats it like {@link
     * #SUPERSEDED}; the dispatcher, which knows whether an event ruled the pull request out, counts
     * a skip for a review that is turned away with no entry to go back to.
     */
    GONE
  }

  /** What became of a request offered to the store. */
  private enum Outcome {
    KEPT,
    REFUSED,
    NEWER_HEAD_WAITS
  }

  final ConcurrentHashMap<Key, Pending> pending = new ConcurrentHashMap<>();

  private final int maxPending;
  private final int maxPendingPerRepository;
  private final LongSupplier clock;

  @Inject
  public DeferredReviews() {
    this(MAX_PENDING, MAX_PENDING_PER_REPOSITORY, System::currentTimeMillis);
  }

  /** Visible for tests: a small limit and a controllable clock. */
  DeferredReviews(int maxPending, LongSupplier clock) {
    this(maxPending, maxPending, clock);
  }

  /** Visible for tests: small limits and a controllable clock. */
  DeferredReviews(int maxPending, int maxPendingPerRepository, LongSupplier clock) {
    this.maxPending = maxPending;
    this.maxPendingPerRepository = maxPendingPerRepository;
    this.clock = clock;
  }

  /**
   * Keeps {@code request} to run from {@code dueAt}, in place of any request waiting for its pull
   * request. For the request of an event that just arrived, which is the newest the pull request
   * has; one that comes back from the dispatcher goes through {@link #requeue}.
   *
   * @return {@code false} when it was not kept, so the caller records the skip: as many pull
   *     requests have an entry as may, over every repository or in this one, and this one has none,
   *     this head has been coming back for {@link #GIVE_UP_AFTER}, or the request holds more text
   *     than an entry may keep ({@link #MAX_HELD_CHARS}), in which case nothing is left waiting for
   *     the pull request
   */
  public boolean defer(ReviewOrchestrator.ReviewRequest request, long dueAt) {
    return keep(request, dueAt, true) == Outcome.KEPT;
  }

  /** Like {@link #defer(ReviewOrchestrator.ReviewRequest, long)}, due {@code delay} from now. */
  public boolean deferFor(ReviewOrchestrator.ReviewRequest request, Duration delay) {
    return defer(request, clock.getAsLong() + delay.toMillis());
  }

  /**
   * Keeps {@code request} to run from {@code dueAt} when it comes back from the dispatcher: a limit
   * turned it away on its worker. Such a request can be older than the entry: a push that arrived
   * while it waited for its turn put a newer head here. That head stays, and this request is
   * dropped in its favour. Only for the pull request's worker, and only for a request an event
   * dispatched; a request {@link #takeDue} handed out goes back through {@link #waitAgain} or
   * {@link #waitUntil}, which do not make an entry again that an event removed meanwhile.
   *
   * @return {@code false} when the pull request is left with no review waiting, so the caller
   *     records the skip, as for {@link #defer}; {@code true} when this request was kept or a newer
   *     head waits in its place
   */
  public boolean requeue(ReviewOrchestrator.ReviewRequest request, long dueAt) {
    return keep(request, dueAt, false) != Outcome.REFUSED;
  }

  /** Like {@link #requeue(ReviewOrchestrator.ReviewRequest, long)}, due {@code delay} from now. */
  public boolean requeueFor(ReviewOrchestrator.ReviewRequest request, Duration delay) {
    return requeue(request, clock.getAsLong() + delay.toMillis());
  }

  private Outcome keep(ReviewOrchestrator.ReviewRequest request, long dueAt, boolean fromEvent) {
    long now = clock.getAsLong();
    var outcome = new Outcome[] {Outcome.REFUSED};
    var key = key(request);
    var held = Held.of(request);
    pending.compute(
        key,
        (_, previous) -> {
          if (!fromEvent && newerHeadWaits(previous, request)) {
            outcome[0] = Outcome.NEWER_HEAD_WAITS;
            return previous;
          }
          boolean sameHead = sameHead(previous, request);
          long retryingSince = sameHead ? previous.firstReleasedAt() : NEVER;
          if (held.chars() > MAX_HELD_CHARS || (previous == null && noPlaceFor(key))) {
            return null;
          }
          if (retryingSince != NEVER && now - retryingSince >= GIVE_UP_AFTER.toMillis()) {
            return null;
          }
          outcome[0] = Outcome.KEPT;
          return new Pending(
              held,
              dueAt,
              false,
              retryingSince,
              fromEvent || (sameHead && previous.fromEvent()),
              false);
        });
    logOutcome(outcome[0], request, dueAt - now);
    return outcome[0];
  }

  /**
   * Whether a pull request with no entry can get none: as many pull requests have one as may, over
   * every repository or in its own. The repository's entries are counted by reading the keys, which
   * only a pull request without an entry pays for, so no count has to be kept in step with every
   * path that removes an entry. The keys are read only once the store holds as many entries as one
   * repository may have, and the reading stops at the entry that fills the repository's share.
   */
  private boolean noPlaceFor(Key key) {
    int held = pending.size();
    if (held >= maxPending) {
      return true;
    }
    if (held < maxPendingPerRepository) {
      return false;
    }
    int ofRepository = 0;
    var keys = pending.keySet().iterator();
    while (ofRepository < maxPendingPerRepository && keys.hasNext()) {
      var other = keys.next();
      if (other.installationId() == key.installationId()
          && other.repositoryId() == key.repositoryId()) {
        ofRepository++;
      }
    }
    return ofRepository >= maxPendingPerRepository;
  }

  private static void logOutcome(
      Outcome outcome, ReviewOrchestrator.ReviewRequest request, long delayMs) {
    if (outcome == Outcome.KEPT) {
      Log.infof(
          "Automatic review of %s/%s #%d (sha: %s) deferred for %dms: a limit on automatic reviews"
              + " holds it back, and it runs once the limit allows",
          request.owner(),
          request.repo(),
          request.prNumber(),
          request.commitSha(),
          Math.max(0, delayMs));
    } else if (outcome == Outcome.NEWER_HEAD_WAITS) {
      Log.infof(
          "Automatic review of %s/%s #%d (sha: %s) not deferred again: a newer head of the pull"
              + " request waits for the limit, and that one is reviewed",
          request.owner(), request.repo(), request.prNumber(), request.commitSha());
    }
  }

  /**
   * Whether the entry holds another head that an event put there. A head only a returning request
   * put there is replaced: the pull request's worker runs its requests in order, so the one that
   * returns later is the newer of the two.
   */
  private static boolean newerHeadWaits(
      Pending previous, ReviewOrchestrator.ReviewRequest request) {
    return previous != null
        && previous.fromEvent()
        && previous.held().commitSha() != null
        && request.commitSha() != null
        && !previous.held().commitSha().equalsIgnoreCase(request.commitSha());
  }

  private static boolean sameHead(Pending previous, ReviewOrchestrator.ReviewRequest request) {
    return previous != null
        && previous.held().commitSha() != null
        && previous.held().commitSha().equalsIgnoreCase(request.commitSha());
  }

  /**
   * Hands out the requests that are due, each once: an entry stays, marked as handed out, until a
   * request for its pull request is kept in its place, its pull request is forgotten, or {@link
   * #GIVE_UP_AFTER} has passed since its first hand-out. A request handed out carries no
   * description ({@link Held#request}).
   */
  public List<ReviewOrchestrator.ReviewRequest> takeDue() {
    long now = clock.getAsLong();
    var due = new ArrayList<ReviewOrchestrator.ReviewRequest>();
    for (var key : pending.keySet()) {
      pending.computeIfPresent(key, (_, entry) -> afterTick(entry, now, due));
    }
    return due;
  }

  /** The entry a tick leaves in place of {@code entry}; {@code null} removes it. */
  private static Pending afterTick(
      Pending entry, long now, List<ReviewOrchestrator.ReviewRequest> due) {
    if (entry.released()) {
      return now - entry.firstReleasedAt() >= GIVE_UP_AFTER.toMillis() ? null : entry;
    }
    if (entry.dueAt() > now) {
      return entry;
    }
    due.add(entry.held().request());
    return new Pending(
        entry.held(),
        entry.dueAt(),
        true,
        entry.firstReleasedAt() == NEVER ? now : entry.firstReleasedAt(),
        entry.fromEvent(),
        false);
  }

  /**
   * Hands {@code request} to {@code dispatch} if its entry is still the one {@link #takeDue} left,
   * and removes the entry when {@code dispatch} refuses it. The check and the hand-back are one
   * step for the pull request: an event dispatched before it has removed the entry, so the request
   * is not handed back over the event's newer one, and an event dispatched after it queues behind
   * the request and replaces it.
   *
   * @param dispatch queues the request, and answers {@code false} when it could not; it must not
   *     come back to this store
   * @return {@link HandedOut#HANDED_BACK}, {@link HandedOut#DROPPED} when {@code dispatch} refused
   *     the request, {@link HandedOut#SUPERSEDED} or {@link HandedOut#GONE}
   */
  public HandedOut handBack(
      ReviewOrchestrator.ReviewRequest request,
      Predicate<ReviewOrchestrator.ReviewRequest> dispatch) {
    var fate = new HandedOut[] {HandedOut.GONE};
    pending.computeIfPresent(
        key(request),
        (_, entry) -> {
          if (!handedOut(entry, request)) {
            fate[0] = HandedOut.SUPERSEDED;
            return entry;
          }
          boolean taken = dispatch.test(request);
          fate[0] = taken ? HandedOut.HANDED_BACK : HandedOut.DROPPED;
          return taken ? withTheDispatcher(entry) : null;
        });
    return fate[0];
  }

  /**
   * Removes the entry of {@code request} if it is still the one {@link #takeDue} left.
   *
   * @return {@link HandedOut#DROPPED}, {@link HandedOut#SUPERSEDED} or {@link HandedOut#GONE}
   */
  public HandedOut dropHandedOut(ReviewOrchestrator.ReviewRequest request) {
    var fate = new HandedOut[] {HandedOut.GONE};
    pending.computeIfPresent(
        key(request),
        (_, entry) -> {
          if (!handedOut(entry, request)) {
            fate[0] = HandedOut.SUPERSEDED;
            return entry;
          }
          fate[0] = HandedOut.DROPPED;
          return null;
        });
    return fate[0];
  }

  /**
   * Makes {@code request} wait {@code delay} to be handed out again, like {@link #waitUntil}.
   *
   * @return {@link HandedOut#WAITS_AGAIN}, {@link HandedOut#DROPPED} when it was given up, {@link
   *     HandedOut#SUPERSEDED} or {@link HandedOut#GONE}
   */
  public HandedOut waitAgain(ReviewOrchestrator.ReviewRequest request, Duration delay) {
    return waitUntil(request, clock.getAsLong() + delay.toMillis());
  }

  /**
   * Makes {@code request} wait until {@code dueAt} to be handed out again, if its entry is still
   * the one {@link #takeDue} left, and removes the entry instead once {@link #GIVE_UP_AFTER} has
   * passed since its first hand-out. For a request that was handed out and could not be handed
   * back, or that a limit turned away again on its worker: it goes back to its own entry and to no
   * other, so an entry an event removed meanwhile is not made again.
   *
   * @return {@link HandedOut#WAITS_AGAIN}, {@link HandedOut#DROPPED} when it was given up, {@link
   *     HandedOut#SUPERSEDED} or {@link HandedOut#GONE}
   */
  public HandedOut waitUntil(ReviewOrchestrator.ReviewRequest request, long dueAt) {
    long now = clock.getAsLong();
    var fate = new HandedOut[] {HandedOut.GONE};
    pending.computeIfPresent(
        key(request),
        (_, entry) -> {
          if (!handedOut(entry, request)) {
            fate[0] = HandedOut.SUPERSEDED;
            return entry;
          }
          if (now - entry.firstReleasedAt() >= GIVE_UP_AFTER.toMillis()) {
            fate[0] = HandedOut.DROPPED;
            return null;
          }
          fate[0] = HandedOut.WAITS_AGAIN;
          return new Pending(
              entry.held(), dueAt, false, entry.firstReleasedAt(), entry.fromEvent(), false);
        });
    return fate[0];
  }

  private static Pending withTheDispatcher(Pending entry) {
    return new Pending(
        entry.held(), entry.dueAt(), true, entry.firstReleasedAt(), entry.fromEvent(), true);
  }

  /**
   * Whether {@code entry} is the one {@link #takeDue} left when it handed {@code request} out. A
   * request kept since, for the same head or another, is not handed out yet.
   */
  private static boolean handedOut(Pending entry, ReviewOrchestrator.ReviewRequest request) {
    return entry.released() && entry.held().equals(Held.of(request));
  }

  /**
   * Drops whatever is kept for the pull request: a newer event decides about it now.
   *
   * @return the entry that was dropped, if one was. Dropping an entry the dispatcher has taken does
   *     not by itself stop its review. Only {@link ReviewDispatcher#ruleOut} calls this, and it
   *     stops that review too
   */
  public Optional<Forgotten> forget(RepoScope scope, int prNumber) {
    var removed = pending.remove(new Key(scope.installationId(), scope.repositoryId(), prNumber));
    return Optional.ofNullable(removed)
        .map(entry -> new Forgotten(entry.held().request(), entry.handedBack()));
  }

  /** Drops whatever is kept for the request's pull request. */
  public void forget(ReviewOrchestrator.ReviewRequest request) {
    pending.remove(key(request));
  }

  /**
   * Drops the entry of the pull request when it is for {@code headSha}: a review of that head has
   * been posted, by a manual {@code /review} or otherwise, so the head needs no review a limit held
   * back. An entry for another head stays: that head was not reviewed.
   *
   * @return whether a review was dropped that the dispatcher had not taken yet, so that dropping
   *     the entry is what keeps it from running; {@code false} for the entry of a review the
   *     dispatcher took, which is the one that was posted or one the dispatcher answers for
   */
  public boolean reviewed(RepoScope scope, int prNumber, String headSha) {
    var notTakenYet = new boolean[1];
    pending.computeIfPresent(
        new Key(scope.installationId(), scope.repositoryId(), prNumber),
        (_, entry) -> {
          if (!headSha.equalsIgnoreCase(entry.held().commitSha())) {
            return entry;
          }
          notTakenYet[0] = !entry.handedBack();
          return null;
        });
    return notTakenYet[0];
  }

  /** Whether nothing is kept, waiting or handed out. */
  public boolean isEmpty() {
    return pending.isEmpty();
  }

  /** Drops every entry. Called at shutdown, when nothing more is handed out. */
  public void clear() {
    pending.clear();
  }

  private static Key key(ReviewOrchestrator.ReviewRequest request) {
    return new Key(request.installationId(), request.repositoryId(), request.prNumber());
  }
}
