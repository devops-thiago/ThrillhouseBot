# Security model

This document describes the bot's access controls, trust boundaries and
security limits. To report a vulnerability, see
[SECURITY.md](../SECURITY.md). Class names below are under
`src/main/java/dev/thiagogonzaga/thrillhousebot/`.

## What you can expect

- Only GitHub can trigger a review. Every webhook request must carry a valid
  `X-Hub-Signature-256` HMAC for the configured webhook secret, or it is
  rejected with 400 before the body is parsed.
- The bot reads pull requests; it never checks out, builds or runs their code.
  Diffs, titles, descriptions, comments, linked issues and CI logs are passed to
  the model as text.
- Credentials (`GITHUB_PRIVATE_KEY`, `GITHUB_WEBHOOK_SECRET`, `AI_API_KEY`,
  `GITHUB_CLIENT_SECRET`, `DASHBOARD_SESSION_KEY`, `NOTIFICATIONS_WEBHOOK_SECRET`) are read from
  the environment. They are not stored in the database and are not written to logs.
- Outbound connections to GitHub, the model endpoint and the notification
  webhook use HTTPS by default, with the JDK's certificate and hostname
  verification. A GitHub address that is not `https` stops the start. The
  notification webhook refuses a plain `http://` URL unless
  `NOTIFICATIONS_WEBHOOK_ALLOW_HTTP=true` is set. The model endpoint is reached
  over plain HTTP only when you set `AI_BASE_URL` to an `http://` address.
- The listener serves HTTPS with the certificate you configure. It serves
  plain HTTP only when `ALLOW_PLAIN_HTTP=true` is set, and with neither the bot
  does not start.
- The dashboard is limited to users who can read a repository where the App is
  installed, and each user sees only the repositories GitHub lets them read,
  asked with their own sign-in. Installation-wide counters go to the account
  itself or, for an organization, its members.
- Features that send more data to the model or to a third party are off by
  default (CI-failure context, linked-issue context, review learnings, outgoing
  notifications, the security scan).
- When an earlier review stored for a pull request cannot be read, the next
  review that finds nothing does not approve. It ends as `COMMENT` and says
  why, because the bot cannot confirm that what that review raised is closed.
  A review that does not approve for another reason does not count as that
  one, so the hold waits for the first review that would otherwise approve.
  One such review covers every unreadable review stored before it: after it,
  what those raised is no longer tracked. A review whose result could not be stored
  counts as unreadable; one that never reached a result does not.
- The bot's approval is for one commit. When commits are pushed to a pull
  request the bot approved, it dismisses its approval at once, before any
  review of the new head and whether or not one will run, so an approval of an
  older head does not go on counting for code the bot has not reviewed. A
  review that does not approve dismisses any approval the bot still has, too.
  Only the bot's own reviews are dismissed.

## What you cannot expect

- Review findings come from a language model. They can be wrong, and a review
  can miss real defects, including security defects.
- The diff and the surrounding context are sent to the model endpoint you
  configure. What that provider keeps or logs is outside the bot's control. Only
  the content of files on the withheld list is left out.
- With `ALLOW_PLAIN_HTTP=true` the listener is plain HTTP and the link from
  your proxy to the bot is not encrypted: webhook payloads and the session
  cookie cross it in the clear. Keep that link on one host or a private
  network. Dashboard session cookies are marked `Secure`, so the browser must
  reach the dashboard over HTTPS either way.
- Dashboard sessions and the WebSocket tickets that open live sockets are stored
  in PostgreSQL. A session row holds the SHA-256 of the opaque session id, the
  GitHub token AES-256-GCM encrypted with `DASHBOARD_SESSION_KEY`, the login,
  avatar URL and display name in clear, and the creation and expiry times; a
  ticket row holds the SHA-256 of the ticket and the session id inside it,
  encrypted the same way, with its expiry. The key is required at boot while
  dashboard OAuth login is enabled, and rotating it signs users out at their
  next request. More than one replica is not supported yet; if you run several
  anyway, rotate the key on all of them together, in one step: a replica that
  holds a different key reads the sessions encrypted with the other key as
  signed out, so users bounce between replicas until every replica holds the
  same key. If the database was down during a logout, the session row stays
  valid until it expires and the GitHub token is not revoked; the browser no
  longer holds the cookie, so the signed-in user on that browser cannot use it.
  A live connection already open for that session, such as another tab, keeps
  receiving events once the database answers, until the session expires or that
  tab reloads. The 30-second WebSocket ticket and the 8-hour session expiry are
  judged by the clock of the replica that reads the row, so replicas need
  synchronized clocks (NTP): a replica whose clock runs ahead refuses tickets
  minted elsewhere. Some review state still lives in memory in a single process
  (see Known limitations in the README).
