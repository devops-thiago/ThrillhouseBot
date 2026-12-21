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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * The pull request's reviews as the bot acts on them: the listing {@link
 * GitHubReviewClient#listReviews} reads, and, when that listing was cut, the bot's own standing
 * approvals, dismissed reviews and pending review that fell outside it.
 *
 * <p>The listing holds at most {@link #MAX_LISTED_REVIEWS} reviews: the newest ones, or the newest
 * its walk reached when GitHub did not say which page is last. Every inline reply adds a review, so
 * anyone who can comment can put that many after an approval the bot gave, and an approval that is
 * not read is not dismissed when commits are pushed or a later round does not approve. No window
 * over everybody's reviews closes that, whichever end it starts from. So for a listing that reached
 * the limit the bot's approvals are asked for by author and state, which the GraphQL API filters on
 * the server: other people's reviews cannot push them out of that answer. Most of them are older
 * than everything in the listing, but one can be newer when the walk stopped short of the newest
 * reviews. So the two are merged by review id, which GitHub hands out in order, and the result is
 * oldest first whichever side a review came from.
 *
 * <p>The reviews GitHub still counts as {@code APPROVED} are asked for, the newest {@value
 * #APPROVALS_PER_LOGIN} for each of the bot's logins; each push dismisses the ones standing, so
 * there is rarely more than one. The bot's {@code DISMISSED} reviews are asked for the same way, on
 * their own so they cannot crowd an approval out: {@link ApprovalOnPush} reads them to tell that
 * the head the rate window covers lost its approval, and one GitHub dismissed on a push can lie
 * outside the listing just as an approval can. Each login is read by itself. When a login's read
 * fails, a warning names it and says that an approval by it outside the listing was not checked;
 * what the other logins' reads returned is still added, and the listing is returned as it is only
 * when every login's read failed.
 *
 * <p>The bot's {@code PENDING} review is asked for in the same call. A round opens a pending review
 * of its own and falls back to posting its inline comments one by one when GitHub turns that down.
 * The code takes an earlier pending review by the bot for a reason GitHub may do so, and does not
 * rely on it. So one that a round left behind (it died between opening and submitting it) is
 * deleted first, and it can lie outside the listing like any other review. Whether GitHub answers
 * an App's own pending review to this read was not confirmed on a live pull request; the first one
 * found this way is logged at info. An answer without that list is logged at warn and costs the
 * approvals nothing.
 *
 * <p>Dismissed reviews are never taken back, so on a long pull request there can be more of the
 * bot's than one page holds, and the one for the covered head need not be among the newest. The
 * pages before the first are therefore read too, at most {@value #MAX_DISMISSED_PAGES} in all for a
 * login. A failure there, or more pages than that, is logged at warn and keeps everything read up
 * to it: the approvals are not given up for a dismissed review that could not be read.
 */
@ApplicationScoped
public class ReviewListing {

  private static final String ACCEPT = "application/vnd.github+json";

  /** The most reviews {@link GitHubReviewClient#listReviews} returns: every page it keeps, full. */
  static final int MAX_LISTED_REVIEWS =
      GitHubReviewClient.MAX_REVIEW_PAGES * GitHubReviewClient.REVIEWS_PER_PAGE;

  static final int APPROVALS_PER_LOGIN = 100;

  /** The most pages of one login's dismissed reviews that are read, the first one included. */
  static final int MAX_DISMISSED_PAGES = 10;

  private static final String NODES = "nodes";

  /**
   * The review's REST id. GraphQL answers this field as a {@code BigInt}, which is text in the JSON
   * answer; {@code databaseId}, the 32-bit field of the same meaning, is deprecated for removal.
   */
  private static final String FULL_DATABASE_ID = "fullDatabaseId";

  /** A review id as text: digits only, and few enough to fit a {@code long}. */
  private static final Pattern REVIEW_ID = Pattern.compile("\\d{1,18}");

  private static final String APPROVED = "APPROVED";
  private static final String DISMISSED = "DISMISSED";
  private static final String REVIEWS = "reviews";
  private static final String DISMISSED_REVIEWS = "dismissed";
  private static final String PENDING = "PENDING";
  private static final String PENDING_REVIEWS = "pending";
  private static final String PAGE_INFO = "pageInfo";
  private static final String START_CURSOR = "startCursor";

  private static final String APPROVALS_QUERY =
      """
      query($owner: String!, $name: String!, $number: Int!, $author: String!, $last: Int!) {
        repository(owner: $owner, name: $name) {
          pullRequest(number: $number) {
            reviews(last: $last, author: $author, states: [APPROVED]) {
              nodes { fullDatabaseId commit { oid } }
              pageInfo { hasPreviousPage }
            }
            dismissed: reviews(last: $last, author: $author, states: [DISMISSED]) {
              nodes { fullDatabaseId commit { oid } }
              pageInfo { hasPreviousPage startCursor }
            }
            pending: reviews(last: $last, author: $author, states: [PENDING]) {
              nodes { fullDatabaseId commit { oid } }
            }
          }
        }
      }
      """;

  private static final String OLDER_DISMISSED_QUERY =
      """
      query($owner: String!, $name: String!, $number: Int!, $author: String!, $last: Int!,
          $before: String!) {
        repository(owner: $owner, name: $name) {
          pullRequest(number: $number) {
            dismissed: reviews(
                last: $last, before: $before, author: $author, states: [DISMISSED]) {
              nodes { fullDatabaseId commit { oid } }
              pageInfo { hasPreviousPage startCursor }
            }
          }
        }
      }
      """;

  /** The pull request a read is for, with the credential to read it. */
  private record Pull(String auth, String owner, String repo, int number) {}

  private final GitHubReviewClient reviewClient;
  private final GitHubGraphQLClient graphQLClient;
  private final BotIdentity botIdentity;

  /** Whether a pending review from outside the listing was found yet; it is logged once. */
  private final AtomicBoolean pendingFoundOutside = new AtomicBoolean();

  @Inject
  public ReviewListing(
      @RestClient GitHubReviewClient reviewClient,
      @RestClient GitHubGraphQLClient graphQLClient,
      BotIdentity botIdentity) {
    this.reviewClient = reviewClient;
    this.graphQLClient = graphQLClient;
    this.botIdentity = botIdentity;
  }

  /**
   * What was read of a pull request's reviews: the reviews, oldest first, and whether every
   * approval the bot still has is known to be among them. That is not known when the listing
   * reached its limit and the bot's own approvals could not all be read apart from it: a read that
   * failed for a login, or an approval that came without a readable id. A caller that concludes
   * "the bot has no approval here" must not do so from such a read.
   */
  public record Listed(List<GitHubReviewClient.ReviewResponse> reviews, boolean approvalsComplete) {
    public Listed {
      reviews = List.copyOf(reviews);
    }
  }

  /** {@link #read}, for a caller that acts on what was read whether or not it is complete. */
  public List<GitHubReviewClient.ReviewResponse> list(
      String auth, String owner, String repo, int prNumber) {
    return read(auth, owner, repo, prNumber).reviews();
  }

  /**
   * The pull request's reviews, oldest first: in the order of their ids once the bot's own reviews
   * from outside the listing are added. A listing that fails throws, as {@link
   * GitHubReviewClient#listReviews} does; a failure to read the bot's own reviews apart does not,
   * and {@link Listed#approvalsComplete()} says so. Each of the bot's logins is read by itself, so
   * a read that fails for one is logged at warn and takes nothing from what was read for another.
   */
  public Listed read(String auth, String owner, String repo, int prNumber) {
    var listed = reviewClient.listReviews(auth, ACCEPT, owner, repo, prNumber);
    if (listed.size() < MAX_LISTED_REVIEWS) {
      return new Listed(listed, true);
    }
    var outside = ownReviewsOutside(listed, new Pull(auth, owner, repo, prNumber));
    if (!outside.unread().isEmpty()) {
      Log.warnf(
          outside.failure(),
          "Reviews on %s/%s #%d reached the %d-review read limit and the bot's own reviews could"
              + " not be read apart from them for %s: the newest %d reviews read are acted on, and"
              + " an approval by that login outside those is neither seen nor dismissed",
          owner,
          repo,
          prNumber,
          MAX_LISTED_REVIEWS,
          String.join(", ", outside.unread()),
          MAX_LISTED_REVIEWS);
    }
    boolean complete = outside.unread().isEmpty() && !outside.approvalLeftOut();
    if (outside.unread().size() == botIdentity.logins().size()) {
      return new Listed(listed, false);
    }
    Log.infof(
        "Reviews on %s/%s #%d reached the %d-review read limit: acting on the newest %d read and"
            + " on %d standing, dismissed or pending review(s) of the bot's from outside them",
        owner, repo, prNumber, MAX_LISTED_REVIEWS, MAX_LISTED_REVIEWS, outside.reviews().size());
    var all = new ArrayList<GitHubReviewClient.ReviewResponse>(outside.reviews());
    all.addAll(listed);
    // One of the bot's can be newer than the listed reviews, so they are not simply put in front.
    all.sort(Comparator.comparingLong(GitHubReviewClient.ReviewResponse::id));
    return new Listed(all, complete);
  }

  /**
   * The bot's reviews from outside a listing: the ones read, the logins whose read failed, the
   * first of those failures for the log ({@code null} when every read worked), and whether an
   * approval was left out because its id could not be read.
   */
  private record Outside(
      List<GitHubReviewClient.ReviewResponse> reviews,
      List<String> unread,
      RuntimeException failure,
      boolean approvalLeftOut) {}

  /**
   * The bot's standing approvals, dismissed reviews and pending review that {@code listed} does not
   * hold.
   */
  private Outside ownReviewsOutside(List<GitHubReviewClient.ReviewResponse> listed, Pull pull) {
    Set<Long> seen =
        listed.stream().map(GitHubReviewClient.ReviewResponse::id).collect(Collectors.toSet());
    var older = new ArrayList<GitHubReviewClient.ReviewResponse>();
    var unread = new ArrayList<String>();
    RuntimeException failure = null;
    boolean approvalLeftOut = false;
    for (var login : botIdentity.logins()) {
      JsonNode own;
      try {
        own = ownReviews(pull, login);
      } catch (RuntimeException e) {
        // The other logins are still read: what one read lost is not taken from the others.
        unread.add(login);
        failure = failure != null ? failure : e;
        continue;
      }
      approvalLeftOut |=
          addUnseen(older, seen, own.path(REVIEWS).path(NODES), APPROVED, pull, login) > 0;
      approvalLeftOut |= moreApprovalsThanWereRead(own.path(REVIEWS), pull, login);
      var dismissed = own.path(DISMISSED_REVIEWS);
      addUnseen(older, seen, dismissed.path(NODES), DISMISSED, pull, login);
      addOlderDismissed(older, seen, dismissed, pull, login);
      addPending(older, seen, own.path(PENDING_REVIEWS).path(NODES), pull, login);
    }
    return new Outside(older, unread, failure, approvalLeftOut);
  }

  /**
   * Whether {@code login} may have more standing approvals than the one answer read: GitHub says
   * there are more, or does not say. Each push dismisses the ones standing, so more than {@value
   * #APPROVALS_PER_LOGIN} means dismissals kept failing; the ones before the newest are not read,
   * and the read says it is not complete. An answer without the page information is not taken for
   * "no more": what was not said is not known.
   */
  private static boolean moreApprovalsThanWereRead(JsonNode approved, Pull pull, String login) {
    var hasMore = approved.path(PAGE_INFO).path("hasPreviousPage");
    boolean said = hasMore.isBoolean();
    if (said && !hasMore.asBoolean()) {
      return false;
    }
    Log.warnf(
        "%s %s than %d standing approvals on %s/%s #%d, and the ones before the newest were not"
            + " read: they are neither seen nor dismissed this time",
        login,
        said ? "has more" : "may have more",
        APPROVALS_PER_LOGIN,
        pull.owner(),
        pull.repo(),
        pull.number());
    return true;
  }

  /**
   * Adds {@code login}'s pending review, the one a round that died before submitting it left
   * behind. An answer without that list warns and takes nothing from the approvals read with it.
   */
  private void addPending(
      List<GitHubReviewClient.ReviewResponse> older,
      Set<Long> seen,
      JsonNode nodes,
      Pull pull,
      String login) {
    if (!nodes.isArray()) {
      Log.warnf(
          "Reviews on %s/%s #%d reached the read limit and GitHub did not answer the pending"
              + " review of %s: one left outside the reviews read was not looked for and is not"
              + " deleted",
          pull.owner(), pull.repo(), pull.number(), login);
      return;
    }
    int before = older.size();
    addUnseen(older, seen, nodes, PENDING, pull, login);
    if (older.size() > before && pendingFoundOutside.compareAndSet(false, true)) {
      // Once a process: it shows that GitHub answers the bot's pending review to this read.
      Log.infof(
          "Found a pending review of %s on %s/%s #%d outside the reviews listed, by asking for"
              + " it by author and state",
          login, pull.owner(), pull.repo(), pull.number());
    }
  }

  /**
   * Adds {@code login}'s dismissed reviews from the pages before {@code newest}, the first page of
   * them, for as long as GitHub says there is one before and the page limit allows. A page that
   * cannot be read ends the walk with a warning and takes nothing back.
   */
  private void addOlderDismissed(
      List<GitHubReviewClient.ReviewResponse> older,
      Set<Long> seen,
      JsonNode newest,
      Pull pull,
      String login) {
    var page = newest;
    for (int read = 1; hasPageBefore(page); read++) {
      if (read >= MAX_DISMISSED_PAGES) {
        Log.warnf(
            "%s has more than %d dismissed reviews on %s/%s #%d and the ones before those were not"
                + " read: a head whose approval was dismissed that long ago can stay skipped as"
                + " reviewed when it comes back inside the rate window",
            login, read * APPROVALS_PER_LOGIN, pull.owner(), pull.repo(), pull.number());
        return;
      }
      try {
        page = olderDismissed(pull, login, page.path(PAGE_INFO).path(START_CURSOR).asString());
      } catch (RuntimeException e) {
        Log.warnf(
            e,
            "Could not read the dismissed reviews of %s on %s/%s #%d before its newest %d: a head"
                + " whose approval was dismissed before those can stay skipped as reviewed when it"
                + " comes back inside the rate window",
            login,
            pull.owner(),
            pull.repo(),
            pull.number(),
            read * APPROVALS_PER_LOGIN);
        return;
      }
      addUnseen(older, seen, page.path(NODES), DISMISSED, pull, login);
    }
  }

  private static boolean hasPageBefore(JsonNode page) {
    var info = page.path(PAGE_INFO);
    return info.path("hasPreviousPage").asBoolean() && info.path(START_CURSOR).isString();
  }

  /**
   * Adds the reviews of {@code nodes} that {@code seen} lacks, as {@code login}'s in {@code state}.
   * A review whose id cannot be read is left out, since nothing could dismiss or delete it, and a
   * warning says so: it is a review that was not checked, not one that is not there.
   *
   * @return how many reviews were left out for want of a readable id
   */
  private static int addUnseen(
      List<GitHubReviewClient.ReviewResponse> older,
      Set<Long> seen,
      JsonNode nodes,
      String state,
      Pull pull,
      String login) {
    int unreadable = 0;
    for (JsonNode node : nodes) {
      // GitHub hands review ids out in order, and the REST dismissal takes this same id.
      var id = node.path(FULL_DATABASE_ID).asString("");
      if (!REVIEW_ID.matcher(id).matches()) {
        unreadable++;
      } else if (seen.add(Long.parseLong(id))) {
        older.add(
            GitHubReviewClient.ReviewResponse.builder(Long.parseLong(id))
                .body("")
                .state(state)
                .commitId(node.path("commit").path("oid").asString(null))
                // The answer names an App without the "[bot]" its REST login ends in.
                .user(new GitHubReviewClient.ReviewResponse.User(login))
                .build());
      }
    }
    if (unreadable > 0) {
      Log.warnf(
          "%d %s review(s) of %s on %s/%s #%d came without an id that can be read and were left"
              + " out: they are neither seen nor acted on",
          unreadable, state, login, pull.owner(), pull.repo(), pull.number());
    }
    return unreadable;
  }

  /**
   * The pull request as GraphQL answers it for {@code login}: the reviews GitHub still counts as
   * approvals under {@code reviews}, the dismissed ones under {@code dismissed}, a pending one
   * under {@code pending}. An answer without both of the first two lists is a read that failed,
   * never a pull request the bot has not approved; {@link #addPending} deals with the third.
   */
  private JsonNode ownReviews(Pull pull, String login) {
    var response =
        graphQLClient.execute(
            pull.auth(),
            new GitHubGraphQLClient.GraphQLRequest(
                APPROVALS_QUERY,
                Map.of(
                    "owner",
                    pull.owner(),
                    "name",
                    pull.repo(),
                    "number",
                    pull.number(),
                    "author",
                    login,
                    "last",
                    APPROVALS_PER_LOGIN)));
    var pullRequest = pullRequestOf(response);
    if (!pullRequest.path(REVIEWS).path(NODES).isArray()
        || !pullRequest.path(DISMISSED_REVIEWS).path(NODES).isArray()) {
      throw GitHubGraphQLException.from(response.path("errors"));
    }
    return pullRequest;
  }

  /**
   * The page of {@code login}'s dismissed reviews that ends before {@code cursor}. An answer
   * without the list is a read that failed.
   */
  private JsonNode olderDismissed(Pull pull, String login, String cursor) {
    var response =
        graphQLClient.execute(
            pull.auth(),
            new GitHubGraphQLClient.GraphQLRequest(
                OLDER_DISMISSED_QUERY,
                Map.of(
                    "owner",
                    pull.owner(),
                    "name",
                    pull.repo(),
                    "number",
                    pull.number(),
                    "author",
                    login,
                    "last",
                    APPROVALS_PER_LOGIN,
                    "before",
                    cursor)));
    var dismissed = pullRequestOf(response).path(DISMISSED_REVIEWS);
    if (!dismissed.path(NODES).isArray()) {
      throw GitHubGraphQLException.from(response.path("errors"));
    }
    return dismissed;
  }

  private static JsonNode pullRequestOf(JsonNode response) {
    return response.path("data").path("repository").path("pullRequest");
  }
}
