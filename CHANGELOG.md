# Changelog

All notable changes to ThrillhouseBot.

## [Unreleased]

### Added

- **The content of credential files is no longer sent to the model** (#1959): for `.env` files,
  `.npmrc`, `.netrc`, `.pypirc`, SSH private keys and `*.key`, `*.p12`, `*.pfx` and `*.jks` files,
  in any case, a review, a command or a reply now gives the model the path, the change type and the
  line counts. The names of the configuration keys such a file adds, never their values, are still
  used to look up the keys' definitions in other files. The bot checks these files itself and
  reports a key file a pull request adds or an added line that writes out a credential, with the
  secret scan on or off and without showing any part of a value. The summary names the files. A
  pull request that changes nothing else is not approved, and neither is one with such a file that
  GitHub gave no diff content for. `.env.example`, `.env.sample` and `.env.template` are reviewed
  as before. `REVIEW_WITHHELD_FILES` replaces the list, an empty value sends every file as before,
  and a repository can add patterns under `review.withheld-files` in `.github/thrillhousebot.yml`.

### Fixed

- **A tokenizer marker in a pull request no longer fails the review**: with text such as
  `<|endoftext|>` or `<|fim_prefix|>` in the diff or the description, the bot could not count the
  tokens of the prompt. The review ended with "ThrillhouseBot review could not be completed" before
  any model call, and `/review` failed the same way. The marker is now counted as plain text.
- **A review no longer repeats a committed credential** (#1958): a finding could quote it in full in
  a review comment and in the stored review. Only the secret scan, which is off by default, removed
  it, and not in every form. Every review now shows at most the first characters and the length, also
  for values without quotes in files such as `.env` and `.npmrc`, `.netrc` passwords, passwords in
  URLs (`postgres://app:<password>@db/orders`) and npm tokens. A suggestion that would repeat the
  credential is no longer offered for commit.
  `REVIEW_SECRET_SCAN_ENABLED` still decides whether the scan reports findings of its own.

## [0.11.0] - 2026-12-30

### Breaking changes

Check these before you upgrade an existing installation. The
[upgrade guide](docs/UPGRADING.md) has the steps, and the way back:

- **The bot does not start with dashboard OAuth on and no `DASHBOARD_SESSION_KEY`** (#23): the
  dashboard's sign-ins moved into the database encrypted with that key, so it is required at boot
  whenever `GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET` are both set. Generate one with
  `openssl rand -base64 32` and set it before you upgrade (`scripts/GenEnv.java` now writes a new
  one into the `.env` it generates); rotating it later signs every user out
  at their next request.
- **PostgreSQL 16 or later is required** (#1697): the bot is now built on Quarkus 4, which
  expects PostgreSQL 16, and it refuses to start against an older server. The
  `docker-compose.yml` database is already `postgres:16`; upgrade a managed database before
  upgrading the bot.
- **The first start changes the database** (#23, #1372, #1879, #1437): it runs four migrations. V6
  adds the `dashboard_session` and `dashboard_socket_ticket` tables, V7 and V8 add three columns to
  `reviewsession`, and V9 adds one to `finding_state`. Going back to 0.10.0 on the migrated database
  is not supported, so back it up before you upgrade.
- **Dashboard users sign in again once** (#23): 0.10.0 kept their sessions in memory.
- **`thrillhouse.reviews.total` has more outcomes** (#1372): a review posted with a disclosed
  gap, such as a failed summary call, now counts as `outcome="completed_degraded"` and no longer
  as `completed`, and the counter also counts `superseded` and `skipped` runs, which it left out
  before. Update an alert or chart that filters on `completed` or adds up every outcome. In the
  outgoing webhook, `failure.category` can now also be `provider_key_rejected` or
  `provider_unavailable`, which were `ai_error`, or `interrupted_shutdown`.
- **Give the container 45 seconds to stop** (#26): a review interrupted by a shutdown now records its
  failure in up to 10 seconds after the 30-second wait. The bundled `docker-compose.yml` sets this;
  change your own Compose file or Kubernetes grace period to match.
- **`GITHUB_WRITE_RETRY_BUDGET` covers more** (#25, #1799): the time one review may spend
  waiting on GitHub (default `5m`) now includes its reads and the repeats after a GitHub server
  error, not only its throttled writes. Raise it if you had set it low.
- **With a custom `GITHUB_BOT_LOGINS`, the bot's texts use that name** (#1700): update a chat
  filter or a label search that matches `ThrillhouseBot review of` or `Added by ThrillhouseBot`.
- **Requests over HTTP/2 are missing from the traces and from `http.server.request.duration`**
  (#1936): this comes with Quarkus 4 and is not fixed yet. It concerns a bot that serves HTTPS
  itself, or a proxy that speaks HTTP/2 to it. Set `QUARKUS_HTTP_HTTP2=false` to have them recorded.

This release needs no new GitHub App permission or webhook event.

### Added

- **A review a restart interrupted is run again after the next start** (#1879): a review that
  outlasted `REVIEW_SHUTDOWN_DRAIN_TIMEOUT`, or that a crash or a kill cut off, left its pull request
  without a verdict until someone pushed or commented `/review`. The bot now runs each one again,
  once, within 24 hours and at most 20 for each start, when the pull request is still open, not
  paused and not reviewed since. The re-run reviews the current head, a `/review` stays one, and an
  automatic review passes the usual filters and limits. Nothing the interrupted review had posted is
  posted again, and a check run it left in progress is concluded. A verdict it had posted stands, and
  its findings are now known to the next review, which could approve over their open threads before.
  Turn it off with `REVIEW_RERUN_INTERRUPTED_ENABLED=false`.

- **Custom App name and separate webhook/dashboard hosts in the installer** (#1460): the offline
  (`install.html`), hosted (`website/public/install.html`) and bundled
  (`src/main/resources/META-INF/resources/install.html`) installers now accept optional **App
  name**, **Webhook host** and **Dashboard / OAuth callback host** fields while keeping
  `public: false`, letting self-hosted deployments expose only `POST /api/webhook` on a public
  host and keep the dashboard and `/api/auth/callback` on a private host. `scripts/GenEnv.java`
  now writes `GITHUB_BOT_LOGINS=<slug>[bot]` into `.env` when the converted App slug differs from
  the defaults (`thrillhousebot`, `thrillhouse-bot`) and refuses malformed slugs fail-closed.
  Setup and operations docs add a short public-webhook / private-dashboard recipe (including a
  note that `/metrics` is unauthenticated) and explain why self-hosted instances need their own
  GitHub App.

- **Review outcomes, failure categories and degradation reasons have the same names in the
  dashboard, the metrics and the outgoing webhook** (#1372): a review that was posted with a
  disclosed gap (a verifier that failed open, a reduced summary, a cut-off model answer, a failed
  batch call or a spending limit reached) is recorded as `completed_degraded` with its reasons. It
  still counts in the completed cost and token totals and in the history later reviews read. A
  review a newer head replaced is recorded as `superseded`, and one a label filter stopped before it
  posted as `skipped`; both were `failed` before. A failure is told apart by category, with
  `provider_key_rejected`, `provider_unavailable` and `interrupted_shutdown` new.
  `thrillhouse.reviews.total` carries `outcome` and `category`, the new
  `thrillhouse.review.degradations` counts the reasons, and the webhook payload gains `outcome`,
  `review.degraded` and `review.degraded_reasons`. The dashboard shows all of these in the session
  list, the session detail, the overview and the live feed.

- **A rate-limited GitHub read is repeated instead of failing the review** (#25): calls made through
  `GitHubTokenRefresh` (the pull request, its files, comparison, contents and tree, the
  installation listings, and the check-run, label, reaction and GraphQL calls outside the comment
  and review writes) were sent once, so a burst of 403 or 429 answers failed the review. Such a call
  is now repeated up to three more times. A wait GitHub names with `Retry-After`, or with the reset
  of a spent `x-ratelimit-remaining: 0` window, is honoured when it is 30 seconds or less and fails
  the call at once when longer. Up to 20 percent of the wait, and at most one second, is added to
  it, so reviews given the same wait do not all come back together. Otherwise the repeat
  backs off for one, two and four seconds plus jitter, and no wait is shorter than one second. The
  waits count against the review's `GITHUB_WRITE_RETRY_BUDGET` together with its writes.
  A review that GitHub's rate limit stops
  ends with a check run that says so and asks for a re-run. Reads made through the GitHub client
  library (`GitHubClientProvider`) are not repeated. A repeat of the installation repository or
  repository label listing asks only for the page that failed, and the three repeats are for
  the whole listing, not for each page; in the label listing, a repeat after a server error (#1799)
  starts that count over.
- **`REVIEW_SHUTDOWN_DRAIN_TIMEOUT`** (#26): how long a graceful shutdown waits for running
  reviews before interrupting them (default `30s`).

- **Configurable check-run failure threshold (`REVIEW_CHECK_FAIL_ON`)** (#1540): operators can now
  choose when the `ThrillhouseBot Review` check run concludes `failure` independently of when the
  pull request review requests changes (`blocking` default = `REQUEST_CHANGES` only, `medium` = any
  open finding whose confidence-weighted grade reaches `MEDIUM` or higher (see
  `REVIEW_BLOCKING_STRICTNESS`), a finding of unknown risk, or an earlier finding that is still
  unresolved but that the bot has no record of to list; `any` = any open finding, or such an
  unresolved one). Non-default thresholds are named in the check title. Findings still open from
  earlier rounds count the same as new ones, the PR review event itself (`COMMENT` / `APPROVE` /
  `REQUEST_CHANGES`) does not change, and a review with nothing open or unresolved does not fail the
  check, even when CI gating holds its approval. Repositories can also override this in
  `.github/thrillhousebot.yml` under `review.check-fail-on` (read from the default branch so a PR
  cannot loosen it for itself).

- **Dashboard login sessions survive a restart and are shared through PostgreSQL** (#23): the
  sessions and the single-use WebSocket tickets moved from memory to two tables, so a restart keeps
  logins and a request or socket can land on any replica sharing the database. A session row holds
  the SHA-256 of its opaque id, the GitHub token AES-256-GCM encrypted with `DASHBOARD_SESSION_KEY`,
  the login, avatar URL and display name in clear, and the creation and expiry times; a ticket row
  holds the SHA-256 of the ticket and the session id encrypted the same way, with its expiry. Every
  REST lookup reads the database, so a logout on any replica ends access at once. Only a live
  WebSocket handshake records a session in the replica's memory, and that record holds no token and
  no raw id; the store re-checks its recorded sessions against the database every 5 seconds in
  batched queries (500 sessions each), so a logout on another replica stops live events within about
  5 seconds, and a re-check that has not answered for 30 seconds stops them until it does; the
  events sent during the pause are not replayed, so reload the page to see them. A row whose value
  cannot be decrypted (wrong or rotated key) reads as signed out until it expires; rotate the key on
  every replica together. Every read, delete and insert has a 5-second timeout, which bounds a slow
  or locked database; `DATABASE_SOCKET_TIMEOUT` (#1794) bounds the commit and a dropped network
  connection. WebSocket tickets are single-use across replicas. Expired rows are purged every 15
  minutes. Running more than one replica is still not supported (the other state stays in memory).

- **A startup warning when the input budget is too small for the review prompt** (#1852): a model
  with a 128k input window, `REVIEW_OUTPUT_BUFFER_TOKENS=96000` and the default safety margin keeps
  19,200 tokens per call, and reviews on it skipped files or the whole review call with only a log
  line per review to say why. The bot now measures its fixed review prompt at startup and logs one
  warning per model that can run the review call when the prompt, plus the part of the budget set
  aside for previous findings and the description, leaves nothing for the diff. The warning names
  the model, both sizes and the settings the budget comes from. It never stops the start.

### Changed

- **The bot runs on Quarkus 4** (#1697): the platform moves from 3.40.1.2 to 4.0.2.1, with Quarkus
  LangChain4j 2.0.0 and the Quarkiverse GitHub App extension 3.0.0. That brings Jackson 3,
  Vert.x 5, Hibernate ORM 8 and OpenTelemetry 1.67, so the dependency overrides for the
  OpenTelemetry, Jackson and Guava advisories are gone (#1289). The bot keeps what Quarkus 4
  changed by default: JSON is written with properties in declaration order and read as leniently
  as before, telemetry is still exported over OTLP gRPC, and every review still keeps its trace.

### Fixed

- **A keep-alive frame from the model provider no longer fails the answer** (#1935): while a model
  reasons, some providers hold the stream open with frames that carry nothing: a comment
  (`: ping`, `: OPENROUTER PROCESSING`), a bare `data:` or a stray blank line. Since v0.7.1 the
  first such frame ended the stream of a review or summary call, so the log showed `AI review
  attempt 1/3 failed` with `No content to map due to end-of-input`, the attempt was billed for
  nothing and made again, and the review failed when every attempt met one. The frame is now
  skipped and the answer arrives whole. A frame with broken JSON or an error object still fails the
  attempt.
- **A database connection the network dropped no longer holds a worker thread forever** (#1794): the
  PostgreSQL driver waited for an answer without a limit, and a query timeout covers neither a
  half-open connection nor a commit. The bot now closes the connection and fails the statement after
  300 seconds without an answer. `DATABASE_SOCKET_TIMEOUT` changes the limit, and `0` removes it. It
  covers the migrations that run at start too; see `docs/UPGRADING.md` for one that waits for a lock.
- **A check of a `pull_request_target` run that a newer run replaced no longer holds approval**
  (#1766): the bot judges a cancelled or failed check by the newer run of the same workflow, event,
  head repository and branch, but it read the event of a `pull_request_target` run as unknown, so
  such a check always counted as reported. Each run listed that way also logged the warning
  `Unknown value pull_request_target for enum class org.kohsuke.github.GHEvent`. The event is now
  read by the name GitHub gives it, so these runs are judged like the others and nothing is logged.
  The same goes for an event GitHub adds later. A run GitHub lists without an event is still judged
  by no other run, and so is a run GitHub starts itself, such as CodeQL default setup or a
  Dependabot update: its event is always `dynamic`, which does not say what started it.
- **A partial review that finds nothing says that approval is held** (#1813): when a review found
  nothing, nothing was open and CI was green, but part of the diff was not reviewed, its body was only
  a banner announcing "the findings and verdict below", with nothing below it. The body now opens
  with the sentence the check run carries, which says that approval is held because the review is
  partial, and the banner under it names the files and the reason. The verdict line of the summary
  comment says "partial review" as well.
- **A finding placed on another line keeps its description's citation of the code it left** (#1706):
  when a finding cited one line and its suggestion quoted another, the thread was posted on the
  quoted line and every `file:line` mention of the first line was changed to match, so the text and
  the agent prompt could cite one line for two different statements. A mention now stays when the
  nearest code quoted in its clause is on the old line and not on the code the finding was moved to;
  quotes of fewer than six characters do not count. The text's other mentions of the old line stay
  with it unless one names the new code. With no such quote, every mention still follows the
  finding.
- **The review thread of a finding whose code left the diff is resolved** (#1761): when a push
  removed the code of a finding from the most recent review with findings, the next review closed it
  as superseded but left its thread open and logged nothing. Only findings of older reviews had
  their thread resolved. Both do now, and a thread that could not be resolved is tried again by the
  next review. On a file GitHub lists without a diff such a thread stays open, whichever review
  raised the finding, since the diff does not show whether the code is gone. The thread of an older review's finding declined on the pull request conversation is
  resolved too. The log now names a closed finding that has no thread, by its file, line and status.
  Threads of superseded findings left open before the upgrade stay open: resolve them by hand, or
  with `/resolve`, which resolves every open finding thread of the bot.
- **A closed finding no longer stays open in `finding_state`** (#1437): a finding the bot closed on
  its own, because its suggested fix landed or a maintainer cleared it while the model said nothing
  of it, was shown to the model again as open. An answer that called it unresolved opened its row
  after its thread was resolved, and the next review dropped it from the count with the row still
  `open`. It is now settled like any other close. A row was also left open for good when it could
  not be written: the next review writes the missing close. The other failures are made up for too:
  a closed finding whose thread could not be resolved has it tried again, and an open finding whose
  round was never stored, which had left the count and the re-check, is counted and checked again,
  or closed by the maintainer's reply on its thread or on the conversation. One with no file, which no review can check,
  holds the approval until a push after a review said so.
  Which came last is read from the review that set the row, kept in a new `statusround` column
  (migration V9), and a finding whose order is not known stays open. A review that cannot read the
  stored findings holds its approval and says so, where it could approve over one. A "Things to
  double-check" item whose code left the diff in the round that raised it again now gets a status,
  where it left with none. A `resolved` reply that resolves a finding's newest thread closes its row
  at once, and the log names the key of every finding whose thread the bot resolves, `/resolve`
  included. `/resolve` still closes no finding, and the README now says so.
- **A finding raised again is no longer dropped as a duplicate of one that is closed** (#1890): a
  "Things to double-check" item that a later review posted as a thread was still taken as open once
  that thread was resolved. When the item was raised again it was dropped, nothing counted it, and
  the review could approve with the code unchanged. The same happened to a finding raised again in
  the review that closed the earlier copy, to one that shared a thread with another defect, and to a
  detection of the security scan. A repeat is now dropped only when the review counts its defect as
  open or a maintainer answered it. A decline of the finding, or of the copy that replaced it, holds
  whatever is pushed, except for a copy posted as a thread at a higher severity. Still posted are an
  item declined on the conversation and raised again as a thread, and a declined thread raised again
  in new words when an older finding on that defect was closed without an answer. `@thrillhousebot
  resolved` holds until a file of either changes. A plain reply on a thread that is closed by now
  holds only when a review recorded it as a decline.
- **An old `@thrillhousebot resolved` comment no longer closes a finding raised again after it**
  (#1897): a finding cleared on the pull request conversation can come back once its file changed.
  It was posted again, and the review after that closed it by the old comment and could approve with
  the defect still there. A `resolved` comment now closes only what was on the pull request when it
  was written, so a finding that came back stays open until it is fixed or cleared by a new comment.
  That includes one posted after the comment by a review that was already running. For a finding
  posted before this release, a comment written while a second review of the same commit ran still
  counts when that review did not raise the finding again (#1916). Editing the old
  comment is not enough, since its date stays. A `declined` comment still covers the same finding
  when it is raised again later.
- **The dashboard's feedback endpoint works on the native image for a repository with feedback**
  (#1881): `GET /api/dashboard/feedback?repository=<owner/repo>` answered 500 as soon as the
  repository had one stored reaction or reply, because the native image could not read the fields of
  a feedback row. The JVM image was not affected.
- **The documented way back to an earlier release no longer blocks the next upgrade**: the operations
  guide restored the backup over the migrated database, which kept the tables the newer release had
  added. The earlier release ran, but the next upgrade stopped with `relation … already exists`. The
  new [upgrade guide](docs/UPGRADING.md) restores into a new database and keeps the migrated one until
  the earlier release runs. (#1376)
- **The documented restore no longer empties the database when the backup is truncated** (#1376): the
  command in the operations guide dropped the tables before it had read the whole file. It now runs in
  one transaction, so a restore that fails changes nothing.
- **The startup warning about ignored per-model variables names the variable that works** (#1871):
  the bot chose between one and two underscores in `THRILLHOUSEBOT_AI_MODELS_…` from the characters
  of the model name, but the configuration library chooses from whether the key is quoted. For a
  quoted `foo-bar`, or a name with `/` or `:`, the working variable was reported as ignored and the
  suggested one had no effect. A variable in the wrong form could also go unreported, such as the
  double-underscore form for `deepseek-v4-pro`. The check now follows how the key is written, and
  the README's per-model section states the rule.
- **A carried linked-issue gap stays while its issue is linked but could not be read** (#1846): a
  `Linked issue #N:` gap from the previous summary was dropped when reading issue #N failed that
  round (a 404, a 410, an outage) and another linked issue was read, so an open requirement left
  the summary because of a failed read. The issue provider now also reports every issue the pull
  request links, read or not (`IssueTrackerProvider.links`), and the carry drops a gap only when
  the pull request links none of the issues it names. When the linked set may be incomplete (the
  closing references could not be read, there are more of them than one page lists, or a link is
  past the candidate cap), every gap stays. A gap on an issue that is or may be linked but was not
  read is not checked against issue text the round does not have; it is still checked against the
  PR text. The closing references are now read even when the PR body's links fill the issue cap,
  so that set is known. A gap whose issue was unlinked still leaves.

- **Description vs. Implementation lists a claim once when one gap says "unX" and the other "not X"**
  (#1773): "other speakers of an accepted track unnotified" and "other speakers of an accepted track
  are not notified" were two bullets, since one side negates and the other does not. They now
  collapse when the "not" side writes the plain word itself and never the "un" word, the plain side
  never writes the plain word or an inflection of it the "not" side lacks, the "un" word is a
  participle or adjective, the "un" word and the plain word follow the same two content words, and
  the "not" sits directly before the plain word.
  A pair that fails any of these, such as "staff accounts are locked and guest accounts are
  unlocked" against "staff accounts are not locked", or "guest accounts are unlocked" against "staff
  accounts are not locked", stays two claims.
- **A comment mixing `resolved` and `declined` directives no longer clears the declined findings**
  (#1725): `FollowUpAnalyzer.ConversationDirectives` now partitions a PR conversation comment
  across both `resolved` and `declined` directives so each `declined` directive matches only its own
  lines and a `resolved` directive below a `declined` one does not enter its reason. Single-verb
  `resolved` comments still read the whole body, and mixed comments exclude only the `declined`
  directives' naming and reason lines from `resolved`, so findings listed above a `resolved` mention
  still clear; `@` followed by a zero-width space (U+200B) is also handled identically by directive
  recognition and parsing. When the same finding is named by both verbs in one comment, `declined`
  wins so it still undergoes the decline re-check. `DirectiveFeedback.ack` and
  `MaintainerReplyService` now list matched `resolved` and `declined` findings under separate
  headings while keeping single-verb acknowledgements unchanged.
- **The hourly webhook delivery-id purge no longer stops for good after a JVM error** (#1838): when
  handing a run to its executor failed with an `Error` rather than an exception (for example
  `OutOfMemoryError` while starting the thread), the purge stayed marked as running and never ran
  again until a restart. It now clears that mark whatever the failure, so the next hourly tick runs.
- **A re-raised double-check item no longer hides the review's delta** (#1831): when a round
  posted no thread and its one finding replaced an item listed earlier under "Things to
  double-check", the review body dropped the "changes since the last review" section and the
  list of findings still open, while the check run counted the item as not new. The section now
  renders for any round that raises a finding, counts the item as still open as the check run
  does, and names it on its own line.
- **"What this PR does" no longer posts "One medium finding holds: …"** (#1705): the screen that
  cuts a sentence stating a finding count read a number before a singular "finding" as a count only
  when a word such as "remains" or "stays" came next. It now also reads one when the next word is
  "holds", "held", "stands", "stood", "survives", "persists" or "applies", and when a colon, a
  semicolon or a dash comes right after "finding" ("One medium finding: …"). A noun after it, as in
  "one finding stage" or "one finding filter", is still not a count.
- **A short GitHub outage no longer leaves the summary describing an older head** (#1799): one
  503 on the read that finds the summary comment made the round drop its summary, and the pull
  request could merge with a summary of the commit before. Reads, GraphQL queries, the thread
  resolve and minimize mutations, and the summary edit are now repeated on a 502, 503, 504 or a 500
  with no body, up to four attempts with waits that honour `Retry-After` and count against
  `GITHUB_WRITE_RETRY_BUDGET`, which now covers the whole review round. Up to 20 percent of the
  wait, and at most one second, is added to it, so reviews that hit the same outage do not all
  repeat together; a summary edit or a minimize, already spaced from the other writes, waits
  without it (#1867). Posts that create a
  comment, a review or an inline comment are still not repeated on a 5xx, since they may have
  landed. A summary edit that still fails no longer posts a second summary comment while the
  first is there for the bot to edit (a new one is still posted when GitHub says the comment is
  gone or the bot may not edit it), and the review of that round says the summary comment could
  not be updated for its head. Reads made while a webhook delivery is handled keep a single
  attempt.
- **The delta comment counts and names the findings a round closed as justified** (#1410): a finding closed as justified left "Previous findings still open" with no line of its own, so the delta's counts stopped adding up to the findings carried in, on a large pull request by 7 in one round. The delta now has a "Previous findings justified" line with the count and the names, like resolved and superseded, and leaves it out when the round justified none. A round that only justified findings now posts the delta too. A decline is counted and named in the review that records it, whichever earlier review raised the finding, and never again. The summary's "Previous Findings Status" table counts it the same way: it used to repeat every older decline in each review, beside resolved and superseded counts that cover one review only.
- **Description vs. Implementation lists a criterion once** (#1770): a gap restating a linked
  issue's criterion was listed beside that criterion's line in two shapes. A gap without the
  `Linked issue #N:` opening now gives way to a linked issue criterion's line when everything it
  quotes is the whole of that criterion and it names no other issue by a `#number`; a number
  written right after a name, such as `acme/other#291` or `café#291`, is another repository's
  issue. Issues named by a bare number or a URL are not read. A gap quoting
  only part of a criterion, even its first clause, still stays, since it may report a different
  defect. A `Linked issue #N:` gap that quotes a criterion up to a clause break, such as the
  semicolon in "for 1 to 14 days; longer requests are rejected", now counts as stating that
  criterion: it gives way to the criterion's line and leaves when the criterion is judged met. The
  ribbon's "Description gaps" count drops with them. Gaps about different criteria or about
  another issue stay apart as before.
- **A secret finding on a folded block is no longer dropped** (#1729): the stand-in screen read the `>` of a `KEY: >-` header as an angle bracket, so a finding on that key's line was dropped whatever the indented lines below it held, a credential written out in full included. A block header is now a written-out value, so such a finding is kept, and so is a carried one. Literal headers (`|`, `|-`) behave as before.
- **A carried linked-issue gap leaves once its criterion is removed from the issue** (#1781): on an
  unchanged head, a `Linked issue #N:` gap carried from the previous summary stayed on every later
  `/review` after its criterion was taken out of the issue's acceptance criteria, since only a
  criterion judged met removed it. It now leaves with the criterion, as a criterion's record line
  does, but only when that is shown: an earlier round recorded the criterion for the issue, the gap
  states it and no criterion the issue lists now, and the issue is read with its list whole. A gap
  that names two issues, whose issue is not read or lists no criteria, whose list was cut ("N more
  not shown", or the section's truncation note), worded in its own words, taken from the issue's
  body, or in another language than the issue, stays.
- **Reviews in flight at shutdown record their failure** (#26): on `SIGTERM` the bot used to force
  the review executor to stop after 30 seconds, by which time the database and the GitHub clients
  had closed, so an interrupted review could not mark its check run failed or post its failure
  notice, and the check run stayed `in_progress`. The executor now drains on shutdown while those
  beans are still open. The wait is configurable as `REVIEW_SHUTDOWN_DRAIN_TIMEOUT` (default
  `30s`); a review still running after it is interrupted and records its failure within 10
  seconds more, so set the termination grace period to the drain timeout plus about 10 seconds
  (`docker-compose.yml` now sets 45 seconds). The HTTP listener closes first, and no new review
  starts once shutdown has begun; a queued approval withdrawal still runs.
- **A bot on a custom App names itself by its own name**: with a custom `GITHUB_BOT_LOGINS` slug,
  0.10.0 still called the bot `ThrillhouseBot`, as 0.9.3 did, in most of what it wrote itself: the
  Slack and Discord headline (`ThrillhouseBot review of …`), the labels comment and a created
  label's description (`Added by ThrillhouseBot`), the notices the commands post (paused, resumed,
  `/summary`, `/resolve`), the review failure notice, the review body's lists
  (`ThrillhouseBot found …`), the file-level finding note, and the replies of `/describe`,
  `/changelog`, `/add-docs` and `/generate-tests`. These now use the first slug with its first
  letter upper-cased (`Acme-reviewer` for `acme-reviewer[bot]`), as the summary footer, the Agent
  next steps cheat sheet, the headings of the command replies, `/help`, the empty `/learnings`
  notice and the `/improve` replies already did, and so do the texts new in 0.10.0, such as the
  `/fix` replies and the reason given when the bot dismisses its own approval. In GitHub comments
  and in Discord, a name with an underscore, such as `Acme_`, shows as written: both escape the
  underscore. On such an installation, a chat filter, a label search or anything else that matches
  the old wording, such as `ThrillhouseBot review of` or `Added by ThrillhouseBot`, stops matching,
  and a label created before keeps its old description. On the default logins the name is still
  `ThrillhouseBot`. The summary and follow-up headings, the check name, the outgoing webhook's
  `X-Thrillhousebot-*` headers, its `bot.name` (`thrillhousebot`) and its User-Agent
  (`ThrillhouseBot/<version>`) are the same on every installation, and a notice posted under the old
  wording is still hidden when a later review tidies the pull request (#1700).
- **A model secret finding is judged by the lines it stands on** (#1631): since v0.7.1, a model
  finding that reports a secret is dropped when its line assigns every credential-named key only an
  interpolation or a placeholder, such as `ENV API_TOKEN=${API_TOKEN}`. That screen read the
  finding's own line only, so it kept such a finding anchored on `ARG API_TOKEN` above that `ENV`
  line, on a range from one to the other, or on a workflow's `env:` line above a
  `${{ secrets.API_TOKEN }}` entry. It now reads the lines the finding stands on: the lines its
  suggestion quotes, the whole Dockerfile instructions they belong to and the instructions of the
  stage that name a build argument it declares or a key the argument is copied into, and of a later
  stage built on that one or that declares the argument again, with or without a default, and the
  lines below a YAML `env:` key with the `run:` values of the step, job or workflow it sets them
  for, reading the file at the head commit when the diff does not show enough of it, and a finding
  on a file the pull request removes, or raised on the lines it removes, is kept rather than judged
  on lines the finding is not about; so is every finding on a workflow that `pull_request_target` or
  `workflow_run` can start. A title
  that names the variable a line copies (`API_TOKEN` on `ENV VET_BOARD_API_TOKEN=${API_TOKEN}`) or a
  key only another of those lines assigns, or that uses a secret word while the finding's own line
  assigns no credential-named key, reports a secret only when it also says the value is baked,
  persisted or persistent, exported, injected, exposed, leaked, hardcoded, committed or embedded,
  or names its persistence, exposure or leakage. The finding is
  kept when one of its lines writes out a value that reads as a credential under any key, whatever
  marks it holds, when a command among them uses the key, when one of them builds another value on
  the build argument rather than copying it, when one beyond the finding's own line takes a
  credential's value from a source the screen does not read (a workflow input, another step's
  output, a template or a command), or when a line of the file gives the copied variable a
  written-out value. Angle brackets mark a placeholder only when no letter or digit stands outside
  them, on the finding's own line too.
- **Open findings from earlier reviews are held to the same rule** (#1631): since v0.7.1 the rule
  has applied only to the findings a review raises, so a thread an earlier review opened on lines
  that assign only an interpolation or a placeholder stayed open and counted on every later review.
  Such a finding is now closed as `resolved` with the reason in its status, its review thread is
  resolved, and the counts drop. A finding a maintainer replied to on its thread, cleared or
  declined keeps the state that gives it, and so does one answered by someone whose write access
  could not be confirmed, or any finding when the review threads could not all be read. A clear or
  decline in the conversation that the review could not read, because the read failed or stopped at
  its 1,000-comment limit, does not stop the close. An earlier finding's line is read only when its
  file is unchanged since that review or its suggestion's quoted lines stand once in the file, on
  that line, never when it was raised on lines the pull request removes, and only when every
  variable those lines copy, other than a repository secret or variable, is declared above them,
  with every line down to them readable in the diff or at the head commit; in any file other than a
  Dockerfile, where a value written below them can still be the one used, the whole file must be
  readable once those lines copy any variable, a secret included. Such a finding also stays open
  when a line it reads gives a credential a value from a command or an expression the screen does
  not follow, such as `${{ inputs.X }}`, and when either check needs more of the file than the
  screen judges of one.
- **A Dockerfile named with a qualifier is read as one** (#1631): since v0.7.0 the scan has applied
  its Dockerfile rules to `Dockerfile`, `prod.Dockerfile` and `Dockerfile.prod` but not to
  `Dockerfile-prod`, `Dockerfile_prod` or `prod_Dockerfile`. These, and the same forms of
  `Containerfile`, are now read as Dockerfiles, by the scan and by the stand-in screen.
- **A finding about the PR description closes once the description is fixed** (#1701): such a
  finding sits on a line of code, and the review kept it open while that file was unchanged, even
  after the author corrected the description and the model reported the finding resolved. A
  maintainer had to clear it with a `@thrillhousebot resolved` reply on its thread or decline it,
  and on a finding raised before the latest review that had findings, any maintainer reply on its
  thread closed it as declined. The model's report now stands once the PR title and description no
  longer hold any passage the finding quotes from them, whichever earlier review raised it, as long
  as one of those passages runs to two words or more, or is one name that runs words together, such
  as `retryForever`; a single word is too short to show it was taken out. While they still hold one,
  the finding stays open and its note says so. A finding counts as one about the description only
  when its title says what the PR, or its description, title or body, states, says, claims or
  promises, or what two of them say, state, claim or promise together, in English, and only the
  words it quotes as the PR's are weighed: a finding about the code keeps the old check, as does one
  with a suggested code change or rated high or critical.
- **A finding kept open after a maintainer's reply now says what settles it** (#1701): the review
  body's note on such a finding ended with "If the reply declines the finding, reply again to keep
  the decline." Another reply is not sure to do that: the review weighs it like the first. When the
  model reported the finding resolved but the bot found its file or its flagged code unchanged,
  each reply the model read as a fix left the finding open again, and the note ran on into that
  sentence ("…and the suggested fix is not If the reply declines the finding…"). The note now ends
  its reason with a full stop and names what settles the finding: changing the code (for a finding
  about the PR description, editing the description first), a `@thrillhousebot resolved` reply on
  its thread, or a `@thrillhousebot declined <path>:<line> — <title>` comment on the PR
  conversation with the reason on the next line. A decline that the re-check turned down still
  says to reply again, since a second reply ends that re-check.
- **A cleared finding the model reported twice counts as resolved once** (#1731): when the model
  reported an earlier finding twice in one follow-up review, and a maintainer had cleared it with
  `@thrillhousebot resolved` on the PR conversation or on its own thread, each report became a
  resolved finding, so the review said "Previous findings resolved: 2" for one finding. Such a
  finding is now resolved once, and, when it was cleared on the PR conversation, its thread still
  gets the reply that records the clear.
- **A summary that failed is disclosed with token budgeting off too** (#1372): with
  `REVIEW_MAX_INPUT_TOKENS=0`, a review whose summary call failed, was cut or was skipped posted a
  counts-only summary without saying why. The summary and the check run now say so, as they do with
  budgeting on.
- **A finding on parsing or validation code no longer says its inputs "belong to this rule's
  domain"** (#1707): the review call is asked to label an input it made up as "input not in the
  diff", and to check that such an input belongs to the rule's expected domain. A finding joined
  the two and posted "Inputs not in the diff that belong to this rule's domain", a rule its reader
  never saw. Right after that label the clause now reads "that this code can receive", and the
  prompt asks for the reason in the author's terms: who or what sends the input. The label itself
  stays, and so does "domain" anywhere else.
- **A failed review no longer leaves its inline comments behind unnoticed** (#1767): when GitHub
  would not open the pending review, or on an install with `REVIEW_BATCHED_INLINE_REVIEW_ENABLED`
  off, the inline comments were posted one by one. A review post that then failed with a timeout or
  a 5xx stored the round as failed while its comments stayed on the pull request with finding
  markers no later round reads. The bot now reads the pull request's reviews after such a failure,
  and again a few seconds later. If neither read finds its review, it deletes the comments it
  posted on their own and the round still fails; a comment already removed counts as deleted. If
  the review is there, the round counts as posted. If the reviews cannot be read, if a review found
  there cannot be told from an earlier one because the round could not list the reviews when it
  began, or if a comment cannot be deleted, the comments stay and the failure notice says that some
  may remain. Rounds that post through a pending review are unchanged.
- **A new finding a few lines from an open one about something else is posted** (#1771): a medium or
  low finding whose text shared enough words with an open finding nearby in the same file was
  dropped as its re-raise, and the shared words could be "the", "is" and "so". "Cooldown window is
  hardcoded to 300 seconds instead of being configurable" was dropped as a repeat of "Alerts are
  hardwired to a placeholder webhook domain" two lines up, and no other finding reported it. When
  both findings have at least eight content words, the words they share are now counted without
  English function words. When both are shorter, all their words count, as before. When only one is
  shorter, the new finding is posted unless its title is like the open one's within three lines, so
  a much shorter rewording of an open finding may now be posted as a second finding. A reworded copy
  with at least eight content words is still dropped.
- **Portuguese function words no longer make two findings one** (#1774): in a pt-BR review, the
  words two nearby findings share are counted without Portuguese function words ("que", "com",
  "como", "para", "seja") as well as English ones, so a finding about a different defect is no
  longer dropped as a re-raise because the two read alike in function words. A long reworded copy of
  an open Portuguese finding is still dropped. When leaving out the Portuguese function words takes
  either finding below eight content words, the new one is posted unless its title is like the open
  one's within three lines. Whether a pair is compared by content words or by all its words is
  still decided with the English stop words, so a short pair is not measured by the raw token
  overlap only because Portuguese function words were left out. English reviews are unchanged.
- **A finding on a setting is no longer dropped as a repeat of another defect of that setting**
  (#1634): a new double-check item was taken for an open finding when both titles named one setting
  and shared a word such as "documented" or "parsed", which says where the setting appears and not
  what is wrong with it. "RAIL_API_TOKEN documented default is 'none' but the code falls back to a
  built-in token" was dropped as a repeat of "RAIL_ZONES and RAIL_API_TOKEN are parsed and
  documented but never applied", and no other finding reported it. "Documented", "docs", "readme",
  "parsed", "defined" and "read" now count only when both titles deny them: the new item above is
  listed, and "is undocumented" and "has no docs" are still one finding. Nor does a finding that
  cites the open one's line repeat it when their titles share only the setting's own words: the
  missing separator of `HIVE_IDS` is not the finding that nothing uses its value. Findings that
  do not read as English are still compared on all the words of their titles. The same comparison decides
  when a finding replaces a double-check item, when the summary says "Same issue as", whether a
  medium or low finding more than nine lines from the open one is its repeat, and whether a finding
  carried over from a superseded run is one the new run raised again. So an item that was replaced
  this way is listed again, and a gap one title puts another way may now be listed or posted twice:
  "README does not mention KEY" beside "KEY is not documented", or "KEY is missing from the docs"
  beside "KEY is undocumented".
- **A "Things to double-check" item is replaced by a thread on the same defect a few lines away**
  (#1630): the summary listed and counted both when the thread was more than three lines off and
  worded differently. The thread now takes the item's place when one of the two describes the defect
  at the other's lines. New findings, and findings carried over from a superseded run, are dropped
  as repeats only by the rules they had. An item can still be replaced wrongly, by a thread on
  another place when one of the two also describes the other's; it is then no longer counted.
- **The log line for a round whose head GitHub does not compare as ahead reads for every status**
  (#1765): after a force-push that diverged from the reviewed head, the line read "the head is
  diverged it, not ahead", a sentence written for "behind" only. It now reads "GitHub compares the
  head to it as diverged, not ahead", and a comparison that carries no status says so instead of
  leaving the word out. Only the log text changes.
- **A manual review's start line no longer ends in an empty sha** (#1768): a `/review`, or any
  review queued without a head, logged "Starting review for … (sha: )", because the line is
  written before the head is read. It now ends in "(sha: (manual))", as the dispatcher's line
  does, and a second line, "Reviewing … at its head …", names the commit once it is read. A review
  that names its head logs the line it always did.
- **"What this PR does" no longer keeps a claim the diff refutes because it is the only sentence**
  (#1704): with `REVIEW_SUMMARY_VERIFICATION_ENABLED` on, the check cut a sentence the diff
  contradicts only when another one was left, so a one-sentence paragraph was posted as written,
  above a section saying the opposite. The sentence is now cut, and the paragraph names the main
  areas the pull request changes instead. A finding alone still never cuts a sentence.
- **A `declined` reply on a finding's thread no longer gets a generated answer** (#1710): the bot
  could reply "I'm marking this finding resolved" while the finding stayed open, because only
  `@thrillhousebot resolved` had a fixed answer on a thread. `@thrillhousebot declined` now has one
  too. It says that the reply does not settle the finding by itself and that the next review weighs
  it, and shows the directive to post on the pull request's conversation. When the finding was
  raised again on a newer thread, it says to reply there. How a review weighs the reply is
  unchanged.
- **The reply to a `resolved` or `declined` comment answers every directive in it** (#1652, #1714,
  #1724, #1760): one that matched no open finding was left out of the reply, or got a line that did
  not say why. The reply now says whether the title is not the one on record, the finding is no longer open
  (fixed or cleared, declined, its code left the diff), only the file is known, or nothing is on
  record there. It shows the directive to paste for each finding at the `path:line` named, with the
  title on record and a line for the reason. When a directive names nothing that is open, it lists
  up to five open findings the same way, or points to the summary comment when there are more. A
  comment that is only a mention and a list of `resolved` or `declined` items, which no review
  reads, gets the same help instead of a generated answer. A question that names open findings by
  `path:line` still gets one, which now sees those findings. When the stored findings cannot be
  read, the reply says so. What a comment clears or declines is unchanged.
- **A description gap no longer says that it was listed before** (#1772): the summary call added notes
  to itself, such as "(already listed, not repeated here)", "(already reported as G-labeled review
  feedback ...)" or "and stays open", and the bullet repeated them in every later review. The note is
  now removed and the claim before it is kept, also in a gap an earlier review posted. The same words
  about the code, in a code span or in quoted text stay.

- **A walkthrough recovery that drops most file summaries records the shape that arrived** (#1769):
  when `file_summaries` did not match the schema and only a few of its entries could be read, the
  warning gave counts only. When more entries are dropped than kept, it now also names the node
  type of the field and the node type and field names of the first dropped entry, as it already did
  when nothing was recovered (#872). No value is logged, and what is recovered does not change.

- **"What this PR does" no longer claims the change delivers what the description states while the
  same summary lists the mismatch** (#1629): a purpose sentence such as "…, the features the PR
  description states" or "…, as issue #N asks" was posted directly above a Description vs.
  Implementation section saying the change does the opposite, with open threads reporting it. While
  that section lists a gap or an unmet linked-issue line, the paragraph is now checked when the
  summary is rendered, with no extra model call. A claim that closes its sentence is cut, and the
  facts before it are kept when they stand on their own. Otherwise the whole sentence goes, or stays
  as written when the cut would leave a denial the author did not write. A first sentence that goes
  is replaced by one computed from the changed paths. With `review.language: pt-BR` the common
  Portuguese forms are checked too. Kept as written: a sentence that reports what a source says or
  names an issue as its source ("from issue #N"), a clause on a concrete noun ("Adds the endpoints
  the issue requires"), a negated or softened claim ("almost as the issue asks"), and a sentence
  saying the change differs from the source. Only the claim is read, never the behaviour, so a
  sentence saying what the change does is never cut.

- **A settings or instructions file over 1 MB is skipped and the next file name is tried**: GitHub
  returns such a file without its content, so 0.10.0 read it as an empty file and tried no other
  name. The bot now logs that the file is ignored for its size and reads the next name.

### Security

- **The startup scope backfill needs a reviewed commit, not only a name**: rows stored before
  0.9.0 were given to the repository that now has their `owner/repo` name when they were not older
  than it. A repository renamed or transferred to the name of a deleted one keeps its creation
  date, so it could take the deleted repository's stored reviews and show them on its dashboard.
  A review session is now filled only when the commit it reviewed is found in the matched
  repository, and feedback and learnings only when every earlier session of their pull request
  was; everything else stays hidden, including feedback and learnings on a pull request with no
  stored review session or with one whose commit cannot be found. Each start looks up at most 100
  commits, in a random order, stops starting new lookups after a minute, stops early when GitHub
  throttles it or after 5 failures in a row, logs how many it found, and leaves the rest and any
  failed lookup to a later start. Legacy pauses still follow the name. Rows an earlier version already filled are not
  looked at again.
- **The native image moves to the 2026-12-27 UBI9 micro base** (#1800), which ships the `glibc`
  fixes for CVE-2026-136270 and CVE-2026-146838 (both high). The native binary links `libc`, so the
  fixes reach the bot itself and not only the image. The `-distroless` image still has `libc6`
  2.36-9+deb12u14 without them: Debian has a package for the first only, and the distroless base has
  not picked it up yet. The bot does not use what either flaw needs: a program that runs with raised
  privileges, or the C library's wide-character conversion.
- Pinned `css-what` to 8.1.0 in `website/` (#1800) for GHSA-2xp8-p559-r942, GHSA-4x64-245j-54h4 and
  GHSA-9j36-46c5-8qff. `svgo` 4.1.0, the newest release, still asks for `css-what` ^7, so an
  override replaces it. It reaches the tree through the docs site's SVG optimizer and is not in the
  bot image.
- **OpenTelemetry moves from 1.62.0 to 1.67.0** (#1289) with Quarkus 4, which fixes
  GHSA-ccrj-gw8r-854m (CVE-2026-118259): a request with a crafted `tracestate` header could take a
  long time to parse. 0.10.0 shipped the affected version.
- Bumped `next` to 16.5.3 in `frontend/` (#1910) for GHSA-4f2j-f7g9-g3gf, GHSA-7v27-pfr2-q832,
  GHSA-8887-pcm3-cj28, GHSA-88fg-wmqf-r2vf, GHSA-ccxq-p9j9-rxm5, GHSA-rq6j-fh97-5944,
  GHSA-v3w4-h9c5-whmh and GHSA-v7pf-f7p7-pj9g. The dashboard is exported as static files, so the bot
  image runs no Next.js server.
- Bumped `domutils` to 4.1.2 and `parse5` to 8.1.1 in `website/` (#1893) for GHSA-67qx-9g9r-35qr,
  GHSA-42h4-gpjh-8xhf and GHSA-wp8c-jm64-5g84, among others, and `postcss-selector-parser` to 7.2.1
  (#1884) for GHSA-67xj-gfww-g738. They build the documentation site and are not in the bot image.

### Dependencies

- Bumped Quarkus 3.40.1.2 to 4.0.2.1, `quarkus-langchain4j` 1.15.1 to 2.0.0, `quarkus-github-app`
  2.16.0 to 3.0.0 and OpenTelemetry 1.62.0 to 1.67.0 (#1826), `maven-surefire-plugin` 3.6.1 to 3.7.0
  and Maven 3.10.2 to 3.10.3 (#1839), and the Maven wrapper 3.3.4 to 3.4.0 (#1917).
  `prometheus-metrics` goes from 1.10.0 to 1.8.0, and its newer releases are held back.
- Bumped the dashboard's `next` 16.4.6 to 16.5.3, `react-chartjs-2` 6.0.0 to 6.0.2, `chart.js` 4.6.2
  to 4.6.3, `typescript` 7.0.2 to 7.1.2, `jsdom` 31.0.1 to 31.3.0, `@testing-library/user-event`
  14.6.13 to 14.6.15, `@types/node` 26.6.11 to 26.6.12, `@types/react` 19.3.3 to 19.3.4 and `semver`
  7.8.5 to 7.8.6 (#1819, #1823, #1910).
- Bumped the documentation site's `astro` 7.4.14 to 7.5.3, `@astrojs/markdown-remark` 7.3.10 to
  7.4.0, `@astrojs/starlight` 0.43.2 to 0.43.4, `astro-mermaid` 2.2.1 to 2.2.2, `mermaid` 12.4.1 to
  13.0.0, `starlight-links-validator` 0.27.1 to 0.27.2, `postcss-selector-parser` 7.1.6 to 7.2.1,
  `css-select` 6.0.0 to 7.0.0, `css-what` 7.0.0 to 8.1.0, `domutils` 3.2.2 to 4.1.2 and `parse5`
  7.3.0 to 8.1.1 (#1800, #1801, #1817, #1884, #1893, #1911, #1913). None of these is in the bot
  image.
- Bumped the CI actions: `github/codeql-action` 4.39.5 to 4.39.7, `actions/setup-node` 7.1.0 to
  7.2.0 and `actions/upload-pages-artifact` 5.0.0 to 5.0.1 (#1821, #1914).

### Errata

- The `[0.10.0]` section's **Fixed** entry "An unmet linked-issue criterion stays listed when a
  commit is reviewed again" (#1200) says more than the code does. Every review of a commit rebuilds
  the line from the newest verdict stored for that commit, so a later review of the same commit
  that judges the criterion met removes the line, also when that judgement is wrong.

## [0.10.0] - 2026-12-08

### Breaking changes

Check these before you upgrade an existing installation:

- **Plain HTTP is off by default** (#1581): the bot does not start unless it has a certificate
  (`TLS_CERT_FILE` and `TLS_KEY_FILE`, served on `HTTPS_PORT`, 8443) or `ALLOW_PLAIN_HTTP=true`.
  Behind a proxy that terminates TLS, set `ALLOW_PLAIN_HTTP=true` before you upgrade; the bundled
  `docker-compose.yml` now sets it, so pull that file too if you use it. The log names both
  options when neither is set.
- **The App needs `Contents: Read & write`** (#1471): grant it under **Settings → Developer
  settings → GitHub Apps → your app → Permissions & events**, then accept the change on each
  installation. Without it the bot keeps reviewing but cannot resolve its review threads.
- **The bot does not start with a GitHub address that is not `https`** (#1489), or one that
  carries a user name or password. Of these addresses v0.9.3 reads only `GITHUB_OAUTH_URL`, so
  check it if you set it.
- **The bot does not start with a `GITHUB_BOT_LOGINS` entry that is not a GitHub login** (#1699):
  an entry may hold only ASCII letters, digits, hyphens and underscores, optionally followed by
  `[bot]`. This holds for every entry, even after a valid first login (as in `acme[bot],@acme`).
  The message shows the entry and its position among the non-empty entries. Write each login
  without an `@`, spaces or markdown characters.
- **Automatic reviews are limited by default**: `AUTO_REVIEW_MIN_INTERVAL=1m`,
  `REVIEW_MAX_TOKENS_PER_REVIEW=1000000`, `AI_MAX_CONCURRENT_CALLS=16`, at most four automatic
  reviews of one repository at once (`AUTO_REVIEW_MAX_CONCURRENT_PER_REPO`) and fifty waiting
  (`AUTO_REVIEW_MAX_QUEUED_PER_REPO`). Set any of them to `0` for the old unlimited behavior.
- **Only people with write access can close or decline a finding**: replies, `resolved` and
  `declined` directives from anyone else no longer clear a finding or let the bot approve.
- **Four features that were off in 0.9.3 are now on by default** (#1623): the follow-up counts in
  the review body (`REVIEW_FOLLOW_UP_SUMMARY_ENABLED`), the large-PR note
  (`REVIEW_LARGE_PR_NUDGE_ENABLED`), the agent prompt on inline findings
  (`REVIEW_AGENT_PROMPT_ENABLED`) and one pending review per round
  (`REVIEW_BATCHED_INLINE_REVIEW_ENABLED`). Set any of them to `false` for the 0.9.3 output. The
  diagram (`REVIEW_DIAGRAM_ENABLED`) stays off by default.

### Added

- **Settings for the summary layout** (#1454): `REVIEW_SUMMARY_OPEN_SECTIONS`
  (`thrillhousebot.review.summary-collapse.open-sections`) starts the listed folded sections
  expanded (`<details open>`) even when `REVIEW_SUMMARY_COLLAPSE_ENABLED=true`. The section names
  are `changes-overview`, `changed-files`, `risk-assessment`, `previous-findings`, `double-check`
  and `what-checked`. `REVIEW_SUMMARY_WALKTHROUGH_MAX_FILES`
  (`thrillhousebot.review.summary-collapse.walkthrough-max-files`) replaces the Changed Files
  walkthrough table with a one-line note when more files changed than the limit.
- **Per-repository `review.language` setting in `.github/thrillhousebot.yml`** (#1255):
  `en`/`en-*` gives the default English and `pt`/`pt-BR` gives `pt-BR`; an unknown or malformed
  value falls back to English with one warning. The review prompt gets a trusted instruction to
  write in that language. JSON fields, enum values, code, suggestions and the English parser
  lead-ins stay unchanged.
- **Estimated review time in the PR summary ribbon** (#1453): the ribbon shows `🕐 <15 min`,
  `🕐 15-30 min` or `🕐 30+ min`, worked out from the changed files, added and removed lines, open
  findings and whether it is a first or follow-up review, with no extra model call.
  `REVIEW_SUMMARY_REVIEW_TIME_ENABLED=false` leaves it out.
- **A folded Merge Risk section in the PR summary** (#1448): under Risk Assessment, on by default.
  It gives a risk level (`Critical`, `High`, `Medium` or `Low`), the affected path prefixes with
  their file counts, the size of the change and the open findings, with no extra model call. It
  is left out on a docs-only pull request and when fewer files than
  `REVIEW_SUMMARY_MERGE_RISK_MIN_FILES` (default `2`) changed, renames not counted.
  `REVIEW_SUMMARY_MERGE_RISK_ENABLED=false` leaves it out.
- **Where an inline finding came from, and "What was checked" on a clean pass** (#1586): with
  `REVIEW_SHOW_EVIDENCE` on, an inline finding comment gets a short `<sub>` footer above the
  hidden finding marker that says what the Basis block does not: which linked issue holds the
  criterion the finding quotes or names. A finding from the bot's security scan already says so in
  its description. The footer is left out when it would take the comment past GitHub's size limit. A clean pass (no
  open findings, no truncation, degradation, fail-open verification or failing CI) now adds a
  collapsed `<details><summary>What was checked</summary>` section, built only from the review's
  own state with no extra model call.
- **Branded headings and site links on command replies and suggestion generators** (#1585):
  `/help`, `/learnings`, `/describe`, `/changelog` and `/generate-tests` now have the branded
  top-level heading and short `<sub>` footer, following `REVIEW_BRANDING_ICON_ENABLED`,
  `REVIEW_BRANDING_SITE_LINKS_ENABLED` and the bot's configured identity. One-line status notices
  stay plain.
- **One style for inline findings, the follow-up delta and generator comments** (#1584): inline
  finding comments get a severity pill header and a small `<sub>` line asking for reaction
  feedback above the hidden finding marker (left out near GitHub's size limit). The follow-up
  delta uses the branded headings (following `REVIEW_BRANDING_ICON_ENABLED`), and the inline and
  copy-paste comments of `/add-docs` and `/improve` use pill headers.
- **A new look for the PR summary** (#1583): the heading carries the mascot icon, the verdict
  ribbon sits in a GitHub Alert card (`[!TIP]`, `[!IMPORTANT]`, `[!WARNING]`, `[!CAUTION]`) that
  updates when a CI hold is released, and the footer links to the documentation site. Controlled
  by `REVIEW_BRANDING_ICON_ENABLED` and `REVIEW_BRANDING_SITE_LINKS_ENABLED`.
- **Dashboard link and reviewed commit in the PR summary footer** (#1452): the footer adds
  `[View session](...)` when a dashboard session URL is available, and
  `Last reviewed commit: <shortSha>`, next to the `/review` re-run hint. On by default;
  `REVIEW_SUMMARY_DEEP_LINKS_ENABLED=false` leaves both out.
- **Branding settings** (#1582): `REVIEW_BRANDING_ICON_ENABLED` and
  `REVIEW_BRANDING_SITE_LINKS_ENABLED` (both default `true`) can be switched off separately, for
  example on an air-gapped GitHub Enterprise Server or a white-label install. One shared renderer
  draws the mascot headings, GitHub Alert cards, severity and status pills and branded footers.
- **`/fix` opens a pull request with the fix** (#57): off by default. With
  `REVIEW_FIX_ENABLED=true`, replying `/fix` on a finding thread makes the bot write the fix (in
  several files if needed), commit it to a bot-owned `thrillhousebot/fix-*` branch through the Git
  Data API and open a PR, marked as the bot's, against the reviewed PR's branch. Merging that PR
  updates the original one; a person always merges it. `/fix` needs the same write access as a
  manual `/review`, does not run while the pull request is paused, and needs the App's
  `contents: write` permission. A fix is all or nothing: if an edit no longer matches the files
  (after a new push, for example), the run stops with a thread reply and commits nothing. A fix
  edits at most `REVIEW_FIX_MAX_EDITED_FILES` files (default 10) and does not work on fork PRs.
  The fix PR and commit name the user who asked, link the finding thread and carry an
  AI-generated disclaimer, in line with the project's "AI review is advisory" stance.
- **A review confidence score** (#1456): the summary shows a score from 1 to 5 with the reason that
  caps it, and carries it in a hidden `thrillhousebot:review-confidence` marker for coding agents.
  No model call, and neither the verdict nor the check run changes.
  `REVIEW_CONFIDENCE_ENABLED=false` leaves it out.
- **A ribbon under the PR summary title** (#1446, #1450): the verdict, the open findings by
  severity with the double-check, description-gap and security-scan counts, `Tests touched`,
  `First review` or `Follow-up`, `Large PR`, and the first sentence of what the PR does, with no
  extra model call.
  `REVIEW_SUMMARY_RIBBON_ENABLED=false` (new, default on) leaves it out;
  `REVIEW_SUMMARY_IMPACT_LINE_ENABLED` (new, default on) adds the highest severity still open.
- **`GITHUB_URL` alone points the bot at another GitHub** (#1489): an unset or blank
  `GITHUB_API_URL` and `GITHUB_GRAPHQL_URL` are now derived from it, as
  `https://api.github.com` for `github.com`, `https://api.<subdomain>.ghe.com` for a `ghe.com`
  subdomain, and `<GITHUB_URL>/api/v3` and `<GITHUB_URL>/api/graphql` for any other host. Until now
  each of the three settings defaulted to `github.com` by itself, so one left out kept calling
  `github.com`. A value you set still wins, trailing slashes are dropped, and with nothing set every
  address is unchanged. The installer pages show the `GITHUB_URL` line for a typed address, and
  `scripts/GenEnv.java --github-url` writes it to `.env`. Nothing has been tested on a real GitHub
  Enterprise instance.
- **Static-analysis context** (`REVIEW_STATIC_ANALYSIS_ENABLED`, off by default): the review prompt
  gets the annotations that completed checks attached to the changed files, fenced as untrusted
  data. That covers Code Scanning alerts, which GitHub publishes as annotations of a check run
  named after the tool (such as "CodeQL") that passes unless an alert reaches its failure
  threshold, and linters that annotate. With `REVIEW_CI_CONTEXT_ENABLED` on, a failing check run
  whose annotations the CI-failure section already reads is not repeated. The checks come from
  the CI gate's own read and one annotations page per annotated check (at most five, other apps
  before GitHub Actions jobs), so there is no new GitHub App permission.
  `REVIEW_STATIC_ANALYSIS_MAX_CHARS` (default 3000) caps the section. (#34)
- **Agent next steps in the PR summary** (#1442): with `REVIEW_AGENT_NEXT_STEPS_ENABLED` on (the
  default), the summary comment gains a fixed-format subsection under its heading with the
  reviewed head, open-finding count, names of pending or failing required checks and maintainer
  command hints, so
  agents need not piece the next work together from several sections. A hidden
  `thrillhousebot:head` line fingerprints the head between edits, and a fixed command cheat sheet
  lets agents use the summary without the repository's AGENTS.md. No extra model call.
- **Hide the bot's outdated output** (#1441): with `REVIEW_HIDE_OUTDATED_ENABLED` on (the
  default), after each posted review the bot minimizes, as outdated, its older reviews, older
  summary comments, earlier status notices and command acknowledgements, and the root comment of
  an addressed thread GitHub would not resolve. The newest summary and review, a standing request
  for changes, the review body that alone describes a still-open finding, open threads, answers
  someone asked for and other people's comments stay visible. Nothing is deleted.
- **The summary names the findings a round closed** (#1449): a folded **Closed this round** list
  with each title struck through, its file and line, whether it was resolved or superseded, the
  reviewed commit and, when it is one of the bot's fixed sentences, the reason. On by default;
  `REVIEW_SUMMARY_CLOSED_LIST_ENABLED=false` leaves it out. No extra model call.
- **The open-findings line names the reviewed commit** (#1548): the hidden
  `<!-- thrillhousebot:findings v=1 ... -->` line in the summary comment now carries
  `head=<sha>`, so an agent or script can tell whether the list covers the latest push. The
  entries and `v=1` are unchanged; a consumer that expects `[` right after `v=1` has to allow
  the new header attribute. A reader passes over attributes and members it does not know
  (docs/VERSIONING.md).

### Changed

- **A changed-files row without a summary reads "Not summarized"**: it read "Not summarized — no
  model summary for this file", which named a part of the bot its reader does not see.
- **The follow-up delta names the new findings it counts**: with
  `REVIEW_FOLLOW_UP_SUMMARY_ENABLED` on, "New findings this round: N" stood alone while resolved,
  superseded and promoted findings were named under their counts, so a round that posted several
  threads did not say which one was new. Each new finding is now named under the count, by
  `path:line` and title, up to ten.
- **More summary and comment features are on by default** (#1623): four settings that were off in
  0.9.3 now default to `true`, so an upgraded installation shows them without a configuration
  change: `REVIEW_FOLLOW_UP_SUMMARY_ENABLED` (the follow-up counts in the review body),
  `REVIEW_LARGE_PR_NUDGE_ENABLED` (the large-PR note), `REVIEW_AGENT_PROMPT_ENABLED` (the agent
  prompt on inline findings) and `REVIEW_BATCHED_INLINE_REVIEW_ENABLED` (one pending review per
  round). Set any of them to `false` for the 0.9.3 output. The settings new in this release,
  `REVIEW_SUMMARY_IMPACT_LINE_ENABLED`, `REVIEW_AGENT_NEXT_STEPS_ENABLED`,
  `REVIEW_HIDE_OUTDATED_ENABLED` and `REVIEW_SHOW_EVIDENCE`, are on by default too.
- **The check run title says the verdict** (#1541): `Changes requested: 2 blocking findings`,
  `3 findings, none blocking`, `Approved ✅`, or what held the approval, in place of a title that
  repeated the check's name. The name stays `ThrillhouseBot Review`, so branch protection is not
  affected.
- **The PR summary folds its long sections** (#1445): **Changes Overview**, **Changed Files** and
  **Previous Findings Status** now open on a click, with their counts in the line you click, and so
  does **Risk Assessment** when there is no critical or high finding. A line above the folded file
  table names its first files. Nothing is removed from the comment.
  `REVIEW_SUMMARY_COLLAPSE_ENABLED=false` (new, default on) keeps every section open as before.
- **The bot does not start with a GitHub address that is not `https`** (#1489): the App JWT,
  installation tokens, the OAuth client secret and user tokens are sent to these addresses. This
  covers `GITHUB_URL`, `GITHUB_API_URL`, `GITHUB_GRAPHQL_URL`, `GITHUB_OAUTH_URL` and the same
  addresses set directly on the GitHub App extension or on the `github-api` and `github-graphql`
  REST client keys. It also refuses an address that carries a user name or password, and its log
  does not repeat the value. **What you will notice:** of these, v0.9.3 reads only
  `GITHUB_OAUTH_URL`, so check it if you set it.
- **A partial review says why the call failed and lists every file** (#1472): the notice names
  what ended a failed batch (a timeout, the model's context window, a response cut before any
  finding was complete, the provider's HTTP status or rate limit, or an unreadable answer). When
  it has to roll file names up as "+N more", a collapsed list under it names every file not fully
  reviewed, up to 200. The wording comes from the kind of failure, never from the provider's
  error body.
- **A test is reviewed in the same call as the source it covers** (#1472): when a review is split
  into several batches, a test file joins the batch of the source file it names where that fits, so
  a failed call no longer drops one without the other. Which files are reviewed and the number of
  calls do not change.
- **The installer pages take a GitHub address and an organization** (#1492): both fields are
  optional. An organization name registers the App under that organization instead of your
  personal account. A typed address has to be a plain `https` origin; left empty, it is
  `https://github.com`, or on the page the bot serves, the address the bot is configured with.
  Each page shows where the manifest will be sent and keeps the button disabled while either
  value is invalid. Support in the bot for other addresses is untested on a real instance
  (#1487).
- **Open findings in the review webhook** (#1443): with `NOTIFICATIONS_WEBHOOK_INCLUDE_OPEN_FINDINGS`
  (new, default off), a `review.completed` payload in the `json` format carries
  `review.open_findings`, the entries of the summary comment's findings manifest: file paths and
  lines, no titles. Off, nothing new leaves the process.
- **The App asks for `Contents: Read & write`** (#1471): GitHub refuses to resolve a review
  thread without it, so an app registered from the manifest or installer never could. The bot
  writes no file, commit or branch.
- **A pull request that changes released history fails a check** (#1479): the `released-history`
  check fails a pull request that changes `CHANGELOG.md` from the first released version's heading
  down, or a released version's archived docs. A correction goes into the next release as an
  Errata entry. CONTRIBUTING.md, "Released history is read-only", has the rules.
- **A GitHub Enterprise setup guide**: `docs/GITHUB_ENTERPRISE.md` and a docs-site page say which
  GitHub Enterprise products work and what to set up on GitHub for an organization (#1488).
- **The bot finds its own earlier output by hidden marker, not by its English wording** (#1260):
  review bodies and the summary comment now carry HTML comments that say which part is a status
  line, which names earlier findings and which lists description gaps. A later round reads those,
  so a heading or lead-in can be worded differently without losing what the earlier round said.
  Comments posted before this change are still read, and nothing you see on GitHub changes.
- **A review says whether anything in it blocks the merge** (#1542): a change request opens with
  how many findings block, which ones (this round's and the earlier ones still open) with their
  threads, and how to clear them, in place of the fixed "requested changes, see inline comments"
  line. Listings under it that hold nothing blocking are folded. A comment review that has findings
  opens by saying that nothing in it blocks, and says when an earlier change request of the bot's
  still stands. Which findings block is unchanged.

### Fixed

- **The bot does not start with a `GITHUB_BOT_LOGINS` entry that is not a GitHub login** (#1699):
  the bot writes its mention, taken from the first login, inside code spans of the comments it
  posts, such as the reply that confirms a maintainer's `resolved` comment. A login holding a
  backtick, a pipe or another markdown character broke those comments. An entry may now hold only
  ASCII letters, digits, hyphens and underscores, optionally followed by `[bot]`, and the message
  at startup shows any other entry and its position among the non-empty entries. Every value
  GitHub accepts as a login still passes.
- **The review failure notice gives the mention the bot answers to**: when a review failed, the
  notice asked for `@Thrillhousebot review` to retry. The bot matches a mention against its
  configured logins, so an App with its own slug did not answer that comment. The notice now gives
  the installation's own mention, `@thrillhousebot review` on the default logins. The command list
  in the README gave the same `@Thrillhousebot review` example and now gives
  `@thrillhousebot review`. `/help`, which said `@Thrillhousebot review` in 0.9.3, already gives
  the installation's mention in this release through #1594 (#1698).
- **No dashboard session link points at localhost** (#1666): with `DASHBOARD_URL` unset, the check
  run's details link and the session link in Slack, Discord and webhook notifications pointed at
  the built-in default `http://localhost:8080`, which no reader of the pull request can open. While
  `DASHBOARD_URL` is unset or names a loopback or unspecified host (`localhost` or a `.localhost`
  name, with or without a trailing dot, or a loopback or unspecified IPv4 or IPv6 address in any
  written form, such as `127.1`, `::ffff:127.0.0.1` or `0.0.0.0`), the check run has no details
  link, the summary footer has no `[View session]` link, Slack and Discord messages leave out the
  session line and the `json` webhook payload leaves out `session_url`. A configured address keeps
  every link.
- **A finding cut at an unheld acceptance criterion keeps the space before "but"** (#1653): when
  the clause citing a criterion the linked issue does not hold was taken out and the sentence went
  on with "but", "while", "whereas" or "so", the words before the cut ran into the conjunction
  ("never readbut the cache grows"). One space is now kept.
- **Code spans in "What this PR does" and in the ribbon's excerpt post as code spans** (#1628):
  the purpose paragraph and the excerpt were escaped so that every backtick became `&#96;`, and a
  code span the summary call wrote showed as literal backticks. Both now keep a one-line code span,
  still escape a `<` that could open a tag or a comment, still guard mentions, and write a span
  holding a `|` as a code element. The excerpt is never cut inside a span, and a sentence end
  inside a span no longer ends the excerpt.
- **"What this PR does" no longer opens mid-sentence after its first sentence is cut**: when the
  check on counts and sizes, the check on file paths or the summary check took out the
  paragraph's first sentence, the paragraph opened with the sentence written to follow it, such
  as "The change set also includes …". The paragraph now opens with a sentence naming the main
  areas the change touches, worked out from the changed files. A glob over one file name such as
  `c/src/dock.*` now counts as naming the files it covers, so a sentence naming one is no longer
  cut as if it named a file that does not exist, and each sentence a check cuts from the
  paragraph is logged (#1626).
- **The opt-in summary check no longer runs two sentences together when it cuts one between
  them**: with `REVIEW_SUMMARY_VERIFICATION_ENABLED` on, a sentence it cut from "What this PR
  does" was rejoined by the widest break around it, but only a `\n` counted as a line break. A
  carriage return or a Unicode line separator was read as a blank, so the sentences on either side
  were joined into one line the model never wrote. Every kind of line break now counts (#1626).
- **A walkthrough row the summary check removes shows the previous round's row when that one
  holds**: with `REVIEW_SUMMARY_VERIFICATION_ENABLED` on, a row the check removed on the head the
  previous round reviewed lost that round's row for the same file too, whatever it said, and the
  file read "Not summarized". The previous round's rows are now judged in the same call, with no
  extra call: a removed row shows the earlier one when the check read it and did not contradict
  it, and an earlier row the check contradicts is no longer carried for any file. A file with no
  row left still reads "Not summarized". (#1627)
- **The review's instructions name what it reads in words a reader of the review knows**: a
  finding or a summary could repeat the instructions' own terms, such as "the review material",
  "withheld from AI review", "the computed findings" or "the changed-file list", none of which a
  pull request's author has seen. The instructions now speak of the reviewed code, the list of
  changed files and files not included in the review, so a phrase copied from them reads
  correctly. Comments already posted keep their wording.
- **Text quoted in one of the bot's comments is not read as the bot's own hidden line**: the bot
  finds its summary comment, the fingerprint of the description it last read and the description
  gaps it listed by hidden lines and headings in its earlier comments. A line of quoted code
  holding the same text was read as one. A comment of the bot's that quoted the summary's marker
  or heading could be taken for the summary and rewritten, and lines quoted in the summary's
  diagram could be carried into the next round as description gaps. The summary is now the comment
  that opens with its marker (before 0.7.0, with its heading), its hidden lines are read from its
  top, and a marker or heading inside a block of code is not read. **What you will notice:**
  nothing on an ordinary pull request.
- **A GitHub connection that stalls no longer holds a review or a dashboard request.** Several
  outbound calls had no time limit of their own, or one that stopped at the response headers, so a
  connection that accepted a request and then went silent kept the review, its worker and its
  repository slot until the connection closed. Now:
  - The installation reads (repository settings, the instructions file, the project stack, linked
    issues, dashboard membership) and the token request behind them end within
    `HTTP_REQUEST_TIMEOUT` each; the linked-issues GraphQL query gets one `HTTP_REQUEST_TIMEOUT`
    for its token and the query together. A read that runs out of time is logged and treated like
    any other failed read, never cached as "no file".
  - `HTTP_REQUEST_TIMEOUT` now covers the response body too for dashboard sign-in and sign-out, and
    `NOTIFICATIONS_WEBHOOK_TIMEOUT` for a notification receiver. A receiver that sends a 2xx status
    and then never finishes its answer counts as a timeout and is sent the notification again, with
    the same delivery id.
  - The GitHub REST clients close a connection that has carried nothing in either direction for
    the global REST read timeout (`quarkus.rest-client.read-timeout`, 30 seconds by default), so a
    body that stalls fails the call as a silent GitHub already did. A read timeout set for one
    REST client alone and longer than the global one is cut at the global one.
  - The body of a coverage artifact or job log download has two minutes once its headers arrive.
  - The bot no longer starts with `HTTP_CONNECT_TIMEOUT`, `HTTP_REQUEST_TIMEOUT` or
    `quarkus.rest-client.read-timeout` at zero or below, and its log names the setting.

  Not changed by this: when GitHub applies a write and its answer is lost, a finding comment or
  the summary can still be posted a second time, and a check run whose creation answer is lost
  stays in progress. `docs/OPERATIONS.md` lists every limit under "Outbound time limits".
- **A finding on a line that is only redaction-marker text is no longer read as gone**: a diff
  line such as `key = [redacted private key material]` (test fixtures and documents hold them),
  with no secret of its own, is stored unchanged as the finding's anchor, and the anchor's marker
  was then read as standing for a secret, which the line does not hold. The finding read as gone on
  the next round. A line equal to the anchor line is now found first. A line that holds marker text
  and a real secret beside it is still not located.
- **A secret that holds an emoji or another character outside the Basic Multilingual Plane is
  located on its line** (#1563): the redaction marker stated its length in UTF-16 units and could
  cut the shown prefix through such a character, while the match counted characters, so the
  finding read as gone on the next round. The marker now counts characters and shows whole ones.
  The title of a scan finding on such a secret states the new count; a finding posted under the
  earlier count is still known as the same finding, unless the earlier form cut such a character
  in two: that one may be closed and raised again under the new title. A model finding stored
  before this with such a character after the shown prefix is still not located.
- **An unmet linked-issue criterion stays listed when a commit is reviewed again** (#1200): the
  line of a criterion the review judged unmet read "the review of the diff found it unmet" and
  was carried as text. A later review of the same commit took those words, a hedge such as
  "may" in the evidence, or a mention of the review for a reason to drop the line, so the list
  and its count changed between reviews of an unchanged commit. On a pull request linked to one
  issue, each round is now stored with what the review judged of the issue's criteria and the
  commit it judged them on, and every review of that commit rebuilds the line from the stored
  verdict, as long as the linked-issue section lists the criterion. A verdict that restates a
  criterion without one of its numbers is stored the same way when it says unmet. After a push the
  line is shown only when the review of the new commit judges the criterion, as before. A finding
  that cites the issue for the criterion takes the line's place while it is open, and the
  summary's own gap on the same criterion gives way to it. The line reads
  `Linked issue #N: <criterion> — unmet: <evidence>`. With two or more issues linked no
  criterion line is added, as before. On a pull request reviewed before the upgrade no round
  has stored verdicts: a line already posted is dropped on the next round as before unless a
  finding restates it, and a review that judges its criterion writes the stored line.
- **The evidence of a linked-issue criterion is shown as written and cut where it can be read**
  (#1200): code quoted in the evidence or in a walkthrough clause showed between literal
  backticks, not as code, and evidence longer than 200 characters was cut at the 199th, inside a
  word or a code span. Code spans are kept, a backtick with no partner no longer joins one in the
  criterion, and the cut falls between two words, or inside a word too long to drop, with any
  code span it meets closed. A mention or an HTML tag in the line is still made harmless.
- **A verdict is tied to its criterion however the criterion was copied** (#1200): a verdict
  that repeated a criterion with its task mark or a label such as "AC1:", without its full stop,
  with straight quotes or without its emphasis was matched by shared words alone, so two
  criteria differing only by a number ("… 500 rows … HTTP 413", "… 5000 rows … HTTP 400") tied
  and neither got its line, and a verdict on "can" could answer a criterion on "cannot". Texts
  are now compared without those marks, and a restated criterion counts only when it agrees with
  the criterion in negation and, to count as met, holds the criterion's numbers.
- **A line of a linked issue's body cannot start another issue's text or a criteria list in the
  bot's section** (#58): a body line reading `### Issue #N`, or
  `Acceptance criteria (from the issue):` with blanks of any kind around it, could be read as
  the start of another issue's text or of a criteria list. Such a line is now set in by a
  blank, and the section is read with the same limits it is built with: 20 criteria of 300
  characters at most.
- **A check that a newer check replaced is judged by that newer check** (#1575, #1578): when a
  workflow ran twice on one commit (with `cancel-in-progress`, or when a workflow started again on
  the same commit), the review reported the first run's cancelled or failed checks as failures and
  held approval, although the second run passed them. Such a check is now judged by the newest
  check of that name that ran after it, in another run of the same workflow and event for the
  same head repository and branch. A failed check is replaced only by a check that started after
  it: it is left out when that check succeeded or failed, counts as pending while that check
  runs, and still counts when that check was skipped or cancelled, or when there is none. A
  cancelled check is left out once a check of that name ran after it, or once the runs started
  after its own have no check of that name and the last of them ended in success or failure. A
  job that "Re-run failed jobs" did not run again clears nothing. While a later run is still going
  without a check of that name, the older check counts as pending, even when that run started at
  the same moment as the newest check of the name. A check counts as before when nothing replaced
  it, or when GitHub lists its run without a head repository, head branch or start time, or with
  an event the GitHub client cannot name, such as `pull_request_target`. The bot lists the
  commit's workflow runs, with the `Actions: Read` permission it already has, only when a GitHub
  Actions check completed without passing. Only the newest 100 runs are read, and a check replaced
  further back counts as before.
- **A failing CI test is tied to the finding that explains it, whatever order the findings are
  in** (#1194): the summary's sentence on a failing check named the first finding in the list
  that mentioned the failing test, so a new finding that only mentioned it ("the CI-failing
  off-by-one reported separately") took the sentence from the finding that explains the failure.
  A finding that names the test to say the failure is another finding's no longer counts, for the
  sentence or for the confidence floor. Each failing test is now tied to the one finding that
  names it, and a test that more than one finding names is tied to none, so a check with two
  failing tests can name two findings. A failing test whose function name holds a word such as
  "pass" (`test_pass_through_quota`) can now be tied by that name; a Go subtest or a pytest
  parameter that holds one still leaves the finding untied. A finding that says one failing test
  passes and another fails ("A passes as written; B fails") is no longer tied to the test it
  says passes: the clause that names a test decides for it.
- **A round with findings still names the checks that have not passed**: the review body and the
  check run summary of a round that raised a finding, or moved an earlier item to a thread, said
  nothing about a failed or pending check, while those of a round without findings listed it.
  The review body now lists each such check under its verdict, and the check run summary adds
  the count after the findings, for example "26 open findings: 1 new (…), 25 still open from
  earlier rounds. 1 required CI check(s) failed." Both also say when the CI status could not be
  read. The body names at most 20 checks and counts the rest.
- **A failed check is said to have failed**: the review body listed a failed check as "Check
  **test** is failed", and the check run summary counted failed checks as "still pending or
  failing". The body now reads "Check `test` failed" or "Check `test` is pending" (the name is
  posted as a name, see below), and the check run summary gives each count, for example "1
  required CI check(s) failed and 2 are still pending".
- **A listed finding with no thread comes with the comment that clears it** (#548): the summary's
  "Things to double-check" list and a review's list of findings it could not post on the diff
  named findings that have no thread to reply on, and did not say how to clear one. Both now
  come with the `resolved` and `declined` comments for such a finding, under the login the
  deployment answers to. The sentence of a review with nothing new no longer spells the comment
  out under the default login; the list of open findings under it gives it. The reply to a
  `resolved` comment that names another finding's `path:line` told the reader to write
  `@thrillhousebot resolved` whatever login the deployment answers to; it names that login now.
- **Every open review thread is listed and counted, and nothing leaves the open set without a
  status** (#1319): a finding still open on its own thread could be missing from the summary's
  counts and lists, the review body's still-open list and the check run, with nothing resolved.
  Findings of different rounds that read alike were held as one entry, so the one listed could be
  another thread or a "Things to double-check" item, the total could fall a round or two after a
  finding was raised, and a reply on one thread settled the others, a more severe finding
  included. Each open finding is now its own entry: listed, counted and closed on its own. Two
  findings that only read alike are listed as two.
- **A thread posted for a "Things to double-check" item replaces it at any severity** (#1319):
  when a round raised an open item again as an inline finding rated lower than the item, both
  stayed listed, the item marked "Same issue as" the thread, and the defect was counted twice,
  once as new. The thread now carries the item: listed once, as open since an earlier review. The
  thread has to reach the pull request: a copy past the comment cap does not carry the item, and
  if GitHub refuses the thread the item is listed again from the next round.
- **A new finding is no longer dropped for sharing a file's wording with another finding**
  (#1319): the checks that keep a finding from being raised twice (open on its thread, answered
  by a maintainer, cleared from the conversation, or rejected by the verifier) compared
  descriptions alone, and two different defects in one file can share as much wording as two
  versions of one. A different defect rated no higher than the earlier one was dropped and posted
  nowhere, at any distance and at any severity; after a maintainer's reply, even a critical one.
  A HIGH or CRITICAL finding is now dropped only when it is the same finding: the same title
  within three lines in the same file, or a finding that reads like the earlier one within nine
  lines and also quotes the same line of code. A quoted line alone is not enough (two findings on
  one line always quote the same code), and titles that differ by one word are two findings,
  except for such a pair a line or two apart that quotes the same line. A MEDIUM or LOW one is
  still dropped on a similar title within three lines or shared wording within nine (nine is a
  judgement, not a measured value), and beyond that only by the stricter test. The cost is more
  threads: a blocking defect the model raises again in new words gets one thread per wording (six
  wordings, six threads), where six wordings of a MEDIUM one end as two or three. A duplicate
  thread can be seen and answered; a dropped blocking finding cannot. A declined MEDIUM finding
  that comes back as HIGH under another title is likewise posted again. The prompt's list of open
  threads not to raise again now names separately two open findings that share a title in one
  file.
- **A status only the bot may write no longer closes a finding when the model writes it**: the
  status of a previous finding is free text in the model's answer. When the model answered
  `superseded` (the bot's own status for a finding whose code left the diff) for an open blocker
  whose file had not changed, that round still held it, but the stored round carried the status
  and every later round read it as a close: the next review could approve with the blocker gone.
  The model's `resolved`, `justified` and `unresolved` are now the only values read as given;
  anything else is `unresolved`. A round already stored with a `superseded` the model wrote no
  longer closes its finding: the finding is open again on the next review unless its code really
  left the diff.
- **A close written with a capital letter is checked like any other**: on a pull request reviewed
  in several calls, a call may close an earlier finding only when it saw the finding's whole file.
  That check read the status case-sensitively while every later step reads it in any letter case,
  so a `Resolved` from a call that never saw the file was kept and the finding was closed. The
  status is now ranked in any letter case, there and where the calls' answers are merged.
- **A finding raised again at a lower grade no longer loses the grade that blocks** (#1319): when
  a round raised an open finding again with the same file, line and title at a lower severity or
  confidence, later rounds saw only the lower copy, and the verdict could fall from changes
  requested to a comment with nothing resolved. The grade that blocks is kept until the finding
  is resolved, declined or its code changes. A "Things to double-check" item raised again at a
  lower rating whose thread never reached the pull request is likewise listed as the item again.
- **An open thread that resembles a numbered finding stays in the prompt's do-not-raise list**
  (#1319): it was left out, so the model could raise it again.
- **The review's count of lower-confidence items says it is this round's**: the review body read
  "noted 1 lower-confidence item(s) under Things to double-check in the PR summary" while that
  section listed 3, the other two open since earlier rounds. The sentence now reads "noted 1
  lower-confidence item(s) in this round, listed under Things to double-check in the PR summary".
- **An ignore glob that matches no changed file is checked against the whole repository** (#1580):
  a `review.ignored-files` glob in `.github/thrillhousebot.yml` that matches none of the pull
  request's changed files is now checked against the repository tree at the head commit. Only a
  glob that matches no file in the repository (or does not compile) is named in the summary's
  `AI review scope` note (`"matched no file in this repository"`). When every glob matches a
  changed file, or every one left over does not compile, the tree is not read. When the tree
  cannot be read or GitHub returns it truncated, the note names only the globs that do not compile.
- **A cancelled check that a newer run replaced no longer counts as failing** (#1575): when a
  workflow with `cancel-in-progress` ran twice on one commit, the review reported the first run's
  cancelled checks as failures and held approval, although the second run passed them. A cancelled
  check is now left out when the newer run of the same workflow and event reports that check or
  has ended in success or failure, and counts as pending while that run goes on. One that nothing
  replaced counts as before. The bot lists the commit's workflow runs, with the `Actions: Read`
  permission it already has, only when a check was cancelled. Only the newest 100 of them are
  read, and a check replaced further back counts as before.
- **Findings carried from a superseded review reach the next review, whichever commit it is of**
  (#1576): the findings a review had verified when a push superseded it were handed to the review
  of the commit that superseded it, and to no other. When that review never ran (the rate window,
  a pause or a trigger filter skipped it, its head moved again while its context loaded, or it
  failed before it took them), the next one dropped them as meant for another commit; when it
  took them and then failed or was stopped by a label gate, they were lost with it. They are now
  kept until a review of the pull request is posted, and the next review uses the ones whose code
  its diff still holds, whichever commit it is of: one whose code a review call reads goes
  through that review's checks, and one no call reads is posted as the earlier review left it
  only while its file is unchanged, and at low confidence otherwise (which cannot hold approval,
  except under strict mode, like any low-confidence high-severity finding). One the pull request
  already answered is not posted again, and neither is one the verifier rejected on the same
  commit. When a claim rejected on
  that commit only shares its title or its description, it is listed at low confidence instead.
  They are kept by repository id, not name, and dropped when the pull request is closed.
- **A commit a manual `/review` just reviewed is not reviewed again by the automatic review that
  waited behind it**: a push event that arrived while a `/review` of the same commit was running
  was queued and ran a second full review of that commit when the first finished. It is now
  dropped when the manual review is posted and counted as skipped (`reason=ALREADY_REVIEWED`),
  and inside an open rate window that commit counts as the one already reviewed. A review of
  another commit, and a manual review that failed or was not posted, change nothing.
- **A finding cleared from the PR conversation is not raised again on an unchanged file**
  (#1430): a later round could report the same defect in other words and count it as new,
  because only a finding answered on its own review thread was dropped. A finding closed with
  `@thrillhousebot resolved` on the conversation is now dropped too while its file, and the other
  changed files it names, are unchanged since the round that raised it. A change to one of them
  still raises it, and the older comment does not close the finding raised after that change.
- **A review no longer drifts into another language** (#1467): no prompt said which language to
  write in, so a model could answer an English pull request with a summary in another one. Every
  prompt now asks for English prose, with code, identifiers, paths and quotations left as they are.
  That includes replies and the `/describe`, `/changelog`, `/add-docs`, `/improve` and
  `/generate-tests` commands.
- **A review that outlives its installation token switches to the new one** (#1431): the first
  call GitHub rejects still gets a replacement and is repeated, and every later call made with the
  old token now sends that replacement. Before, each of them drew its own `401 Bad credentials`
  first, so a long review made two requests for every one it needed and logged a warning for each.
- **A review names the earlier findings it says are still open** (#1436): a review with no new
  findings used to state only how many remain unresolved. Its body now lists each of them by
  `path:line` and title, most severe first, with a link to its review thread or a mark saying it
  has none (a "Things to double-check" item, or no thread found). A review that also raises
  findings lists them under its delta section (`REVIEW_FOLLOW_UP_SUMMARY_ENABLED`), which states
  the still-open count. A list too long for GitHub's comment limit ends with the number of rows
  left out.
- **A clear or decline comment says what it matched** (#1463): the reply lists the open findings
  the comment names by `path:line` and title, and gives the title on record for a `path:line` named
  with another one, where it used to promise to close whatever was named even when nothing was. A
  title containing a backtick, `<` or `|` now also matches as the summary's source escapes it.
- **GitHub Enterprise Server can be used.** The bot called `https://api.github.com` and linked to
  `https://github.com` whatever the deployment: the REST and GraphQL clients, the GitHub App
  extension, dashboard sign-in and sign-out, pull request links in notifications and learnings, and
  the App install page were all fixed to github.com. `GITHUB_URL`, `GITHUB_API_URL` and
  `GITHUB_GRAPHQL_URL` now set the web, REST and GraphQL endpoints (for example
  `https://ghes.example.com`, `https://ghes.example.com/api/v3` and
  `https://ghes.example.com/api/graphql`), and `GITHUB_OAUTH_URL` follows `GITHUB_URL` unless set.
  The defaults are unchanged.
- **A refused thread resolve says why** (#1471): GitHub's reason is logged instead of being
  discarded, and a missing permission is named in the reply to a `resolved` directive and to
  `/resolve`, which no longer answers that there is nothing to resolve.
- **Dashboard links and issue URLs follow `GITHUB_URL`** (#1491): the two pull request links in the
  dashboard's session history pointed at `github.com` whatever was configured, and a linked issue
  written as a full URL was only recognised there. The session payloads now carry
  `pullRequestUrl`, and only issue URLs on the configured web address are read.
- **A one-line private key no longer stops the application at start** (#1314): the extension, which
  reads `GITHUB_PRIVATE_KEY` too, rejected the form `.env.example` asks for (one line with literal
  `\n` escapes) and a key without its PEM header and footer. Every key the start-up check accepts
  is now handed to the extension in a form it can read, and a padded `GITHUB_APP_ID` is stripped
  for it as the bot's own signer did.
- **The summary comment follows a verdict held on CI** (#1462): when CI turns green and the held
  approval is posted, the summary no longer says it cannot be approved or lists the checks as
  pending. While the hold stays, its table shows the checks' current state. The Agent next steps
  section, when on, follows it too. A summary posted before this change is not rewritten.
- **A push inside the automatic review window is reviewed when the window closes**: a push that
  arrived inside `AUTO_REVIEW_MIN_INTERVAL` was skipped and never reviewed, so an approval of the
  previous commit could stay on code the bot had not read. The bot now keeps the latest pushed head
  and reviews it when the window closes. A reopen or a repeated ready-for-review of the commit
  just reviewed is still skipped. The waiting review is held in memory: a restart loses it, and a
  push is still skipped when 10,000 pull requests, or 1,000 of one repository, already have a
  review waiting. A waiting review is dropped when the pull request is converted to a draft and
  drafts are skipped.
- **A failed read of a pull request's reviews is logged as a warning**: it was a debug line that
  read as a normal first review. Reaching the limit of 1,000 reviews read per pull request is logged
  too.
- **A review does not approve when an earlier review of the pull request cannot be read**: when
  the stored result of an earlier review was unreadable, or could not be stored, a follow-up
  review had nothing to check what it raised against and approved if it found nothing new. The
  first review that would otherwise approve now ends as `COMMENT`, and the summary, the review
  body and the check run say that an earlier review could not be read. One such round covers every
  unreadable review stored before it, whether or not other reviews can be read. A first review,
  and a pull request whose earlier reviews can all be read, are unchanged. **What you will
  notice:** a pull request that already has an unreadable stored review gets one such `COMMENT`
  round after the upgrade.
- **A re-raised finding that quotes unchanged code is a repeat, not a gap (#1397)**: a finding
  raised again after its fix was kept as "a gap the fix left" even when its quote sat only on lines
  the pull request did not change. It is now dropped as a repeat of the answered finding.
- **An added line that starts with `++` is read as added (#1396)**: a line such as `++i;` was
  mistaken for the diff's file header when the bot collected changed names and configuration keys,
  so what it declared was missed. The file header a patch may carry was also scanned for environment
  reads, so a path that spells one (such as `process.env.ts`) could spend a fetch for
  configuration-key context; it is now skipped.
- **A suggestion's new code loses a copied line number (#1364)**: when the quoted old code kept its
  diff markers and a new line dropped them, the copied line number stayed in the suggestion.
- **An environment read named in a docstring is not a read (#1473)**: a read named inside a
  multi-line docstring or block comment counted as one when the bot chose which changed files to
  fetch for configuration-key context.
- **The findings manifest says when it could not look for a thread**: an entry for a finding
  carried from an earlier review read `"thread":true` or `false` from the finding's grade, whether
  or not the pull request had the bot's thread for it. `thread` is now `true` only when the thread
  is on the pull request. When the bot could not read the pull request's inline comments, or read
  the first 1,000 without finding the thread, the entry reads `"thread":false` and ends with a new
  optional member, `"threadRead":false`. The member is absent from every other entry, `thread`
  stays a boolean and `v` stays `1`; `review.open_findings` in the webhook carries the same entries.
  A reader passes over attributes and members it does not know (docs/VERSIONING.md).
- **The findings manifest's `thread` value follows the threads that were opened (#1465)**: when
  GitHub refused a thread, or a refusal let a finding past the comment cap take the freed slot, the
  summary's manifest still carried the value announced before the review posted. The bot now
  corrects the manifest line after the review posts.
- **`/resolve` says when it could not read or resolve the threads (#1471)**: it answered that there
  were no open finding threads when GitHub failed to return the pull request's review threads, and
  reported nothing when every resolve attempt failed. It now says the threads could not be read, or
  how many it tried and GitHub left open.
- **`scripts/GenEnv.java` refuses arguments it cannot read**: an unknown option, a stray argument or
  an option given without a value was dropped without a word, so `--host` given last wrote the
  `<your-host>` placeholder. The script now stops with a message and writes no `.env`. `--host=...`
  is accepted too.
- **A repository config whose key is a self-referencing collection no longer fails the review**: a
  `.github/thrillhousebot.yml` with a mapping key that is itself a mapping or list holding an alias
  to its own container (`? {k: &a {self: *a}}`) ran out of stack while the file was loaded, and
  the review of that pull request failed. A file with a key that is not plain text is now ignored
  with a warning, like any other file that cannot be read, and the review runs on the global
  settings. Affects every release up to 0.9.3.
- **Label writes are repeated with a fresh token (#1551)**: adding or creating a label sent the
  token the review read at its start and was not repeated after a 401, so a review that outlived its
  token skipped its labels with only a warning. Label writes, check-run creation, reactions and the
  read of an installation's repository are now repeated once with the replacement token, as the
  other calls are. Label writes also take their turn with the bot's other writes, one second apart.
- **A finding raised again on unchanged lines no longer opens a second thread (#1553)**: when a
  round resolved a finding and raised one like it, the new one was kept as a gap the fix left
  without a check that the quoted lines had changed since the earlier finding. One that quotes only
  lines unchanged since then is now dropped as already answered; when that cannot be established the
  finding is kept. A round that raised nothing also keeps its place among the rounds, so a finding
  is compared with its own round.
- **The review body's list of findings without a thread renders like the summary** (#1438): code
  quoted in a description, indented by two spaces or more, shows as a code block inside its bullet,
  each bullet carries the finding's confidence note, and a bare carriage return can no longer end a
  bullet. The list of lower-confidence items sends the reader to **Things to double-check** only
  when this round's summary comment was written with them, and otherwise says the review itself
  lists them.
- **Findings from a superseded review are now posted** (#1411): the review that replaces it posts
  the ones whose code its diff still holds, as its own findings. Before, they were never posted but
  were counted as "open since an earlier review", and some stayed open without appearing anywhere on
  the pull request. The summary's review-scope note now counts each of them once, by what the
  review ended with: put through its own checks and posted, posted as the earlier review left it
  because the file is unchanged, listed at low confidence because it could not be confirmed,
  posted with a grade a later step of the review set, left out, or dropped because the diff no
  longer holds its code.
- **A pending review the bot could not delete is logged as a warning**: deleting a pending review
  that an earlier round left behind, and a failure to delete it, were logged at debug only, so the
  default log did not say why later rounds posted their inline comments one by one. The delete is
  now logged at info and a failure at warn, both with the pull request and the review id, and a
  failure no longer skips another pending review that waits to be deleted.
- **A pending review the bot left behind is deleted on a pull request with more than 1,000
  reviews**: a round that died between opening its pending review and submitting it leaves that
  review behind, which the bot deletes before it opens the next one. The bot found it only among the
  1,000 reviews it read, so one outside them stayed, and every later round posted its inline
  comments one by one. At that limit the bot now asks GitHub for its own pending review too, in
  the call that reads its approvals.

### Security

- **A file name is written into review prompts on one line**: a changed file's name was written as
  it is into the text the reviewing and verifying models read: the diff's section headers, the
  list of files left out of a call, the summary overview and the note that tells the verifier which
  file a finding's code was read from. A name holding a line break therefore continued on a line of
  its own in that text. These places now write the name with each line break replaced by a space.
- **The listener serves HTTPS, and plain HTTP only when asked** (#1581): webhook deliveries, the
  dashboard and its session cookie arrived on a plain HTTP listener that no setting could turn
  off. The bot now serves HTTPS on `HTTPS_PORT` (8443) with `TLS_CERT_FILE` and `TLS_KEY_FILE`
  (new), re-read every `TLS_RELOAD_PERIOD` (new, unset) when they change, and serves plain HTTP
  on `PORT` only with `ALLOW_PLAIN_HTTP=true` (new, default off). It does not start with
  neither. **What you will notice:** an installation behind a proxy needs
  `ALLOW_PLAIN_HTTP=true`; `./mvnw quarkus:dev` still serves plain HTTP without it.
- **Patterns over pull request, CI and model text read each line once**: four of the patterns the
  review applies took time that grew much faster than the text. They were the match of a quoted line
  that holds redacted key material, the match of a quoted passage with shortened words against the
  description, the single-quoted passages of a linked issue's criteria, and every word-boundary
  pattern on a long run of combining marks. Text written for the purpose, in a diff, a description,
  an issue or a model's answer, could keep a review worker busy for minutes. Each of the first three
  is now read in one pass, and a run of combining marks is cut to 30 in text the bot did not write
  before it reads the text: added lines, the pull request's title and description, CI output, issue
  text, comments, replies and review bodies, and the prose of a model's answer, also one stored by
  an earlier round. A finding's file path and suggested code are kept as written. Two more reads
  of model text are fixed with them: a run of three or more tildes in a title or a purpose line is
  now escaped, where it could open a block of code that hid the summary's later sections from the
  next round, and a long chain of learning ids is read in one pass, where it could end the review
  round with an error. Reading a long sentence of the summary could keep a review worker busy for
  minutes; its clauses are now read once each. Ordinary text matches as before.
- **The bot's approval is found on a pull request with more than 1,000 reviews**: reviews were read
  oldest first, up to 1,000, and every reply on a review thread counts as one. Past that point a
  later approval by the bot was not seen, so it was not dismissed when a round ended without
  approving, and anyone who can comment could take a pull request there. The newest 1,000 are now
  read, and at that limit the bot also asks GitHub for its own approvals.
- **A declined secret finding no longer covers a different secret**: a decline is matched on later
  rounds by the hidden marker at the end of the finding, and the comparison also accepted the
  unkeyed value that v0.7.0 wrote. Anyone can compute that value, so a pull request's author could
  look for another line that gives the same one and have the earlier decline cover it. A marker now
  names its scheme (`scan-content=v2:…`), a stored marker is compared only under the scheme it was
  written with, and the unkeyed one is no longer accepted. **What you will notice:** a decline
  recorded on v0.7.0 lapses once: the finding is raised again and can be declined again. Declines
  recorded on v0.7.1 to v0.9.3 keep matching.
- **A CI check's name and a file's path are posted as names, not as markdown**: a workflow job's
  name and a changed file's path are chosen by the pull request's author. The list of failing or
  pending checks under a held approval printed each check's name as GitHub returned it, the
  summary's CI table escaped only a `|` and a backslash in it, and the "Scope" line of a finding's
  agent prompt escaped only `<`, a backtick and `|` in the path. A name could therefore
  `@`-mention users and teams, be read as a link, an image, a web address or a reference to an
  issue or a commit, and in the review body open an HTML comment that hid the rest of the review.
  In all three places the name is now a code span (`build`, where it was **build**), in which
  GitHub reads no markdown; a name holding a `|` is a `<code>` element with its punctuation
  written as character references, which reads the same in a table cell. A posted name holds no
  control or format character and no mark that turns the direction of text, except a zero-width
  joiner or non-joiner between two visible characters, which some scripts need in a path; a name
  with nothing a reader can see reads `(unnamed)`. The same applies to the path in the bullet of
  a finding that got no thread, and to the sentence the summary writes on each failing check under
  "What this PR does": the check and the failing tests the job log names are code spans (`test`,
  where it was "test"), and a finding without a title is named by its path and line as a code
  span. That sentence is written after the model's paragraph and is no longer escaped with it as
  prose.
- **Text a model wrote can no longer notify people, post raw HTML or offer its own suggestion**:
  a finding's title and description, a status note, a file summary, a description gap, a reply and
  the `/describe` and `/changelog` drafts were posted as the model wrote them, so text steered by a
  pull request could `@`-mention users and teams, hide content in HTML, forge one of the bot's
  hidden markers, or add a second `suggestion` block a reader could commit with one click. An `@`
  that could start a mention is now followed by a zero-width space (`@&#8203;name`), which reads
  the same and notifies nobody; an `@` directly after a letter or digit, as in an email address,
  is unchanged, and so is one after a `/` in the path of an `http(s)://` address (bare, as a
  markdown link's destination, or in `<…>`), where GitHub reads no mention. In descriptions, notes
  and replies a `<` that could open a tag or comment is escaped, a fenced block marked
  `suggestion` becomes a plain code block, and an unclosed fence is closed. Code spans and fenced
  code show the code they were written with; a fenced block nested in a list or quote is moved to
  the top level, and a code span holding a `|` is posted as a `<code>` element, which GitHub shows
  as the same code in a paragraph and in a table cell (in a cell it reads a backtick span holding
  a pipe as text). The bullet of a finding that got no thread is followed by a blank line, so
  nothing in its description (a line of `---` or `===`, a table's delimiter row) turns the bullet
  into a heading or a table header. A title copied from the rendered summary into an
  `@thrillhousebot resolved` or `declined` comment still names its finding.
- **The skip counter on `/metrics` no longer names repositories**: `thrillhouse.review.skips`
  carried a `repository` label (`owner/repo`), and the Prometheus endpoint is unauthenticated, so
  anyone who could reach it could list private repository names. The counter keeps `reason` only,
  over OTLP as well. **What you will notice:** dashboards or alerts that group or filter this
  metric by `repository` need updating; the repository and pull request of each skip are still in
  the `Automatic review skipped` log line.
- **Dashboard WebSocket access is re-checked with the keepalive off**: `WEBSOCKET_KEEPALIVE_MS=0`
  also stopped the periodic check of what each open connection may still read, so a login whose
  access was removed kept receiving events until it disconnected. The check now runs every 25
  seconds on a timer of its own, whatever the keepalive is set to.
- **Installation tokens are limited to the repository being worked on**: every token was minted
  for all repositories of the installation. Reviews, commands, replies, reactions and the other
  work on one repository now use a token that reaches that repository only, with the same
  permissions; a refreshed token keeps the same limit. The dashboard backfill, which lists an
  installation's repositories, and the calls made through the GitHub App extension's own client
  (repository settings, instructions, permission checks, linked issues, dashboard access) still
  use installation-wide tokens.
- **Lines exempted from the security scan are listed in the summary**: a
  `thrillhousebot:allow-secret` or `thrillhousebot:allow-iac` comment silenced a match with no
  trace, and anyone who can push to the pull request can write one. The summary's review-scope
  note now counts the exempted lines and names them by `path:line` and marker, never by content
  (the first 30 are named, the rest are a count), so a reviewer can check that each one is
  deliberate.
- **The hosted installer no longer sends the manifest code to smee.io**: with a Smee channel as
  the host, GitHub redirected the browser to the channel URL with the one-time `?code=` that
  converts into the new App's private key and secrets. The redirect now goes to
  `http://localhost:8080`, as the OAuth callback already did; the webhook stays on the channel.
- **A file read refuses a path that leaves the repository**: a path from model output or a
  repository file with a `..` segment or a leading `/` could address another endpoint of the
  GitHub API with the bot's token. Such a path is now treated as a missing file without a request.
- **A "Basis" block on each finding** (#1435, on by default): `REVIEW_SHOW_EVIDENCE` prints
  under the description what the review established for it: the path-scoped rules covering the
  file, the failing check the finding cites, the second pass's verdict, and the review learning
  that demoted it. Each line is a name, path, id or fixed phrase, and is left out when empty.
- **GitHub App authentication goes through the Quarkiverse GitHub App extension** (#1314): the
  extension signs the App JWT, and its application client mints installation tokens and lists the
  App's installations, so the bot's own JWT signing and the `nimbus-jose-jwt` dependency are gone.
  Minting a token now takes three GitHub requests instead of one (the App, the installation, then
  the token), and the installation listing adds one for the App. These calls follow
  `HTTP_CONNECT_TIMEOUT` and `HTTP_REQUEST_TIMEOUT` (10s each by default) rather than the REST
  client's settings. They go to `GITHUB_API_URL`. hub4j's response logger is capped at `INFO`: below
  that it writes out an answer it cannot parse, which for a token request holds the token.
- **Workflow run, artifact and installation repository listings go through hub4j** (#1314): the
  patch coverage lookup and the startup scope backfill make them with the same installation token
  as before, to `GITHUB_API_URL`. The coverage lookup adds one request, to read the repository.
  These calls follow `HTTP_CONNECT_TIMEOUT` and `HTTP_REQUEST_TIMEOUT` (10s each by default)
  rather than the REST client's settings.
- **Artifact and job log downloads and the dashboard's repository listing go through hub4j**
  (#1314), with the same tokens and to `GITHUB_API_URL`. A job log's address now costs three
  requests instead of one, as the repository and the job are read first. These calls follow
  `HTTP_CONNECT_TIMEOUT` and `HTTP_REQUEST_TIMEOUT` rather than the REST client's settings.
- **Pull request and label reads go through hub4j** (#1314): details, files, comparisons, file
  contents, trees and labels are read with the same installation token as before, from
  `GITHUB_API_URL`. hub4j reads the repository first, once per token; listing a pull request's
  files also reads the pull request; and its labels now come with one read of its issue instead of
  a paged listing. These calls follow `HTTP_CONNECT_TIMEOUT` and `HTTP_REQUEST_TIMEOUT` rather
  than the REST client's settings.
- **An approval is withdrawn when commits are pushed, and when a later review does not approve**:
  after the bot approved a pull request and more commits were pushed, the approval of the old head
  kept satisfying a required-review rule for code the bot had not approved: until the new head was
  reviewed, for good when it was not (a draft, a filtered or paused pull request, a failed run),
  and even after a review that ended as `COMMENT` (findings, an earlier finding still open, a CI
  hold, a partly reviewed diff), because GitHub goes on counting an approval after its author
  posts a comment review. The bot now dismisses its approvals of earlier commits as soon as the
  push arrives (or the pull request is reopened on another commit), with no model call and whether
  or not the new head will be reviewed; the message says commits were pushed after the approval
  and names the new head. A review that does not approve also dismisses every approval the bot
  still has before it posts, naming the head it reviewed. Only the bot's own reviews are
  dismissed. A pull request that stays clean shows a dismissal and a new approval for each push;
  a force-push back to the approved commit dismisses nothing. Each push costs one request to list
  the pull request's reviews, and one to read its head when the bot has an approval standing (the
  approval is kept only for the head GitHub reports, whatever commit the event names). A dismissal
  that a failed read or call kept from finishing is tried three times, then again after 1, 5, 15
  and 30 minutes, then given up with a warning; a refusal for want of permission is final and
  logged once. No approval is dismissed because a read failed, and one on a closed pull request is
  left alone. The dismissal uses the `Pull requests: Read & write` permission the App already
  has. On a protected branch GitHub may refuse it unless the App is allowed to dismiss reviews
  there (the rule's "Restrict who can dismiss pull request reviews" list); the bot then logs a
  warning, reviews as usual and the old approval stays. Keep "Dismiss stale pull request approvals
  when new commits are pushed" on wherever the bot's approval counts, for a push the bot never
  hears about or cannot act on. Affects every release up to 0.9.3.
- **Only someone with write access can get a finding closed or declined.** A reply on a finding's
  thread was shown to the model whoever wrote it, and a finding the model then reported as
  declined (`justified`) no longer held the approval, so a reply from the pull request's author
  could close a finding and let the bot approve. Separately, the `resolved` and `declined`
  directives and maintainer replies were accepted on the comment's `author_association` alone, so
  an organization member or invited collaborator with read or triage access could close or decline
  a finding. Each follow-up review now asks GitHub for the collaborator permission of the people
  who replied or wrote a directive, once per person, and only write, maintain or admin counts. A
  finding reported as declined stays open unless such a reply is on its thread or such a person's
  `declined` directive names it, and the review body says "Decline not accepted, finding kept
  open" with how to keep the decline. Other replies reach the model marked "no write access,
  context only". When the permission cannot be read, nobody is confirmed for that review and
  findings stay open until the next one. The bot's reply to a directive uses the same check. No new
  GitHub App permission is needed.
- **Text from a pull request can no longer make a review spend minutes in pattern matching.**
  Several patterns read to the end of their input from every place a match could start, so the
  time grew with the square of the input's length: a description made of line breaks (about 8
  seconds at GitHub's 65,536-character limit, on the checked "Bug fix" box test), one added line
  made of `val`, `fun` or `const a=(` (minutes at a few hundred thousand characters), and, with
  `REVIEW_DIMENSION_ROUTING_ENABLED` or CI-failure context on, an added line that is one long
  name. Each of these patterns now reads a bounded stretch or reads each word once. An added line
  longer than 1,000 characters is no longer scanned for parser-like code, so a minified or
  generated line no longer brings the heuristic-code guidance into the prompt. A "Bug fix"
  checkbox is read on its own line only: a list marker on one line and `[x]` on the next no longer
  counts.
- **A long run of blanks in a model answer no longer stalls the clean-up of its text.** The
  patterns that tidy finding descriptions, description gaps, file summaries and quoted code spans
  started at every blank of a run and read the rest each time: a description with a run of 16,000
  spaces took about 15 seconds, four times that for twice the length. Each now reads a run once,
  from its first blank, and removes what it removed before.
- **A glob in `.github/thrillhousebot.yml` can no longer stall a review.** `ignored-files` and
  `path-instructions` globs were matched by the JDK's backtracking matcher, where each `*` multiplies
  the work: `*a*a*a*a*b` against a 250-character file name took over a minute and one more wildcard
  took hours. They are now matched without backtracking, in time proportional to the glob's length
  times the path's. The syntax and what a glob matches are unchanged. A glob longer than 500
  characters is dropped with a warning, as an unparseable glob is.
- **Malformed input no longer ends a review with an error.** A hunk header whose start line has
  ten or more digits (`@@ -1 +99999999999 @@`) threw a `NumberFormatException`; it now opens no
  hunk, like any header that cannot be read. A finding description naming a path of several
  thousand directories overflowed the stack while its `file:line` mention was moved; such a path
  is now read without recursion. A model answer whose status map has a key of ten or more digits
  threw too, and now reads as naming no finding.
- **The native image moves to the 2026-11-25 UBI9 micro base**, which ships `pcre2` 10.40-7.el9_8
  (RHSA-2026:81532) with the fixes for CVE-2026-89161, CVE-2026-86145 and CVE-2026-103111, so their
  `.trivyignore` entries are removed. CVE-2026-84782 (`libssl3`, DTLS only) stays ignored for the
  `-distroless` image: Debian has a fixed package, but the distroless base has not picked it up.
- **The release pipeline checks what it publishes**: a release now needs a signed tag on
  `main`, made with an SSH signing key GitHub lists for a maintainer, and images that carry
  provenance from `ci.yml` on `main` for the tagged commit. Before, any `vX.Y.Z` tag on any commit
  started a release, and whatever image held the commit's tag in the registry was scanned, promoted
  and signed by tag name. The images are now resolved to digests once and scanned, tagged, signed
  and unpacked by digest; a published version tag is never moved to other images; the publishing
  jobs run in the `release` environment; `crane` is checked against a pinned SHA-256. Releases
  through v0.9.3 cannot be run again with `workflow_dispatch`, because their images predate the CI
  provenance. The README's verification commands now name the release workflow and the tag; the
  old cosign pattern was unanchored and matched any workflow in the repository.
- **A test image built from a pull request can no longer plant a build cache or reach the
  registry token**: with `pr_number` set, the Docker test image workflow ran the pull request's
  build in the job that held `packages: write`, and saved its Maven, npm and Docker layer caches
  where `main` CI and the release workflow restored them. The build now runs in read-only jobs
  and hands over an artifact, a pull request build saves no cache, and no job restores a Maven
  cache through the prefix every job shared. The Maven wrapper checks the SHA-256 of the
  distribution it downloads, and CI's native builds use a builder image pinned by digest.
- **The docs deploy builds only the ref it runs on**: `docs.yml` took a `ref` input and deployed
  any branch or commit to the live site from a run started on an allowed ref. The input is gone,
  so the `github-pages` environment's branch and tag rules decide what can be published.
- **Every path has a code owner**: `CODEOWNERS` had entries for the workflows and two script
  directories only, so the required code-owner review did not cover the build files, the composite
  actions or Dependabot's configuration. A default entry now covers everything. Dependabot also
  watches the composite action directory, whose `upload-sarif` pin had fallen a major version
  behind the workflows.
- **Automatic reviews are bounded without any setting**: a pull request author needs no write
  access to start a review, and until now every limit on automatic reviews shipped switched off,
  so the number of pull requests and pushes alone decided how many reviews and model calls ran.
  The defaults are now `AUTO_REVIEW_MIN_INTERVAL=1m`, `REVIEW_MAX_TOKENS_PER_REVIEW=1000000` and
  `AI_MAX_CONCURRENT_CALLS=16`, and two new settings limit one repository to four automatic
  reviews at once (`AUTO_REVIEW_MAX_CONCURRENT_PER_REPO`) with up to fifty waiting, one per pull
  request (`AUTO_REVIEW_MAX_QUEUED_PER_REPO`). Reviews past the first limit wait and are still
  reviewed; one past the second is skipped as `REPOSITORY_QUEUE_FULL`. Converting a pull request
  to draft and back no longer starts a new review of the same commit each time: ready-for-review
  lifts the interval once per head commit. Setting any of these to `0` turns it off, as before.
  **What you will notice:** a push, reopen or repeated ready-for-review within a minute of an
  automatic review of the same pull request is skipped (`RATE_LIMITED`) and not reviewed later,
  so push again or comment `/review`; a deployment that raised `REVIEW_MAX_INPUT_TOKENS` or
  `REVIEW_MAX_AI_CALLS` should raise `REVIEW_MAX_TOKENS_PER_REVIEW` too (the bot warns at startup
  when the planned input is above it); and a provider that allows fewer than sixteen concurrent
  requests still needs `AI_MAX_CONCURRENT_CALLS` set to its limit.
- **The bot writes nothing for a command before checking who sent it**: `/review` on a paused pull
  request posted the paused notice for any commenter, every command got the 👀 reaction whoever
  sent it, and `/help` was answered every time anyone asked. The write-access check now comes
  first, so a commenter it refuses gets no reaction, no notice and no reply, and `/help` from a
  commenter without write access is answered once per pull request per hour.
- **File names in the bot's notes are shown as code**: the summary's pure-rename note, the
  partial-review notice and the lead-in of a finding filed on a whole file printed a pull request's
  file names as they were, so a crafted file name could mention a user or insert HTML in the bot's
  comments.
- **The agent prompt block no longer follows the finding marker**: with
  `REVIEW_AGENT_PROMPT_ENABLED`, the block came after the comment's hidden finding marker and
  printed the file name, so a crafted file name could stand in for the marker and detach the thread
  from its finding. The block is now placed before the marker.
- **Nine patterns over model-written text read each run once**: the URL pattern in finding text, the
  quoted-passage patterns and the file-name, trailing-stop and omission patterns of the
  description-gap screen took quadratic time on a long run of one kind of character, so 64,000 such
  characters could hold a review worker for several seconds per pattern. The matches are unchanged.
- **The secret-scan marker is keyed from the GitHub App private key**: the hidden marker a
  secret-scan finding carries was keyed from the webhook secret, so a pull request author could use
  posted markers to test guesses of a short webhook secret. Declines recorded under earlier markers
  keep matching. A `GITHUB_WEBHOOK_SECRET` shorter than 16 characters now logs a warning at start.
  If yours is short, replace it: markers already posted stay public.

### Dependencies

- Bumped `build-helper-maven-plugin` 3.8.0 to 3.9.0 (#1648), Spotless 3.11.0 to 3.12.0 and the
  Maven wrapper 3.10.1 to 3.10.2 (#1512). The OpenTelemetry upgrade (#1643) and
  `quarkus-langchain4j` 2.0 (#1644) are held back.
- Bumped the dashboard's `react-chartjs-2` 5.3.1 to 6.0.0 (#1642), `chart.js` 4.6.1 to 4.6.2,
  `@testing-library/user-event` 14.6.12 to 14.6.13, `@testing-library/jest-dom` 7.0.1 to 8.0.0,
  `vitest` 5.1.0 to 5.1.2, `@types/node` 26.6.6 to 26.6.11 and `@types/react` 19.3.0 to 19.3.3
  (#1505, #1507, #1641).
- Bumped the documentation site's `astro` 7.4.12 to 7.4.14, `@astrojs/markdown-remark` 7.3.9 to
  7.3.10, `@astrojs/starlight` 0.43.1 to 0.43.2, `astro-mermaid` 2.2.0 to 2.2.1, `mermaid` 12.3.0
  to 12.4.1, `sharp` 0.35.5 to 0.35.6, `starlight-links-validator` 0.27.0 to 0.27.1 and
  `dompurify` 3.4.17 to 3.5.1 (#1506, #1649, #1650). None of these is in the bot image.
- Bumped the CI actions: `github/codeql-action` 4.39.3 to 4.39.5, `actions/dependency-review-action`
  5.0.0 to 5.0.1, `ossf/scorecard-action` 2.5.0 to 2.6.0 and `sigstore/cosign-installer` 4.1.3 to
  4.1.4 (#1509, #1511, #1646).

## [0.9.3] - 2026-11-26

Follow-up rounds re-check older findings whenever a fix could stand and stop closing the same
finding twice, a webhook redelivered after a restart is no longer reviewed again, and `/review`
on a closed or merged pull request is answered with a notice. The first start runs migrations V4,
which adds the `webhook_delivery` table, and V5, which adds the `failedmodelcalls` column to
`reviewsession`. `OTEL_RESOURCE_ATTRIBUTES` is new, and the two new review options,
`REVIEW_AGENT_PROMPT_ENABLED` and `REVIEW_BATCHED_INLINE_REVIEW_ENABLED`, are off by default.
There are no new GitHub App permissions.

### Added

- **A collapsed agent prompt on inline findings** (#1432): with `REVIEW_AGENT_PROMPT_ENABLED`
  (default off), each inline finding comment ends with a collapsed "Agent prompt" block giving the
  file, line, problem and suggested fix, built from the finding already posted. It makes no model
  call, and file-level comments do not get it.
- **Inline findings in one pending review** (#1434): with `REVIEW_BATCHED_INLINE_REVIEW_ENABLED`
  (default off), a round opens one pending pull request review, attaches each inline comment to
  it and submits it once, instead of posting each comment on its own. A round with nothing to
  post inline opens none. A pending review the bot left behind is deleted before a new one is
  opened. When GitHub refuses the submit, or it fails without an answer and the review is still
  pending, the round deletes the pending review and posts a review that lists its findings by
  file and line. Threads are attached with the GraphQL `addPullRequestReviewThread` mutation, and
  a reply in a finding's thread waits for the pending review to close, for at most two minutes.
- **The summary comment carries a machine-readable list of the open findings** (#1433): a hidden
  `<!-- thrillhousebot:findings v=1 [...] -->` line after the summary's markers lists each open
  finding's key, file, line, risk, confidence, whether the review opens an inline thread for it
  (it posts inline, on a file the pull request changes, within the comment cap), whether it has a
  suggestion, and whether it was carried from an earlier review. It holds no model-written text,
  lists at most 100 entries or 16,000 characters (`omitted=N` counts the rest), and is `[]` when
  nothing is open.

### Changed

- Repository permission checks for manual reviews, feedback capture, learnings and dashboard
  access now read collaborator permission and organization membership through the extension's
  installation-scoped GitHub client (`GitHubClientProvider`) instead of
  `GitHubInstallationClient` and `GitHubAuthClient`. `RepositoryPermissions.canAct` takes a
  `GHPermissionType`. (#1428)

### Fixed

- **`/review` no longer reviews a closed or merged pull request (#1458).** The comment path never
  looked at the pull request's state, so a `/review` after the merge ran a full review and asked
  for fixes nobody could push. The bot now answers with a fixed notice and calls no model; reopen
  the pull request to review it again.
- **Config key definitions are found in ordinarily-named files** (#642): the "Config key
  definitions from the repository" section only read `application*` resources and source files
  whose name ended in `config`, `settings`, `properties` or `env`, so a key read in `main.go`,
  `main.py`, `main.rs`, `Main.java`, `Program.cs` or `app-config.service.ts` produced no section.
  The resolver now also reads C#, PHP, Swift, Scala, `.kts`, `.mjs` and `.cjs` sources, matches the
  config word in any dotted, hyphenated or underscored part of the name, and after the named files
  reads changed source files whose diff reads the environment (`os.Getenv`, `getenv(`,
  `process.env`, `Environment.GetEnvironmentVariable`, `env::var`, …), then entry-point files
  (`main`, `Program`, `app`, `index`, `server`, `startup`). The fetch budget is unchanged, and the
  new tiers only use what the named files leave.
- **A GitHub rate limit no longer holds a review open until it resets**: reads made through the
  GitHub App client (linked issues, repository instructions and settings, stack manifests, and
  from this release permission and membership checks) used the client library's default, which
  sleeps until the limit resets, up to an hour. They now fail at once, and each caller goes on
  without what it could not read, as it does for any other failed read.
- **A source file whose name ends in "test" or "spec" is no longer taken for a test**: the config
  key lookup skipped any file whose name contained `test.` or `spec.`, so `latest.go`,
  `contest.py` or `attest.go` was never read for key definitions. A name now counts as a test only
  when `test`, `tests`, `spec` or `specs` is a word of its own before the extension
  (`foo_test.go`, `config.spec.ts`, `AppConfigTest.java`, `FooSpecs.swift`), or when it is
  `conftest.py`.
- **A carried-gap label after a possessive or "the" no longer reads "the a previously listed
  gap"** (#1398): the summary rewrote an echoed label such as "G1" to "a previously listed gap"
  wherever it stood, so "the earlier summary's G1" became "the earlier summary's a previously
  listed gap". After a possessive (`'s`, `’s`, a plural `s'`, "its", "their") or "the", "this" or
  "that" the rewrite now leaves out the article, and "the G1 gap" reads "the previously listed
  gap". A "that" that opens a clause ("says that G1 is open") keeps it.
- **Findings from rounds before the previous one are re-checked when they could be fixed**
  (#1316): an older round's open finding was put back to the model only when its file was known
  to have changed since the round that raised it. When that could not be told (more round heads
  than the review compares, or a comparison at GitHub's file cap) it was never asked about again
  and stayed open after its fix. It is now asked about every round. A finding whose own file is
  unchanged is also asked about, and its `resolved` stands, when another file its title or
  description names changed since: a finding that a document and the code disagree can be fixed
  in the document while the code line it quotes stays the same.
- The review session row records the review's outcome instead of per-call values (#1417):
  - `durationMs` is the review's elapsed time from start to its final status. It was the sum of
    the model calls' durations, which counted parallel and retried calls each time and left out
    the time spent outside model calls.
  - A model call that fails no longer sets the session to `failed`. The review's final outcome
    sets the status, so a call that is retried and succeeds leaves the review `completed`.
  - A completed session has no error message. Failed calls are counted in a new
    `failedmodelcalls` column (migration V5, default 0), shown as "Failed model calls" on the
    dashboard's session page.
- **A webhook redelivered after a restart is no longer reviewed twice** (#1374): the delivery ids
  used to drop GitHub redeliveries were kept only in memory, so after a restart, a redeploy or a
  scale from zero, a retried or manually redelivered `pull_request` delivery ran a second full
  review on the same commit. The ids are now also stored in a new table, `webhook_delivery`
  (migration V4, created on the first start), for `WEBHOOK_DEDUP_TTL`; the first instance to store
  an id handles the delivery, a delivery whose dispatch failed can still be redelivered, and
  expired rows are deleted hourly. A database failure falls back to the in-memory check.
- **The review probes path and name rules that match too much** (#1385): the request for parsing
  and matching code weighted silent misses over false matches, and its examples were all regex,
  whitespace and line-ending probes. A whole-word file-name match and a Go import resolved by
  directory suffix both matched files they should not, and neither was ever probed. The request
  now treats both directions alike, lists path and name matching (`endsWith`, basename, whole-word
  matches over paths) as decision rules with same-name, suffix/prefix and module-path probes, asks
  for one probe per branch of a per-language rule, and counts a guard that one branch has and its
  parallel lacks as evidence.
- **A finding closed in one follow-up round is no longer closed and counted again in later
  rounds** (#1409): a round stored the model's status for each previous finding, not the status
  the round ended with, so a finding a maintainer's clear resolved or whose code left the diff
  was still open to the next round, which closed it again under "Previous findings resolved" or
  "superseded" and named it again. A round now stores its final statuses, and a stored
  `superseded` closes the finding for later rounds. Findings carried from a run that stood down
  no longer drop the earlier rounds' closes recorded with the round they join, which had made a
  finding close a third time.
- A pull request head that moved while the review loaded its context no longer posts the "review
  could not be completed" comment. The run ends as superseded, like a head that moves later in the
  review: the skip is counted under `HEAD_MOVED`, the check run is concluded as skipped, and no
  failed review is counted or notified. The review of the new head runs as before. A head that
  cannot be read is still a failure. (#1412)
- **Exported telemetry carries `service.instance.id`** (#1373): instances exporting to one
  backend had identical resource attributes, so their metrics landed in one series and cumulative
  counters such as `thrillhouse.reviews.total` overwrote each other. The id is `HOSTNAME`, or a
  random id generated at startup when it is unset, and `OTEL_RESOURCE_ATTRIBUTES` (new) can set it
  or add other resource attributes.
- **The DCO check accepts a Dependabot commit merged into a release branch unsquashed**: when a
  Dependabot pull request was merged with a merge commit, its own commit reached the release pull
  request as it was, and the check failed it there because a person, not the bot, opened the
  release pull request. The commit now passes when it is GitHub-verified as the bot's, sits in the
  head of exactly one merged pull request in this repository that the same bot opened, and is not
  that pull request's squash. Squash merges keep the existing checks.

### Dependencies

- Bumped the Maven minor and patch group, holding back OpenTelemetry (#1418), the actions group
  (#1416), the frontend npm dependencies (#1414) and the website docs dependencies (#1413)

## [0.9.2] - 2026-11-16

Follow-up rounds now count each finding once and decide whether it is fixed from the file's
content instead of the model's judgement, and findings are placed on the code they quote. The
first start runs migration V3, which adds the `finding_state` table; it starts empty and fills as
each open pull request is reviewed again. `FINDINGS_RETENTION` (default `30d`) is new, and
`THRILLHOUSEBOT_REVIEW_MAX_AI_RETRIES` now defaults to 3. There are no new GitHub App permissions.

### Changed

- The review call's diff now shows each added and context line's line number in the new file
  (`842 +code`), so the model reads a finding's `line` instead of counting it from the hunk
  header. Only the prompt carries the numbers; the stages that check quotes and place threads
  still read the plain patch, and a number the model copies into `suggestion_old` or
  `suggestion_new` is removed before either is used. The numbers add about 10% to the diff's
  tokens on the test corpus, and the token budget counts them. (#1320)
- **`THRILLHOUSEBOT_REVIEW_MAX_AI_RETRIES` defaults to 3, down from 5** (#1329): with the 2 s
  exponential backoff, five attempts spent about 30 s of waiting before a call that kept failing
  gave up. Throttles, timeouts and provider errors keep their handling within the smaller budget.
  Set the variable to keep the old value.
- Linked-issue context now reads issues through the extension's installation-scoped GitHub client
  and GraphQL client (`GitHubClientProvider`) instead of the hand-rolled
  `GitHubCommentClient`/`GitHubGraphQLClient` REST clients. `GitHubIssuesProvider` no longer takes
  an installation token string; the installation id comes from the review request. (#1314)
- Repository instructions (`.github/thrillhousebot.md` and fallback chain) now read through the
  extension's installation-scoped GitHub client (`GitHubClientProvider`) instead of
  `GitHubPullRequestClient`/`GitHubAuthClient`. `InstructionsResolver` no longer takes an auth
  client or REST client. (#1314)
- Repository settings (`.github/thrillhousebot.yml`) and project stack manifests now read through
  the extension's installation-scoped GitHub client (`GitHubClientProvider`) instead of
  `GitHubPullRequestClient`/`GitHubAuthClient`. `RepoSettingsResolver` and `ProjectStackResolver`
  no longer take an auth client or REST client. (#1314)
- **Each finding's state is stored across review rounds** (#1319): a new table, `finding_state`
  (migration V3, created on the first start), keeps one row per finding of a pull request with its
  status, the code it quotes and its file's blob SHA in the round that raised it. A later round
  reads which files are unchanged from these rows instead of asking GitHub, and a round that
  raised nothing new and changed no stored status reports no change: its review carries no delta
  section, and the summary is only edited in place. Closing or merging a pull request starts a
  retention period, `FINDINGS_RETENTION` (default `30d`), after which a daily sweep deletes its
  rows; reopening it keeps them. Uninstalling the App deletes the installation's rows; suspending
  it does not. The table starts empty and each open pull request's rows are written by its next
  review. See `docs/OPERATIONS.md`.

### Fixed

- **The Description vs. Implementation section drops bullets the code already answers** (#1387):
  a bullet that restated a finding the round resolved stayed listed beside the resolved thread,
  and a bullet saying nothing shows a piece of code stayed even when the pull request added that
  code by name. Both now leave the section, and so are not carried to the next round. A bullet
  stating a mismatch of its own, or naming any code the pull request does not add, stays.
- **A follow-up round reports a fix that leaves the same defect in place** (#1388): a round
  could only mark the earlier finding resolved and was told never to repeat it, so a fix that
  replaced the flagged code but kept the defect through another mechanism was reported as fixed
  and nothing else. Before marking a finding resolved, the review now tries the replacement code
  with inputs the finding did not use. When the defect is still there, it marks the earlier
  finding resolved and posts a new finding on the replacement lines, quoting the new code. The
  check that drops a repeat of an answered finding keeps such a finding.
- **A parsing or matching rule is no longer reported for an input that cannot reach it** (#1386):
  the review could describe a failure on an input the language itself rejects, or one an earlier
  capture group can never produce, such as a dotted name in a Python from-import list. Before
  reporting such an input, the review now checks that it is legal in the language the rule reads
  and traces it through every earlier capture, quoting the character class that admits it. A legal
  input the rule mishandles is still reported.
- **The follow-up delta names threads posted for earlier double-check items** (#1312): a round
  that raised a "Things to double-check" item again inline counted it as still open, correctly,
  but the "changes since the last review" section never said so. It could show no new finding
  while the round posted a thread, and a round with only that change showed no section at all.
  The section now names each such thread under "Earlier double-check items now posted as
  threads", and the new-findings count says how many new findings went only under "Things to
  double-check". The counts are unchanged.
- **Two findings about different keys in one file are no longer counted as one** (#1383): the
  follow-up count merged two findings whose descriptions overlapped, such as two rows of the same
  configuration table, even when their titles named different settings. One of them then dropped
  out of the totals. A pair whose titles name different identifiers or conflicting defect classes
  is now kept as two findings.
- A follow-up round's status for a previous finding, and a verifier verdict, named its finding
  only by its position in the list, so a swapped number could close, reject or downgrade the wrong
  finding unnoticed. Each previous finding and each verifier candidate is now listed with its key
  (the one its thread marker carries), and each status and verdict must repeat that key beside the
  number. One whose key names another listed finding applies to that finding, since the key is
  copied and the number counted; one whose key names no listed finding is dropped and logged: the
  finding of a dropped status stays held as open, and the candidate of a dropped verdict is kept
  as one the verifier did not judge. A "resolved" status on a finding whose file is unchanged
  since the round that raised it is now kept open and the contradiction is logged; on a changed
  file it stands, wherever in the file the fix sits. When the two commits cannot be compared, it
  stands only when the finding's flagged code has left the diff or its suggested fix is in it. A
  repaired answer can no longer move a finding to another file or line or renumber a status: the
  failed answer's values are put back, and an answer whose structure cannot be read is not
  repaired at all, so the full retry runs. (#1322)
- **Follow-up rounds count each previous finding once and decide its status from its file**
  (#1316, #1317, #1318): a finding raised two or more rounds back was never checked again, so a
  fixed one stayed open; the same defect raised again from an older round, or from another file it
  names, was counted twice; and a finding could be superseded while its file was unchanged, with
  the delta comment leaving superseded findings out of its counts. A finding whose file is
  unchanged since the round that raised it now stays open and is never superseded; an older
  round's open finding on a changed file is listed to the model for a status like the previous
  round's; a finding whose flagged code is gone while the change it suggested is in the file is
  resolved; and a new finding is matched against every open finding of every round, by the code it
  quotes and by the sites it names, before it counts as new. The summary, the delta comment and
  the check run take their numbers from the same statuses, and the delta comment counts and names
  superseded findings.
- The summary no longer posts counts or sizes the summary call wrote. That call sees only the
  round's findings, so on #1315 its "What this PR does" paragraph said "One medium finding
  remains" while 17 findings were open. A sentence of the purpose paragraph or the overall
  assessment that states a number of findings ("17 findings", "One medium finding remains") or the
  change's size ("+555 lines", "touches 6 files") is now cut, the rest kept, and the same goes for
  a purpose carried from an earlier round of the same commit. The summary call is no longer asked
  for its totals or told to state sizes; the stored totals are counted from the findings, and the
  dashboard's session total is taken from the severity counts the posted risk table shows, so the
  two agree. Older stored sessions still load and render. (#1323)
- A finding whose line the diff cannot take a comment on was moved to the nearest line that
  could, however far away, so its thread could land in a different hunk on code it never
  described. It now moves only when that line is at most three lines away; otherwise the finding
  is filed on the file. The line it moves to is now stored on the finding before any later step
  reads it, so the summary, the stored round and the thread agree, and a `file:line` mention of
  the finding's own location in its description follows the move. (#1320)
- `/add-docs` placed a single-line doc suggestion on the line the model cited without checking
  that the line holds the quoted declaration, so accepting it could rewrite another line. It is
  now placed on the line that holds the quoted declaration, indentation included, and skipped
  when there is no such line. (#1320)
- **A rejected API key fails the call on its first attempt** (#1329): an HTTP 401 or 403, or
  LangChain4j's `AuthenticationException`, was retried like any transient failure, so a wrong or
  revoked key cost every review all its attempts and the backoff waits, and the failure read as a
  generic retry exhaustion. Every call now stops at its first rejection, with no wait and no move
  to `AI_FALLBACK_MODEL`, and the log line says the provider rejected the API key. On the review
  and batch calls and the review repair, the review fails and the session's failure reason names
  `AI_API_KEY`; a multi-call review fails instead of retrying each batch. On the summary call the
  review keeps its findings under the counts-only summary, and on the verifier call it keeps them
  unscreened, as for any other failure of those calls. `PromptEvalTest` stops the whole suite at
  the first rejected call, including one that fails open, and fails at once when
  `QUARKUS_LANGCHAIN4J_OPENAI_CONCISE_API_KEY` is not set beside
  `QUARKUS_LANGCHAIN4J_OPENAI_API_KEY`, since the summary, verifier, summary check and summary
  repair calls use the concise client's key.
- **A finding is no longer superseded because its quote starts just outside the patch** (#1321,
  #1318): presence was checked against the patch's added and context lines only, so a quote that
  began one line before its hunk read as gone, and the next round superseded the finding even
  though its file had not changed. A quote that is not in the patch is now looked for in the
  whole file at the head commit, read the way cited locations are (at most 16 files per review).
  The patch is parsed once with both sides, and the quote check, the thread placement, the
  security scan, the patch-coverage reader and the prompt's line numbers all read it, so they
  agree on every line number. A quote never matches across two hunks. A finding that quotes lines
  the pull request removes is now posted on those lines, on the diff's base side, without a
  suggestion block, when its line points at them; before, it was posted on a nearby line of the
  new file.

### Dependencies

- Bumped the Quarkus group (#1333), the Maven minor and patch group (#1337), guava-bom and
  spotless-maven-plugin (#1332), the actions group (#1338), the frontend npm dependencies (#1334,
  #1336) and the website docs dependencies (#1335, #1344)

## [0.9.1] - 2026-11-09

The webhook endpoint now runs on the Quarkiverse GitHub App extension. There are no new settings,
no schema changes and no new GitHub App permissions. A monitor or proxy that checks the webhook's
status codes should expect `400` instead of `401` for a missing or mismatched signature; a valid
delivery still gets `200`.

### Changed

- The Quarkiverse GitHub App extension (`io.quarkiverse.githubapp:quarkus-github-app` 2.16.0)
  now serves `POST /api/webhook`: it checks `X-Hub-Signature-256` against `GITHUB_WEBHOOK_SECRET`
  and parses the delivery, then `WebhookEvents` routes it as before (deduplication, pauses,
  trigger filters, commands, CI rechecks). The replies follow the extension: `400` for a missing
  or mismatched signature (previously `401`), `500` for a signed body that is not JSON (previously
  `400`), and `200` with an empty body for an accepted delivery. Startup still fails without a
  webhook secret. (#1291, #1303, #1308)

### Dependencies

- Bumped the actions group (#1307), the frontend npm dependencies (#1305) and the website docs
  dependencies (#1306)

### Errata

- The `[0.9.0]` section's **Changed** entry about the webhook entry and the Quarkiverse GitHub
  App extension describes this release, not v0.9.0. It was added to the changelog after v0.9.0
  was tagged, and v0.9.0 still uses `WebhookController` and `WebhookVerifier`. The change is
  described under **Changed** above.

## [0.9.0] - 2026-11-04

This release adds a live review view, multi-installation dashboard access, optional model routing
and fallback, and file-priority batching. Before upgrading:

- Back up the database. Flyway now migrates it at startup; upgrade from v0.8.x. Older databases
  must first be started on v0.8.x. Restoring the backup is required to roll back a schema change.
- Subscribe an existing GitHub App to the **Repository** event under Permissions & events, and add
  **Organization → Members: read** there too, then accept the new permission on each
  installation. Organization members need it to see the installation-wide skip counters; without
  it those counters stay hidden.
- `thrillhousebot.dashboard.github.account-owner` no longer shows its account every installed
  repository. The owner, like everyone else, now sees what GitHub lets them read; when set, the
  property only limits the dashboard to that account's installations.
- Metrics now follow `OTEL_EXPORTER_ENDPOINT` as traces do. If only a per-signal traces endpoint
  was configured, also set the generic endpoint for metrics. Log export remains opt-in.

See [the operations guide](docs/OPERATIONS.md#upgrades-and-database-changes) for backup, migration
and rollback details. New review features below are off by default unless stated otherwise.

### Added

- A **Live** dashboard page follows a review from start to end: the step it is on (reading the
  pull request, reviewing, checking findings, summarizing, publishing), the tokens and cost spent
  so far across all its model calls, its output and its batch progress. The new `review.phase`
  WebSocket event carries the step, and `review.progress` now carries the running spend.
  `DASHBOARD_REASONING_STREAM_ENABLED` (off by default) also streams the review call's reasoning
  as `review.reasoning`, from providers that send `reasoning_content`. (#66)

- `REVIEW_TRIAGE_ENABLED` (off by default) packs a large pull request's batches by review
  priority: build manifests, then files matching `AI_ROUTING_HIGH_RISK_PATHS`, then the rest, then
  files matching `AI_ROUTING_LOW_RISK_PATHS`, the larger change first within each. When
  `REVIEW_MAX_AI_CALLS` leaves files out, the low-risk ones are left out first instead of the smallest. The
  globs are the ones model routing reads; no model call is made. (#666)

- `REVIEW_LABELS_BLOCKED` (`thrillhousebot.review.labels.blocked`) lists labels the bot never
  suggests, applies or creates, matched ignoring case, such as a team's own `review` label. They
  are left out of the labels shown to the model and dropped from its suggestions. (#1238)

- **Risk-based model routing and fallback** (#43). `AI_ROUTING_LOW_RISK_MODEL` sends the review
  calls of a low-risk pull request (no high-risk path, which wins over an overlapping low-risk glob,
  and either only docs, text or lockfiles or a small change) to a cheaper model, and
  `AI_FALLBACK_MODEL` takes over a review or summary call's remaining retries after a provider error
  or rate limit. Both are off by default and use the same provider; the paths and the size threshold
  are configurable.
- `WEBHOOK_EXCLUDED_AUTHORS` skips automatic reviews of pull requests opened by the listed logins,
  for example `dependabot[bot]`. Dependabot can open a pull request before it adds its labels, so
  `WEBHOOK_EXCLUDED_LABELS=dependencies` could let a review run the model before the label arrived;
  the author is in every `opened` event. A manual `/review` still runs (#1278).
- A weekly workflow prunes old container images: snapshot builds from `main` beyond the 10 newest
  of each variant, `test-*` images older than 30 days, and the untagged images that only those
  used. Releases, `latest`, `snapshot` and their signatures and attestations are kept. A manual
  run prints the plan and deletes only when asked. (#1275)

### Changed

- The Docker test image workflow builds the native variant for arm64 as well as amd64, each on a
  runner of its own architecture, and publishes one multi-arch tag. The JVM variant stays amd64.
  (#1252)
- The bot follows installation and repository events. Uninstalling or suspending the App, or
  removing a repository from an installation, invalidates cached dashboard permissions and
  requests a live-connection refresh; unsuspending or adding it back restores access. A renamed or
  transferred repository's stored rows show its new name. The App now subscribes to the
  **Repository** event; an existing App must tick it under Permissions & events. Purging an
  installation's rows by installation id is documented in `docs/OPERATIONS.md`. (#1222)

- Flyway now owns the database schema. Migrations in `src/main/resources/db/migration` run at
  startup, and Hibernate only validates the entities against them instead of updating the schema
  itself. A database created before this release has the tables but no history; on its first
  start it is recorded as version 1, the v0.8.0 schema, and only later migrations run. Upgrade
  from v0.8.x. The dev and test databases are in-memory H2 in PostgreSQL mode, built from the
  same migrations. (#22)
- New reviews, pauses, finding feedback and learnings record the GitHub App installation and
  numeric repository ids instead of using only the `owner/repo` name. Reads match both ids, so
  already-scoped history stays with its repository after a rename. On the first start after the
  upgrade, existing name-only rows are matched to the App's current repositories. Unmatched rows,
  and rows stored before the matched repository was created, stay hidden, except a pause, which
  is still honored. Repository configuration caches are keyed by installation too. (#1220)
- With `AI_REASONING_ENABLED=true`, the one repeat of a call that spent its whole response cap
  reasoning now goes out at `reasoning_effort=low` instead of `none`, and a lane already at `low`
  or `none` is not repeated. `glm-5.3-flash` ignores `none`, so that repeat spent the cap a
  second time and was billed in full. The new `AI_REASONING_REPEAT_EFFORT`
  (`thrillhousebot.ai.reasoning.repeat-effort`) sets the repeat's effort with reasoning on or off; set it to `none` to keep
  the previous behavior on a provider that honors it. (#1173)
- With `AI_REASONING_ENABLED=false`, the warning logged for a call that spent its whole response
  cap reasoning now says to set `AI_REASONING_ENABLED=true` for a model that reasons by default,
  and the docs recommend it. On `glm-5.3-flash` that took the concise calls from 9 of 12 cut at
  the cap to none, and their output from 94,533 to 6,982 tokens. (#1174)
- The on-request commands (`/describe`, `/changelog`, `/improve`, `/add-docs`,
  `/generate-tests`) and the replies to maintainer comments now repeat a call that spent its whole
  response cap reasoning, once at a lower effort, as review calls do. Each command or reply counts
  its own calls against `REVIEW_MAX_TOKENS_PER_REVIEW`, and the repeat is skipped once it reaches
  it. Before, the user got no answer. (#1175)
- The dashboard's `next` dependency is raised to 16.4.3 (#1230, #1286). The dashboard is a static
  export, so the Next.js server advisories these releases fix do not apply to it.

### Security

- Guava is raised to 33.7.2-jre (GHSA-xxph-c9ww-hj94, unbounded allocation when deserializing
  `CompactHashMap` and related collections). The Quarkus platform does not ship the fix yet.
  (#1288)

- `GITHUB_ALLOWED_ACCOUNTS` (`thrillhousebot.github.allowed-accounts`) limits the bot to the
  installations on the listed accounts. Events from any other installation are ignored before
  any work and logged, and the dashboard does not list those installations. Dashboard sign-in for
  anyone but the App's owner needs a public App, which anyone can install, so set it when the App
  is public. Unset serves every installation, as before. (#1235)

- Dashboard access is decided by GitHub with the user's own sign-in: the App's installations
  they can access and the repositories they can read there, across every installation. An
  outside contributor or a non-member sees nothing, an organization member whose base
  permission is none does not see a private repository, and a token GitHub rejects ends the
  session. The installation-wide skip counters go to the account itself or to organization
  members, per installation. `thrillhousebot.dashboard.github.account-owner` no longer grants its
  account every installed repository; when set, it limits the dashboard to that account's
  installations, and the "not configured" error is gone. Live connections
  use the same repository permissions, refreshed in the background. Acting through the bot (`/review`, decline
  learnings, finding feedback) needs write, maintain or admin. (#1221)

- The dashboard WebSocket no longer takes its session from the endpoint configuration that every
  handshake shares. After any user had connected, a socket opened without a session cookie was
  authenticated as that user and received their live review events, and two handshakes at the
  same time could swap identities. The page now fetches a single-use ticket from
  `POST /api/auth/socket-ticket` and opens the socket with it in the query string; the ticket
  expires after 30 seconds and works once. When the server cannot check access with GitHub (503)
  or the request gets no answer, the page keeps retrying with backoff; a denied or expired session
  stops it. The session cookie is no longer accepted as a query parameter. (#1223)
- A session link posted on GitHub (`/session/<id>`) now redirects to the session's page only for
  a dashboard login that may read it; anyone else is sent to the sessions list, so the link no
  longer reveals the session's numeric id. (#1220)

### Fixed

- Four true summary statements are no longer cut. A description gap that quotes the description
  with a bracketed ending, such as "follow[s]" for "following", is no longer taken for a misquote.
  An omission bullet saying the description "provides no coverage of" files the description names
  is dropped like one that says it "does not mention" them. The summary verification, which reads
  the diff in batches, now also gets the pull request's file and line totals and the files withheld
  from review, so it no longer cuts a true file count or a pure rename. A file summary saying a
  document omits a setting, such as "the missing BLOODBANK_PORT row", keeps it. (#1206)
- On a pull request linked to one issue, Description vs. Implementation now names an acceptance
  criterion the change does not meet even when no finding or summary sentence mentions it. The
  review call, which reads the diff, judges each criterion as met, unmet or unclear, and a
  criterion it judges unmet gets its "Linked issue #N:" line with what the review looked for. In a
  multi-call review a criterion any batch judges met counts as met, and a criterion judged met
  leaves the list on a later round, so it is not shown as unmet after a push implements it. (#1200)
- Spans and metric points exported after a quiet spell are no longer sent to the collector twice.
  Quarkus used the 10-second export timeout as the connection's idle timeout and closed a connection
  right after writing a new export, which its retry then sent again
  ([quarkusio/quarkus#57107](https://github.com/quarkusio/quarkus/issues/57107)). The timeout now
  defaults to 65 seconds for traces, metrics and logs, above the collector's 60-second keep-alive,
  and `OTEL_EXPORTER_TIMEOUT` sets it. (#1268)
- Metrics are exported over OTLP, as the README describes. Before, only traces were, and the
  metrics reached only the Prometheus endpoint. `OTEL_EXPORTER_ENDPOINT` now sets the endpoint for
  every signal, so metrics go where traces already went; a Quarkus per-signal variable such as
  `QUARKUS_OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` still overrides it. Quarkus's JVM and HTTP server
  metrics are exported too, and with `PROMETHEUS_METRICS_ENABLED=true` they also appear on
  `/metrics` (`jvm.*`, `http.server.request.duration`); `OTEL_JVM_METRICS_ENABLED=false` and
  `OTEL_HTTP_SERVER_METRICS_ENABLED=false` turn them off. Log records can be exported
  with `OTEL_LOGS_ENABLED=true`, off by default. A deployment that set only
  `QUARKUS_OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` now also sends metrics to `OTEL_EXPORTER_ENDPOINT`
  (default `http://localhost:4317`): set that variable to the collector too. (#1262)
- A review's spans share one trace. Each review runs in a `review` span that links to the webhook
  delivery that started it, or to every delivery a coalesced review serves, including a `/review`
  the running review answers, and its model calls,
  multi-call batches included, are spans in that trace. Before, every model call of a review
  started a trace of its own. Commands, maintainer replies and notifications stay in their
  delivery's trace. (#1263)
- On a follow-up round, the check run's open total and new count now match the summary and the
  "changes since the last review" section. A finding that replaces an open "Things to double-check"
  item from an earlier round was counted twice on the check run, once as new and once as still
  open. (#1199)
- A "Things to double-check" item about a test file is no longer marked "Same issue as" an inline
  finding on the production code it tests. A test fake that accepts what the real type rejects, and
  a defect in that real type, are now listed as two separate defects even when both titles name the
  type. (#1198)
- A multi-line suggestion that loses the indentation of the lines it replaces gets it back before
  it is posted, so "Commit suggestion" no longer commits misformatted code. This covers a first
  line written at column 0 while the following lines keep their indent, and spaces written where
  the file indents with tabs. A suggestion is rewritten only when its quote of the replaced code
  shows the same loss, so a deliberate change of indentation, such as a Python dedent, is kept.
  (#1197)
- When the PR description is edited between two reviews of the same commit, Description vs.
  Implementation is judged again against the new text. Bullets written against the old description,
  such as "it describes only the tracker feature", are no longer carried over. Linked-issue gaps
  still carry until the code meets them, and a round whose summary call fails keeps every gap.
  (#1196)
- The summary's sentence on a failing CI check no longer credits a finding that names the check
  and a failure in different sentences, or quotes the check's name as a key such as the
  package.json script `"test":`. It now credits a finding that names the C test function whose
  `CHECK` label the log prints, or quotes a test's assertion in single quotes, and it reads the
  failing test's name from sbt's `[info] - name *** FAILED ***` line. (#1194)
- Findings and the summary no longer carry the review's internal wording. "The withheld list" and
  "a withheld path" read as the files not shown, "see description_gaps" points at Description vs.
  Implementation, a clause such as "the summary should carry the description gap" is dropped, and
  an opening "Name the exact layer to verify:" is removed so the check it introduced starts the
  sentence. (#1195)
- The post-release version bump commit now carries a `Signed-off-by` trailer matching the bot's
  author identity, so it passes DCO directly. It is signed off, rather than cryptographically
  signed. (#1226)

### Known limitations

- OpenTelemetry API 1.62.0 remains affected by GHSA-ccrj-gw8r-854m. A compatible dependency
  upgrade is tracked in [#1289](https://github.com/devops-thiago/ThrillhouseBot/issues/1289); the
  Guava update above does not resolve it.

### Changed

- The webhook entry now rides the Quarkiverse GitHub App extension (`io.quarkiverse.githubapp:quarkus-github-app`): it owns the `POST /api/webhook` route, the `X-Hub-Signature-256` check and delivery parsing, and `webhook/WebhookEvents` keeps the existing routing (dedupe, pause, trigger filters, commands, CI rechecks). `WebhookController` and `WebhookVerifier` are gone. Malformed-request answers change to the extension's (`400` for missing/mismatched signature, `500` for a signed non-JSON body, `200` with an empty body on success).

## [0.8.0] - 2026-10-21

This release adds suggestion verification, an optional summary check, response repair,
and a Prometheus endpoint. It requires no new GitHub App permissions or events and
makes no database schema changes. New settings are listed below; existing installations
can keep their configuration. Reviews can make additional repair calls, charged against
`REVIEW_MAX_TOKENS_PER_REVIEW` when a ceiling is configured.

### Added

- The finding verifier also checks suggested fixes and contradicted description sentences (#1080). It can correct or remove a suggestion while keeping the finding. Missing or malformed revision instructions leave the finding unchanged.
- Optional summary verification (#1078): `REVIEW_SUMMARY_VERIFICATION_ENABLED=true` adds a concise-model call that checks summary statements against the diff and findings. It can remove contradicted sentences, walkthrough rows or the diagram. Errors keep the summary as written; findings are unchanged. Off by default.
- Response repair (#1079): a malformed review or summary answer gets a small repair call before a full retry. The repair receives the failed answer and response contract, without resending the diff. A rejected repair falls back to the existing retry. Enabled by default; set `REVIEW_RESPONSE_REPAIR_ENABLED=false` to disable it.
- Prometheus metrics at `GET /metrics`, including review outcomes, token usage, latency and cost. Enable with `PROMETHEUS_METRICS_ENABLED=true`; the unauthenticated endpoint returns 404 while disabled. Restrict access at the proxy or firewall. OTLP export is unchanged.

### Changed

- DCO checks validate commit sign-offs and verified source-PR certifications when GitHub squash merges change author emails or discard trailers. New contributions use `git commit -s`; incomplete evidence requires author remediation. Archive timestamps are fixed for reproducible JVM builds. The contributor and security documentation describes project governance and trust boundaries (#1124).
- Native-build CI boots the compiled binary against PostgreSQL and tests health endpoints, webhook signatures and payload binding (#671). Pushes to release branches also run the native build.

### Fixed

- Screen summary claims about pages, screens, migrations and endpoints against changed paths and added code, removing unsupported artifact claims (#1090).
- Name the linked issue and its unmet criteria in Description vs. Implementation, including criteria represented by findings (#1093).
- Remove prompt labels and unresolved paths without leaving broken parentheticals or sentence openings. Preserve quoted code spans, and reuse the previous overview on an unchanged head when its replacement only describes the change's size (#1095).
- Restore a finding's original risk when failing CI supports it. Merge additional model findings that duplicate deterministic scan results, and drop secret findings on interpolation-only assignments (#952).
- Complete suffix-only file paths and check paths in finding quotes and suggestions. Remove an unsupported suggestion while keeping its finding (#1094).
- Recognize a quoted failing-test assertion as a citation of that test, applying the CI confidence floor and linking the finding to the failing check in the summary (#952).
- Refresh CI before publishing when checks were pending or had not appeared at review start. Include newly failed checks in the summary and raise findings that cite them from low to medium confidence (#1092, #952).

### Security

- The native image blocks the eight compromised eMudhra intermediate CA certificates of
  CVE-2026-91403. A native binary keeps the blocked-certificate list of the JDK it was built
  with, and no Mandrel release carries the updated list yet, so the build replaces it with
  OpenJDK's updated `blocked.certs`. Runtime revocation flags have no effect on the native
  binary. CI checks that every fingerprint of the list is in the binary. (#1215)

### Documentation

- Restricted-network deployment instructions cover outbound connections, local models and offline installation. `OTEL_SDK_DISABLED=true` disables telemetry export and `/metrics` without disabling database-backed dashboard totals (#45).
- A versioning and support policy defines the public contract, deprecation process and upgrade guarantees (#46).
- Generate the configuration reference from Quarkus configuration metadata to keep names and defaults in sync with the application (#672).
- An operations guide covers persistence, single-instance deployment, health probes, shutdown, backups and restoration (#47).

## [0.7.1] — 2026-10-13

A bug-fix release. Most of the fixes are in follow-up rounds and the summary comment: findings from earlier rounds now get a status and have their threads resolved once fixed, the summary and its Description vs. Implementation section keep to what the change and its description contain, and a finding is placed, counted and matched to its duplicates the same way on every review.

There are no new settings and no schema changes. Visible after the upgrade: `pom.xml` is reviewed by default, because `**/pom.xml` left the default `THRILLHOUSEBOT_REVIEW_IGNORED_FILES`. With `REVIEW_CI_CONTEXT_ENABLED=true`, the logs of failing GitHub Actions jobs are read even when `REVIEW_CI_CONTEXT_INCLUDE_LOGS` is off. Unpinned image tags are graded low instead of medium. The next follow-up round resolves the threads of findings from older rounds that were fixed or cleared. The secret-scan marker is now keyed with `GITHUB_WEBHOOK_SECRET`: declines recorded under the old marker still match, but changing the webhook secret raises each declined secret finding once more.

### Fixed

- **The summary no longer describes the description's unimplemented claims as delivered** (#920): the summary call now sees the names each changed file declares or modifies, and treats the PR title and description as the author's claims. A behaviour that no file or finding shows is listed under Description vs. Implementation as unconfirmed instead of being described as implemented.
- **Description vs. Implementation lists only real description gaps, and keeps them on a re-review** (#946, #964): a gap is dropped when it misquotes the title or description, cites neither the description nor a linked issue, or says the description omits files that it names. The section names each finding that reports a mismatch with the description, and a re-review of the same commit keeps an open gap unless the author edited the description to settle it.
- **Linked-issue findings name the issue and stay within its acceptance criteria** (#1073): with one issue linked, "the linked issue" now reads "the linked issue #N". A criterion the issue does not contain is removed from findings and from Description vs. Implementation, and a finding about an unmet criterion is always posted on a review thread.
- **The Changed Files walkthrough and the summary text keep to what the change contains** (#964, #1076): a file summary on a mistyped path is moved onto the changed file it means instead of leaving every row "Not summarized", and placeholder text, review bookkeeping, settings the file does not have and invented ticket keys are removed. A path in the summary or in a finding's description that names neither a changed file nor a file of the repository is corrected when it is a near miss of one changed file, and removed otherwise.
- **A summary diagram that would not render is left out, and Key Findings and the verification banner count correctly** (#952, #964): a flowchart with broken edge syntax, unbalanced quotes or unbalanced brackets is omitted. At equal severity Key Findings lists the security scan's findings first and says how many findings its cap left out, and the verification banner counts the findings the round posts.
- **A re-review of the same commit keeps the previous overview when the new summary is degraded or incomplete** (#965): when the summary call is skipped, refused or fails, the previous round's overview, file summaries and diagram are shown under a banner. A partial answer keeps the earlier file summaries and diagram it is missing.
- **The CI-failure context names the failing tests, and the summary says which finding explains each failing check** (#922): with `REVIEW_CI_CONTEXT_ENABLED=true`, the logs of up to two failing GitHub Actions jobs are read and the failed tests they name are listed; `REVIEW_CI_CONTEXT_INCLUDE_LOGS=true` now only adds the last 30 log lines. The summary's sentence on each failing check is computed from the open findings that cite the check or one of its tests.
- **Findings backed by the diff or by CI are no longer posted at low confidence** (#926, #952): an injection finding that quotes both the untrusted input and the sink from the diff, and a finding that cites a failing CI check or test, are raised from low to medium confidence after verification.
- **A finding is placed inline or under "Things to double-check" by the same rule on every review** (#1077): pull requests reviewed in several calls skipped the severity calibration that single-call reviews apply, so the same finding could open a thread on a small pull request and only be listed on a large one. Critical and high findings are posted inline at any confidence, and medium and low ones unless their confidence is low.
- **Deterministic IaC findings post at high confidence, and model findings that repeat a scan finding are merged into it** (#921, #952, #1072): scan findings no longer carry the "verify before acting" hedge. A model finding near an IaC detection that names the same defect is dropped in favour of the scan's, and so is a model secret finding that names a scanned secret's variable or environment key, anywhere in the same file or in a documentation or configuration file of the pull request.
- **Unpinned image tags are graded low, and versioned images and placeholder values are not reported** (#926): an unpinned base image, action or chart is now a low-risk finding. An image that a `COPY --from=` names by an explicit version is not reported as unpinned, and a model secret finding on a line that assigns only an interpolation (`${VAR}`) or a placeholder is dropped.
- **Fewer false positives and misses in the security scan** (#981, #983): the generic secret rule skips values that are mostly regular-expression syntax and complete quoted test samples, while executable credential assignments remain scanned. The IaC wildcard rule reports a `"*"` at any position in a one-line `Action` or `Resource` list.
- **Unrelated scan findings no longer trigger all-pairs duplicate checks** (#1031): matching uses file, line and identifier indexes instead of comparing every detection with every model finding or earlier decline. Separate defects remain separate.
- **Follow-up changes are reported once, and finding markers are unique across rounds** (#927, #1117): when `REVIEW_FOLLOW_UP_SUMMARY_ENABLED` is on, new, resolved and still-open counts appear in the review outcome instead of a separate delta comment, with each closed finding named once. The hidden finding marker carries a key derived from the finding's file, line and title, so a later round binds each thread to the right finding.
- **Findings from earlier rounds get a status, and fixed or cleared ones have their threads resolved** (#957, #958, #959, #1066): a finding raised before the newest round is counted as superseded, resolved or justified when its code leaves the diff, its fix lands, or a maintainer clears or declines it. Its thread is resolved, it is named once among the round's closed findings, and a decline that stands can become a review learning. An `@thrillhousebot resolved` reply on a finding's thread now resolves that thread with a fixed acknowledgement instead of a generated reply.
- **The reason for keeping a declined finding open is shown** (#963): when the review keeps a finding open after a maintainer's reply on its thread, the review body gives the reason. When a decline says the code cannot run concurrently and the diff states that it does, the note quotes that statement.
- **One test decides whether two findings are the same defect** (#956, #972, #964): replacement, the duplicate guard and the "Same issue as" note now agree, so a reworded re-raise is not counted twice and a finding is not paired with an unrelated one nearby.
- **A double-check item replaced by an inline finding stays counted** (#969): the item counts as still present, and the finding that replaced it is marked open since an earlier review instead of being reported as new.
- **The check run counts every open finding** (#952): when earlier findings are still open, the check run leads with the open total, for example "21 open findings: 1 new (0 critical, 0 high, 1 medium, 0 low), 20 still open from earlier rounds".
- **A suggestion is posted only on the lines it quotes** (#924): a finding is moved onto the lines its `suggestion_old` occupies, or loses its suggestion when they cannot be found, so applying a suggestion no longer deletes code nobody flagged. A suggestion that changes a Markdown table row's cell count is dropped.
- **A finding on a mistyped or wrongly cased path is posted on the changed file it means** (#945, #925, #1022): a path that matches exactly one changed file by suffix, file name or letter case is mapped onto it, and a finding that still names no changed file is listed in the review body instead of being sent to GitHub. When GitHub refuses or rate-limits a thread, the warning gives the actual reason.
- **Build manifests are reviewed** (#935): `**/pom.xml` is no longer in the default `THRILLHOUSEBOT_REVIEW_IGNORED_FILES`, build manifests are packed ahead of larger files, and the scope note names every file the ignore list kept out. A deployment that sets its own list keeps it.
- **Excluded labels added just after a pull request opens are honoured** (#1021): when `WEBHOOK_REQUIRED_LABELS` or `WEBHOOK_EXCLUDED_LABELS` is set, the labels are read from the API instead of the `opened` payload, so a Dependabot pull request labelled a moment later is skipped. An automatic review checks the labels again before it writes, and an approval held back for CI is dropped when the labels no longer allow the review.
- **Stored maintainer decisions constrain repeated policy findings** (#971, #1070): the review applies a decision to the same kind of finding in the same kind of file. A selected learning that accepts mutable Dockerfile image tags keeps a repeated low-risk policy finding under "Things to double-check"; a current digest requirement, a failing CI check or a different defect still takes precedence.
- **The review asks how a rule handles a format's special lines** (#979): when a change reads a standard format, the failure-mode request asks the model to run that format's special lines through it, such as a unified diff's `\ No newline at end of file` marker.
- **Posted text no longer includes the model's self-corrections or internal wording** (#964, #986, #987): working notes such as "wait, the binding is …", other stages' terms such as "confirmed findings" or "no findings in this batch", and the note on how the review input was supplied are removed without leaving fragments or dropping an indented bullet's marker.
- **A linked issue named after a mid-line run of backticks is still found** (#1032): a code block in the pull request body now opens only at the start of a line, so a later "Closes #17" is no longer skipped.
- **Dispatch text in a single-quoted string no longer reopens a correct "it runs serially" decline** (#762): in languages that always write strings with single quotes (Python, JavaScript, TypeScript, Ruby, PHP, shell and others), a single-quoted span is read as a string, not code.
- **Checking a long finding description for an absence claim takes linear time** (#1030): the verifier's check for claims such as "nothing sanitizes the input" no longer slows down quadratically on long descriptions.
- **The verifier prompt gives both reasons cited-location evidence can be missing** (#1033): the field is absent when nothing was resolved, and also when the resolved text did not fit the evidence budget.

### Security

- **The secret-scan content marker is keyed, so it cannot confirm a guessed value** (#985): the hidden marker on a secret finding was a plain SHA-256 prefix, which let anyone test guesses for a short secret offline. It is now an HMAC-SHA-256 under a key derived from `GITHUB_WEBHOOK_SECRET`. A decline recorded under the old marker still matches, and changing the webhook secret raises each declined secret finding once more.
- Bumped Jackson (`jackson-bom`) from 2.22.2 to 2.22.3 (#914) for four advisories in the JSON parser the bot uses on webhook payloads and model responses: GHSA-7hhh-6rmp-j9qf, GHSA-p6pp-m3f8-5c89, GHSA-cxp5-3px4-pw24 and GHSA-wv8q-qhhj-9h54

- **The documentation site uses patched cache, math-rendering and CSS-selector dependencies** (#1118): `http-cache-semantics` moves from 4.2.0 to 4.3.0, KaTeX from 0.16.47 to 0.18.11, and `postcss-selector-parser` from 6.1.4 to 7.1.6, fixing GHSA-ch52-4w7c-c8xp, GHSA-238p-pmpm-9mq7 and GHSA-rj75-hqrm-r3gf. Mermaid moves from 11.17.2 to 12.2.0 so its bundled KaTeX code is patched too; these packages are not part of the bot image.

### Documentation

- **The shipped samples state the secret entropy threshold's units and range** (#1034): `application.properties` and `.env.example` now say that `REVIEW_SECRET_SCAN_ENTROPY_THRESHOLD` is in bits per character, must be in (0, 8], and applies only to the generic credential-assignment rule. The default (3.5) is unchanged

### Dependencies

- Bumped Quarkus from 3.39.4 to 3.40.1 (#1008, #1012) and Quarkus LangChain4j from 1.13.3 to 1.14.0 (#1010)
- Bumped `spotless-maven-plugin` from 3.10.2 to 3.10.3 (#914)
- Bumped the actions group (#1011), the frontend npm dependencies (#1015, #1019, #1020) and the website docs dependencies (#1009, #1014, #1017, #1018)

## [0.7.0] — 2026-10-01

Six opt-in review features drove this release: a deterministic scan of the added lines for leaked secrets and risky IaC settings, the issues a pull request links and their acceptance criteria, the CI checks that had already failed on the head commit, the maintainer decisions earlier reviews were taught (review learnings), a per-call choice of the review dimensions a call's files can use, and an outgoing notification when a review completes or fails. The summary changed shape alongside them: every review now ends with the dedicated summary call, and the summary comment is edited in place on every round instead of being posted once. Most of the Fixed list is older follow-up-round behaviour that work brought to light: findings re-posted beside their own open threads, a follow-up that called the pull request clean or did not block on an open critical finding, and the prompt's own vocabulary (dimension numbers, context-block names, notes about how the input reached the model) showing up in posted text.

Every new setting is off by default, so an upgrade with an unchanged environment reviews without any of the new material: `REVIEW_SECRET_SCAN_ENABLED` and `REVIEW_IAC_SCAN_ENABLED` (with `REVIEW_SECRET_SCAN_ENTROPY_THRESHOLD` and `REVIEW_SECURITY_SCAN_SKIPPED_FILES`), `REVIEW_TICKET_CONTEXT_ENABLED` (with `REVIEW_TICKET_CONTEXT_PROVIDER`, `REVIEW_TICKET_CONTEXT_MAX_ISSUES`, `REVIEW_TICKET_CONTEXT_MAX_CHARS` and `REVIEW_TICKET_CONTEXT_FROM_BRANCH`), `REVIEW_CI_CONTEXT_ENABLED` (with `REVIEW_CI_CONTEXT_INCLUDE_LOGS` and `REVIEW_CI_CONTEXT_MAX_CHARS`), `REVIEW_LEARNINGS_ENABLED` (with `REVIEW_LEARNINGS_MAX_PER_REPO`, `REVIEW_LEARNINGS_PROMPT_MAX_ITEMS` and `REVIEW_LEARNINGS_PROMPT_MAX_CHARS`), `REVIEW_DIMENSION_ROUTING_ENABLED`, and the `NOTIFICATIONS_WEBHOOK_*` group, which stays off until `NOTIFICATIONS_WEBHOOK_URL` is set. Each feature's bounds are validated at boot while it is on, and turning learnings on while `REVIEW_DECLINE_RECHECK_ENABLED` is off fails startup. No new GitHub App permission is needed. One existing setting changes meaning: `REVIEW_MAX_AI_CALLS` now counts the summary call every review makes, so at `1` a review that makes its review call gets a counts-only summary.

There are no migration scripts; the schema is still managed by Hibernate. The first start creates one table, `review_learning`, whether learnings are on or not, and it stays empty until they are. Visible after the upgrade: a pull request small enough for one review call now also makes the summary call, so it costs one more model call, and the first round on a pull request reviewed before the upgrade edits that pull request's existing summary comment, found by its heading, instead of leaving it as it was. The image moves to the 2026-09-27 UBI9 micro base.

### Added

- **Opt-in per-call review dimension routing** (#665): every review call carried all ten review dimensions of the system prompt, whatever its files were, so a documentation or test batch paid for the IaC rules, the pagination rules and the config-key documentation rules, and on a large pull request that cost was paid once per batch. The prompt is now a core plus one block per dimension, and with `REVIEW_DIMENSION_ROUTING_ENABLED=true` each call carries only the blocks its files can use. The router reads each file's kind (documentation, configuration or infrastructure, script, source, test) and probes its patch for API or list code and for mocks. Correctness, security and regressions are always included, an unrecognized file type brings every block in, and a batch of mixed files gets the union, so doubtful cases resolve to more blocks, not fewer. A documentation-only call's system prompt shrinks by about 27%, a source-only call's by 19–22%. The budget planner sizes the shared overhead from the pull request's routed prompt, which no batch's exceeds, so a pull request without configuration, test or API code also fits more diff per call. A routed prompt puts the whole core first, so every call shares a ~7,000-token prefix for a provider's prompt cache. The verifier's dimension carve-outs follow the files its candidates are anchored in. Each call's routing is logged at INFO with the file that brought each block in. Off by default: off, both prompts are byte for byte what they were. The eval corpus gains a must-find case for each routed dimension that had none (comment contradicts code, quality and complexity, pagination, config/IaC, config-key documentation), and a unit test now fails when routing would drop a dimension a corpus case needs
- **Opt-in outgoing notification when a review completes or fails** (#73): set `NOTIFICATIONS_WEBHOOK_URL` and each final review outcome is posted to it once, as a structured JSON payload or as a Slack or Discord incoming-webhook message (`NOTIFICATIONS_WEBHOOK_FORMAT`). By default only metadata leaves the process: repository, PR number, head commit, verdict, finding counts by severity, failure category, dashboard link, timestamp and bot version; `NOTIFICATIONS_WEBHOOK_INCLUDE_CONTENT` adds the PR title and finding titles, never finding prose or code. Requests can be signed with HMAC-SHA256 (`NOTIFICATIONS_WEBHOOK_SECRET`, sent as `X-Thrillhousebot-Signature-256`), run off the review thread with a bounded timeout and retry, never follow redirects, and never log the URL beyond its scheme, host and port. A run superseded by a newer push sends nothing, and a verdict held on CI is sent once, not again when CI turns green. The configuration is validated at boot
- **Opt-in CI-failure context in the review** (#59): with `REVIEW_CI_CONTEXT_ENABLED=true`, the checks that had already failed on the head commit when the review started reach the review prompt, so a finding can name the failing test or build step it explains. Each failing check contributes its name, conclusion, output title and summary, and a page of annotations; `REVIEW_CI_CONTEXT_INCLUDE_LOGS=true` adds the tail of up to two failing GitHub Actions job logs under the `Actions: Read` permission the app already has. The checks come from the CI gate's own read, the section is capped by `REVIEW_CI_CONTEXT_MAX_CHARS` (validated at boot) and counted in the token budget, and the output is stripped of control characters and fenced as untrusted data. Checks still running add only a count next to a failure, and a CI failure after the review does not trigger a new one
- **Opt-in review learnings** (#38): with `REVIEW_LEARNINGS_ENABLED=true`, a maintainer's decline of a finding is remembered for the repository, with its reason, once it has survived the decline re-check, and a later review of a related file is told not to raise the same finding while that reason still holds. A decline whose reason rests on a premise the code could refute (a "this cannot run concurrently" answer to a race finding, PR #160's case) is never stored, nor is one that stood only because the maintainer answered the re-check twice; a 👍/👎 alone is not a learning. `/remember <text>` stores an explicit convention, `/learnings` lists what is remembered with source links, and `/forget <id>` retracts one; all three need write access, and `GET /api/dashboard/learnings` shows the history. Learnings are scoped to one repository and installation, refused when they contain anything credential-shaped, capped per repository (`REVIEW_LEARNINGS_MAX_PER_REPO`) and per prompt (`REVIEW_LEARNINGS_PROMPT_MAX_ITEMS`, `REVIEW_LEARNINGS_PROMPT_MAX_CHARS`), and fenced as untrusted data in the review call only. Startup fails if the store is on while `REVIEW_DECLINE_RECHECK_ENABLED` is off. The new `review_learning` table is created on first start
- **Opt-in linked-issue context and ticket compliance** (#58): with `REVIEW_TICKET_CONTEXT_ENABLED=true`, the issue(s) a pull request links (closing keywords in the PR body, then GitHub's closing references, and optionally the head branch name) are read from GitHub Issues and their title, acceptance criteria and body reach the review. The review call reads them as intent; the summary call lists acceptance criteria the change does not address under Description vs. Implementation, never as findings. Same-repository issues only, read-only, capped by `REVIEW_TICKET_CONTEXT_MAX_ISSUES` and `REVIEW_TICKET_CONTEXT_MAX_CHARS` (validated at boot) and counted in the token budget; the text is stripped of control and bidi characters and fenced as untrusted data. The tracker sits behind a provider interface (`REVIEW_TICKET_CONTEXT_PROVIDER`) so an external tracker can be added later
- **Opt-in deterministic scan for leaked secrets and risky IaC in the added lines** (#60): `REVIEW_SECRET_SCAN_ENABLED` matches AWS access key IDs, GitHub, Slack, Google API and Stripe live tokens, private keys, JWTs, and credential-named assignments whose literal passes an entropy threshold (`REVIEW_SECRET_SCAN_ENTROPY_THRESHOLD`, default 3.5); `REVIEW_IAC_SCAN_ENABLED` matches admin ports open to `0.0.0.0/0` or `::/0`, public S3 buckets, IAM `Action: "*"` on `Resource: "*"`, privileged pods and host namespaces, a Dockerfile whose final stage runs as root, and Terraform `encrypted = false`. No model call is made: each match is a finding at a fixed grade (a known-format credential is critical) that joins the review after the verifier, so no model demotes it and it is never marked unverified. A matched secret is shown only as its first characters and length in every comment, log line, stored session and dashboard view, and is scrubbed from model findings that quoted it; a model finding on the same defect is dropped, and a later round does not post the same finding again. The review's ignore globs apply, fixtures and snapshots are skipped (`REVIEW_SECURITY_SCAN_SKIPPED_FILES`), placeholders such as `example`, `changeme`, `<...>` and `${...}` are ignored, and a `thrillhousebot:allow-secret` / `thrillhousebot:allow-iac` comment exempts a line. Both halves are off by default and the threshold is validated at boot

### Changed

- **The summary comment is updated in place on every review round** (#868): the summary was posted on the first round only, so after a few pushes it described code the pull request no longer had while the current state was spread across review bodies. Each later round now finds the bot's summary comment by a `<!-- thrillhousebot:summary -->` marker (or, for summaries posted before this release, by its heading) and replaces its body with the current render, disclosures included; a round that renders the same body spends no write. When no summary is left (a maintainer deleted it) the round posts a new one, and a failed edit falls back to posting one, logged at WARN. The comment keeps no history: inline findings, review bodies and the opt-in delta comment stay per round, and GitHub keeps the edit history. An edit notifies nobody, so a follow-up round still posts its review and delta comment as before
- **Every review ends with the dedicated summary call, and the review call returns findings only** (#664): the single-call lane asked one response to carry the findings and the whole summary object (counts, verdict, purpose, description gaps, file summaries, labels, diagram), so the hottest call in the system spent input on that spec and output on the object, and a response cut at its length cap (as one was in production, inside `file_summaries`) lost the summary with it. Both lanes now run review, refine, then the summary call the multi-call lane already made: the review prompt asks for `findings` and `previous_findings_status` and nothing else, the label list and diagram request ride the summary call only, and the summary is written from the findings after verification, so its counts describe what is posted. A cut review response keeps its summary, and a summary call that fails, is cut or meets the spend ceiling leaves the same disclosed counts-only summary on either lane instead of failing the review. The rendered summary comment is unchanged. `REVIEW_MAX_AI_CALLS` now counts the summary call on both lanes; at `1` a review that makes its review call skips the summary call and says so, while a review whose every file exceeded the budget, which makes no review call, still gets its summary. `REVIEW_OUTPUT_BUFFER_TOKENS` keeps its 8192 default: it reserves room for the response cap, not the expected response, and on a shared window it must also cover the concise summary call's own 8192 cap
- **The summary omits the Description vs. Implementation section when the check found no mismatch** (#867): the clean state's heading and "No mismatch found" line appeared on most reviews and pushed the findings down. A summary that came back means the check ran, and a counts-only summary (no model prose) is visibly different, so an absent section on a summary with model prose means the description matched. Listed gaps and the collapsed "reported as a finding below" state render as before

### Fixed

- **Notes on how the review's input reached the model, and its account of the confidence rule it applied, no longer reach review text** (#975): posted findings read "I am rating this claim at the required arithmetic-claim confidence", quoted a withheld path as "rust/Cargo.lock (excluded from review scope by the ignore list)" as if the pull request said it, and cited "the repository's config key definition for POLL_INTERVAL (supplied from …/Config.kt)" and an issue "as provided with this review". The review prompt now asks the model not to explain its confidence or describe how material reached it, and to cite a key's defining file by path; the guard behind it (#918) drops the confidence-rule clause, the withheld-path note and "as provided with this review", and rewrites "(supplied from <path>)" to "(in <path>)" and "config key definition for" to "definition of".
- **The prompt's context-block names no longer reach review text** (#950): the review prompt names its context blocks ("config key definitions", "the provided material"), so posted findings read "line 16 of the config-key definition section". The prompt now lists these names among the vocabulary not to cite, and the guard behind it (#918) rewrites what still leaks, in findings, review bodies, the summary and conversational replies alike: the block's name becomes "the configuration code" and "the provided material" becomes "the reviewed code".
- **A "Things to double-check" bullet is linked "Same issue as" only to the inline finding it restates** (#951): matching a bullet's title against any finding's description had linked configuration-doc items to a Dockerfile finding and an events-table item to an unrelated poll finding. A bullet is now linked only when its title restates the finding's title, or when the two sit within three lines of each other in one file and the bullet restates the description.
- **A follow-up round requests changes while an earlier critical finding is still open** (#948): the verdict was computed from the round's new findings and the previous round's `unresolved` statuses, while the findings only the approval backstop kept open (every earlier round's, once a later round raised anything) could turn an approval into a comment but never request changes. On ThrillhouseBot-test#151 the summary listed an open CRITICAL SQL injection while the round, whose new findings were all low, ended as COMMENT. The verdict is now computed over the same still-open set the summary lists, so a held finding blocks at its own severity under the configured blocking strictness.
- **A follow-up round no longer re-posts findings that are still open on their threads** (#939): a follow-up is shown one earlier round's findings by number, the newest round that raised any, so once a round raised even one new finding, the findings the rounds before it left open were no longer listed to the model, and the next `/review` posted most of them again on new threads beside the open ones. The retry after an invalid response on ThrillhouseBot-test#146 was incidental; the retry already resends the first attempt's prompt unchanged, and a test now pins that. Findings earlier rounds left open on their own threads are now listed in the prompt as already posted, and before a round is summarized and published it drops any finding that restates a prior finding, from any round, still open on its own thread with its code still in the diff.
- **The approval backstop holds each open finding on its own, at its most severe rating** (#934): it merged two findings one round raised into a single hold, so a reply on either thread cleared both, and when it held one defect raised again at a new severity it kept the first rating rather than the more severe one. Each finding is now held separately, and a defect raised again is held at the more severe rating.
- **GitHub's "submitted too quickly" 422 is retried as a throttle instead of spending the finding's fallback routes** (#919): GitHub's content-creation limit on review comments also answers `422 Validation Failed` with "was submitted too quickly", which the write retry read as a refusal of the payload. So the comment was not repeated, and the finding went down its suggestion-less and file-level routes, each refused the same way within milliseconds; with twelve pull requests reviewed at once, 118 writes were refused and 42 findings ended with no thread. A 422 carrying that phrase or GitHub's secondary-limit wording is now a throttle, waited out and repeated on the same comment and line, while any other 422 still fails fast. The suggestion-less and file-level routes run only after GitHub refuses the payload or the anchor ("could not be resolved"), never after a throttle. A throttle's wait now also holds the process-wide write pacer, so writes from other reviews queue behind it instead of drawing refusals of their own. A finding still throttled when its retries run out, or once the review's write-retry budget is spent and it is not retried, is listed in the review body with a note that GitHub's rate limit refused it and a re-run may post it, and the review logs once how many findings ended without a thread
- **Findings no longer cite the review prompt's own guidance blocks** (#918): the prompt numbered its review dimensions and cited them by number ("dimension 4") throughout, and the model cited them back, so posted findings read "Dimension 7 artifact-name mismatch", "Comment-contradiction (dimension 4)" or "Parsing-rule probe (heuristic section)", references to instructions the maintainer has never seen. The leak predates dimension routing (#665): pull requests reviewed in August without routing carry it at a similar rate. The dimension headings are now unnumbered, the rules name each dimension by what it checks, and the prompt tells the model not to name, number or quote its instructions in a finding. A deterministic guard also removes the labels from finding titles and descriptions, previous-finding notes, the summary's prose, the summary comment, the delta comment and the review body before anything is stored or posted. It only matches shapes the prompt produced, so `dimension` as an ordinary word, a numbered tensor axis, code spans and code blocks are left as written. The "previous findings remain unresolved" sentence and the directive acknowledgements showed `path/to/File.java:42` as their example on C and Rust pull requests; they now show `<path>:<line>`
- **A follow-up review no longer says the pull request has no issues while earlier findings are open** (#933): a `/review` that opened nothing new over open threads posted "ThrillhouseBot found no issues in this PR" under CHANGES_REQUESTED whenever CI also held the verdict. The review body now leads with "No new issues in this revision, but N previous finding(s) remain unresolved" and lists the CI hold after it without the no-issues claim, and the held check-run summary adds the same open count. Both read the count the delta comment's "still open" line uses. With nothing open, the wording is unchanged
- **A bracket in the deliberation ahead of the answer no longer costs the review its findings** (#894): the parser and the truncation salvage both started reading the response at its first `{` or `[`, wherever it was. A 256,302-character production response opened with deliberation whose first `[` was a `[LOW]` severity tag at index 242, 252,138 characters before the answer, so the salvage of that cut response recovered nothing and the review failed with a complete findings array in hand. Both now start at the answer, recognized as the tail of the body: the earliest object from which the rest reads as a run of JSON documents to the end (a cut counting as the end), whose first document opens on or holds `findings`, `previous_findings_status` or `summary` (the verifier's salvage uses `verdicts`). That finds the answer whether it is fenced, unfenced or cut before its closing fence, past any fenced Swift, diff or JSON excerpts, and past a previous round's findings quoted back as JSON in the deliberation, which must not be published again. A root that opens on another key is still read whole, cut or not; a response split over several documents is still merged with the same warning; and a response with no such object is read exactly as before
- **The reasoning step-down no longer bills the cap a second time on a model that writes its deliberation into the response** (#893): a call that stops at its length cap with no content is repeated once with reasoning disabled (#839), which frees the output allowance only where the provider keeps reasoning in its own channel. In production a model on the Ollama endpoint answered that repeat by writing its deliberation into `content` instead: 252,380 characters of prose before the answer opened, then the same cap again, and the review was billed 65,536 completion tokens twice with nothing posted. The repeat is now watched: once its content reaches 8,000 characters with no JSON object opened in it, it is stopped and its connection closed. The call then fails with the first call's truncation, the one billed at the cap, and the log line, the failed check run and the pull-request notice state its cap and usage, what the repeat showed, and that lowering `AI_REASONING_EFFORT` (or `AI_REASONING_EFFORT_CONCISE` on the summary lane) is the other lever. A batch or summary call stopped this way is disclosed as before, and the summary's review-scope note says the repeat was stopped, apart from the existing note for a repeat that ran. A provider whose repeat answers from its first characters, including after a short lead-in or a code fence, is not affected, and deliberation that quotes a JSON object before the bound is left to run as it did before
- **A cut response states the cap the request licensed and what the provider billed, and advises raising the cap only when the stop reached it** (#895): on a length stop the log line, the failed check run and the pull-request notice told the operator to raise `max-output-tokens` without saying what it was set to or what the provider had honoured. In production every request carried `max_tokens=96000` and the provider stopped both passes at exactly 65,536 completion tokens, so the advice pointed at a setting that could not have changed the outcome, and the only figure given was a character count nobody can compare with a token setting. All three surfaces now state the licensed `max_tokens` and the setting that supplied it (the active model's per-model `max-output-tokens` key, or `REVIEW_CONCISE_MAX_OUTPUT_TOKENS` on the concise lane), the billed completion tokens and the prompt tokens. The setting is named as the remedy only when the billed completion reached the cap; a stop short of it is reported as a provider-side bound that a higher setting will not move. A request that carried no cap says the provider default applied, and a provider that reports no usage gets today's advice with an explicit "usage not reported". The blocking lanes (`/improve` and siblings, the verifier, replies) now carry the provider's usage on the failure as the streaming lane already did, and the character count survives only as the size of the partial body that reached the salvage step. The concise-lane advice no longer says to leave `REVIEW_CONCISE_MAX_OUTPUT_TOKENS` unset to reach the provider default: unset, it falls back to 8192, and only an empty value drops the cap
- **A finding the verifier never ruled on no longer reads as if it had been screened** (#885): verification fails open, so an empty response body, a cut response, an error or a call skipped at the review's spend ceiling keeps the findings the reviewer raised, and #623 made the round's banner say how many went unverified. The finding itself still posted at the severity and confidence the review pass gave it, with no second opinion behind it, as one did on #871. Such a finding now posts with its confidence capped at medium and a line in its own text saying the second-pass audit returned no verdict on it. Nothing is dropped and nothing moves: medium keeps a medium-risk finding on the diff, where low would have sent it to the collapsed "Things to double-check" block and made it eligible for the litigated-anchor withhold, a loss caused by the verifier's silence alone. Under the default `balanced` strictness a capped finding can no longer request changes on its own; `strict` still blocks on critical or high risk at any confidence, as it does for verifier demotions. The same applies to a candidate a partial or cut response left without a verdict, so the marked findings are exactly the ones the banner counts, and the banner now says they post capped. Production logs show the path is rare (none in a week on 0.6.9, the ceiling disabled there), which is why holding the findings for a retry on the next round was declined
- **The release's Trivy scans no longer leave a stale warning in the Security tab** (#869): code scanning measures a category's freshness against the default branch, and the release scans run on a tag, so `trivy-release` and `trivy-release-distroless` never received an analysis on `main` after June and were reported as months out of date. The release scans still gate on CRITICAL and HIGH in both images and now upload no SARIF; the reports are kept as the run's `trivy-release-sarif` artifact, and the job no longer holds `security-events: write`. `main` stays covered by the image scans in `ci.yml` and `security-scan.yml`.
- **The weekly image scan reads `.trivyignore`** (#1005): the scheduled scan of `:latest` and `:latest-distroless` ran without the ignore file the pull-request and release scans use, so every documented no-fix CVE reopened its code-scanning alert each Monday. It now applies the same file
- **A malformed count in the summary response no longer drops the whole PR summary** (#944): the model sent an array for the summary's `high` count, the summary node failed its schema mapping, and the salvage dropped it, so the summary comment had no "What this PR does" paragraph and every Changed Files row read "Not summarized". A count field that is not a whole number is now coerced when it is a numeric string and dropped otherwise, since the risk table recomputes the counts from the findings, and the rest of the summary maps normally.

### Security

- **The dashboard shows each login only the repositories it can access** (#991): only `/feedback` and `/learnings` checked the repository; `/sessions` listed every installed repository's reviews (and any repository named in `?repository=`), `/sessions/{id}` returned any session by id with its findings, quoted code, PR title and error, `/costs`, `/tokens` and `/summary` aggregated across all repositories, and the WebSocket sent every live review to every connection, so a collaborator on one installed repository could read another private repository's reviews. Present since v0.1.0. The owner still sees every installed repository; anyone else sees the installed repositories they collaborate on, resolved once per request from the cached installation snapshot and applied in the queries, so paging totals and aggregates count only those. A `?repository=` outside the set answers 403 and a session id from one answers 404, the same as a missing id. The installation-wide skip counters in the summary go to the owner only
- **The native image moves to the 2026-09-27 UBI9 micro base, and the image CVEs with no upstream fix are documented instead of failing the release** (#915): the new base ships the fixed `libacl` (CVE-2026-54369), so that ignore and its `libattr` companion are gone. `pcre2` 10.40 (CVE-2026-89161, CVE-2026-86145) has no fixed el9 package, and Red Hat marks CVE-2026-86145 "will not fix"; it is in the image only because the base's `libselinux` requires it, and the bot's native binary links `libz` and `libc` alone, with its regular expressions compiled from `java.util.regex`. `libssl3` in the distroless image (CVE-2026-84782) is a DTLS-only defect; the bot uses TLS over TCP through the JVM's own implementation and never loads `libssl3`. Each ignore in `.trivyignore` states the condition for removing it
- Bumped `devalue` from 5.9.2 to 5.9.4 (#999) and `dompurify` from 3.4.13 to 3.4.16 (#998) in `website/` for seven advisories: CVE-2026-92708, GHSA-mcm9-63f2-9j32 and GHSA-x5rw-q4pp-hg5g (high), GHSA-hx4r-w6wj-j8fg and GHSA-4q55-j62x-fr9h (medium), GHSA-wf3x-273g-mvxv and GHSA-p98j-92pf-mc4p (low). Both are transitive dependencies of the documentation site (through Astro and Mermaid); neither is in the bot image.
- CVE-2026-103111, a third `pcre2` out-of-bounds write in the UBI9 micro base (fixed upstream in 10.49, no fixed el9 package), joins the two `pcre2` CVEs already documented in `.trivyignore` (#1001). As with those, the native binary does not link PCRE2; the library is only in the base image for `libselinux`, and the distroless image does not ship it.
- CVE-2026-14456 (OpenSSL QUIC server) is resolved for the published images (#1002): Debian's tracker now marks `libssl3` 3.0.x in Debian 12 as not affected, since that branch has no QUIC server code, and Trivy no longer reports it, so its `.trivyignore` entry is removed.
- Bumped `undici` from 8.10.0 to 8.11.2 in `website/` (#892) and `frontend/` (#905) for eleven advisories, three of them high: CVE-2026-19534 (denial of service through an unrequested WebSocket subprotocol), CVE-2026-84961 (TLS certificate validation bypassed in `BalancedPool`) and CVE-2026-85152 (cross-origin cache poisoning in the interceptors). The others are CVE-2026-18149, CVE-2026-84890, CVE-2026-84933, CVE-2026-85014 and CVE-2026-85024 (medium) and CVE-2026-18540, CVE-2026-84947 and CVE-2026-85008 (low). It reaches `website/` through the docs build's font loader and `frontend/` through `jsdom` in the test toolchain, and is not in the bot image

### Documentation

- `AGENTS.md` records the invariants the build and tests enforce, where each review pipeline stage lives, and the alternatives that were tried and rejected, and `CONTRIBUTING.md` points to it before a change to the review pipeline, prompts or model calls. `docs/ARCHITECTURE.md` now names the patch-coverage class correctly, `PatchCoverageResolver` (#673, #910)
- The README, architecture, comparison and contributor docs are updated for 0.7.0 and simplified: shorter sentences, each fact stated once, and the release's new review features described where they apply

### Dependencies

- Bumped Quarkus from 3.39.3 to 3.39.4 (#887)
- Bumped the actions group: `codecov/codecov-action` 7.1.0 to 7.1.1 and `github/codeql-action` 4.38.0 to 4.38.1 (#891)
- Bumped the frontend npm group: `next` 16.3.5 to 16.3.6, `@types/node` 26.5.1 to 26.6.3, `jsdom` 30.0.1 to 30.1.1 and `vitest` 5.0.0 to 5.0.2 (#913)
- Bumped the website docs group: `astro` 7.3.2 to 7.3.3 and `@astrojs/starlight` 0.42.0 to 0.42.2 (#890)

## [0.6.9] — 2026-09-21

What the reviewer knows when it judges a finding drove this release. The second-pass verifier saw only the findings and the diff, so a finding raised from the coverage report or a path-scoped rule read to it as a claim about material it could not see, and it demoted them; a finding's cited location was never checked against the file it named; and a claim the verifier had already rejected could be re-raised and published by a later round on the same commit. The rest is what production showed on 0.6.8: one call could spend a whole review's retry budget at the streaming deadline, a review killed by a restart stayed marked as running for good, and a walkthrough could lose every file summary with nothing recorded about why.

No configuration changes and no database migrations; upgrading is a redeploy. One thing is visible on the first start: sessions left running by an earlier restart are recorded as failed, with "Review interrupted before it finished (bot restart or crash)" as the reason.

### Added

- **A finding raised from the coverage report or a path-scoped rule carries that material to the verifier** (#475): the review pass is given context the verification pass is not: the patch-coverage measurement for the head commit (#115) and the maintainers' path-scoped rules (#33). So a finding raised from one of them reached the verifier as a claim about material nobody had shown it, which is the ground the verifier's own prompt tells it to reject on. Every context dimension added to the review pass widened that gap. The finding now carries its own grounding: the review prompt requires a finding raised from a context section to quote the measurement or the rule it rests on, and before the verification call the bot matches each finding against the sections the review actually supplied and attaches what they say. A finding anchored to a line the coverage section lists carries that measurement, and a finding on a file a scope governs carries that scope's rules verbatim. The verifier is told to treat that material as established, so it no longer demotes such a finding for resting on an artifact outside its own material. The other direction is attached too: a finding that credits a coverage report for a line the section does not list, or in a review that read no report at all, carries that fact instead, and the verifier is told the attributed measurement is not established and earns the finding nothing, since a quoted measurement nobody took must not buy a finding its verdict. The evidence rides on the candidate JSON beside #650's resolved cited location rather than in a verifier input of its own, so the next context dimension needs no new prompt slot, and the two share one character budget so this material can never rival the diff. What is read is the section the reviewer was shown, caps and all, and no model call is added; when nothing matches, nothing is attached and the verifier behaves exactly as before. The coverage section's own size cap now falls on a line boundary rather than at a character count, since half of an uncovered line's `61` is `6`, which is a line number too: a cut entry would have read to every later stage as a measurement the report never made
- **A finding's cited `path:line` is resolved against the real file before the verifier rules on it** (#650): the verifier is one model call over a diff and cannot look anything up, so a finding whose evidence sits in the same file a few lines outside the nearest hunk reads to it as a claim about code nobody showed it, which is the ground its own prompt tells it to reject on. #636 lost a real security-invariant violation that way: the quoted line existed, nine lines from where the finding cited it, and was not in the batch's hunks. Before each verification call the bot now looks the finding's quoted code up in the file it names, at the pull request's head commit, and hands the verifier what is there: the line the quoted code is really on, the window around the cited line when the quote is nowhere in the file, the file's length when the cited line is past its end, or the fact that no changed file has that path. A citation that differs only in case, that misses a leading directory, or that names the file's pre-rename path resolves to the file it means; an ambiguous one resolves to nothing. The finding keeps the file and line the review raised it with and each correction is logged at INFO, so a citation the model got wrong still reaches the maintainer as the model wrote it. Resolution runs before the quote validator drops the suggestion of a finding whose quote is outside the window under review, since that is the finding this exists for. Only files the pull request changes are read, so no model-chosen path reaches the contents API and the review's ignore globs apply as they already do; reads are capped at 8 files per review and cached across batches, and no model call is added. When nothing resolves, nothing is attached and the verifier behaves exactly as before

### Fixed

- **A claim the verifier rejected is not published by a later round on the same commit** (#711): the second-pass audit reached opposite verdicts on one claim and one unchanged commit within a single dogfood round. It rejected a SQL-injection candidate with correct reasoning, that the route value is gated by a catalog allow-list before it reaches the query, and forty minutes later, on the same commit, published that claim as CRITICAL on a public route. A second audit of the same claim on the same code is not a second opinion; it is the same question put again to a sampled model, and nothing about being later makes the second answer the right one. Nor is a second audit guaranteed to happen: verification fails open, so an empty response body, a timeout or the review's spend ceiling posts the candidate exactly as the reviewer raised it, and production has logged rounds that published a finding no second stage had screened. Rejections are now remembered for the head commit they were reached on, and a later round on that head drops the claim before the verification call instead of putting it to the model again, so it also stays dropped on the rounds where no verdict comes back at all. Only rejections are remembered, never confirmations, which means the store can only ever publish fewer findings than before. A push clears the entry: a rejection is an answer about code, and the code changed.
- **The three recurring container defects are graded the same way in every pull request** (#773): a round of dogfood scoring read 65 findings over twelve pull requests against the code, 62 of them true, and found the grading rather than the findings to be the problem. The same unpinned base image drew medium on four of those pull requests and low on three, with nothing in the changes to tell them apart. A root-owned volume under a non-root `USER` drew low on the pull request where the container dies on its first write and medium on another of the same shape. The same omission drew a confident inline finding in one half of a paired-language change and a low-confidence collapsed item in the other, on evidence that was equally provable from the diff in both. A severity that moves with the review rather than with the defect teaches a reader that the field carries no information. Three classes now carry a stated grade, decided by what the defect costs and who it reaches rather than by the review's impression of it: a mutable external reference (a base image, action or chart named by a tag instead of a digest) is medium, a path the running user cannot write is high, and a container that never drops privilege is medium, each at medium confidence. The review prompt states them, and a calibration stage applies them after the finding verifier, so a downgrade there cannot re-spread the class. It regrades only a finding anchored in a Dockerfile, manifest, compose file, workflow or Terraform file that states the class in its own words, and it leaves alone any finding that also asserts something the class does not cover: a privileged container, a host mount or namespace, an added capability, a credential, a named CVE. Nothing is dropped, added or reworded, so the finding set is exactly the one the review produced. Medium confidence puts every anchored finding on the diff instead of in the collapsed "Things to double-check" block, and leaves the merge verdict to the rest of the review: under the default `REVIEW_BLOCKING_STRICTNESS=balanced`, which needs high confidence, no anchored finding requests changes on its own, and one the review over-graded at critical with high confidence stops doing so, which is the calibration working rather than a side effect of it. The prompt also states the mirror of the severity rule for confidence, which is the half no deterministic stage can decide: equally provable defects get equal confidence, and an unequal one must name the fact it could not check
- **Repeated timeouts on one AI call stop spending the whole retry budget** (#862): a streaming attempt waits `THRILLHOUSEBOT_REVIEW_AI_TIMEOUT_SECONDS`, 900 seconds in production, and a timeout was then retried like any other transient failure up to `THRILLHOUSEBOT_REVIEW_MAX_AI_RETRIES`, so one call could spend 75 minutes of wall clock while its review held the pull request's dispatcher slot. Production saw 20 timed-out attempts in 24 hours, all on one 503-file pull request, and the failed reviews of that day cost more than the completed ones. At most two attempts of one call may now end at the deadline: the second one fails the call instead of spending the attempts that are left, and the decision is logged at WARN with the session id, the attempt and the wait. Every other transient failure keeps the whole budget, a timeout followed by a successful attempt still succeeds, and the reasoning step-down's repeat (#839) shares the bound rather than getting a second pair of waits. The repeat keeps the full deadline, since it is there for the attempt whose first token never arrived because the provider queued the request, and the bound already brings the ceiling down from 75 minutes to 30. The setting still means one attempt's wait. The final summary call shares the loop and behaves the same way, and a review whose batches time out still discloses the files it did not read
- **A review interrupted by a restart no longer stays `in_progress` for good** (#863): a session row is written `in_progress` when the review starts and updated when it ends, so a review killed between those two writes, by a deploy restart, a crash or a `docker kill`, never got the terminal one and stayed `in_progress` for the life of the database. Production had 10 such rows, the oldest from 2026-06-09 and the newest from the 2026-09-09 restart, each counting as a running review and hiding the genuinely in-flight ones among them. Startup now moves every `in_progress` row to `failed` with "Review interrupted before it finished (bot restart or crash)" as the reason, which is what tells it apart on the dashboard from a review that failed on its own. Nothing carries a review across a restart, so a row still in progress at boot belongs to a review that is over: the sweep needs no age threshold and reconciles the rows stranded before it existed, with no manual SQL. Only the status and the reason are written, so the tokens and the cost the review had already paid for stay on the row. Sweeping every row at boot is safe because the bot is a single process; running more than one replica would need the rows to carry an owner first
- **A walkthrough recovery that drops every file summary records the shape that arrived** (#872): `summary.file_summaries` comes back in several shapes the schema does not accept: a map keyed by path, entries keyed `file`/`description`, `"path: summary"` strings, a single object where the array belongs. The parser recovers what it can and drops the rest. The warning counted the drops and said nothing about what it had read, so when a production review dropped all four of its entries the Changed Files table rendered with no summaries and nothing was left to explain it: the session row stores the response after normalization, so its `file_summaries` reads `[]` there. When nothing at all is recovered, the warning now also carries the node type `file_summaries` arrived as and the node type and field names of the first dropped entry, which is what tells an unknown key apart from a non-textual value or a level of nesting nobody expected. Those names are the model's text: each one goes through the log sanitizer, at most eight are listed, each is cut at forty characters and the rest are counted, and no value is ever logged. The node itself stays out of the session row, being a whole walkthrough's worth of model prose for a question the type and the field names answer. Nothing else moves: a conforming array is still returned untouched and in silence, a recovery that saves some entries keeps the count line it always logged so one stray entry does not start logging a shape on every review, and no key was added to the recovery lists on a guess, since the evidence comes first

### Security

- Bumped `devalue` from 5.8.1 to 5.9.2 in `website/` (#875) for CVE-2026-81176 (medium: a malformed input makes the parser spend unbounded time). It reaches the tree through the docs site's build and is not in the bot image

### Dependencies

- Bumped Quarkus from 3.39.2 to 3.39.3 (#876) and `quarkus-langchain4j-bom` from 1.13.1 to 1.13.3 (#882)
- Bumped the actions group: `actions/setup-java` 6.0.0 to 6.0.1, `codecov/codecov-action` 7.0.0 to 7.1.0, `docker/build-push-action` 7.3.0 to 7.4.0, `docker/setup-buildx-action` and `docker/setup-qemu-action` 4.3.0 to 4.4.0, and `github/codeql-action` 4.37.9 to 4.38.0 (#881)
- Bumped the frontend npm group: `next` 16.3.4 to 16.3.5, `react` and `react-dom` 19.2.8 to 19.3.0, `@types/react` 19.2.18 to 19.3.0, `@types/react-dom` 19.2.7 to 19.3.0 and `@types/node` 26.5.0 to 26.5.1 (#879)
- Bumped the website docs group: `astro` 7.3.1 to 7.3.2 and `@astrojs/markdown-remark` 7.3.0 to 7.3.1 (#878)

## [0.6.8] — 2026-09-15

Moving production to Ollama cloud drove most of this release. The provider limits concurrent requests per account, sometimes ends a stream without reporting token usage, and its model often answered the summary call in a shape the parser refused, so reviews of large pull requests failed after every batch had been paid for. The other large change is CI gating: a review held on pending CI now posts its approval when CI turns green, without a manual `/review`. There are no database migrations. Four configuration points matter when upgrading:

- An app registered before this release has to be subscribed to the **Check suite** and **Status** events by hand (README, CI gating). Until it is, a held verdict stays held until the next `/review`.
- `GITHUB_WRITE_RETRY_BUDGET` is new and defaults to `5m`. A review that has waited that long on GitHub's rate limit stops repeating throttled writes. `0` turns the budget off.
- `GITHUB_WRITE_MAX_WAIT` now defaults to `90s`; it shipped as `60s`.
- `AI_MAX_CONCURRENT_CALLS` is new and defaults to `0`, which sets no limit. Set it for a provider that limits concurrent requests.

### Added

- **A verdict held on pending CI is posted when CI turns green, without another review** (#825): with `REVIEW_CI_GATING=strict`, a review that found nothing while a required check was still running ended as a neutral check run saying approval waited on CI, and nothing came back to it. The bot handled only `pull_request` and comment events, so it never saw CI finish, and every such pull request needed a manual `/review` that paid for a second model run to reach the verdict it already had. Every pull request on this repository since 0.6.6 went through that. The app now subscribes to `check_suite` and `status`. When one of them reports on a head with a held verdict, the bot re-reads the CI gate alone, through the code that placed the hold. If CI is green it posts the approval and concludes the check run `success`. A failed check keeps the hold and the check-run summary says so; a later green re-run lifts it, and a push replaces it. The re-evaluation runs on the pull request's review worker after any review in progress, and re-reads the head before posting. Held verdicts are kept in memory per replica
- **A finding with no review thread can be declined from the PR conversation, and the reason is re-checked** (#709): the decline re-check read only inline review comments. A finding published without a thread, under "Things to double-check" or in the unanchored list, could be closed with `resolved` but not declined with a reason, and on the round-7 corpus that was 10 of 13 findings on one pull request and 11 of 13 on another. Writing `@thrillhousebot declined <path>:<line> — <title>` on the PR conversation, with the reason on the lines below, now records the finding as justified. The directive is matched as strictly as `resolved`: the whole locator and title, write access, quoted and fenced text ignored, questions refused. The reason goes through the same contradiction re-check as a reply on a thread, with the same single push-back before a second directive closes the finding. The directive line is never read as the reason, and a comment that declines several findings gives each the reason written under its own directive. The bot acknowledges it as it does `resolved`, and the approve backstop and the litigated-anchor count treat it like a reply on a thread
- **`AI_MAX_CONCURRENT_CALLS` caps the model calls in flight, and a provider throttle waits before the retry** (#838): Ollama cloud refuses requests past a per-account slot count with `timed out waiting for a concurrent request slot`. Production saw five of those in an hour while five pull requests were under review, and each used up one of its review's retry attempts. Nothing in the bot limited how many calls were open: reviews of different pull requests run in parallel, and a large review sends its batches out together. The setting limits calls across the process, covering review batches, the final summary, the finding verifier, maintainer replies and the `/describe`, `/changelog`, `/add-docs`, `/improve` and `/generate-tests` commands. A call over the limit waits for a slot in arrival order for up to `THRILLHOUSEBOT_REVIEW_AI_TIMEOUT_SECONDS`. The wait does not count against the call's own timeout, and a wait over 5 seconds is logged at INFO. A call that gets no slot in time is not sent and is retried like other transient failures. The slot is released when the call ends, including after a timed-out or interrupted stream is cancelled. `0`, the default, sets no limit and takes no lock, and a negative value is rejected at startup. A 429, or a response carrying the slot refusal's wording under any status, now waits 30 seconds before the next attempt; the first retry used to come after 2 seconds and landed in the same full queue

### Changed

- **A review stops waiting on GitHub's rate limit after a per-review budget** (#734): the backoff caps one write at 90 seconds, but a review makes one call per route per finding, so a review GitHub kept refusing could hold its pull request's dispatcher slot for about 225 minutes at the default comment cap, and the log never said it was waiting. Each backoff wait during a review's publication is now charged to `GITHUB_WRITE_RETRY_BUDGET` (default `5m`, `0` turns it off). The wait that crosses the budget is still served and is logged once at WARN with the pull request. After it, a throttled write in that review is sent once without a repeat and takes the path of any write GitHub outlasted, through the file-level fallback to the review body. The review body's list of findings without a thread then gives the budget as the reason and asks for a re-run. The on-demand commands and thread replies post outside a review and keep only the per-call limit
- **A pull request that touches the native image's inputs builds the native image** (#792): `native-build` ran only on `main`, so a change that works on the JVM and fails under GraalVM (reflection, resource loading, serialization, a swapped YAML engine) reached `main` before the native image was built. The `changes` job now also reports whether the pull request touches `pom.xml`, `src/main/java`, `src/main/resources`, `src/main/docker` or the CI workflow, and `native-build` runs when it does. Pushes to `main` build as before. A pull request build keeps no binary, and a skipped run concludes `skipped`, so the job can be made a required check without blocking a docs-only or test-only change. The build shows that the image links. There are no `@QuarkusIntegrationTest` classes, so a failure that appears only when a code path runs, such as a missing reflection registration, is still not caught (#671)
- **The artifact download client is built once per bean** (#478): `ArtifactZipFetcher` created and closed an `HttpClient` for every coverage-artifact download, which cost a selector thread and a TLS handshake each time for a client with no per-call state. One client now lives as long as the bean and is shut down with the application. The per-request timeout stays on the request, and the shared client carries no credential. The JVM's default proxy selector is read when the bean is built instead of on each download, which makes no difference for a proxy set through system properties at startup

### Fixed

- **CI is read again after the model call when the first reading held approval** (#853): the review reads the CI gate while the model call runs, and used that reading when it built the verdict minutes later. On `kart_backend#446` CI was read at 14:26:39, the last required check passed at 14:27, and at 14:33 the review still reported `Backend (Django tests)` as pending and ended `neutral`. When the first reading holds approval (a required check pending, failing or missing, or CI unreadable), the gate is now read once more after the call, through the same evaluation, and the verdict uses the new reading. A first reading that did not hold approval makes no second read. A green second reading approves and places no hold, so a `check_suite` event that arrived during the call finds nothing to revisit. A second reading that still holds places the #825 hold as before. When the two readings differ, an INFO line names the checks that held the first one
- **The summary call accepts a response with no `findings` node or no `summary` object** (#850): the summary response went through the review-batch parser, which since #805 refuses a root without a `findings` node. The pipeline takes only the summary from that call and builds the findings from the batches, so the rule protected nothing there. In production it refused about one summary response in eight, and each was retried at full price, often until all five attempts were used. Most of those responses also put the summary fields (`total_findings`, `overall_assessment`, `pr_purpose`, `file_summaries` and others) on the root with no `summary` object, so accepting the missing node alone would still have left the walkthrough at counts only. The parser now has a summary mode, chosen by the call's model lane. In it a root without `findings` reads as an empty list, and summary fields on a root without a `summary` object are collected into one under the field names of the `Summary` record. A root that has a `summary` object keeps it and ignores fields beside it. Each case is logged once at INFO with counts. Review batches still refuse a missing node, since there it can mean findings that never arrived, and `/describe`, `/add-docs`, `/improve` and `/generate-tests` use their own parsers
- **A summary call that fails every retry leaves a counts-only summary and keeps the review** (#851): the summary call runs after every batch has succeeded and been billed. Two of its failures were handled, a response cut at the length cap and a refusal at the token spend ceiling, and both kept the findings under a counts-only summary. Any other failure after the retries, such as a response the parser refused five times, a timeout or a connection reset on the last attempt, failed the whole review and dropped the paid findings. One 503-file pull request lost 16 reviews this way in 30 hours, $3.68 of findings, and collected 17 "review could not be completed" comments. Those failures now take the counts-only path as well, including on the lane whose only call is the summary. It is logged at WARN with the session id, attempt count and finding count, and the posted review says the summary could not be generated: in a banner of its own when no file was left out, and in the partial-review banner, the check-run summary and the delta comment when one was. An interrupted call still ends the review, and a head-moved signal is not caught here
- **A length stop with no content is repeated once with reasoning off** (#839): a streamed review call that ends with `finish_reason=length` and an empty body spent its whole output allowance on reasoning and never started the answer. Three production reviews in a row failed this way at `AI_REASONING_EFFORT=max`, each billed for 65536 output tokens with nothing to show. The retry loop gave up on every length stop after one attempt, which is right for an answer that outgrew the cap and wrong for one that never began. Content length now tells the two apart. A stop with content keeps the salvage path and is not repeated. A stop without content is repeated once with `reasoning_effort=none` for that call, logged at WARN with the input and output token counts, and noted in the review's scope note. The repeat turns reasoning off in one step, because on the provider where this was measured the lower tiers reasoned about as long as the higher ones. The configured effort is unchanged for the next review, and a repeat that also hits the cap fails as before. The final summary call shares the loop and is handled the same way. The blocking verifier and reply calls do not stream through it and keep their fail-open handling
- **A streamed response without token usage is still metered** (#857): `OtelObservabilityListener` read `ChatResponse.tokenUsage()` without a null check. An OpenAI-compatible stream can end without its usage chunk even when the request sets `stream_options.include_usage`, and production saw that twice in four minutes during one review. The listener threw a `NullPointerException`, which langchain4j logs and ignores, and the rest of its work for that call was skipped: the token spend ceiling from #499 never counted the call, and neither the session's tokens, cost and duration nor the duration and cost metrics were recorded. The listener now records what it has. The ledger gets the counts as reported and counts a missing one as 0, the session row gets the call's duration and model with a missing count as 0, and the duration and cost metrics are recorded. A count the provider left out adds no token histogram sample or span attribute, so it does not drag the distribution toward 0, and usage that carries only one of the two counts is handled the same way. The first such call in a process is logged at WARN, since the ceiling cannot see its tokens. A response with no model name falls back to the model the request named; with no pricing configured, a null name used to throw in the missing-pricing warning
- **A file GitHub sent no content for is disclosed and holds approval when budgeting is off** (#785): #783 gave files without a patch their own disclosure, but only on the budgeted path. With `max-input-tokens=0` the planner packed such a file as reviewed, the plan carried no list of them, and the verdict's legacy path did not read file classes from the plan. A binary file, or a text diff too large for GitHub to show, was never disclosed and never held approval, so the bot could approve a pull request containing a file it had not read. The check now runs before the budget branch, the unbudgeted plan carries the list, and the legacy path adds these files to the line-cap count and names them in the budgeted path's wording. The line-cap count, which that path knows only as a number, keeps its own sentence next to the named files
- **A repository without a config file is read as having none again** (#836): #481 kept a 404 out of the transient-failure path by catching `NotFoundException`, but the REST client never throws that. Its 404 is a `ClientWebApplicationException` with the status on the response, so every review of a repository without `.github/thrillhousebot.yml` fetched both file names, logged three warnings that the config could not be read, and never cached the result. The status now decides: a 404 from any `WebApplicationException` means no config and is cached as before, and any other status is a failed read that is tried again on the next review
- **A 403 whose throttle wording is not recognized is logged** (#784): both checks on a refused write, whether it is a throttle worth repeating and whether it is the content-creation block the 30-second floor is sized for, match specific phrases, and a body worded differently matched neither. A missed block lost the floor and spent the budget on 5, 10 and 15 second waits. A missed throttle failed on the first refusal without a repeat, and the generated content was lost. Neither case logged anything. The headers GitHub documents (`retry-after`, `x-ratelimit-remaining: 0`) are now read first and decide the class by themselves, and the wording is only the fallback for a 403 with neither header, which is how GitHub documents a secondary limit. The phrase list adds only wording GitHub is known to send: the `secondary-rate-limits` anchor of the `documentation_url` those responses carry, and the `Request quota exhausted` primary-limit sentence. A 403 that still matches nothing but mentions a rate limit, blocking or abuse is not retried, and is logged at WARN with its body. A throttle that names a block in unknown words is logged at WARN once per call, since its wait goes out without the 30-second floor. New wording can then be added from what GitHub actually sent
- **The write pacer ships with the 90-second ceiling its test pins** (#830): `GitHubWritePacer.DEFAULT_MAX_WAIT` is 90 seconds and a test pins it to `GitHubWriteRetry.TOTAL_BUDGET`, but the packaged bot reads `thrillhousebot.github.write-max-wait`, which still shipped as 60 seconds after #723 raised the budget. The test checked a value production never used, and a caller could give up its pacing slot 30 seconds before the backoff would have. The property, `.env.example` and the README default are now 90 seconds, and the test also reads the shipped property
- **A coverage artifact with the HTML report next to `jacoco.xml` is read, and a refused one is disclosed** (#813): the archive reader counted every file toward the 512-entry cap, including the ones that cannot hold a report. Uploading all of `target/site/jacoco/` (one `.html` per class plus the stylesheet, images and script) went over the cap on a project with a few hundred classes, and the artifact was refused with a DEBUG line as the only trace. Only `.xml` entries count toward the cap now. Every other entry is still read through in full against the 128 MB budget from #789, so the decompression bound is unchanged. A refusal is logged at WARN with the counts, and the review's scope note says the coverage artifact was not read and why. This applies only when `thrillhousebot.review.patch-coverage.enabled` is on
- **Kotlin raw strings and Kotlin or Python triple-quoted strings are read by the file's language** (#814): since #791 `LiveCodeScanner` has taken the escape rule for backtick literals from the diff header, and it left two misreadings of `"""` documented because nothing else gave a hint. A Kotlin raw string ending in a backslash (`"""C:\Users\"""`) was read with Java's text-block escape, never closed, and blanked the rest of the hunk, so a wrong "runs serially" decline stood. A Kotlin or Python triple-quoted body that starts with a statement terminator and runs past its line was read as the closer of a literal opened above the hunk, so dispatch words quoted inside it overruled a correct decline. The file name now selects a per-file profile: `.kt` and `.kts` turn off the `"""` escape, `.kt`, `.kts` and `.py` turn off the closer rule, and any other file, or a fragment with no file name, is read as before. The profile is also taken from the `### path (…)` heading `ReviewDiffFormatter` writes above each file, because that is the text the re-check reads and a GitHub patch has no `diff --git` line. Until now the backtick rule from #791 applied only to a bare patch
- **The same input produces the same batch plan** (#604): the planner sized the shared prompt overhead from a live `fence(" ")`, and each fence carries a new 32-character random token whose token count varies: over 200,000 draws the two fence lines took 51 to 87 tokens. The diff budget moved within that range, the same pull request could batch differently on two runs, and tests with a small `max-input-tokens` failed about once in 1500 runs on unrelated commits (#586, then `DocGenerationServiceTest` on #596). The overhead is now sized from a fixed-width placeholder whose token alternates digits and letters, which costs one token per character and is the widest a random token can be. The prompt that is sent still gets a random fence. The estimate is off by at most that difference, toward a smaller batch
- **The on-demand commands no longer build a whole-PR diff they do not use** (#474): since #457 `/describe`, `/changelog`, `/improve` and `/generate-tests` send per-batch diffs planned from the file list, but `loadInputs` still built the `max-diff-lines`-capped diff of the whole pull request on every call, hundreds of kilobytes on a large one, only to check whether it was blank. It is never blank when the file list is not, so a pull request whose changed files were all ignored or pure renames passed the check, loaded its title, body and instructions, and stopped later on an empty batch plan. The command now checks the reviewable-file list and stops before fetching anything else when it is empty. The posted result is the same in every case. The `diff` field is gone from the shared `Inputs` record, where its meaning depended on the command that built it
- **The `:latest` gate ignores pre-release and floating tags and records its decision** (#733): `promote` found the highest release with `sort -V`, which ranks `v0.6.8-rc1` and `nightly` above `v0.6.8`. A repository with either tag would have treated a real release as older and skipped `publish-docs` and `bump-version` without a word, which is the silent miss #717 set out to end. Only `vMAJOR.MINOR.PATCH` tags are compared now, and the outcome (promoted, or held back and by which version) is written to the run summary and a notice annotation. A refused docs dispatch still fails the job. This repository has no such tags, so no release was affected
- **A truncation's concise-model flag is set together with its message** (#600): `AiResponseTruncatedException#implicatingConciseModel()` changed the flag and kept the message, which is how a summary truncation once told the operator to raise a setting its own flag said did not apply (#581). Since #595 both come from `ModelLane#truncation`, and the method had no production caller left, so it is removed. The javadocs of `TruncatedResponseSalvager#salvage` and `AiResponseTruncatedException` still said the blocking lanes keep no response body, which stopped being true when #592 put `Result#content()` on the truncation for those lanes. They now say every lane carries the text it received before the cut, and a null body means the call produced none
- **A test shows an empty server-sent event is skipped by the real streaming client** (#237): #237 is the older report of the exception #555 fixed in 0.6.0, where an event with no payload (a keep-alive comment, a bare `data:` or a blank line) reached Jackson on the event loop and was logged as `Uncaught exception received by Vert.x`. The report waited on an upstream fix that has not come: `OpenAiRestApi.OpenAiRestApiReaderInterceptor` in quarkus-langchain4j 1.13.1 matches 1.11.2 line for line and still passes the empty payload to the mapper, so the interceptor from #555 is still the fix. The new test runs the real `OpenAiRestApi` client against a loopback server that sends all three kinds of empty event between two real chunks. Both chunks arrive and nothing reaches the Vert.x handler. With the interceptor reduced to a pass-through, the same stream reports four uncaught mapping failures

### Security

- **The frontend's `sharp` override is raised to 0.35.4 for the libheif advisories** (#852): GHSA-rgj7-g3m4-5g8c covers `sharp` before 0.35.4, whose bundled libheif is affected by GHSA-g89c-p67h-r497 and GHSA-2jg2-4ch7-h545 (CVE-2026-84383). The override added to `frontend/package.json` in #423 pinned `sharp` to exactly 0.35.3, and an npm override replaces the range every dependent asks for, so Dependabot could not update it. The override is now `^0.35.4`. The dashboard is a static export with image optimization off, so `sharp` does not run in the shipped bot; the exposure was the frontend build
- Bumped `svgo` from 4.0.2 to 4.1.0 in `website/` (#835) for CVE-2026-84370 (high: `removeScripts` let executable links through namespace and control-character bypasses) and CVE-2026-84369 (medium: `removeScripts` left executable HTML inside `foreignObject`)
- Bumped `js-yaml` from 4.3.1 to 4.3.2 in `website/` (#840) for CVE-2026-84375 (high: `maxTotalMergeKeys` did not limit the CPU spent on empty merge sources)
- Bumped `smol-toml` from 1.7.0 to 1.8.0 in `website/` (#843) for CVE-2026-85730 (high: denial of service on malformed TOML)
- Bumped `baseline-browser-mapping` from 2.10.37 to 2.11.22 in `frontend/` (#841) for CVE-2026-45819 (medium: the process exits on invalid input). This and the three `website/` packages run only when the docs site or the dashboard is built, and none of them is in the bot image

### Dependencies

- Bumped Quarkus from 3.39.1 to 3.39.2 (#844)
- Bumped `spotless-maven-plugin` from 3.10.1 to 3.10.2 and `sonar-maven-plugin` from 5.7.0.6970 to 5.8.0.7211 (#846), and `spotbugs-maven-plugin` from 4.10.4.0 to 4.10.4.1 (#849)
- Bumped the website docs group: `astro` 7.2.10 to 7.3.1, `@astrojs/starlight` 0.41.10 to 0.42.0 and `starlight-links-validator` 0.25.3 to 0.26.0 (#848)
- Bumped the frontend npm group: `@testing-library/user-event` 14.6.6 to 14.6.7, `@types/node` 26.4.0 to 26.5.0 and `@types/react-dom` 19.2.5 to 19.2.7 (#845), and `vitest` from 4.1.11 to 5.0.0 (#847)

## [0.6.7] — 2026-09-07

Two production reviews drove this one: a pull request that was approved after most of the model's answer was thrown away, and one that was pushed to while under review and lost every finding to the push. The rest is hardening found by auditing the merged pull requests and by dogfooding the repository configuration. No configuration changes; upgrading is a redeploy. The one behaviour a deployment may notice is that `ignored-files` globs now match the way the documentation always said they did, so a pattern that was silently doing nothing starts excluding files.

### Fixed

- **A review response split across two JSON documents is read whole, and a response that was not read whole is not approved** (#805): a reasoning model answered with prose, then an object carrying the summary, then a fenced second object carrying the findings. `readTree` returns after the first complete value and ignores the rest, so the second document was dropped with no log line, the root had no `findings` node, that read as an empty list, and the pull request was approved with 0 findings. The finding dropped in the observed run was a public-endpoint 500 on a registration path. The parser now reads every JSON object in the response and merges them: findings append in document order, an identical finding is kept once, and every other field keeps the first non-null value. One warning records how many documents and characters lay past the first. A closing sentence after the last document is discarded with a warning that says how much was dropped; a further document that is cut or malformed fails the response as malformed, so it is retried instead of approved from a partial read. A root with no `findings` node at all is a format failure for the same reason. Only an explicit `"findings": []`, which both prompts ask for, is a clean review
- **A run that stands down for a moved head hands its verified findings to the run that replaces it** (#806): #704 made a review whose head moved abandon its post, since the coalesced run for the new head re-reviews in its place. That run's findings went with the post, and nothing about the replacement's fresh pass guaranteed it would find them again. On a pull request pushed to three times while under review, runs with four and two verified findings were discarded and the only outcome that reached GitHub was an approval from the one run that found nothing. The superseded run's verified findings are now folded into the round the replacement reports on: the model is asked to confirm or resolve each one against the new head, a finding whose code the push removed is closed by the vanish pass, and one the model confirms holds the verdict at its verified severity. The hand-off is keyed by pull request, released only to the review of the head that displaced the run, taken once and capped, so it cannot leak across pull requests or accumulate across pushes. The count carried is logged at WARN and named in the summary's review-scope note
- **Walkthrough rows go to the files the model summarized** (#804): the Changed Files table rendered the first 20 files in GitHub's alphabetical order while the model summarized the 20 files it judged mattered, and the two lists were only intersected. #477 made the caps equal, which guarantees a fillable row only while the whole change set fits in the table; on a 148-file pull request the overlap was one file, 19 rows read "Not summarized" and the summarized views, auth and service files sat behind the "…and 128 more" note. The summarized files take the rows now, in diff order, and the remaining rows fill from the rest of the change set; the rollup count is unchanged. Only a changed file can be a row, so a summary naming a path outside the diff creates none. Both prompts now say an entry names one file and never a directory, after the same response spent an entry on `billing/`
- **Per-repo and deployment ignore globs match the gitignore syntax they are documented as** (#481): the matcher was raw Java NIO globs, under which the common idioms matched nothing. `build/` matched no file at all, a bare `vendor` matched only a file literally named that, `*.lock` matched only a root-level lockfile, and a leading `/` compiled to an absolute path that could never match. Each of those failed open: a path the repository asked to exclude was sent to the model anyway, with no warning at any log level, because a pattern that compiles and matches nothing is indistinguishable from one that had nothing to match. Declared patterns are now normalized to gitignore's reading (anchored when they carry a `/`, at any depth when they do not, a trailing `/` meaning that directory's tree) before compiling, `!negations` are dropped with a warning instead of compiling to a literal `!` file name, and the shipped default list is pinned by test to exclude what it always did. The deployment key and a repository's own list go through one matcher, so they cannot drift apart
- **A declared ignore glob that matches nothing is disclosed** (#481): the review summary's scope note names the repository's globs that excluded no file in the pull request, so a typo or a wrongly shaped pattern is visible instead of doing nothing forever
- **A brace glob survives the scalar form of `ignored-files`** (#481): the scalar spelling is comma-split to match the environment-variable form, which cut `**/*.{js,ts}` in half; one fragment then failed to compile and the other became a matcher for a file named `ts}`. The split now ignores commas inside a brace group, and a brace that nothing closes is literal, so a truncated alternation costs its own entry and not every entry after it
- **A duplicate key no longer discards every setting in the file** (#481): one repeated line threw out of the whole parse, far wider than the parser's per-entry rule that one bad entry costs only itself. It is warned about and read with YAML's usual last-one-wins reading
- **YAML anchors, aliases and merge keys are resolved** (#481): jackson-dataformat-yaml never runs snakeyaml's composer, so `*common` arrived as the literal string `common`. An aliased ignore list became a glob for a file called `common`, and an aliased scope path became a short literal that passed every check and was rendered into the review prompt as the repository's rule for those files. The document is loaded through snakeyaml's own loader now, which also makes the nesting-depth and alias ceilings real; they were inert while their comments claimed protection. The alias ceiling counts uses, and a ladder of lists that each name the rung below twice stays under it while expanding to millions of nodes, so the parser also sizes what the aliases expand to and refuses a document past the code-point ceiling a spelled-out file could not pass
- **A transient GitHub failure is no longer cached as "this repository has no config"** (#481): `WebApplicationException` covers `ServerErrorException` (500/502/503) and the 403 secondary rate limit as well as 404, so a blip pinned the negative cache for a minute and every review in that window ran on the deployment ignore list alone. Only a real 404 is cached now; anything else runs on the global list for that review and is asked again on the next
- **Config-key definition files under an ignored path are no longer fetched or rendered** (#483): the definition sites the review pulls in for a documented config key come from a walk of the whole repository tree, and that walk was never handed the review's ignore globs; only the changed files that name the keys were filtered. A repository that excluded `config/` from review still had `config/application.yml` read and quoted into the prompt whenever a doc line mentioned a key defined there. The candidate files now pass through the same compiled ignore set as the diff, with the same gitignore reading
- **The patch-coverage report reader attributes correctly** (#483, #789): latent, since `thrillhousebot.review.patch-coverage.enabled` defaults to off, but each of these degraded to a wrong coverage signal that the prompt tells the model to treat as measured fact. One report entry was attributed to every same-named file across modules; only a unique report-to-path match contributes now. Coverage from a run that completed without succeeding was used as fact; runs are filtered on `conclusion` as well. A multi-module artifact kept only its first report; every one contributes now, and where two reports measure the same path their misses are intersected instead of unioned, so one module's misses are never charged to another module's file
- **A bound `callId` is registered under the lock that decides whether its session survives** (#763, #788): `ReviewSessionContext.bind` looked the session's in-flight set up with `computeIfAbsent` and added to it in a second step, outside the per-bin lock. A sibling batch of the same session finishing in between unmapped that set, the add landed on an orphan, and a live stream's usage callback was discarded as stale. Those tokens never reached the ledger, so the per-review spend ceiling (#509) under-counted and a review that should have degraded kept spending. Reviews run their batches on virtual threads, so this interleaving is the ordinary case. A single `compute` puts the add back under the lock
- **`LogSafe`'s documented reach is enforced by a test** (#764, #788): five rounds had found INFO logs splicing in a raw model-supplied value (a finding's title, a path, a suggestion) that the class javadoc said always went through the sanitizer, and each fix enumerated the sites someone had noticed. `LogSafeInvariantTest` derives the untrusted accessor names from the response records themselves and scans every log call in `src/main/java` for one used without `LogSafe`, so a field added to a response record or a log line added anywhere is covered as soon as it exists
- **Live code is told from quoted text by a lexical state machine** (#651, #791): `RebuttalContradiction` may only overrule a maintainer's "this runs serially" decline on code the revision runs, and it told the two apart with a character walk that toggled on any single quote plus one special case per shape the toggle got wrong. A dispatch named inside a block comment, a multi-line literal or after a `case 1://` label counted as evidence against a maintainer who was right, while a Java text block or C++ raw string holding an interior quote cut the line early and hid the dispatch after it. The walk is replaced by `LiveCodeScanner`: one delimiter table drives text blocks, triple quotes, raw strings, template literals with their `${…}` interpolations, block comments and backslash-continued strings, and the diff header decides whether a backtick literal escapes. It errs toward reading text as quoted, since firing overrules a human

### Security

- **Aggregate decompression of a coverage artifact is bounded** (#483, #789): the reader capped each entry but not the total. The next `getNextEntry()` inflates the remainder of a skipped entry, so a 16 MB artifact at the download ceiling reached roughly 16 GB of decompression per review, and a `pull_request` workflow that builds a fork's code lets a fork publish such an artifact under the configured name for the head under review. Every entry, directory-named ones included, is now drained through a counting copy against a 128 MB budget, and the archive is abandoned the moment the budget is blown. Latent until `thrillhousebot.review.patch-coverage.enabled` is turned on

### Dependencies

- Bumped Quarkus from 3.38.2 to 3.39.1 (#793, #799) and `quarkus-langchain4j-bom` from 1.12.2 to 1.13.1 (#794, #801)
- Bumped `spotbugs-maven-plugin` 4.10.3.0 to 4.10.4.0, `maven-compiler-plugin` 3.15.0 to 3.16.0, and `maven-surefire-plugin` / `maven-failsafe-plugin` 3.5.6 to 3.6.0 (#794, #801)
- Bumped the website docs group: `astro` 7.2.2 to 7.2.10, `@astrojs/starlight` 0.41.7 to 0.41.10, `@astrojs/markdown-remark` 7.2.2 to 7.3.0, `starlight-versions` 0.9.1 to 0.10.1, `mermaid` 11.16.1 to 11.17.2 and `sharp` 0.35.3 to 0.35.4 (#795, #802)
- Bumped the frontend npm group: `next` 16.3.1 to 16.3.4, `vitest` 4.1.10 to 4.1.11, `@testing-library/react` 16.3.2 to 16.3.3, `@testing-library/user-event` 14.6.5 to 14.6.6, `@types/node` 26.2.0 to 26.4.0 and `@types/react-dom` 19.2.4 to 19.2.5 (#796, #800)
- Bumped the actions group: `actions/setup-java` v5.7.0 to v6.0.0 (#798), `github/codeql-action` v4.37.7 to v4.37.9, `docker/setup-qemu-action` v4.2.0 to v4.3.0 and `actions/deploy-pages` v5.0.0 to v5.0.1 (#797, #803)

## [0.6.6] — 2026-08-24

Round-8 dogfooding drove this one. Three defects had the reviewer overruling a maintainer who was
right, or publishing an entry that argues against itself, and `/improve` shipped two suggestions that
break the code once applied. No configuration changes; upgrading is a redeploy.

### Fixed

- **`/improve` no longer proposes a change that fails to build** (#779): round-8 scoring caught two committable suggestions that break the code when committed. One inlined a mutated local into a Java lambda, which does not compile, because the local was the author's workaround for the effectively-final rule; the other replaced a C literal count with `sizeof(table)/sizeof(table[0])` on a fixed-capacity array, which compiles and then silently rejects every custom unit. The command now carries the buildability constraints `/generate-tests` was given in #590: a suggestion has to build and behave the same after commit, an element count is never derived from a fixed-capacity array's declared size, and a suggestion that deletes a local, guard or check has to say in its rationale why the deletion is safe
- **Quoted text no longer counts as evidence of concurrent dispatch** (#780): `stripLineComment` became quote-aware in #647, so a `//` inside a string literal stopped truncating the line and hiding the dispatch after it. The literal's own contents still reached the dispatch scan, so a log message, an error string or a test fixture that merely mentions `.submit(` or `.execute(` read as proof of live concurrency and overruled a maintainer whose "it runs serially" decline was correct
- **A serial pool whose count wraps onto the next line reads as serial again** (#781): added lines were scanned with their leading `+` diff marker intact, so a `newFixedThreadPool(1)` split across two lines arrived as `newFixedThreadPool(` followed by `+        1)`. The marker is neither whitespace nor a comment, the serial-pool exemption never saw the `1`, and a single-threaded pool registered as concurrent dispatch, overruling a correct decline for the second reason in this release
- **Entries that argue there is no defect are dropped** (#635, #782): the review prompt's self-check now states that a candidate which survives investigation as *not* a defect is discarded, since "I considered this and it is fine" is reasoning and not a reportable outcome. A deterministic backstop drops such an entry before the verifier call, which also keeps it out of the published review on the runs where verification fails open (#623). The backstop stays conservative: it reads only the description's concluding clause and requires an anchored shape, so a scoped denial ("no defect in the fast path") or an attributed one keeps the finding, and anything it misses still reaches the verifier
- **A file GitHub returned no content for is disclosed under its own reason** (#628, #783): a reviewable file with real additions and deletions but no patch text, which is what GitHub returns for a binary file and for a text diff too large to display, was folded into the budget-omitted list. The review then told the maintainer the file "exceeded the review budget", pointing at a knob that would have changed nothing. It is now named as its own class, with its own wording. This covers the budgeted path; a deployment that disables budgeting entirely is tracked in #785

### Security

- **CVE-2026-14456 is ignored in Trivy scans with the reasoning recorded** (#778): the advisory covers unbounded memory growth in OpenSSL's QUIC **server** listener, which exists only from OpenSSL 3.5. The base image ships the 3.0.x branch, which carries no QUIC server code, Debian has published no fixed package, and the bot runs no QUIC listener in any configuration

### Dependencies

- Bumped `jackson-bom` from 2.22.1 to 2.22.2, and Spotless from 3.9.0 to 3.10.0 with `google-java-format` 1.27.0 to 1.33.0 (#774)
- Bumped the website docs group: `astro` 7.2.0 to 7.2.2 and `starlight-links-validator` (#775)
- Bumped the frontend npm group: `next` 16.3.0 to 16.3.1 and `@testing-library/user-event` 14.6.3 to 14.6.5 (#776)
- Bumped the actions group: `github/codeql-action` v4.37.6 to v4.37.7 and `docker/setup-buildx-action` v4.2.0 to v4.3.0 (#777)

## [0.6.5] — 2026-08-18

The audit of 0.6.4 and a fix round on what it found. Most of the release is
the write path and what a review says about its own work: a credential the
bound severs is masked whole, a throttle is recognised from the body rather
than from the line the log gets, and a review stops arguing with a decline
the maintainer has already made twice. The Quarkus platform moves up a patch
to clear a Netty advisory. No configuration changes; upgrading is a redeploy.

### Fixed

- **A re-review converges on an anchor the maintainer has already settled** (#726): five rounds over essentially unchanged code each raised a brand-new lower-confidence item against the same thirty lines, and the rounds contradicted each other — one asked for wording rules to be widened, the next asked for them to be narrowed. Every item was novel by title and anchor, so previous-findings tracking never matched them and each cost the maintainer a manual disposition. Once two distinct findings on one `path:line` have been dispositioned, a further lower-confidence finding on that anchor is withheld and logged. A finding that posts inline is never withheld, so a high-confidence or critical claim on a litigated line still reaches the review
- **A description mismatch is stated outright rather than left hedged** (#718): a description gap collapsed onto a finding that the verifier then downgraded left the summary asserting a mismatch under a warning heading, while the only thing below it was a "verify before acting" item folded into a collapsed block and never posted inline. The model's own unhedged statement had been deleted in favour of a weaker surface. A gap now collapses only onto a finding published inline; when every finding it restates was downgraded, the gap stays a bullet. A downgraded finding still trims a walkthrough clause that restates it
- **A round names the findings it closed on a surface a default install posts** (#737): the names rendered only on the follow-up delta comment, which is off by default, and the other route was a reply on the resolved thread — which a finding that never got a thread does not have. Clearing such a finding therefore showed a bare count. The names now render on the review body, which is behind no flag. The bot does not read that section back as prior findings on the next round
- **An author-sized description cannot switch off verification of their own PR** (#736): the PR description reached the finding verifier with no length bound, and that call does no budget arithmetic. A description at GitHub's 65,536-character maximum measures about a third of the per-call budget as ordinary prose and over the whole of it as dense text, so an author could exhaust the call and have their own PR go unverified every round. The description now takes a tenth of the per-call budget, cut on a code-point boundary, with the truncation disclosed to the verifier so text it cannot see is not read as absent from the description
- **A crafted finding path cannot forge a log record** (#742, #755): model-supplied paths and titles reached warn and info lines uncollapsed, so a path carrying a line terminator could open what reads as a second log entry. The first fix collapsed with the ASCII six, which leaves NEL, the line and paragraph separators, NUL and the ANSI escape intact. Every log-destined value now goes through one collapse that covers the control and format categories and the space separators, so two values that differ only by an invisible character can no longer print identically
- **A throttle is recognised from the body, not from the line the log gets** (#732, #747): the retry decision read the same 512-character redacted string the log line uses, so whether a completed generation was retried depended on where GitHub put its message, and credential redaction could compress the wording away entirely. The log line keeps its cap; classification now reads the collapsed body bounded at 8 KB. The rate-limit headers that share that line are collapsed too, since they come from the same response
- **A review body its fallback rescued is no longer announced as lost** (#748, #756): the review body has the same shape #729 fixed for a finding — one piece of content with more than one route to the pull request — and was left ungrouped, so a throttled review post recorded a loss and the comment that then delivered the same body opened by saying it had never been posted. Its routes are now one delivery. A delivery opened for another pull request no longer hides the one enclosing it, so a route that lands still settles the delivery it belongs to
- **A credential the bound severs is masked, and ordinary text is not** (#746, #757): the body is cut before it is scanned, and the token shapes required ten value characters, so a token straddling the cut fell below every quantifier and reached the log with its first characters intact. The sigil is the discriminator, so the floors are gone. The JWT shape had been widened far enough to mask ordinary text — a hostname beginning `eyj` came out as `***.com` — and is now anchored to a token boundary and matched case-sensitively

### Dependencies

- Bumped the Quarkus platform from 3.38.1 to 3.38.2, which takes `netty-codec-http` from 4.1.136.Final to 4.1.137.Final and clears GHSA-8c42-7qj2-3j46 / CVE-2026-59903 (#769): Netty's CORS handler overwrote the `Vary` header instead of appending to it, so a shared cache in front of the service could key a response without the origin that produced it and serve it to another. The platform bump was taken in preference to a `netty-bom` override, which would have closed the advisory equally but left a pin to remove once the platform caught up

## [0.6.4] — 2026-08-16

Four defects the audit of 0.6.3 turned up, three of them in the write path
0.6.3 had just changed. A finding the file-level fallback rescued no longer
announces itself as lost, a content-creation block is outlasted however
GitHub words its deadline, an error body is bounded before it is scanned for
credentials, and a review can no longer report full verification over a
finding its audit never ruled on. No configuration changes; upgrading is a
redeploy.

### Fixed

- **A rescued finding is no longer announced as lost** (#729): the dropped-post accounting counted refused HTTP calls, but since #712 one finding has up to three routes to the pull request, so a throttle on the line-anchored route was remembered as a loss even when the file-level fallback then landed the content. The review body that followed carried "an earlier reply on this pull request was never posted — run the command again" directly above the finding it claimed to have thrown away, and counted two losses for one finding when both line-anchored routes were tried. The routes for one finding are now one delivery: a throttled route is held rather than remembered, a route that lands settles it, and only a delivery that ends undelivered is remembered, once. A write that genuinely fails every route is still announced
- **A content-creation block is outlasted however GitHub words its deadline** (#730): #722's floor applied only to a delay derived from headers, so an explicit `Retry-After` shorter than the floor was taken at face value — four attempts inside fifteen seconds against a block measured at seventy-two, which gave up sooner than the linear backoff it replaced. The floor now applies to the wait however it was derived. A `Retry-After` longer than the floor still wins outright, and a primary window that really is exhausted keeps its own reset instant
- **An error body is bounded before it is scanned for credentials** (#731): redaction ran over whatever the configured API host sent, and its JWT shape is quadratic — 160 KB cost nineteen seconds of CPU and 1.2 MB about eighteen minutes, spent on the review's own thread inside the failure path that exists to explain a failed write. The body is now cut before the scan. Bounding first narrowed what redaction covered, so the token shape was widened to match a token the cut split: everything after its first dot is optional, and the one shape left unmasked is a cut before that dot, which exposes the header's algorithm and type claims and no secret. The collapse also takes Unicode format controls, so a bidi override cannot reorder what an operator reads
- **Verification coverage counts only the verdicts the audit acted on** (#735): #710's fix shared the decision reader between the audit and the count but not the duplicate-id resolution — the audit collapsed duplicates first and read the survivor, the count filtered by label first and collapsed after. An id whose first verdict was unreadable was therefore kept unverified and counted as screened, so a review could still report full verification over a finding it never ruled on. Both now collapse through the same first-wins resolution

## [0.6.3] — 2026-08-15

Follow-ups from the round-7 dogfood corpus, on two surfaces: the GitHub write
path, and what a review says about its own work. A comment GitHub throttles is
now outlasted and its refusal explained, a finding whose inline comment cannot
land keeps a working review thread, and a review can no longer claim coverage
or closures its audit never made. The docs site also deploys itself on
release. No configuration changes; upgrading is a redeploy.

### Fixed

- **A comment GitHub refuses is outlasted, and the refusal reason reaches the log** (#722): the content-creation secondary limit was measured blocking for 72 seconds while the write retry's budget spanned 60, and both ways of deriving a delay without a `Retry-After` undershot it — the linear fallback summed to 30 seconds, and a stale `x-ratelimit-reset` yielded zero, spending every attempt while GitHub was still refusing. The retry now makes four attempts and floors a derived delay at 30 seconds during a content-creation block; an explicit `Retry-After` still wins outright, and a genuinely exhausted primary window keeps its own reset instant. Every rejection now logs GitHub's status and message at warning level, so a throttle is distinguishable from a rejected position — the round that motivated this left 29 rejections undiagnosable and blamed line anchoring for them. When the with-suggestion and without-suggestion attempts fail differently, both reasons are kept
- **A finding whose inline comment cannot land posts a file-level thread, not a bare bullet** (#712): the bullet carried no code context, no suggestion block and no review thread, and everything thread-dependent died with it — the finding could not be declined, a status note had nowhere to land, and clearing it acknowledged a count rather than a name. The suspected anchoring defect was ruled out: the same file and line posted successfully at the same commit, which is what pointed to the throttle above
- **An overturned decline is disclosed on every review body, and a round names the findings it closed** (#713, #714): the note explaining that a decline was overturned on diff evidence rode only the no-new-findings body, so a round that also raised a finding dropped it, and a maintainer who wrote a considered decline could not tell whether it was read, rebutted, or missed. The note now rides the with-findings bodies too, above the partial-coverage banner. The resolved tally likewise names each finding it closed instead of reporting a bare count
- **Verification coverage counts only the verdicts the audit acted on** (#710): the coverage record asked whether some verdict carried a finding's id, but `apply()` acts only on `confirmed`, `downgraded` and `rejected` — a blank or unrecognized verdict falls open and the finding posts unscreened. Such findings were counted as screened anyway, so a review could claim full verification over a set it never ruled on. One decision normalizer now feeds both the switch and the count, and an unrecognized verdict counts as unverified, which errs toward an over-cautious clause rather than silence
- **The verifier sees the PR description it judges description-gap findings against** (#711, first part): a finding weighing the author's stated intent against the code had half its claim in material the verifier never received, and the verifier's own prompt tells it to reject a claim whose material is missing — so survival came down to whether the model noticed the absence. Five planted description-versus-code mismatches split three kept, two rejected, on identical grounds. The verifier now receives the PR title and description under the same untrusted-data fencing the reviewer uses
- **The docs site deploys itself on release** (#717): the `release: published` trigger in `docs.yml` has fired zero times in the repository's history, because the release is created with the workflow's own `GITHUB_TOKEN` and GitHub starts no workflows for events that token raises — every site deploy through v0.6.2 was manual. `release.yml` now dispatches the docs build against the release tag once the release exists, gated on `update_latest` so a patch cut on an older line does not republish the site; the job fails loudly when the dispatch is refused

## [0.6.2] — 2026-08-14

Follow-ups to the review threads on 0.6.1, plus the first piece of the release
chain automation. A review GitHub refuses is now diagnosed and preserved, a
review whose PR moved under it stands down for the run that replaces it, and the
decline re-check and injection-sink floor each close a further set of gaps found
by the dogfood corpus. No configuration changes; upgrading is a redeploy.

### Changed

- **The post-release version bump fails loudly** (#11): the release workflow's bump job branched on `gh pr create` succeeding or the PR already existing, and reported success for every other outcome, so a bump lost to a permissions or API error passed silently. It now distinguishes the three cases and fails the job on the third. `docs/RELEASING.md` describes the release flow end to end, including the one-time repository settings the bump depends on

### Fixed

- **A review post GitHub refuses is diagnosed, abandoned when stale, and never lost** (#704): a rejected review post logs GitHub's own response body, redacted and length-capped, so the cause is visible; previously only the status code reached the logs. A run whose PR head moved during the model call now stands down, recorded as a structured `HEAD_MOVED` skip with its check run concluded as skipped, because the coalesced run for the new head re-reviews and posts in its place. A summary-only review that GitHub definitely refused, meaning a response-carrying 4xx, falls back to posting the same body as an issue comment through the capped and paced write path, so the generation survives. An ambiguous timeout or 5xx still fails, since the review may have landed
- **Inline code spans in a decline are stripped delimiter-aware** (#697): the decline re-check scans backtick runs the CommonMark way, where an opening run of N backticks closes at the next run of exactly N. A span whose body carries a longer backtick run (`` `a``b` ``) or one line ending is now stripped whole, so quoted claim text can no longer reopen a correct decline. An unclosed run stays literal, and a length bound keeps a stray backtick from swallowing the reply
- **Mention-form commands follow the configured bot login** (#698): `TriggerDetector` builds the `@<bot> <command>` trigger patterns from `BotIdentity.mentionNames()`, so `@my-review-bot review` works on an install whose GitHub App runs under a custom login. The mention's `@` must open the comment or follow a non-word character, so an email local part never triggers a command. Slash forms and default-config behaviour are unchanged
- **The injection-sink floor closes four residual defeater gaps** (#696): "Nothing escapes parameterization" and "Nothing escapes; the sanitizer runs on render" are read as the mitigations they assert, so the floor no longer over-fires on them. A do-supported mitigation carrying an adverb ("does always escape") defeats the floor. A modal absence claim ("Nothing can sanitize the value") registers and floors at high. A comma-coordinated asserted mitigation ("Nothing escapes, but the sanitizer runs on render") defeats the floor, while its denial twin ("...but the sanitizer is disabled") still floors

### Dependencies

- Bumped the Quarkus platform from 3.38.0 to 3.38.1 (#706)
- Bumped `actions/attest-build-provenance` from 4.1.1 to 4.2.2 in the release workflow (#708)

## [0.6.1] — 2026-08-13

Fixes for defects found after 0.6.0 shipped, most of them during the audit of
that release's review threads. The largest: a review now discloses when its
finding verification did not run, and a GitHub read issued after the
installation token expired mid-review is retried with a fresh token instead of
failing the review. The docs and frontend dependency groups are also brought
current. No configuration changes; upgrading is a redeploy.

### Changed

- **Summary-surface deduplication derives each claim's word and phrase sets once** (#678): at claim construction rather than for every comparison pair. Deduplication decisions are unchanged

### Fixed

- **Token refresh heals reads, not only writes** (#626): every installation-token read (PR details, file and comment pages, check runs, statuses, workflow artifacts, GraphQL thread lookups) goes through the refresh seam #625 added for writes. A read that gets a 401 after the token expires mid-review is repeated once with a fresh token instead of failing the review
- **A review says when finding verification did not run** (#623): the second-pass verifier fails open by design, and roughly one review in three published findings it never screened, with nothing to tell them apart from a verified set. The posted review, the check-run summary and the follow-up delta comment now state when verification did not run, or covered only some findings ("verification covered X of Y"). Fail-open behavior and the verdict are unchanged
- **The clear directive follows the configured bot login** (#679): the `resolved` directive, its acknowledgements and the conversational-mention gate are built from `github.bot-logins`, so an install whose GitHub App runs under a different login can clear findings. The mention's `@` must open the comment or follow a non-word character, so an email address is not a mention; Unicode space separators are accepted inside a directive; and an invisible character cannot turn `resolved?` into a clearing order
- **Files whose review call failed get their own coverage reason** (#655): they are disclosed as "not reviewed because the review call for them did not complete" instead of being blamed on the diff budget, which matched neither the cause nor the remedy
- **The omitted-file count survives a summary degradation** (#659): on the legacy line-cap path, a review whose summary was shortened or skipped dropped the "N file(s) were omitted" count. Both now render
- **An unclosed quote no longer hides dispatch evidence** (#656): when a quote opener never closes (a Rust lifetime, an apostrophe in prose), the comment scan continues quote-aware past it, so a `//` inside a later closed string literal no longer truncates the line and a "runs serially" decline is still checked
- **A context-window rejection is not retried** (#622): the rejection is deterministic, so the call fails on the first attempt instead of paying for up to `max-ai-retries` identical requests. A multi-call review discloses the rejected batch's files and keeps the other batches' findings; a single-call review fails with a notice naming the cause and the `REVIEW_MAX_INPUT_TOKENS` knob to lower (default 48000)
- **The dashboard token test no longer assumes an en-US locale** (#661): it asserts the same `toLocaleString()` output the component renders, so it passes under any runtime locale
- **The injection-sink floor closes three defeater gaps** (#676): "Nothing sanitizes ..." counts as an absence claim, "does not prevent SQL injection" is not read as denying the sink, and a coordinator inside a conditional clause ("If, however, ...") no longer cuts the hypothetical span short and left its mitigation verb read as asserted
- **Dimension 7 carries its own external-producer boundary** (#680): an artifact whose producer is legitimately outside the diff (a base image, a release binary) is treated as unshown state to verify, not as a mismatch to floor, and the closing escape refers back to the same rule
- **`pr_purpose` is rendered through `MarkdownSafe.inline`** (#636): like every other model-supplied string in the summary, so a crafted purpose cannot inject headings, HTML, fences or table pipes into the posted comment
- **A backticked quotation cannot reopen a decline** (#652): inline code spans are stripped from a maintainer's reply before the decline re-check, so quoting a construct such as `` `executor.submit` `` is not matched as an assertion about the reviewed code
- **Format characters no longer defeat the whole-locator guards** (#654): a zero-width space, zero-width joiner, soft hyphen or BOM inside a range spelling (`src/A.java:1<U+200B>-3`) made `:1` read as a whole locator and cleared the wrong finding. Such characters now continue the line-number token and the finding is held
- **A digit-leading finding title clears the finding it names** (#653): `@thrillhousebot resolved src/A.java:1 — 2 call sites of ...` is the exact form the summary prints, but it read as a line range, so the finding stayed held and the maintainer was told the comment named nothing. The em dash followed by the finding's full printed title now clears it; any other spaced separator still reads as a range, and the ambiguous shape is acknowledged as ambiguous

### Dependencies

- Bumped the website docs-minor-patch group — `astro` 7.1.4 → 7.2.0 and `@astrojs/starlight` 0.41.4 → 0.41.7 — adding `@astrojs/markdown-remark` as a devDependency because Astro 7.2 no longer ships it with the new default Sätteri Markdown processor and the site's `remarkInclude` plugin still runs on the unified pipeline (#658, #689)
- Bumped the frontend npm-minor-patch group — `next` 16.2.12 → 16.3.0 (fixes CVE-2025-13465 in its vendored lodash), `@testing-library/jest-dom` 7.0.1, `@testing-library/user-event` 14.6.3, and `@types/node`, `@types/react`, `@types/react-dom` patches — recasting the partial API mocks in the costs and tokens page tests through `unknown`, which the Next 16.3 production type check now requires (#662, #689)
- Bumped `typescript` from 6.0.3 to 7.0.2 in the frontend (#369)

## [0.6.0] — 2026-08-13

On-demand commands for improving a PR and generating tests, per-repository review
configuration, and cost controls that bound what one review may spend. Review
accuracy work concentrates on the verifier and on saying plainly when a file was
not read.

### Added

- **`/improve`** (#452): reads the whole change set under the token budget and posts committable suggestions for improvements a review would otherwise only describe. On by default; disable with `REVIEW_IMPROVE_ENABLED=false`
- **`/generate-tests`** (#461): proposes tests for the code a PR changes. On by default; disable with `REVIEW_GENERATE_TESTS_ENABLED=false`
- **Per-repository ignore patterns** (#51): a repository can declare its own ignore globs in `.github/thrillhousebot.yml` under `review.ignored-files`. The effective set is the union of the deployment list and the repository's, so a repository can remove files from review scope but cannot restore one the deployment excludes. The file is read from the default branch and cached for five minutes. A missing file, invalid YAML, an unexpected shape or an uncompilable glob is logged and skipped, leaving the deployment list in force. Set `THRILLHOUSEBOT_REVIEW_REPO_CONFIG_ENABLED=false` to disable
- **Path-scoped review instructions** (#460): `.github/thrillhousebot.yml` can attach review guidance to path globs, so an API surface, a migration directory and a test tree can be held to different rules
- **Per-review token spend ceiling** (#509): `REVIEW_MAX_TOKENS_PER_REVIEW` bounds the tokens one review may consume across every AI call it makes, counting retries, the finding verifier and the summary call. Once reached, remaining batches are disclosed as not reviewed and the summary degrades to counts. `0`, the default, keeps the previous unbounded behaviour
- **A `concise` model binding for fixed-shape calls** (#507): the summary, the finding verifier and maintainer replies run on their own model with their own response cap, `REVIEW_CONCISE_MAX_OUTPUT_TOKENS` (default `8192`), so they no longer share a cap sized for batch review output
- **`separate-output-budget` per-model flag** (#496): declares whether a provider bills completion against the same window as the prompt, which the input-budget arithmetic needs on shared-window providers
- **Patch coverage in the review context** (#467): when a PR's CI publishes a coverage report, the changed lines it does not cover are given to the review, so untested new code can be named as such. Off by default; enable with `REVIEW_PATCH_COVERAGE_ENABLED=true`
- **Config-key documentation checks** (#109, #450, #465): the review reads a documented config key's real definition out of the repository and reports documentation that is incomplete, such as a missing default, an unstated unit, or an undocumented sibling key
- **Producer-to-consumer tracing** (#117): a change to a shared record or payload shape is followed to the code that reads it, so a field renamed or narrowed at the source is reported against the consumer that still expects the old shape
- **Decline re-check** (#453): when a maintainer declines a finding, the stated reason is checked against the reviewed code before the finding is recorded as justified. It stays open one more round only when the code contradicts the reason. `REVIEW_DECLINE_RECHECK_ENABLED=false` restores the unconditional close
- **Clearing a finding that has no review thread** (#553): a finding raised below the inline-posting bar has no thread to reply on, so commenting `@thrillhousebot resolved path/to/File.java:42 — <title>` on the PR closes it. A question (`resolved?`) is not treated as a directive, and a directive naming no location is answered as such
- **Follow-up delta comment** (#459): a follow-up review can post a short summary of what changed since the last one, listing new, resolved and still-open findings. Off by default; enable with `REVIEW_FOLLOW_UP_SUMMARY_ENABLED=true`
- **Salvage of a length-capped response** (#511): findings completed before a response hit the model's length cap are kept. Previously the whole response was discarded
- **Large-PR notice** (#466): a large PR whose review produced no inline finding now says so explicitly. Off by default; enable with `REVIEW_LARGE_PR_NUDGE_ENABLED=true`, with `REVIEW_LARGE_PR_NUDGE_MIN_FILES` and `REVIEW_LARGE_PR_NUDGE_MIN_CHANGED_LINES` setting what counts as large
- **Write pacing for GitHub calls** (#597): `GITHUB_WRITE_MIN_INTERVAL` (default `1s`) spaces comments, review comments, thread replies and reviews across the process so a burst does not reach GitHub's secondary rate limit. `GITHUB_WRITE_MAX_WAIT` (default `60s`) caps how long one caller waits

### Changed

- **`/describe`, `/changelog` and `/add-docs` are planned as token-budgeted batches** (#463, #469): these commands no longer render one call capped by `REVIEW_MAX_DIFF_LINES`, so a large PR is covered whole. `REVIEW_MAX_DIFF_LINES` now applies only to the remaining single-call renders, which are replies, base comparison, and review with budgeting disabled. The commands added in this release, `/improve` and `/generate-tests`, are planned the same way from the start
- **The summary is grounded in the whole change set** (#335): the summary call is given the authoritative file and line totals and a directory breakdown, so a change spread across several packages is no longer described as a single-file edit when the input budget clamps the file list
- **Security severity follows the defect class** (#575): an unmitigated injection sink is held at high risk even when the surrounding context is only partly visible
- **Chat memory is disabled on every AI service** (#585): each call is stateless, so no round inherits context from an unrelated one

### Fixed

- **Oversized comments were rejected by GitHub** (#487, #503): comment bodies are capped at 65,536 characters and check-run output fields at their own limits, so an oversized review is trimmed and still posts
- **A file GitHub reported without patch text could crash a review** (#472, #551): null filenames reached null-hostile immutable collections. Such files are now counted and disclosed by name, and they withhold approval rather than passing as reviewed (#489)
- **A response cut at the length cap was retried at full price** (#495, #504): a length stop is detected on the blocking command paths and not retried
- **The finding verifier deleted correct findings** (#611, #612, #613, #614): all claims a withheld path licenses are refused, where previously only the first was, a second defect in the same hunk is filed as its own finding, an unmatched-quote finding is kept, and demonstrated sinks and standard-library semantics are carved out of the downgrade pressure
- **The previous-findings context grew without bound across rounds** (#615) and could crowd out the diff. It is now bounded to a share of the input budget
- **Walkthrough rows were missing their file summaries on large PRs** (#544), and a row without a summary now says why (#549)
- **One observation could be published on up to three surfaces of the same comment** (#596)
- **The heuristic failure-mode review dimension was inert** (#618): it was gated on a diff string that token budgeting leaves empty
- **`quarkus:dev` did not boot usable on a fresh clone** (#591, #620): the dev-mode schema is created at startup, and the README states the `.env` and PEM steps a fresh clone needs
- **An empty SSE frame failed the stream on the event loop** (#555). It is now skipped
- **Runtime image size and contents** (#561, #564): the native binary is no longer stored twice, the website is out of the build context, and the H2 driver is kept out of the runtime image

### Dependencies

- Overrode `nanoid` to `^3.3.17` in the `website/` and `frontend/` npm trees to clear GHSA-2v37-7h3g-55p8, in which a custom generator loops indefinitely when it is called with a size of zero. Every Astro and Starlight package reached the vulnerable 3.3.16 through `postcss`, which asks for `^3.3.16`, so the fixed 3.3.18 satisfies the range already declared and no direct dependency moves (#660)
- Bumped the Quarkus platform from 3.37.4 to 3.38.0 and `quarkus-langchain4j` from 1.12.0 to 1.12.2
- Declared `jackson-dataformat-yaml` explicitly. It was already on the classpath transitively and is version-managed by the Jackson BOM; reading a repository's own `.github/thrillhousebot.yml` uses it directly
- Bumped the frontend `next` to 16.2.12 and the dev-only `jsdom` to 30.0.1, with `@types/node` on a patch release
- Bumped GitHub Actions `github/codeql-action` to v4.37.6, `actions/setup-java` to v5.7.0 and `docker/login-action` to v4.6.0
- Bumped the Spotless Maven plugin to 3.9.0

## [0.5.0] — 2026-07-26

Review precision: confidence now decides where a finding lands, newly-added parsers and regexes are stress-tested for their own failure modes, and several classes of false positive are guarded at both the generator and the verifier. Operators gain configurable CI-gating and blocking strictness, structured skip reasons, and per-model generation parameters.

### Added

- **Mock-fidelity review check** (#111): when a PR changes tests, the review prompt compares stubs/mocks (`when`/`doThrow`/`doReturn`) against the real collaborator's contract when that definition is already in the provided material, and flags contradictions (e.g. a mock that throws an exception the real method swallows) at low/medium confidence instead of treating the green test as proof. Softens the related-tests framing that previously reinforced unfaithful stubs; the skeptical verifier gains a matching rule. Broader cross-file collaborator retrieval remains with #55
- **Structured skip transparency for automatic reviews** (#341): every path that skips an automatic review (draft, base-branch and label gates, `/pause`, rate window, duplicate webhook delivery, rejected dispatch) now emits a structured reason code — a `Automatic review skipped [reason=...]` log line, a `thrillhouse.review.skips` OTLP counter tagged with `reason` and `repository`, and per-reason counts on the dashboard summary endpoint (`skippedReviewsByReason`). README gains a "PR opened but no review posted" troubleshooting checklist
- **Bug-fix efficacy check** (#110): when a PR declares itself a bug fix (the PR-template "Bug fix" checkbox or a `Fixes/Closes/Resolves #N` reference), the review prompt now extracts the concrete failure trigger from the PR description and the linked issues' text (fetched best-effort, up to 3 issues) and verifies the change actually alters behavior on that trigger's path — a locally-correct fix that the stated trigger never reaches is reported as a finding instead of passing silently, and when the deciding code is outside the diff the verdict is held at low confidence as a verification request rather than approved
- **Finding feedback capture for the learnings pipeline**: records maintainer 👍/👎 reactions (and conservative "not useful" reply heuristics) on bot finding comments into a `finding_feedback` table, with per-repo aggregates on `GET /api/dashboard/feedback` and a documented data model/retention policy (`docs/FEEDBACK.md`). GitHub Apps have no `reaction` webhook, so reactions are polled via the Reactions API on review-thread replies and follow-up reviews. Feedback is permission-gated in both directions: only verified write-capable collaborators reacting on bot-authored finding threads are recorded, and `GET /api/dashboard/feedback` returns only repositories the authenticated user can access — so the endpoint cannot be used to enumerate activity on repos you are not a member of. Capture runs on a bounded executor that prioritizes newer findings and drops work rather than queueing without limit, and review logs no longer carry source-line contents at INFO. Precursor to cross-review learnings (#38); does not yet feed prompts (#324)
- **Adversarial failure-mode characterization for new heuristics** (#123): when a diff introduces parsing, regex, validation, or heuristic code — a `Pattern.compile`, a tokenizer, a normalize step, a scope window or threshold constant — the reviewer switches those hunks from happy-path reading into decision-boundary characterization: it synthesizes the inputs that probe the rule's edges (a lambda against a paren-counting regex, an NBSP against an ASCII whitespace class, a token inside a fenced code block against a "starts with" check, a present-but-wrong-shape value against a presence check), names them literally, and reports false negatives as well as false positives. The triggering input is absent from the diff by definition, so the verifier gains a matching exemption from the verbatim-quote rule — without it the quote requirement rejects this entire class. Findings land at low/medium confidence as verification requests, and a synthesized failure is only confirmed when the expected domain or contract is visible in the material — a contract-free probe stays a low-confidence verification request. Executing the synthesized inputs is #96. The trigger spans languages: explicit regex construction (Java, JS/TS, Python, Go, C#, Kotlin), JS/TS regex literals and `function`/arrow validators, declared parse/validate/tokenize members including package-private Java methods, and construction split across lines via a bounded, file-reset-aware window. It stays deliberately narrow so ordinary `substring`/`indexOf`/`trim`/`parseInt` code does not trigger it (dogfood: three review rounds on PR #114 returned "no issues" while human review found ~10 precision/recall defects in exactly this kind of code)
- **Configurable CI gating strictness for APPROVE** (#322): `REVIEW_CI_GATING` chooses how CI status factors into approval — `strict` (default) holds APPROVE while required CI is pending, failing, or unreadable; `warn` allows APPROVE but records the CI uncertainty in the summary and check run; `off` decides on findings alone
- **Configurable blocking strictness** (#323): `REVIEW_BLOCKING_STRICTNESS` sets when findings escalate to `REQUEST_CHANGES` — `balanced` (default: CRITICAL/HIGH at high confidence), `strict` (any CRITICAL/HIGH), or `lenient` (CRITICAL at high confidence only), so a repo can tune how loudly the bot blocks without editing prompts
- **Model generation parameters** (#64): `frequency-penalty`, `presence-penalty` and `seed` join the existing per-model settings under `thrillhousebot.ai.models.<model>.*`, sent on every chat call when set. `seed` makes a provider's sampling reproducible where supported, which is what lets the #113 eval corpus compare runs meaningfully

### Changed

- **Passing in-diff tests must exercise the claimed path before suppressing a finding** (#116): the review and verifier prompts no longer treat a green test in the same diff as automatic disproof. A test may invalidate (generator) or reject (verifier) a finding only when it demonstrably exercises the claimed path — asserting on the path's output and stubbing collaborators into the relevant state, not leaving them unmocked so a default bypasses it (and not with stubs that contradict the real collaborator — see #111). When that exercise cannot be shown from the provided material, confidence is lowered with an explanation instead of dropping the finding (dogfood: PR #99 approve-path test green because `getPullRequest` was unmocked)
- **Low-confidence findings post in the summary instead of inline** (#105): inline review comments are now gated on confidence — a low-confidence finding is listed in the summary body rather than anchored to a line. Uncertain claims still surface, but they stop occupying the position that reads as "this line is wrong", and they can no longer request changes on their own
- **Exact-arithmetic and "this test fails" claims are capped and hedged** (#97): a finding that rests on line-count, array-length, or index arithmetic the model performed by counting, or that asserts a specific test fails, is now capped at low confidence when nothing but counting backs it, and must be phrased as a verification request ("CI will confirm") rather than settled fact. The verifier gains the symmetric rule and rejects such a claim stated as fact with no execution or CI signal behind it — it cannot settle the question by recounting, being the same modality reading the same diff. The cap is evidence-dependent, not absolute: when an execution or CI signal in the provided material actually shows the failure, the finding keeps the confidence that evidence justifies instead of being forced low. Mirrors the existing "why would this test still pass" guard for the failure direction (dogfood: PR #84 produced a definitively-worded off-by-one — "the section is 7 lines, so 7 − 3 = 4 omitted" — against a test that passes as written, and the verifier re-did the same arithmetic and agreed)
- **Dual-gate merge policy for contributors** (#342): merging now requires both the static analysis gate and a ThrillhouseBot review, so neither signal alone can carry a change in. Affects anyone opening a PR against this repo rather than anyone running the bot
- **Wider default ignored-files patterns** (#52): `thrillhousebot.review.ignored-files` now skips far more generated and vendored output out of the box — `pnpm-lock.yaml`, `go.sum`, protobuf output (`*.pb.go`, `*_pb2.py`), minified bundles and sourcemaps (`*.min.js`, `*.min.css`, `*.map`), and the directories `node_modules/`, `dist/`, `build/`, `out/`, `.next/`, `vendor/`, `__pycache__/`, `.venv/`, `bin/`, `obj/`, alongside the previous lockfile/`pom.xml`/`target/` set. Less budget burned on artifacts nobody reviews. Worth checking on upgrade: the directory globs match by name, so a repository that keeps handwritten source under `build/`, `bin/`, `out/` or `vendor/` will stop having it reviewed — narrow the list per deployment if that applies to you

### Fixed

- **False parameter-nullability / precondition findings when the caller is outside the diff**: a finding could assert a method parameter may be null (or violates a precondition) and post at MEDIUM even when the only callers that supply the argument were unchanged and absent from the reviewed material — so nullability was assumed rather than demonstrated (a MEDIUM false positive on `DashboardAccessChecker.installedRepos` in PR #101 claimed `accountOwner` could be null while the unshown `checkAccess`/`evaluateAccess` callers already guarantee non-null). The reviewer now caps such claims to low confidence unless the calling code is present and shown to pass a violating value (or the changed signature itself declares a nullable contract such as `@Nullable` / `Optional`), and the verifier rejects them when neither the caller nor such a contract is in the material — with the PR #101 case embedded as an inline regression example (#107)
- **Findings survived a force-push that removed the lines they targeted** (#336): when a rebase or amend made a targeted diff hunk disappear, prior findings anchored there were still carried forward and re-reported against code that no longer existed. Presence is now re-checked against the current diff and findings whose anchors are gone are invalidated instead of re-raised
- **False injection and constructor findings on framework-idiomatic code** (#337): the reviewer flagged idiomatic framework usage as broken — most visibly a "missing no-arg/default constructor" on a CDI/Quarkus bean whose constructor is annotated `@Inject` (and the Spring `@Autowired` equivalent), where constructor injection is the documented idiom and needs no such constructor. The generator and verifier now recognise these shapes and refuse the claim rather than posting it
- **Duplicate CI-pending comment when the summary already listed the pending checks** (#334): a follow-up COMMENT review announcing pending CI could post alongside a summary that already enumerated the same checks, telling maintainers the same thing twice. The extra comment is now suppressed unless the summary did not actually post

### Performance

- **Pure renames no longer consume AI review budget** (#386): a rename with no content change contributes an empty hunk, so it was spending token budget while carrying no reviewable text. Renamed files are excluded from the reviewable diff (still passed to the related-tests and mock-fidelity context so test moves stay visible), leaving more of the budget for files that actually changed
- **Deduplicated work on the follow-up backstop hot path** (#135): the #118 backstop rebuilt the `DiffLineResolver`, re-parsed prior AI responses, and copied the status list more than once per review. Each is now built once and shared across the pass

### Dependencies

- Bumped the Quarkus platform group, the frontend npm-minor-patch group, `@testing-library/jest-dom` to 7.0.0, the website docs-minor-patch group, `dompurify` to 3.4.12, `svgo` to 4.0.2, and the GitHub Actions minor/patch group
- The docs site now requires Node 22 and pins PostCSS 8.5.23 and Sharp 0.35.3, so a clean `npm ci` on npm 11 resolves without known high-severity advisories

## [0.4.0] — 2026-07-12

Token-budgeted reviews for large PRs, per-model AI settings, a published docs site, and a few operator-facing controls (command ack reactions, an opt-in auto-review interval, missing-pricing visibility on the dashboard).

### Added

- **Hosted documentation site** at <https://devops-thiago.github.io/ThrillhouseBot/> — getting started, commands, configuration, providers, architecture, and contributing, built with Astro Starlight from `website/` and linked from the README. Repo markdown stays the source of truth via build-time includes. `install.html` on the site builds the GitHub App manifest from a typed-in hostname (Smee-aware), so first-time App registration no longer needs a local static server. Docs CI fails on broken internal links. The live site tracks GitHub Releases (not every push to `main`): versioned archives via `starlight-versions`, `current` labels the release being cut, and Pages deploys on `release: published`. Freeze a release with `cd website && npm run docs:archive -- <slug>` before starting the next version's docs
- **👀 ack reaction on commands**: the bot reacts 👀 to the comment that triggered any slash or `@mention` command as soon as the webhook is received, before pause/authorization gates and before the work finishes. The reaction is best-effort and bounded by `ACK_REACTION_TIMEOUT` (default 3s) so a slow GitHub API cannot delay the webhook `200`. Conversational `@thrillhousebot` mentions (no command word) get a reply, not a reaction
- **Per-PR automatic review rate limit** (opt-in): `AUTO_REVIEW_MIN_INTERVAL` / `thrillhousebot.review.auto-review-min-interval` spaces automatic reviews of the same PR by that duration — a push inside the window is skipped, even on a new head SHA. Off by default (`0`); use `/pause` to silence one PR without a global interval. In-memory per replica; manual `/review` bypasses and does not shift the window. Marking a draft ready (`ready_for_review`) clears the window so the PR is reviewed immediately
- **Whole-PR review for large diffs (token-aware, multi-call)**: big PRs are split into priority-ordered, token-budgeted batches (jtokkit estimates), each reviewed in its own call, then rolled up with one summary call. Every file is covered by some batch or listed by name as omitted — nothing is dropped silently. Normal-size PRs stay on one streaming call. Multi-call runs fan out batches on virtual threads and emit `review.batch` progress on the dashboard instead of a token stream. Settings: `REVIEW_MAX_INPUT_TOKENS`, `REVIEW_OUTPUT_BUFFER_TOKENS`, `REVIEW_MAX_AI_CALLS`, `REVIEW_TOKEN_SAFETY_MARGIN`; `REVIEW_MAX_DIFF_LINES` still caps single-call renders (on-demand commands, maintainer replies, base comparison, budgeting-disabled reviews) but not token-budgeted review calls (`0` disables the line cap)
- **Per-model AI configuration** under `thrillhousebot.ai.models.<model>.*`, keyed like the pricing map. `max-input-tokens` is the model input hard cap; the review budget becomes `min(REVIEW_MAX_INPUT_TOKENS, cap)` with a 128 000 default for models without an entry. `output-buffer-tokens`, `token-safety-margin`, `temperature`, `top-p`, and `max-output-tokens` can be overridden per model and are sent on every chat call when set. Entries are range-validated at boot. README and `.env.example` document the review knobs and `THRILLHOUSEBOT_AI_MODELS__*` env-var mapping for hyphenated keys
- **Missing model pricing is warned and flagged**: when `AI_MODEL` has no `thrillhousebot.ai.pricing.<model>.*` entry, the bot logs a warning (once per model per process) and sets `pricingMissing` on the session; the dashboard shows "no pricing" instead of `$0.000000`. Token counts are unchanged. Startup backfill clears the flag once pricing exists and cost is recomputed
- **Reasoning-effort control**: `AI_REASONING_ENABLED` (default `false`) and `AI_REASONING_EFFORT` (`none`/`low`/`medium`/`high`, default `low`) send OpenAI-compatible `reasoning_effort` on every AI call when enabled; when disabled, no parameter is sent and the provider default applies
- **Docker test image workflow** (`docker-test-image.yml`): manually build and push disposable JVM or native images for a branch or PR to GHCR (`test-sha-*`, `test-pr-*`, `test-branch-*` tags) without touching `latest` or release tags

### Dependencies

- Bumped the Quarkus platform (`quarkus-bom` and `quarkus-maven-plugin`) from 3.37.0 to 3.37.2, `quarkus-langchain4j` from 1.11.2 to 1.12.0, and `jackson-bom` to 2.22.1
- Pinned OpenTelemetry to 1.62.0 (overrides the platform-managed line for CVE GHSA-rcgg-9c38-7xpx)
- Bumped GitHub Actions `actions/cache` to 6.1.0 and aligned `actions/setup-java` pins across workflows

## [0.3.1] — 2026-07-02

A patch release of disclosure and correctness fixes found dogfooding v0.3.0: truncation is now disclosed on every surface (the formal review body, the check run, and the on-demand commands), the PR summary reports GitHub's authoritative totals, `/summary` regenerates a deleted summary comment, sequence diagrams render again, CI hold copy no longer mislabels checks as required, and the label reconciler sees every page of a PR's labels.

### Fixed

- **A truncated review with findings discloses the partial review in the body and check run**: on a truncated diff, a review that produced findings carried the truncation banner only in the PR summary comment — which is posted best-effort and only on first reviews — so if that post failed or was skipped, nothing on the PR said the review was partial. The formal review body now appends the partial-review notice whenever the diff was truncated (including when every finding anchored inline, where previously no body was posted at all), and the check-run findings caption discloses the omitted-file count alongside the counts (#338)

- **`/summary` regenerates a deleted summary comment**: the command gated on persistence state ("a review ever completed for this PR") rather than the live PR, so once the summary comment was deleted it could never be regenerated — and `/summary` logged that a summary "already exists" when none was present. It now checks the PR for the bot's own summary comment and, when it is missing, re-posts it (even on a PR that already carries a formal review, where the first-review gate alone would suppress it); it still no-ops when the summary is present. The log line and README wording no longer claim a summary exists when it doesn't (#297)
- **PR summary "Changes Overview" no longer undercounts files/lines**: the overview reported the file and line totals summed over the bot's *reviewable* file list — the ignore-glob-filtered subset — so a PR with any ignore-globbed file (e.g. a lockfile) showed fewer files and lines than GitHub's own totals, and the changed-files walkthrough's "…and N more file(s)" rollup was short by the same amount. The overview and the rollup now report GitHub's authoritative `changed_files` / `additions` / `deletions` for the PR (fetched from the pulls endpoint), while the walkthrough table still lists only the reviewable files. Truncation gating and disclosure are unchanged, and if the PR totals can't be fetched the summary falls back to the previous diff-derived counts (#298)
- **Mermaid `sequenceDiagram` in the PR summary now renders on GitHub**: the opt-in control-flow diagram (#181) could emit a sequence diagram that declared participants with flowchart bracket-label syntax (`participant O["ReviewOrchestrator"]`) and quoted its message text — a side effect of the "quote every node label, whatever the shape" guidance that had been added for flowcharts (#299). Bracket labels are a parse error in a sequence diagram, so GitHub silently dropped the whole diagram. The diagram prompt now scopes the double-quote rule to flowchart node labels and gives sequence diagrams their own syntax (`participant X as Label`, plain message text after the colon); as a defensive backstop the summary now drops — rather than posts — a sequence diagram whose participant/actor lines still carry a bracket label (#311)
- **`/describe`, `/changelog`, and `/add-docs` disclose a truncated diff**: the three on-demand commands run against the same size-capped diff as the review path, but silently dropped the omitted-file count — on a large PR they posted a description, changelog entry, or doc suggestions derived from a partial diff and presented them as complete. Each command's comment now ends with a partial-coverage disclosure naming the omitted-file count whenever files were dropped, reusing the review path's wording; nothing is appended when the diff was read in full (#296)
- **CI hold copy no longer calls checks "required" when the required set is unknown**: when branch-protection required contexts cannot be resolved, the bot fails closed and gates on every non-passing check — but the check-run summary and PR summary still described those checks as *required*, which branch protection never named. The copy now uses neutral "CI check(s)" wording in that mode and keeps the accurate "required" wording when a concrete required list was resolved; the gating behavior itself is unchanged (#302)
- **Label reconciliation sees every page of a PR's current labels**: the per-PR label budget was computed from the first page of the PR's labels only (GitHub paginates at 100), so a PR carrying more than a page of labels could have its budget undercounted and labels re-applied past the `max-labels` bound over successive re-reviews. The current-label fetch now walks every page, and a mid-walk fetch failure keeps the pages already read rather than discarding them (#304)

## [0.3.0] — 2026-06-30

### Added

- **`/describe` command**: ask the bot to generate or improve the PR title and description from the diff. It posts a suggestion comment the author can copy in — it never edits the pull request, so the author's own title and body are never overwritten. Respects the repository instructions file, is write-gated like the other paid commands, and honors a `/pause` (#35)
- **`/changelog` command**: ask the bot to draft a CHANGELOG entry for the PR from the diff, in the Keep a Changelog format (Added/Changed/Fixed/Security…). It posts a suggestion comment the author can copy into `CHANGELOG.md` — it never commits, so nothing is changed without consent. Respects the repository instructions file, is write-gated like the other paid commands, and honors a `/pause` (#62)
- **`/add-docs` command**: ask the bot to generate docstrings for undocumented changed symbols. It posts each as an inline `suggestion` comment on the symbol's declaration so the author applies it with one click (or, when the declaration can't be anchored as a committable suggestion, a note describing the gap with the drafted docs to add manually) — it never commits. Write-gated like the other paid commands, honors a `/pause`, and is on by default (turn off with `REVIEW_ADD_DOCS_ENABLED=false`) (#56)
- **Changed-files walkthrough in the PR summary**: the first-review summary comment now includes a table of the changed files with their change type, giving a quick map of the PR before the findings (#179)
- **Opt-in Mermaid control-flow diagram**: the PR summary can include a collapsible Mermaid diagram of the change's control flow, off by default and enabled per-deployment via `REVIEW_DIAGRAM_ENABLED` (#181)

### Changed

- **CI status resolves concurrently with the model call, with one fewer API request**: required-check resolution and CI evaluation depend only on the commit and base branch, not the model response, so they now run concurrently with the (blocking) AI call instead of strictly after it — the GitHub latency overlaps the model latency rather than stacking on top of it — and the base branch is carried on the review request, so the CI resolver no longer issues a separate `getPullRequest` just to read the target branch (#217)
- **Multi-line suggestions**: when a finding's fix replaces several consecutive lines, the bot now posts a multi-line review comment (`start_line`..`line`) so the GitHub suggestion replaces the whole range in one click, instead of anchoring to a single line and mis-applying the rest. The range is derived from the flagged code's position in the diff and falls back to a single-line comment when it can't be resolved (#71)
- **Config/IaC findings no longer suppressed**: the reviewer was high-precision but had weak recall on declarative diffs (Kubernetes/Helm manifests, Terraform, CI workflow YAML, Dockerfiles) — it would *consider* issues like over-broad RBAC, missing container hardening, token automounting, or a schema-invalid manifest and then drop them, because the SECURITY dimension named only application-code threats and severity was anchored on "will fail at runtime". The review prompt now names infra/config security classes, adds a config/IaC correctness dimension, and recalibrates severity so a change that fails schema/lint/CI validation — or that weakens a safety property the PR itself claims to add — is a defensible finding. Precision is preserved by the verifier (it still rejects config claims that rest on cluster/provider state not in the diff), not by blanket suppression (#238)

### Fixed

- **Check run concluded before the review was posted**: the orchestrator marked the check run `completed` with its final conclusion *before* posting the review and comments, so a transient failure while posting left a concluded — for a zero-findings PR, green `success` — check run with no review actually on the PR (branch protection saw green; the human saw nothing). The review and its comments now post first, and the check run is concluded only afterwards. A failure while posting takes the normal failure path — check run marked failed plus a retry notice — instead of being swallowed (#254)
- **A post-result failure no longer leaves a session stuck in progress**: after the review and its comments were on the PR, a failure in a later step — most importantly the session-completion persistence write — was caught and only logged, skipping the completion broadcast and leaving the session shown as perpetually running in the dashboard even though the review had posted. The completion now always runs and the session reaches a terminal state (#254)
- **Trimming the regression context no longer forces a "partial review"**: the truncation gate counted omitted files from the supplementary base↔head comparison as well as the PR diff, so a PR whose full diff was reviewed could still be held back from approval and labelled a partial review when only the extra regression context was trimmed. Only the PR diff's omitted files now gate the verdict (#234)
- **No crash on a prior review from a deleted account**: prior-review author checks dereferenced each review's author with no null guard, so a review left by a since-deleted GitHub account (serialized as `user: null`) threw a NullPointerException — failing the whole review (the first-visible-review check) or aborting the stale-pending-review dismissal partway, which left the bot's own pending review undeleted and could block the next review. Both checks now null-check the author, matching the sibling comment and summary checks
- **Findings that can't be anchored are always reported**: a finding whose line fell outside the current diff was dropped when other findings in the same review *did* anchor inline — they were only listed in the review body when none anchored at all. Such findings are now always reported in the review body, with their description, so a problem is never silently dropped just because a suggestion couldn't be placed (#215)
- **No more green ✅ over a held conclusion on a truncated PR**: the check-run title re-derived "all clear" by hand and omitted the truncation guard, so a clean PR whose diff was truncated showed a `✅` title over a `neutral` (held) conclusion. The title is now derived from the single verdict gate, so it celebrates only when the review actually approves (#234)
- **A truncated review no longer shows the all-clear celebration**: a clean review whose diff was too large to read in full is held to a comment, but the check-run summary and the PR summary comment still rendered the "no issues found" celebration, hiding that only part of the change was reviewed. Both now report a partial review (#234)
- **Unreadable CI status no longer allows an approval**: the CI gate works off the *offending* checks, and an empty list meant "nothing blocks". But when the Check Runs / Combined Status API threw or returned a null body, that empty list was indistinguishable from "CI all green", so a PR whose CI was actually failing or still pending could receive an APPROVE on a transient GitHub hiccup. An unread CI source now holds the verdict to a comment (findings still post, only the approval is held) and is disclosed in the summary, instead of being mistaken for green (#253)

### Dependencies

- Bumped the Quarkus platform (`quarkus-bom` and `quarkus-maven-plugin`) from 3.36.3 to 3.37.0 (#263), the frontend `@types/node` to 26.0.1 (#262), and the GitHub Actions `actions/checkout` (7.0.0), `actions/cache` (6.0.0), and `actions/setup-java` (5.4.0) (#265, #266, #267)

## [0.2.1] — 2026-06-24

A patch release of review-path correctness and robustness fixes. Most are matching and anchoring bugs — duplicate merges that mishandled severity, quote and line lookups that bound to the wrong place, and pagination gaps that truncated comments and reviews — alongside several approval-safety fixes (no approval after a failed file fetch, on an unknown CI state, or on a truncated diff), a stale "retry" notice no longer posted over a finished review, tolerance for malformed model JSON, and the commit-statuses permission that CI gating needs.

### Changed

- **One fewer review fetch per run**: the orchestrator listed a PR's reviews twice on every review — once to decide whether this was the first review, and again to dismiss any stale pending review the bot had left. Nothing creates a review between the two calls, so the second was redundant; dismissal now reuses the list already fetched. The saving grew once that fetch started paginating (see #219) (#74)
- **GitHub App permission — commit statuses (read)**: CI-aware approval gating reads a commit's combined status, which needs the App's commit-statuses permission; it was never requested, so the call failed and gating quietly fell back to gating on every check. Added `statuses: read` to `manifest.json` and `install.html` — which had itself drifted from the manifest, also missing `actions: read` and the `pull_request_review_comment` event. Existing installations must re-accept the updated permissions (#236)

### Fixed

- **Approval on a failed file fetch**: when `getPullRequestFiles` failed — a deleted PR, a rate limit, a transient error — the orchestrator caught the error, carried on with an empty file list, and could approve a PR whose diff it had never read. The failure now propagates to the normal failure path (check run marked failed, no approval) instead of being swallowed (#211)
- **Unknown CI state counted as passing**: the approval gate treated any check state it did not explicitly recognize as a success, so a `null` or unfamiliar status could let an approval through while CI was still unsettled. An unrecognized or pending state is now held as not-yet-passing and the bot waits (#217)
- **Stale "retry" notice after a posted review**: once the verdict was on the check run, a failure in a later step — applying labels, resolving threads, persisting the session — reached the same handler as an early failure and posted a "review could not be completed" comment over the review that had already gone out. The bot now records when the result is posted and takes the full failure path only for failures before that point (#220)
- **A truncated diff could still auto-approve, with no disclosure**: when a PR's diff exceeded the size budget the bot dropped whole files but carried on, and could post a clean approval whose summary reported the full file count without mentioning the omission. A truncated review is now held to a comment — never an approval — and the summary states how many files were left out (#234)
- **Findings lost when every inline comment was rejected**: on a follow-up review where GitHub rejected all of the inline comments — stale line numbers after a force-push, for instance — the bot posted nothing and the findings it had just computed were dropped. It now falls back to a single review body listing those findings (#215)
- **Pending bot review past page one never dismissed**: `listReviews` read only GitHub's first page of 30, so on a long-lived PR a stale pending review left beyond that page was never deleted, and the next review ran into GitHub's one-pending-review-per-user limit; first-review detection and the approval backstop read the same truncated list. It now walks pages of 100, bounded at 10 (#219)
- **Inline-comment fetch truncated to one page**: the inline review-comment fetch also stopped at the first 30, so on a busy PR follow-up de-duplication, `/resolve`, and the unresolved-thread backstop ran against a partial set — re-raising findings that had already been answered and leaving handled threads open. It now paginates, and the single-page variant was removed so nothing reaches for it again (#212)
- **Even-cluster merge downgraded severity**: when an even number of duplicate findings were merged, the bot took the lower of the two middle severities, so a finding could end up reported one level milder than it came in. The merge now keeps the more severe of the two (#213)
- **Distinct findings merged on severity and proximity**: the follow-up de-duplicator treated two findings as the same when they shared a severity and sat close together, even when they described different problems, so a nearby second finding could be dropped. A match now also requires the titles to be similar, with the content-overlap check kept as a fallback (#214)
- **Multi-line quote matched scattered lines**: a finding's multi-line quote counted as a full match as long as each line turned up somewhere in the diff, so a quote assembled from non-adjacent lines could anchor in the wrong place. A full multi-line match now requires the quoted lines to appear as a contiguous run (#216)
- **Line lookup bound to the wrong file on a suffix collision**: the `getLineText` fallback matched a path by suffix, so two changed files ending the same way — `foo/Config.java` and `bar/Config.java` — could resolve to the wrong one. It now resolves only when exactly one file matches, and returns nothing when the match is ambiguous (#218)
- **Model JSON with a raw control character failed the whole review**: the model sometimes emitted a literal tab or newline inside a JSON string value (verbatim code in a suggestion field), which strict parsing rejected, failing the attempt and forcing a full-cost retry. Raw control characters inside string values are now escaped before parsing, so both the review and the verifier tolerate them (#235)

### Dependencies

- Bumped `jackson-bom` to 2.22.0 to clear GHSA-5jmj-h7xm-6q6v / CVE-2026-54515 — a `@JsonIgnoreProperties` deserialization bypass — in the `jackson-databind` 2.21.4 the Quarkus platform manages; the 2.21.x patch fix is not yet on Maven Central (#244)

## [0.2.0] — 2026-06-21

This release makes the bot interactive and controllable from the PR — conversational replies, comment commands, context-aware labels, and configurable triggers — and hardens startup and the manual-review path.

### Added

- **Conversational replies**: a maintainer can `@thrillhousebot` anywhere in a PR thread — including as a reply to one of the bot's review findings — and the bot answers in context, pulling in the original finding, the surrounding diff, and the prior thread replies instead of having to re-run the whole review. An explicit `@`-mention is required; a bare reply on a thread (even the bot's own finding) does not pull it in. Replies are posted back into the same review thread (or as a PR comment for top-level mentions), gated to the same write-access/allowlisted users as a manual `/review`, and can be turned off with `REVIEW_CONVERSATIONAL_REPLIES_ENABLED=false`. Requires subscribing the GitHub App to the new `pull_request_review_comment` event (added to `manifest.json`) (#31, #202)
- **Comment commands**: drive the bot from a PR with `/help`, `/summary`, `/resolve`, `/pause`, and `/resume` (each also accepts the `@Thrillhousebot <command>` mention form). `/pause` silences the bot on a PR — skipping automatic reviews and conversational replies, and ignoring `/review` and `/summary` — until `/resume`; `/resolve` resolves the bot's open finding threads; `/summary` posts the PR summary if one was not generated yet. Every command except `/help` requires repository write access (#32)
- **Context-aware PR labels** (opt-in): the model is shown the repository's existing labels and picks the few that best describe the change. Off by default (`REVIEW_LABELS_ENABLED`); when on, it either posts a one-line suggestion comment or applies the labels (`REVIEW_LABELS_APPLY`), with optional creation of new labels (`REVIEW_LABELS_ALLOW_CREATE`) and a per-PR cap (`REVIEW_LABELS_MAX`, default 3). Labelling is best-effort and never blocks a review (#61)
- **Configurable review triggers**: narrow which pull requests are auto-reviewed — skip drafts (`WEBHOOK_SKIP_DRAFTS`), gate on labels (`WEBHOOK_REQUIRED_LABELS` / `WEBHOOK_EXCLUDED_LABELS`), and filter by base-branch glob (`WEBHOOK_BASE_BRANCHES` / `WEBHOOK_IGNORED_BASE_BRANCHES`); base-branch globs are gitignore-style, so `*` does not cross `/` — use `**` to span slashes (e.g. `dependabot/**`, or `**` alone for every branch). Defaults review every PR, matching prior behavior; a manual `/review` always bypasses the filters (#40)
- **Review on ready-for-review**: a draft PR marked "Ready for review" is reviewed immediately, pairing with `WEBHOOK_SKIP_DRAFTS` so drafts can be skipped until they are ready (#72)
- **Fail-fast configuration validation**: required configuration (`GITHUB_APP_ID`, `GITHUB_PRIVATE_KEY`, `GITHUB_WEBHOOK_SECRET`, `AI_API_KEY`) is validated at startup, and the app refuses to boot with a single message naming every missing or malformed value — including a non-numeric App id or a private key that is not valid PEM RSA — instead of failing later on the first webhook (#27)
- **Configurable bot identity**: the bot's own account login(s) are configurable via `GITHUB_BOT_LOGINS`, so loop protection, `/resolve`, summary deduplication, and follow-up finding tracking all keep recognizing the bot's own activity when the App is deployed under a different slug (#165, #201)
- **Reviewer flags single-page collection fetches**: the review prompt now has a pagination/truncation dimension, so a diff that lists a paginated collection (a GitHub REST endpoint or a GraphQL connection) and then consumes the result as if complete — searched, counted, iterated, or used to drive an action like `/resolve` — without walking every page is reported as a silent-truncation finding. The bot had been catching one such case while missing analogous REST and GraphQL ones (including in the same PR) because no dimension prompted the pattern; severity scales with what is dropped and confidence stays calibrated for the page-size assumption (#166)
- **Reviewer rejects refuted runtime-crash claims**: the review prompt now traces an alleged runtime failure (`NullPointerException`, index-out-of-bounds, and the like) from the enclosing method's entry down to the flagged line, and discards the finding when an in-diff guard makes that line unreachable for the claimed input — an earlier return/continue/throw, or a null/range check on a value derived from the flagged one. This removes a recurring class of confident false-positive crash findings the reviewer raised against code that already guards the condition (#112)

### Changed

- **Manual-trigger authorization is time-bounded**: the write-access check for a manual `/review` (installation-token mint + collaborator-permission call) now runs under a configurable timeout (`MANUAL_TRIGGER_AUTH_TIMEOUT`, default `5s`) on the webhook ack thread and fails closed if GitHub is too slow, so a degraded GitHub can no longer tie up a webhook worker past the delivery SLA (#92)
- **CI — actionlint guardrail**: workflows and the consolidated Trivy composite action are linted (including inline shell via shellcheck), with the release-gate scan path mirrored so it is validated on PR CI (#93)
- **CI — faster pipeline**: SpotBugs moved off the test job's critical path into the parallel lint job, the test job collapsed into a single Maven reactor, and the native build + image publish skipped for docs-only pushes to `main` (#170)
- **CI — SonarCloud scoping**: the Sonar scan runs only on `main` and same-repo pull requests (matching the SonarCloud community plan), and a `.dockerignore` keeps the Docker build context small (#165)

### Fixed

- **AI prompts dropped every context variable but the first**: each AI service (`PrReviewer`, `ReplyAssistant`, `FindingVerifier`) declared `@UserMessage` on a method *parameter*, which makes quarkus-langchain4j send only that parameter's raw value as the user message and never render the prompt template. So reviews ran on the diff alone — silently ignoring the repository instructions (`.github/thrillhousebot.md`), project stack, PR title/description, base comparison, related tests, and previous findings — the finding verifier audited candidates without the diff, and conversational replies saw only the maintainer's question with no diff, finding, or thread. Moved `@UserMessage` to the method so every `@V` variable is interpolated, and reduced `PromptTemplateEscaper` to marker-neutralization (its Qute unparsed-section wrapper was never stripped for data-bound values and corrupted any content containing `|}`). Added end-to-end and structural regression tests that pin the rendered prompt (#186)
- **Reviewer corrupted the marker-handling code it was reviewing**: the prompt-injection defense rewrote the diff-section delimiters (`<<<DIFF_START>>>` / `<<<DIFF_END>>>`) found *inside* the diff, so whenever the bot reviewed code that legitimately contains those markers — the escaper, the prompt templates, and any PR that edits them — it saw altered source. That produced false "contradictory assertion"/no-op findings and silently degraded review accuracy of exactly those files. Replaced the fixed delimiters with a per-review unguessable random fence around the diff (the "random sequence enclosure"/spotlighting defense) and now pass the diff byte-exact; the small prose context slots keep the lightweight marker-neutralization as defense-in-depth (#187)
- **Large PRs were silently truncated to 30 files**: `getPullRequestFiles` fetched only GitHub's default first page, so any PR with more than 30 changed files was reviewed — and described / changelog'd / replied to — on a partial diff, with no warning. It now paginates (100 files per page, bounded at 30 pages) so the whole diff is assembled before review (#190)
- **False "undefined / missing symbol" findings when the definition is just outside the diff**: a finding could confidently flag a variable, env var, import, or config key as undefined/unset when its definition sat in the same file a few unchanged lines outside the diff hunk's context window — GitHub serves only ~3 lines of context, so the definition was never in the reviewed material (a CRITICAL false positive on `release.yml` in PR #88 claimed `NEXT`/`TAG` were undefined when the step's `env:` block defined them). The reviewer now treats an unseen definition as unconfirmed rather than absent, and the verifier rejects an "undefined / missing symbol" finding only when the scope its definition would occupy isn't shown in the material (an unverifiable claim) — a genuinely missing symbol that the diff *does* demonstrate (e.g. the diff removes the definition) still stands (#192)
- **Approval gating ignored ruleset-based branch protection**: CI-aware approval gating resolved the required status checks only from *classic* branch protection, so a repository that protects its base branch with a repository/organization **ruleset** (the modern mechanism) silently fell back to gating approvals on every check instead of the actual required set. Required contexts are now unioned from rulesets and classic protection both (#178)
- **Duplicate "no issues, but CI pending" message on a clean first review**: when a PR had no findings but a required check was still pending or failing, the bot posted the held-back notice twice — once in the PR summary's CI-status table and again as a separate COMMENT review restating it. The redundant COMMENT review is now skipped when a first review is held back solely by CI; an unresolved prior finding, a follow-up review, or a `REQUEST_CHANGES` verdict still posts it (#175)

### Documentation

- **Repository review guidance**: added a dogfooded `.github/thrillhousebot.md` with GitHub platform facts and review heuristics for this codebase, so the bot stops repeating known false positives and primes recurring misses (#168)
- Documented the new v0.2.0 configuration keys in `README.md` and `.env.example` — review triggers, PR labels, conversational replies, `MANUAL_TRIGGER_AUTH_TIMEOUT`, and `GITHUB_BOT_LOGINS` (#165)

### Dependencies

- Bumped the Quarkus platform and Maven plugins, GitHub Actions (`actions/checkout`, `actions/setup-java`), and frontend packages (`undici`, `vitest`) (#151, #152, #153, #154, #155, #156)

## [0.1.1] — 2026-06-16

### Added

- **Webhook de-duplication**: redelivered webhook events are ignored within a configurable TTL (`WEBHOOK_DEDUP_TTL`), so GitHub redeliveries no longer trigger a second review of the same event (#20)
- **CI-aware approval gating**: the bot no longer posts a green approval while a PR's required checks are red or still pending — it waits for CI before approving. Requires the new `actions: read` GitHub App permission (#95)

### Changed

- **CI**: consolidated the seven duplicated Trivy scan + SARIF-upload steps across `ci.yml`, `release.yml`, and `security-scan.yml` into a single `.github/actions/trivy-scan` composite action, centralizing the pinned action SHA, Trivy version, `format: sarif`, and the `limit-severities-for-sarif` flag. The filesystem and image scans now apply `limit-severities-for-sarif` like every other scan (#12, #76, #82)
- **GitHub App permissions**: added `actions: read` to `manifest.json` (and documented in `README.md`), required to read workflow runs and check-suite status for CI-aware approval gating (#95)
- **Observability**: traces and metrics report the actually-configured AI provider instead of a hardcoded `deepseek` (#19)

### Fixed

- **Follow-up review tracking**: previous-findings tracking now survives a force-push or rebase. Findings are matched by their persisted code anchor rather than a raw line number, so still-open findings are no longer silently dropped or re-raised under a drifted severity, and the approve backstop replays every prior round (not just the newest), judges presence by content, handles unrecognized statuses, resolves path variants, and clears holds on a maintainer reply even for thread-less or null-title findings (#118, #129, #130, #131, #132, #133, #140, #143)
- **First-review summary**: a PR that was persisted but never reviewed still receives its first-run summary comment; first-review UX no longer keys off persistence state (#134)
- **Finding quote validation**: fabricated code quoted in a finding's _description_ is now caught (not just `suggestion_old`); the chained-call citation matcher spans nested parentheses; and the matcher tolerates wrapped lines, Unicode whitespace, and intra-literal spacing — so fewer real findings are demoted and fewer phantom citations slip through (#98, #106, #120, #121, #122)
- **Diff truncation**: oversized diffs are no longer cut mid-hunk in a way that dropped the closing code fence (#21)
- **Webhook delivery**: a dispatch failure no longer burns the dedup slot, so a manual redelivery is processed instead of being silently dropped (#89)

### Security

- **Manual triggers**: manual `/review` triggers are restricted to authorized logins (`manual-trigger-allowed-logins`) (#70)
- **Dashboard access control**: the dashboard fails closed when the GitHub App owner cannot be resolved; installation and repository access checks now paginate, so access is no longer mis-decided past the first page; and the repo-snapshot cache is no longer reused across a changed account owner (#17, #18, #91)

### Documentation

- Documented the new v0.1.1 configuration keys (`WEBHOOK_DEDUP_TTL`, `manual-trigger-allowed-logins`) (#94)
- Corrected the dashboard access section of the `README.md`, which still described the removed fail-open behavior (#90)

## [0.1.0] — 2026-06-12

### Added

- **AI-powered PR review**: analyzes diffs for correctness, security, regressions, comment consistency, and code quality
- **Multi-provider support**: OpenAI-compatible API — works with DeepSeek, OpenRouter, Alibaba Cloud, OpenAI, Ollama, and more
- **Click-to-apply suggestions**: inline GitHub suggestion blocks on PR review comments, applied with one click
- **Risk classification**: every finding tagged `critical`, `high`, `medium`, or `low`
- **Second-pass verifier**: drops or downgrades unverifiable findings before they are posted
- **Follow-up reviews**: tracks whether previous findings were addressed or justified across every prior review round
- **PR summary**: first-run summary comment with risk breakdown and key findings
- **Check runs**: pass/fail status for branch protection, alongside PR reviews with inline comments
- **Live dashboard**: Next.js UI with real-time WebSocket activity feed, cost analytics, token tracking, and session history
- **GitHub OAuth login**: secure dashboard authentication via GitHub App OAuth
- **OpenTelemetry observability**: traces, token histograms, cost counters, and latency metrics
- **Repository instructions**: reads `.github/thrillhousebot.md` (with Copilot/Claude/Agents fallback)
- **GraalVM native binary**: compiles ahead-of-time for fast startup (~50MB footprint)
- **Docker Compose deployment**: one-command setup with PostgreSQL
- **Container images**: multi-arch (linux/amd64, linux/arm64) UBI9-micro and hardened `-distroless` variants
- **Release pipeline**: semver tags, `:snapshot` / `:vX.Y.Z-<sha>-snapshot` main builds, cosign-signed images and tarballs with provenance attestations
- **GitHub App manifest flow**: `install.html` for quick app registration
- **`/review` slash command**: manual trigger for re-review
- **Zero-issues approval**: auto-approves clean PRs; celebratory message lives in the PR summary comment

### Changed

- **Review quality**
  - Findings that quote code absent from the diff are dropped; partially wrong quotes lose their suggestion and post at low confidence
  - Duplicate findings inside one review are merged (median severity, richest description)
  - Findings a maintainer answered on a prior round do not return on follow-up review
  - The verifier receives prior findings and rejects re-raises, cross-scope misattributions, and out-of-diff artifact claims above medium severity
  - Review prompts require verbatim quoting, both sides of consistency comparisons, convention-respecting suggestions, and one finding per defect
  - Review-quality probe (`docs/REVIEW_EVAL.md`) for scoring deploys against collected failure cases

### Fixed

- **Clean-review summary**: zero-finding reviews post the PR summary (with the Thrillhouse message inside it); the approval carries no separate body
- **Dashboard auth**: expired sessions redirect to login; valid sessions without repo access show an access-denied screen instead of looping back to login

### Security

- **Dashboard sessions**: opaque server-side session IDs in cookies — GitHub OAuth tokens never stored in the browser; 8h TTL; HttpOnly, Secure, SameSite=Lax
- **OAuth login**: dynamic authorize/callback parameters are URL-encoded; authorization codes must match a strict allowlist before token exchange