- The bot's approval of an earlier commit can stay after a push. It stays
  when the bot did not receive the push event (the bot was down, or the
  delivery failed and was not redelivered); when the repository's account was
  taken off `GITHUB_ALLOWED_ACCOUNTS` after the approval (the bot then ignores
  every event from it); when GitHub refuses the dismissal for want of permission, which
  a branch protection rule that restricts who may dismiss reviews does (the bot
  logs one warning each time the dismissal runs, which is once for a push, or
  twice when a review of the earlier commit was running, and does not try again
  for that head; when it also could not read all of its approvals it retries as
  below, with a warning for each of up to 15 attempts and one for each of up to
  five tries); and in the three cases below.
  An event that arrives late, out of order or again decides nothing by the
  commit it names: the bot reads the pull request's head and keeps its approval
  only when it is of that head. The bot trusts that read; GitHub documents no
  bound on how stale it can be. A pull request reopened with commits added
  while it was closed is treated like a push; an approval on a closed or
  merged pull request is left alone.
  - **Reads or dismissals that keep failing.** A dismissal counts as done only
    when the approval was dismissed, when it is of the current head, or when a
    complete read shows the bot has none. A failed read of the credential, the
    reviews or the head is never taken for "nothing to dismiss", and no
    approval is dismissed because a read failed. The bot tries three times
    within about twelve seconds, then again after 1, 5, 15 and 30 minutes, and
    then gives up with a warning that names the pull request: five tries in a row,
    three attempts each. If every one of them fails, the approval stays on a
    head nobody reviewed. Only time brings these retries: no comment, review or
    CI event does.
  - **A restart.** The dismissal and its retries are held in memory. A restart
    before one ran loses it, and nothing works it out again at start-up.
  - **More than 100 pull requests of one repository waiting for a retry.** One
    more gets no retry, and a warning.
  In each of these the approval is withdrawn by the next push to the pull
  request and by the next review of it that does not approve; a manual
  `/review` runs a review. A review that approves withdraws nothing: it posts
  a newer approval, of the commit it reviewed. The bot reads at most 1,000 reviews per pull request, the newest
  ones. On a pull request with more, it asks GitHub separately for its own
  approvals, so one that older reviews or a flood of replies pushed out of
  that window is still found and dismissed. If that second request fails, an
  approval older than the newest 1,000 reviews is not seen that time, the
  bot logs a warning, and after a push the dismissal is retried as above. The
  same request asks for a pending review the bot left behind; that GitHub
  answers an App's own pending review there has not been confirmed on a live
  pull request, and the bot logs the first one it finds that way. The dismissal waits for a review of the same pull request that is
  already running, so for that long the old approval still counts. It does
  not wait for a review that is itself waiting for one of the repository's
  review slots. If the
  bot's approval counts towards a required review, also turn on "Dismiss stale
  pull request approvals when new commits are pushed" for the branch, so
  GitHub drops it on the push whatever happens to the bot.
- A push inside `AUTO_REVIEW_MIN_INTERVAL` or past a full repository queue is
  kept and reviewed late instead of skipped, so timing a push to land inside
  the window does not by itself avoid the review. That later review is held in
  memory. It does not run if the bot restarts while it waits, if 10,000 pull
  requests, or 1,000 of the same repository, already have one kept, if the
  repository's queue stays full for an
  hour, if the review cannot be started (the executor refuses it, or starting
  it fails for an hour), or if the pull request is closed, merged or paused
  meanwhile (by an event or by a `/pause` comment), or
  converted to a draft while drafts are skipped. The bot learns of each of
  these from the webhook, which stops the kept review until the moment it starts,
  and reads the pull request once more just before starting it in case the
  webhook for a draft was missed; if that read fails the review runs, and a review that
  has already started is not stopped. A kept review also does not run when a
  manual `/review` of the same commit was posted first. The bot keeps the
  pull request's title for a kept review and not its description, at most
  2,048 characters of text for each. The approval of the old head
  is dismissed on the push all the same, so the pull request is then left
  without the bot's approval, not with a stale one.
- Only the latest release gets security fixes.

## Threat model

Assets:

- The GitHub App private key and the installation tokens minted from it, which
  can write reviews, comments, check runs and labels on installed repositories.
  A token minted for work on one repository reaches that repository only.
- The model API key, which costs money to use.
- The signed-in users' GitHub tokens (stored encrypted in PostgreSQL).
- The webhook secret, the OAuth client secret and dashboard session tokens.
- Review history and cost data in PostgreSQL.
- Private source code in the diffs the bot reads.

Attackers considered:

- Anyone on the internet who can reach the webhook endpoint and send forged
  requests.
- A pull request author, including on a fork, who controls the diff, title,
  description, comments and any text the bot reads from the PR. They may try
  to inject instructions into the model prompt, make the bot leak data, approve
  a bad change, or run up the model bill.
- A commenter without write access who tries to trigger paid reviews, to make
  the bot post, or to get a finding closed or declined so that the bot approves.
- A model endpoint that returns malformed, oversized or hostile output.
- A web visitor trying to reach the dashboard or ride on a signed-in session.

## Trust boundaries

