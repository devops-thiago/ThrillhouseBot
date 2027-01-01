# Troubleshooting
<!-- docs:troubleshooting:start -->

## PR opened but no review posted

When a `pull_request` webhook arrives but no review is posted, the bot logs
`Automatic review skipped [reason=...]` with the repository and pull request,
increments `thrillhouse.review.skips` (by reason only), and counts skips per
reason in the dashboard summary
(`GET /api/dashboard/summary`, field `skippedReviewsByReason`). Check in order:

1. **Is the app installed on the repository?** No delivery at all means the app
   is not installed or the webhook URL or secret is wrong. See the app's
   **Advanced → Recent Deliveries** page.
2. **Draft** (`reason=DRAFT`): with `WEBHOOK_SKIP_DRAFTS=true`, drafts wait until
   marked ready.
3. **Paused** (`reason=PAUSED`): someone commented `/pause`; comment `/resume`.
4. **Label and author gates** (`reason=MISSING_REQUIRED_LABEL` /
   `EXCLUDED_LABEL` / `EXCLUDED_AUTHOR`): check `WEBHOOK_REQUIRED_LABELS`,
   `WEBHOOK_EXCLUDED_LABELS` and `WEBHOOK_EXCLUDED_AUTHORS`.
5. **Base-branch filters** (`reason=BASE_BRANCH_NOT_ALLOWED` /
   `IGNORED_BASE_BRANCH`): check `WEBHOOK_BASE_BRANCHES` and
   `WEBHOOK_IGNORED_BASE_BRANCHES`.
6. **Rate window** (`reason=RATE_LIMITED`): an automatic review of the same
   commit already ran within `AUTO_REVIEW_MIN_INTERVAL` (default `1m`), as with
   a reopen or a second ready-for-review. A push inside the window is kept:
   its review starts when the window closes, and the log says `deferred` until
   then. A push the bot could not keep is counted here too: 10,000 pull
   requests, or 1,000 of this repository, already had a review kept for later,
   or the same commit was still
   being held back an hour after its review was first started.
7. **Redelivery** (`reason=DUPLICATE_DELIVERY`): GitHub redelivered a webhook
   the bot already handled. This is normal.
8. **Executor refused the review** (`reason=DISPATCH_REJECTED`): the review
   executor refused the task, which it does only while the bot shuts down;
   redeliver the webhook from GitHub.
   A review kept for later is counted here too when the executor refuses it as
   it comes due, or when starting it failed for an hour (the log says
   `Could not hand back the deferred review`); push again or comment
   `/review`.
9. **Repository queue full** (`reason=REPOSITORY_QUEUE_FULL`): as many automatic
   reviews of the repository were waiting as `AUTO_REVIEW_MAX_QUEUED_PER_REPO`
   allows for a whole hour, so the review that kept asking for a place was given
   up, or the queue was full while 10,000 pull requests, or 1,000 of this
   repository, already had a review kept for later, so this one was skipped at
   once. Push again later or comment
   `/review`. See
   [Limits on automatic reviews](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#limits-on-automatic-reviews).
10. **Closed while a review was kept for later** (`reason=PULL_REQUEST_CLOSED`): the pull
    request was closed or merged before the review a limit had held back for it started. Nothing
    to do.
11. **Already reviewed by a `/review`** (`reason=ALREADY_REVIEWED`): a manual `/review` of the
    same commit was posted while the automatic review waited, so the commit was not reviewed a
    second time. Nothing to do.
12. **Interrupted and not run again** (`reason=INTERRUPTED_NOT_RERUN`): a restart interrupted the
    review, and GitHub could not be read, or refused, when the bot wanted to run it again. Push
    again or comment `/review`. See
    [Reviews a restart interrupts](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#reviews-a-restart-interrupts).

A review that seems slow to start may be waiting for one of the repository's
`AUTO_REVIEW_MAX_CONCURRENT_PER_REPO` slots.

A `/review` from a user with write access bypasses the draft, label,
base-branch and rate-window gates, but not `/pause`, and it does not review a
closed or merged pull request.

<!-- docs:troubleshooting:end -->