| Boundary | Data crossing it | Control |
|----------|------------------|---------|
| GitHub to `POST /api/webhook` | Event payloads | HMAC-SHA256 signature check, delivery-ID deduplication, Jackson parsing into typed records |
| Bot to GitHub API | Reads of PR data, writes of reviews and comments | Short-lived installation tokens over HTTPS, limited to the repository being worked on where the bot mints them itself, App permissions limited to what the bot uses; model text is posted with mentions, raw HTML and `suggestion` fences neutralized |
| Bot to model endpoint | Prompts with untrusted PR text out, model text in | Untrusted text fenced in the prompt, model output parsed as data and verified before posting |
| Browser to dashboard | OAuth login, session cookie, API calls | HTTPS from the bot's own certificate or from the proxy in front of it, GitHub OAuth with a `state` check, per-request access checks |
| Bot to notification webhook | Review outcome payload | HTTPS required by default, optional HMAC signature |
| Bot to PostgreSQL | Review sessions, feedback, learnings, finding state, webhook delivery ids, dashboard login sessions | Hibernate with bound parameters, credentials from the environment; a login row holds the SHA-256 of its session id, its GitHub token AES-256-GCM encrypted with `DASHBOARD_SESSION_KEY`, and the login's profile fields in clear |

## Secure design principles

### Least privilege

The App manifest (`manifest.json`) asks for `contents: write`, `actions: read`,
`statuses: read`, `checks: write`, `pull_requests: write` and `issues: write`.
Contents write serves two features. GitHub refuses `resolveReviewThread`
without it, so resolving a finding's thread (`/resolve` and a `resolved` reply)
needs it. The opt-in `/fix` command (off by default) needs it to push its fix:
the bot pushes only bot-owned `thrillhousebot/fix-*` branches, never a branch a
person owns, and deletes the branch again when GitHub refuses the fix pull
request.
Issues write is needed because pull request conversation comments, labels and
reactions go through the Issues API; linked issues are only read. Pull requests
write also covers dismissing the bot's own earlier approval.
With `/fix` off the bot writes no file, commit or branch, but an installation
token carries the permission, so a leaked token or private key could; an
operator who sets Contents to read gives up thread resolution and `/fix`, and
nothing else. Every
workflow declares its token permissions, read-only unless a workflow or job
needs a write scope, such as the image push or the Dependency Review comment.
The container images run as an unprivileged user (UID 1001 on UBI9-micro,
`nonroot` on distroless) and the binary is installed read-only (`0555`).

Reviews, commands, replies and reactions run on an installation token minted
for the one repository they concern (`github/GitHubAuthClient`), so a leaked
token does not open the installation's other repositories. Two paths still use
installation-wide tokens: the dashboard backfill, which lists an installation's
repositories and looks up the commits its stored sessions reviewed, and the GitHub App extension's own client, used to read
repository settings and instructions, check permissions, read linked issues
and decide dashboard access.

### Fail-safe defaults

`WebhookEvents` runs behind the Quarkiverse GitHub App extension's route, which rejects a
request whose signature header is missing or does not match the body, and the application does
not start without a webhook secret. It starts with a short one, and logs a warning when the
secret has fewer than 16 characters: whoever learns the secret can send deliveries the bot
accepts, so use a long random value. With `GITHUB_ALLOWED_ACCOUNTS` set,
an event from an installation on any other account is ignored before any work,
so a public App installed by a stranger never spends the operator's budget. The dashboard refuses a login it
has never been able to check with GitHub, keeps a known login's last answer for
at most 30 minutes while GitHub is unreachable, and ends the session when GitHub
rejects its token. Access is refused on every path that saw the rejection: REST
answers 401, and the live socket closes at its access re-check (every 25
seconds). On the same replica, the session's other sockets stop receiving events
at once and are closed at their next access re-check. If the session row cannot be deleted at that moment, it stays until a
later check of that session deletes it, or until it expires and is purged; there
is no automatic retry. Another replica learns of the rejection only when its own
cached answer from GitHub expires, within 5 minutes. While that replica cannot
reach GitHub, it keeps serving the last answer for up to 30 minutes after GitHub
gave it, plus up to one minute until it asks again: 31 minutes at most.
That is the same bound as for detecting a revoked token at all.
Organization membership is granted only on GitHub's explicit answer. Optional context and outgoing
notifications are off until enabled, and a manual `/review` needs write access
to the repository (`webhook/ManualReviewAuthorizer`). That check runs before the
bot writes anything for a command: a commenter it refuses gets no 👀 reaction,
no paused or closed notice and no reply. `/help` is the one command open to
anyone, answered for a commenter without write access once per pull request per
hour (`webhook/HelpReplyLimiter`).

A pull request author needs no write access to start automatic reviews, so
their cost is bounded with no setting. One review spends at most
`REVIEW_MAX_TOKENS_PER_REVIEW` tokens (default 1,000,000). A repository runs at
most `AUTO_REVIEW_MAX_CONCURRENT_PER_REPO` automatic reviews at once (default 4)
with at most `AUTO_REVIEW_MAX_QUEUED_PER_REPO` waiting (default 50), and the
process sends at most `AI_MAX_CONCURRENT_CALLS` model calls at once (default
16). A pull request is not reviewed again within `AUTO_REVIEW_MIN_INTERVAL` of
its last automatic review (default one minute). A reopen of an unchanged head
and a repeated ready-for-review of the head just reviewed are skipped; a push
is kept, the latest head only, for a review when the window closes, so pushes
cost at most one review per window. These
bound how fast spend can accrue, not its total: an author who keeps pushing new
commits to several pull requests keeps the repository's four slots busy. Use
`WEBHOOK_EXCLUDED_AUTHORS`, the label gates or `GITHUB_ALLOWED_ACCOUNTS`, and a
spending limit at the model provider, where that is not acceptable. Setting a
limit to `0` turns it off.

Closing a finding is a maintainer's decision. A reply on a finding's thread and
an `@thrillhousebot resolved` or `declined` directive count only when GitHub's
collaborator-permission answer for the author is write, maintain or admin
(`review/VerifiedWritersResolver`, asked once per author per review). The
comment's `author_association` is a first check that spares the call and never
grants anything: an organization member or invited collaborator with read or
triage access is not a maintainer. A finding the model reports as declined
stays open unless such a reply or directive is behind it, whatever any other
reply on the thread says. When the permission cannot be read, nobody is
confirmed and the finding stays open.

A review does not repeat the credentials it finds in the diff, whether or not
the secret scan is on. They are replaced by their first characters and length in
the findings, the status notes and the summary, before the review is stored or
posted. The match is by pattern, so a credential in an unknown form can still be
quoted, and the replies to commands are not covered. The diff itself still goes
to the configured model endpoint with its values in it, except for the files on
the withheld list.

The content of a file matching `REVIEW_WITHHELD_FILES`, or a glob a repository
adds under `review.withheld-files`, is not sent to the model endpoint: not in a
review, its verification or its summary, not in a command and not in a reply.
The model gets the path, the change type and the line counts. The names of the
configuration keys the file's added lines assign, never their values, are used
to look up the keys' definitions in other files, and a definition found there is
sent. By default the list holds `.env` files (except `.env.example`,
`.env.sample` and `.env.template`), `.npmrc`, `.netrc`, `.pypirc`, SSH private
keys by name, and `*.key`, `*.p12`, `*.pfx` and `*.jks`, matched in any case.
Such a file is not read at the head commit for a prompt either, under the name
it has or one the pull request renames it from. What an earlier review stored
or posted about such a file is given to the model as a place and, for a finding
of the bot's fixed rules, the rule's name. The bot checks the file with fixed
rules whose findings show no part of a value.

The limits:

- A file is withheld by its name. A secret in a file with another name is sent
  with the diff, as is a file moved out of a listed name in an earlier, merged
  pull request.
- A repository's own list is read from its default branch. When that read fails
  or the file does not parse, the list read last for the repository is used. It
  is kept in memory, so after a restart, or for a repository whose list was
  never read, only the deployment's list applies until the read works again:
  a file that only the repository's list names is then sent. The review's scope
  note says when that happened. Commands and replies post no such note.
- The pull request's title, description and comments are sent as written, and so
  are replies people wrote on a thread.
- A withheld file that GitHub gives no diff content for, a binary key store that
  is changed or a file too large to show, was read by nothing. The review names
  it and does not approve.

## What you cannot expect

- Review findings come from a language model. They can be wrong, and a review
  can miss real defects, including security defects.
- The diff and the surrounding context are sent to the model endpoint you
  configure. What that provider keeps or logs is outside the bot's control. Only
  the content of files on the withheld list is left out.
- With `ALLOW_PLAIN_HTTP=true` the listener is plain HTTP and the link from
  your proxy to the bot is not encrypted: webhook payloads and the session
  cookie cross it in the clear. Keep that link on one host or a private
  network. Dashboard session cookies are marked `Secure`, so the browser must
  reach the dashboard over HTTPS either way.
- Dashboard sessions and the WebSocket tickets that open live sockets are stored
  in PostgreSQL. A session row holds the SHA-256 of the opaque session id, the
  GitHub token AES-256-GCM encrypted with `DASHBOARD_SESSION_KEY`, the login,
  avatar URL and display name in clear, and the creation and expiry times; a
  ticket row holds the SHA-256 of the ticket and the session id inside it,
  encrypted the same way, with its expiry. The key is required at boot while
  dashboard OAuth login is enabled, and rotating it signs users out at their
  next request. More than one replica is not supported yet; if you run several
  anyway, rotate the key on all of them together, in one step: a replica that
  holds a different key reads the sessions encrypted with the other key as
  signed out, so users bounce between replicas until every replica holds the
  same key. If the database was down during a logout, the session row stays
  valid until it expires and the GitHub token is not revoked; the browser no
  longer holds the cookie, so the signed-in user on that browser cannot use it.
  A live connection already open for that session, such as another tab, keeps
  receiving events once the database answers, until the session expires or that
  tab reloads. The 30-second WebSocket ticket and the 8-hour session expiry are
  judged by the clock of the replica that reads the row, so replicas need
  synchronized clocks (NTP): a replica whose clock runs ahead refuses tickets
  minted elsewhere. Some review state still lives in memory in a single process
  (see Known limitations in the README).
- The bot's approval of an earlier commit can stay after a push. It stays
  when the bot did not receive the push event (the bot was down, or the
  delivery failed and was not redelivered); when the repository's account was
  taken off `GITHUB_ALLOWED_ACCOUNTS` after the approval (the bot then ignores
  every event from it); when GitHub refuses the dismissal for want of permission, which
  a branch protection rule that restricts who may dismiss reviews does (the bot
  logs one warning each time the dismissal runs, which is once for a push, or
  twice when a review of the earlier commit was running, and does not try again
  for that head; when it also could not read all of its approvals it retries as
  below, with a warning for each of up to 15 attempts and one for each of up to
  five tries); and in the three cases below.
  An event that arrives late, out of order or again decides nothing by the
  commit it names: the bot reads the pull request's head and keeps its approval
  only when it is of that head. The bot trusts that read; GitHub documents no
  bound on how stale it can be. A pull request reopened with commits added
  while it was closed is treated like a push; an approval on a closed or
  merged pull request is left alone.
  - **Reads or dismissals that keep failing.** A dismissal counts as done only
    when the approval was dismissed, when it is of the current head, or when a
    complete read shows the bot has none. A failed read of the credential, the
    reviews or the head is never taken for "nothing to dismiss", and no
    approval is dismissed because a read failed. The bot tries three times
    within about twelve seconds, then again after 1, 5, 15 and 30 minutes, and
    then gives up with a warning that names the pull request: five tries in a row,
    three attempts each. If every one of them fails, the approval stays on a
    head nobody reviewed. Only time brings these retries: no comment, review or
    CI event does.
  - **A restart.** The dismissal and its retries are held in memory. A restart
    before one ran loses it, and nothing works it out again at start-up.
  - **More than 100 pull requests of one repository waiting for a retry.** One
    more gets no retry, and a warning.
  In each of these the approval is withdrawn by the next push to the pull
  request and by the next review of it that does not approve; a manual
  `/review` runs a review. A review that approves withdraws nothing: it posts
  a newer approval, of the commit it reviewed. The bot reads at most 1,000 reviews per pull request, the newest
  ones. On a pull request with more, it asks GitHub separately for its own
  approvals, so one that older reviews or a flood of replies pushed out of
  that window is still found and dismissed. If that second request fails, an
  approval older than the newest 1,000 reviews is not seen that time, the
  bot logs a warning, and after a push the dismissal is retried as above. The
  same request asks for a pending review the bot left behind; that GitHub
  answers an App's own pending review there has not been confirmed on a live
  pull request, and the bot logs the first one it finds that way. The dismissal waits for a review of the same pull request that is
  already running, so for that long the old approval still counts. It does
  not wait for a review that is itself waiting for one of the repository's
  review slots. If the
  bot's approval counts towards a required review, also turn on "Dismiss stale
  pull request approvals when new commits are pushed" for the branch, so
  GitHub drops it on the push whatever happens to the bot.
- A push inside `AUTO_REVIEW_MIN_INTERVAL` or past a full repository queue is
  kept and reviewed late instead of skipped, so timing a push to land inside
  the window does not by itself avoid the review. That later review is held in
  memory. It does not run if the bot restarts while it waits, if 10,000 pull
  requests, or 1,000 of the same repository, already have one kept, if the
  repository's queue stays full for an
  hour, if the review cannot be started (the executor refuses it, or starting
  it fails for an hour), or if the pull request is closed, merged or paused
  meanwhile (by an event or by a `/pause` comment), or
  converted to a draft while drafts are skipped. The bot learns of each of
  these from the webhook, which stops the kept review until the moment it starts,
  and reads the pull request once more just before starting it in case the
  webhook for a draft was missed; if that read fails the review runs, and a review that
  has already started is not stopped. A kept review also does not run when a
  manual `/review` of the same commit was posted first. The bot keeps the
  pull request's title for a kept review and not its description, at most
  2,048 characters of text for each. The approval of the old head
  is dismissed on the push all the same, so the pull request is then left
  without the bot's approval, not with a stale one.
- Only the latest release gets security fixes.

## Threat model

Assets:

- The GitHub App private key and the installation tokens minted from it, which
  can write reviews, comments, check runs and labels on installed repositories.
  A token minted for work on one repository reaches that repository only.
- The model API key, which costs money to use.
- The signed-in users' GitHub tokens (stored encrypted in PostgreSQL).
- The webhook secret, the OAuth client secret and dashboard session tokens.
- Review history and cost data in PostgreSQL.
- Private source code in the diffs the bot reads.

Attackers considered:

- Anyone on the internet who can reach the webhook endpoint and send forged
  requests.
- A pull request author, including on a fork, who controls the diff, title,
  description, comments and any text the bot reads from the PR. They may try
  to inject instructions into the model prompt, make the bot leak data, approve
  a bad change, or run up the model bill.
- A commenter without write access who tries to trigger paid reviews, to make
  the bot post, or to get a finding closed or declined so that the bot approves.
- A model endpoint that returns malformed, oversized or hostile output.
- A web visitor trying to reach the dashboard or ride on a signed-in session.

## Trust boundaries

| Boundary | Data crossing it | Control |
|----------|------------------|---------|
| GitHub to `POST /api/webhook` | Event payloads | HMAC-SHA256 signature check, delivery-ID deduplication, Jackson parsing into typed records |
| Bot to GitHub API | Reads of PR data, writes of reviews and comments | Short-lived installation tokens over HTTPS, limited to the repository being worked on where the bot mints them itself, App permissions limited to what the bot uses; model text is posted with mentions, raw HTML and `suggestion` fences neutralized |
| Bot to model endpoint | Prompts with untrusted PR text out, model text in | Untrusted text fenced in the prompt, model output parsed as data and verified before posting |
| Browser to dashboard | OAuth login, session cookie, API calls | HTTPS from the bot's own certificate or from the proxy in front of it, GitHub OAuth with a `state` check, per-request access checks |
| Bot to notification webhook | Review outcome payload | HTTPS required by default, optional HMAC signature |
| Bot to PostgreSQL | Review sessions, feedback, learnings, finding state, webhook delivery ids, dashboard login sessions | Hibernate with bound parameters, credentials from the environment; a login row holds the SHA-256 of its session id, its GitHub token AES-256-GCM encrypted with `DASHBOARD_SESSION_KEY`, and the login's profile fields in clear |

## Secure design principles

### Least privilege

The App manifest (`manifest.json`) asks for `contents: write`, `actions: read`,
`statuses: read`, `checks: write`, `pull_requests: write` and `issues: write`.
Contents write serves two features. GitHub refuses `resolveReviewThread`
without it, so resolving a finding's thread (`/resolve` and a `resolved` reply)
needs it. The opt-in `/fix` command (off by default) needs it to push its fix:
the bot pushes only bot-owned `thrillhousebot/fix-*` branches, never a branch a
person owns, and deletes the branch again when GitHub refuses the fix pull
request.
Issues write is needed because pull request conversation comments, labels and
reactions go through the Issues API; linked issues are only read. Pull requests
write also covers dismissing the bot's own earlier approval.
With `/fix` off the bot writes no file, commit or branch, but an installation
token carries the permission, so a leaked token or private key could; an
operator who sets Contents to read gives up thread resolution and `/fix`, and
nothing else. Every
workflow declares its token permissions, read-only unless a workflow or job
needs a write scope, such as the image push or the Dependency Review comment.
The container images run as an unprivileged user (UID 1001 on UBI9-micro,
`nonroot` on distroless) and the binary is installed read-only (`0555`).

Reviews, commands, replies and reactions run on an installation token minted
for the one repository they concern (`github/GitHubAuthClient`), so a leaked
token does not open the installation's other repositories. Two paths still use
installation-wide tokens: the dashboard backfill, which lists an installation's
repositories and looks up the commits its stored sessions reviewed, and the GitHub App extension's own client, used to read
repository settings and instructions, check permissions, read linked issues
and decide dashboard access.

### Fail-safe defaults

`WebhookEvents` runs behind the Quarkiverse GitHub App extension's route, which rejects a
request whose signature header is missing or does not match the body, and the application does
not start without a webhook secret. It starts with a short one, and logs a warning when the
secret has fewer than 16 characters: whoever learns the secret can send deliveries the bot
accepts, so use a long random value. With `GITHUB_ALLOWED_ACCOUNTS` set,
an event from an installation on any other account is ignored before any work,
so a public App installed by a stranger never spends the operator's budget. The dashboard refuses a login it
has never been able to check with GitHub, keeps a known login's last answer for
at most 30 minutes while GitHub is unreachable, and ends the session when GitHub
rejects its token. Access is refused on every path that saw the rejection: REST
answers 401, and the live socket closes at its access re-check (every 25
seconds). On the same replica, the session's other sockets stop receiving events
at once and are closed at their next access re-check. If the session row cannot be deleted at that moment, it stays until a
later check of that session deletes it, or until it expires and is purged; there
is no automatic retry. Another replica learns of the rejection only when its own
cached answer from GitHub expires, within 5 minutes. While that replica cannot
reach GitHub, it keeps serving the last answer for up to 30 minutes after GitHub
gave it, plus up to one minute until it asks again: 31 minutes at most.
That is the same bound as for detecting a revoked token at all.
Organization membership is granted only on GitHub's explicit answer. Optional context and outgoing
notifications are off until enabled, and a manual `/review` needs write access
to the repository (`webhook/ManualReviewAuthorizer`). That check runs before the
bot writes anything for a command: a commenter it refuses gets no 👀 reaction,
no paused or closed notice and no reply. `/help` is the one command open to
anyone, answered for a commenter without write access once per pull request per
hour (`webhook/HelpReplyLimiter`).

A pull request author needs no write access to start automatic reviews, so
their cost is bounded with no setting. One review spends at most
`REVIEW_MAX_TOKENS_PER_REVIEW` tokens (default 1,000,000). A repository runs at
most `AUTO_REVIEW_MAX_CONCURRENT_PER_REPO` automatic reviews at once (default 4)
with at most `AUTO_REVIEW_MAX_QUEUED_PER_REPO` waiting (default 50), and the
process sends at most `AI_MAX_CONCURRENT_CALLS` model calls at once (default
16). A pull request is not reviewed again within `AUTO_REVIEW_MIN_INTERVAL` of
its last automatic review (default one minute). A reopen of an unchanged head
and a repeated ready-for-review of the head just reviewed are skipped; a push
is kept, the latest head only, for a review when the window closes, so pushes
cost at most one review per window. These
bound how fast spend can accrue, not its total: an author who keeps pushing new
commits to several pull requests keeps the repository's four slots busy. Use
`WEBHOOK_EXCLUDED_AUTHORS`, the label gates or `GITHUB_ALLOWED_ACCOUNTS`, and a
spending limit at the model provider, where that is not acceptable. Setting a
limit to `0` turns it off.

Closing a finding is a maintainer's decision. A reply on a finding's thread and
an `@thrillhousebot resolved` or `declined` directive count only when GitHub's
collaborator-permission answer for the author is write, maintain or admin
(`review/VerifiedWritersResolver`, asked once per author per review). The
comment's `author_association` is a first check that spares the call and never
grants anything: an organization member or invited collaborator with read or
triage access is not a maintainer. A finding the model reports as declined
stays open unless such a reply or directive is behind it, whatever any other
reply on the thread says. When the permission cannot be read, nobody is
confirmed and the finding stays open.

A review does not repeat the credentials it finds in the diff, whether or not
the secret scan is on. They are replaced by their first characters and length in
the findings, the status notes and the summary, before the review is stored or
posted. The match is by pattern, so a credential in an unknown form can still be
quoted, and the replies to commands are not covered. The diff itself still goes
to the configured model endpoint with its values in it, except for the files on
the withheld list.

The content of a file matching `REVIEW_WITHHELD_FILES`, or a glob a repository
adds under `review.withheld-files`, is not sent to the model endpoint: not in a
review, its verification or its summary, not in a command and not in a reply.
The model gets the path, the change type and the line counts. By default these
are `.env` files (except `.env.example`, `.env.sample` and `.env.template`),
`.npmrc`, `.netrc`, `.pypirc`, SSH private keys by name, and `*.key`, `*.p12`,
`*.pfx` and `*.jks`. Such a file is not read at the head commit for a prompt
either. The bot checks it with two fixed rules, whose findings show no value. A
credential in any other file is still sent with the diff, and a file is withheld
by its name alone: a secret in a file with another name is not. The pull
request's title, description and comments are sent as written.

A decline of a secret-scan finding covers the line it was recorded for and no
other. Later rounds match it by a short keyed fingerprint of that line, held in
a hidden marker on the finding, and compare a stored marker only under the
scheme it names: the current one, keyed from the App private key, or the one
0.7.1 to 0.9.3 posted, keyed from the webhook secret. A pull request author can
compute neither, so they cannot prepare a different secret that an earlier
decline would cover. The marker 0.7.0 posted was not keyed and is not compared;
a decline recorded under it lapses once and the finding is raised again. The
same holds for a marker that names a scheme the running version does not know,
as after a rollback: it covers nothing.

### Complete mediation

Every dashboard API call validates the session and checks repository access
through `dashboard/DashboardAccessChecker`, which asks GitHub with the user's own
token and caches the answer for five minutes. The WebSocket closes a connection
that does not present a valid single-use ticket from `POST /api/auth/socket-ticket`,
reads nothing identifying from the endpoint configuration that every handshake
shares, only forwards events for repositories the session may read, and
re-checks that access on a worker thread, closing the connection once it is gone
(`dashboard/DashboardWebSocket`).

### Economy of mechanism

One process with no plugin system and no code execution. Configuration is
checked at startup (`config/StartupConfigValidator`), and the bot refuses to
start when a required value is missing or out of range.

### Separation of credentials

Secrets come only from the environment, so they can be supplied by a secret
manager and rotated with a restart, without rebuilding.

## Common weaknesses countered

| Weakness | Countermeasure | Where |
|----------|----------------|-------|
| Forged webhooks (CWE-345) and timing attacks on the signature (CWE-208) | HMAC-SHA256 over the raw body, compared with `MessageDigest.isEqual` | the Quarkiverse GitHub App extension's route (`quarkus.github-app.webhook-secret`) |
| Replayed deliveries | An `X-GitHub-Delivery` ID seen within `WEBHOOK_DEDUP_TTL` is dropped, across restarts and instances: the ids are stored in the database, and the first instance to insert one handles the delivery. A database failure falls back to the in-memory check. The header is not covered by the signature, so this stops redeliveries, not a replay of a signed body under a new ID | `webhook/WebhookDeduplicator`, `webhook/SeenDeliveries` |
| Prompt injection from PR content | All model-visible external text is wrapped in fences built from a per-call random value and labelled as untrusted data; findings go through a second verification call. The agent-prompt block (`REVIEW_AGENT_PROMPT_ENABLED`, on by default) repeats model text derived from the PR; treat it as untrusted input to any agent it is pasted into | `review/PromptTemplateEscaper`, AGENTS.md "Untrusted data" |
| Log injection (CWE-117) and secrets in logs (CWE-532) | Model and GitHub text is flattened with `LogSafe.oneLine`, enforced by `LogSafeInvariantTest`; the security scan logs counts and never a matched secret, and a notification URL is logged as scheme, host and port only | `LogSafe`, `review/SecurityScan`, `notification/` |
| CSRF on login (CWE-352) | Random OAuth `state` in an `HttpOnly`, `Secure`, `SameSite=Lax` cookie, checked on callback | `dashboard/AuthResource` |
| Guessable session IDs (CWE-330) | 256-bit IDs from `SecureRandom`, 8-hour expiry. Rows are keyed by the SHA-256 of the ID; a pending WebSocket ticket holds the ID encrypted with `DASHBOARD_SESSION_KEY` until it is redeemed or purged, so a database dump alone cannot be replayed as a cookie, and the GitHub token a session holds is AES-256-GCM encrypted with `DASHBOARD_SESSION_KEY`, bound to the row's own hash | `dashboard/DashboardSessionStore`, `dashboard/SessionCipher` |
| SQL injection (CWE-89) | Panache and JPQL queries with bound parameters only | `dashboard/`, `review/FindingFeedbackService` |
| Improper certificate validation (CWE-295) | No custom `TrustManager`, `HostnameVerifier` or trust-all setting; the JDK and Vert.x defaults verify certificates and host names | `config/HttpClientProducer`, `application.properties` |
| Slow or failing parsers on hostile text (CWE-1333, CWE-400) | The patterns run on a pull request's description and added lines read a bounded stretch of text forward from each place they can start, and an added line over 1,000 characters is not scanned for parser-like code. A word boundary also reads backward over a run of combining marks, so the text is bounded where it comes in: a review holds the pull request's title and description with each such run cut to 30 marks, and CI output and linked-issue text are cut the same way where they are cleaned. Comment and review bodies are cut the same way where they are read from GitHub or from a webhook, and so is the prose of a model's answer once it is parsed, including an answer stored by an earlier round. A finding's file path and suggested code are kept as written, since they are matched against the diff line by line. Ignore and path-scope globs from a repository's settings are matched without backtracking, in time proportional to the glob's length times the path's, and a glob over 500 characters is dropped. A hunk header whose line number fits no `int` opens no hunk instead of failing the review. The screens that look in the model's findings and description gaps for quoted passages, URLs and file names read a run of letters, digits, quotes or punctuation once rather than again from each of its characters; that covers the linked-issue criteria's quoted passages and a quoted word's inflected endings. A finding's redacted anchor line is matched against a line piece by piece, each piece reading only the part of the line it can sit in: a line of any number of redacted values is read once, and one anchor line makes one line be read at most 64 times over and one piece more (two pieces more for an anchor whose marker is read in both of its counts), after which the line is given up and the finding is held as present, not read as gone. That bound is per anchor line and per line read. A search tries the anchor's first line on every line of the file's patch, and on the head file's lines when the patch does not hold the anchor, so one search costs up to that bound for each of those lines; a finding's anchor can hold several lines and is searched for in more than one place in a round. GitHub's repository limits put a single file's diff at 20,000 lines or 500 KB; that figure is from its repository-limits page and is not stated for the REST API's `patch` field. A file name is written into the diff text on one line, so a name holding line breaks cannot write a section header, a fence or a line of code there. Added lines read for risky infrastructure settings, parser-like code and documented configuration keys, and a reply read for a not-useful signal, are matched on a copy cut the same way; no line is skipped for it | `review/HeuristicCodeDetector`, `review/BugFixContextResolver`, `review/LinearGlob`, `review/PatchIndex`, `review/QuotedPassages`, `review/PathMentions`, `review/DescriptionGapScreen`, `review/RedactedAnchor`, `CombiningMarks`, `review/ReviewOrchestrator`, `review/CiFailureContextResolver` |
| Unchecked input (CWE-20) | Webhook event types and dashboard parameters are matched against fixed lists, page sizes are clamped, configuration ranges are checked at startup | `webhook/WebhookEvents`, `dashboard/DashboardResource`, `config/StartupConfigValidator` |
| Vulnerable dependencies (CWE-1395) | Dependabot, Dependency Review on every pull request, Trivy on the source tree and images, weekly scheduled scans | `.github/dependabot.yml`, `.github/workflows/` |

CI also runs CodeQL for Java and TypeScript, SpotBugs at maximum effort and the
lowest threshold, and the SonarCloud quality gate, which requires an A security
rating on new code.

Release images and binaries are signed with keyless cosign and carry build
provenance attestations; the README explains how to verify them. The release
workflow publishes only a signed tag on `main`, and only images whose provenance
shows CI built them on `main` from that commit; it scans, tags and signs them by
digest. [RELEASING.md](RELEASING.md) lists these checks and the repository
settings they depend on.
