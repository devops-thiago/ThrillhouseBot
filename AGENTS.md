# AGENTS.md

Engineering reference for anyone changing this code base, human or tool. It records the rules
that are easy to break without knowing they exist, where each pipeline stage lives, and the
alternatives that were tried and rejected.

- Product and request-flow overview: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
- Setup, PR bar, dual-gate merge policy, commit style, commit signing, eval corpus how-to: [CONTRIBUTING.md](CONTRIBUTING.md).
- Operator configuration: [docs/CONFIGURATION.md](docs/CONFIGURATION.md) (generated), the
  [README.md](README.md) feature sections, and `src/main/resources/application.properties`.

Paths below are relative to `src/main/java/dev/thiagogonzaga/thrillhousebot/` unless they start
with `src/`, `.github/` or a repo-root file. Classes and methods are cited by name; line numbers
rot.

**Keep this file current.** A PR that changes an invariant listed here updates this file in the
same diff.

## Build and verify

- **JDK 25 is required** (`maven.compiler.release` is 25 in `pom.xml`). An older default JDK fails
  with "release version 25 not supported"; point `JAVA_HOME` at a JDK 25 first.
- The local loop, in order:
  1. `./mvnw spotless:apply` (google-java-format; CI runs `spotless:check`).
  2. `./mvnw verify`: unit tests, the JaCoCo bundle line-coverage floor (0.80), and SpotBugs at
     `effort=Max` / `threshold=Low`. Restructure a SpotBugs false positive first; an exclusion in
     `config/spotbugs-exclude.xml` needs a justification comment.
  3. Patch coverage: `codecov.yml` sets the patch target to `auto`, so the bar is the project's
     current coverage (near 100%), not the JaCoCo floor. Treat every uncovered changed line as a
     failure. Files listed under `ignore:` in `codecov.yml` do not count.
- Dashboard changes: `cd frontend && npm ci && npm test && npm run build` (what the `frontend` CI
  job runs, plus `npm audit`).
- Docs-site changes (`website/`, or text inside the `docs:*:start/end` markers of `README.md`,
  `CONTRIBUTING.md` or `docs/ARCHITECTURE.md`, which the site includes):
  `cd website && npm ci && npm run build`. Links inside the included regions are absolute GitHub
  URLs because the site renders them out of repo context.
- Installer pages: `install.html` (offline, reads `manifest.json`), `website/public/install.html`
  (hosted, takes a typed bot host) and `src/main/resources/META-INF/resources/install.html`
  (served by the bot, uses its own origin, and takes its default GitHub address from `GET
  /api/install/github`). Each stays self-contained, so the `app-fields` and `github-fields`
  markup and the `manifest-options` and `github-target` scripts — which apply optional App name
  and split webhook/dashboard hosts and build the form action from user input — are copied byte
  for byte into all three; change them together. `node --test scripts/installer/install.test.mjs`
  (a step of the `frontend` CI job) fails when the copies differ.
- CI also runs Dependency Review, Trivy, SonarCloud (new issues fail the `test` job's scan step)
  and, when `pom.xml`, `src/main/**`, the native integration tests or the CI workflow change,
  the GraalVM native build followed by the `*IT` suite against the built binary (#671).

## Commit signatures

- The `main` and `release/**` rulesets require signed commits: GitHub must show every commit
  of a pull request as Verified. No CI job reports a missing signature; the pull request can
  end up blocked at merge time, after the checks and approvals are in (#1477, redone as #1482).
  A squash merge has let unsigned commits through before (#1484), so do not read a past merge
  as proof that the rule is off.
- The signature (`git commit -S`, or `commit.gpgsign=true`) and the DCO sign-off
  (`git commit -s`) are two requirements. Every commit needs both. Setup steps:
  CONTRIBUTING.md, "Signed commits".
- Before the first commit on a branch, check that signing is configured:
  `git config --get commit.gpgsign` prints `true`. With SSH signing (`git config --get
  gpg.format` prints `ssh`), `git config --get user.signingkey` must also print a key; with GPG
  that setting is optional, because Git falls back to the key matching the committer email.
  After committing, `git cat-file commit HEAD` must show a `gpgsig` header. Do not rely
  on `git log --format=%G?`: unless `gpg.ssh.allowedSignersFile` is set, Git cannot check an SSH
  signature and reports a signed commit as unsigned (`N`, seen with Git 2.43) or as uncheckable
  (`E`).
- A tool cannot make the signature without the contributor's key. When signing is not
  configured, stop and ask the contributor to set it up. Do not push unsigned commits, and do
  not pass `--no-gpg-sign` or turn `commit.gpgsign` off to get a commit through.
- To sign commits that are already pushed on a topic branch:
  `git rebase --force-rebase --gpg-sign <base-branch>`, then `git push --force-with-lease`. The
  push dismisses existing approvals (`dismiss_stale_reviews_on_push`).

## DCO provenance check

- The required `dco` job runs `scripts/dco/check.mjs` and its Node regression tests.
  Keep the job read-only. A matching trailer passes directly; the squash fallback
  needs an authenticated GitHub squash, the exact merged source PR, an identical
  reconstructed tree and certified original contributions. Email aliases require
  a verified same-author source sign-off. Both checked-range and source merges
  must be unchanged automatic merges or carry their author's certification; neither
  can hide uncertified conflict resolutions. Proofs run in an isolated temporary
  repository without local attributes or custom drivers. Try the default merge,
  then only the root `CHANGELOG.md` keep-both (`merge=union`) policy; either must
  reproduce the entire tree exactly, and the selected policy is recorded. Missing
  API or Git evidence fails closed.
- `DCO-Remediation: <full SHA>` in an authenticated, signed-off commit in the PR
  range certifies only commits GitHub associates with that same author. Never
  manufacture a certification or rewrite shared release history to pass DCO.
- Validator changes targeting a release branch also preflight the complete
  release range from `origin/main` in CI, not only the topic PR commits. Both
  evidence reports are uploaded; a missing base or incomplete proof fails.
- `scripts/dco/` is code-owner protected like the workflow that delegates to it.

## Workflow and release checks

- `scripts/workflows/policy.test.mjs` holds the workflows to their rules: actions pinned to one full
  commit SHA each, no Maven cache restored through a prefix every job shares or that no CI job on
  `main` saves, no cache saved from a pull request (CI and the test-image workflow), the
  test-image job with registry access running no build, `docs.yml` building only its own ref, and
  the release workflow working by digest inside the `release` environment. Change the workflow and
  the rule together, and say why in the pull request.
- `scripts/release/check-tag.mjs` decides whether a tag may be released: `vX.Y.Z`, a signed
  annotated tag from an account in `RELEASE_TAG_SIGNERS`, on `main`, matching `pom.xml`. The
  release workflow runs the copy on `main`, never the tag's, and its `verify` job builds
  nothing from the tagged tree. Every check fails closed.
- `scripts/upgrade/upgrade.mjs` upgrades a database that a released image created and used to the
  candidate image (#1376): old schema, seeded rows, then the candidate on the same database. It
  builds nothing and runs on images other jobs built: the JVM image in `docker-pr` for a pull
  request, the published native image in `upgrade-test` on `main`, and the digest about to be
  released in `release.yml`, where `promote` waits for it. `baselines.mjs` names the starting
  releases by digest, with the settings `docs/UPGRADING.md` says to add; the candidate must refuse
  to start without them and name them. What it judges is in `checks.mjs`, tested without Docker.
- The three suites (`release`, `workflows`, `upgrade`) run with `node --test` in the `frontend` CI
  job. `docs/RELEASING.md` lists the repository settings the release checks assume.
- A job that runs a pull request's build holds a read-only token and no registry login; it hands
  results on as artifacts. Pass workflow inputs through `env:` and validate them in the script.

## Package map

| Package | Owns |
|---|---|
| `webhook/` | The webhook entry (`WebhookEvents`, driven by the Quarkiverse GitHub App extension's route on `POST /api/webhook`; it owns the HMAC check), triggers and filters (`TriggerDetector`, `ReviewTriggerFilter`), dedupe, pause state, the comment commands (`CommentCommandService`), the `/help` limit for commenters without write access (`HelpReplyLimiter`) |
| `review/` | Everything between "a review was requested" and "the result is on GitHub": orchestration, context loading, prompt assembly, budgeting, the post-model finding chain, verdict, publishing, CI gating, follow-ups, the on-request commands |
| `review/ai/` | The LangChain4j layer: AI service interfaces and their prompt constants (`*Prompts`), streaming and retries (`AiReviewService`), parsing and salvage, the verifier, the token ledger, the call gate |
| `github/` | REST and GraphQL clients (plus hub4j through the Quarkiverse `GitHubClientProvider` for permission, membership, issue and file reads, and with a caller's installation token through `GitHubTokenReads` for workflow run, artifact, installation repository and label listings, and through `GitHubPullRequestReads` for pull request details, files, comparisons, contents and trees), app auth (`GitHubAppApi`, through the extension's application client), write pacing and retry (`GitHubWritePacer`, `GitHubWriteRetry`, `GitHubIdempotentRetry`), the throttle repeat of every call routed through `GitHubTokenRefresh.retrying` (reads and the writes without a backoff of their own; 401 swap and throttle backoff, 4 attempts, a named wait of 30 seconds or less plus a jitter of at most 20 percent of it or one second, whichever is smaller, #1848), instructions and repo-settings resolution |
| `dashboard/` | OAuth sessions, the WebSocket broadcaster, `ReviewSession` persistence, finding-feedback aggregates |
| `notification/` | The opt-in outgoing review-outcome webhook |
| `observability/` | The Prometheus endpoint, review-outcome metrics, and the OpenTelemetry resource's `service.instance.id` (`ServiceInstanceResource`: `HOSTNAME`, else a random id per start; `OTEL_RESOURCE_ATTRIBUTES`, comma-separated `key=value` pairs, overrides it) |
| `config/` | `ThrillhouseConfig` (typed config), `StartupConfigValidator`, the review executor, HTTP client, `ActiveModelSettings`, `BotIdentity` |
| root | `LogSafe` (log sanitizing) |

## Review pipeline map

| Stage | Where |
|---|---|
| Dispatch, per-PR serialization, coalescing, the per-PR window and the per-repository slots for automatic reviews, and the reviews those limits hold back | `review/ReviewDispatcher` (with `AutoReviewRateLimiter`, `AutoReviewSlots`, `DeferredReviews`, `DeferredReviewRelease`) |
| Top-level run: check run, context, plan, pipeline, verdict, publish | `review/ReviewOrchestrator` |
| Re-run, once, of the reviews a restart interrupted, and what they had posted (#1879) | `review/InterruptedReviewRerun` (timer), `review/InterruptedReviewCheck` (which ones), `review/InterruptedRounds` (stored result, settled before every review), `review/LeftOverCheckRuns`, over `dashboard/InterruptedSessions` |
| Tidying after a posted review (`REVIEW_HIDE_OUTDATED_ENABLED`, on by default): minimize the bot's superseded reviews, summaries, status notices and the roots of addressed threads GitHub would not resolve. Only the bot's own entries, never a delete; a new notice or acknowledgement is built from an opening there (a constant `NOTICE_OPENINGS` lists, or a function of the bot's name the hider matches under the installation's name and under `ThrillhouseBot`, which every notice carried before), or is pinned in a test | `review/OutdatedOutputHider.hide`, the last write step in `ReviewOrchestrator` and after the held approval in `CiHoldRevisit`, over `github/CommentVisibilityService` |
| Stand down before the first write: a chain of `review/PrePublishGuard`s run in order, first stand-down wins, shared consequences (skip counted, check run skipped) applied once. Order: head moved (#704, with the #806 carry-over), then a rejecting label gate (#1021). A new guard is added to the coordinator's list, not to the orchestrator. A head that moved while the context loaded (`ReviewContextLoader.StaleReviewException.headMoved`) gets the same consequences and is not a failure; it stashes nothing, and an entry it was due to take stays for the next review of the pull request (#1576; `SupersededFindingsCarryover.take` hands the entry to a review of any head and does not use it up, `ReviewStandDown.published` does once a review is posted, so a run that fails, is label-gated or never starts loses nothing: only a run that stands down for a moved head replaces the entry, and a run that ends without posting for any other reason leaves it as it found it but for the doubts it cast on carried findings, which are written to the entry when cast (`NotGot.doubted`, under "A run whose head moved stands down before its first write" below); do not drop the entry for a head again, and do not write it back from a run that was not superseded. The entry is keyed by installation id, repository id and number, never by name, and goes on closure. No head is compared: what a carried finding may claim is decided for each finding against the code the review has, by the rule under "A run whose head moved stands down before its first write" below): no failure notice, failed-outcome metric or failure notification (#1412), and the session/metric record `superseded` (`FailureCategory.SUPERSEDED`) rather than `failed` (pre-publish label gates record `skipped` via `ReviewOrchestrator.closeStoodDownSession`, #1372); an unreadable head stays a failure | `review/ReviewStandDown.beforeFirstWrite` over `HeadMovedGuard` (with `SupersededFindingsCarryover`), `LabelGateGuard` (with `PullRequestLabelGate`); `ReviewStandDown.supersededWhileLoading` from `ReviewOrchestrator.closeSupersededWhileLoading` |
| Load diff, every earlier round (from the stored `ReviewSession.aiResponseJson`), threads and conversation, instructions, labels, project stack, config-key and patch-coverage context. The content of a file on the withheld list is taken out of the changed files here, before anything else reads them (#1959, under "Untrusted data") | `review/ReviewContextLoader` (with `PatchCoverageResolver`, `ConfigKeyContextResolver`, `BugFixContextResolver`, `SupersededFindingsCarryover`, `WithheldFiles`) |
| Previous-findings prompt section: the numbered effective round, then the unnumbered "still open from earlier rounds" and "answered in earlier rounds" sections, then the older rounds' open findings a `resolved` could stand for (file changed, change unknown, or a named file changed), numbered on after the effective round's (#1319, #1316), and last the older findings about the PR description, answered on their thread or not, whose quoted claims the PR text no longer holds (#1701); a numbered finding is left out of the answered section (`FollowUpAnalyzer.withoutNumbered`) | `review/FollowUpAnalyzer.buildPreviousFindingsContext` (with `effectivePreviousRoundIndex`, `openEarlierRoundFindings`), `FollowUpAnalyzer.priorListing` / `formatEarlierListed` (`review/PriorListing`), joined in `ReviewContextLoader.load` |
| Early CI reading and the opt-in CI-failure section | `review/ReviewCiReadings` (the readings a review takes and when), `review/CiStatusEvaluator`, `review/CiFailureContextResolver`; a GitHub Actions check run that completed without passing is judged by the newest check run of its name that ran after it, among the other runs of the same workflow, event, head repository and head branch (`review/SupersededCheckRuns`, whose class comment states the rule and whose truth table `SupersededCheckRunsTest.theRuleForOneCheckAndOneLaterStartedRun` pins it, #1575, #1578). The unit that is newer or older is the check run (`started_at`), never the workflow run: after "Re-run failed jobs" a run starts last while the jobs it did not run again keep their first-attempt check runs, which started before the run's reset `run_started_at` and replace nothing. A failed check is replaced only by a namesake that started after it (left out when every such namesake in the deciding run succeeded or failed in its place, pending while one runs, standing when one was skipped, neutral or cancelled). A cancelled check is stamped when it was cancelled, so it is also replaced by a namesake that a later-started run ran in its own attempt (started at or after that run's start); with no namesake that counts it is left out only when no later-started run holds the name at all and those that started last ended in success or failure (a job cancelled before its matrix expanded has no namesake, #1575; do not match names by prefix; a required check dropped this way is re-added as pending by `addMissingRequiredChecks`). A later run still going on without the name, started at or after the newest namesake that counts, makes the check pending. Runs that started together are ordered by `created_at`; a missing or tied time that would decide replaces nothing; a check is never judged by another check of its own run. Accepted limits: a run listed without an event, a head repository (a fork deleted since), a head branch or a start time belongs to no group (`Trigger.known`; the event is the name GitHub sends, read through hub4j's mapping writer in `GitHubTokenReads.eventOf` and never through `getEvent()`, which warns and gives `UNKNOWN` for an event it has no constant for, `pull_request_target` among them, #1766; the rule only compares names, so an event GitHub adds later forms groups like any other), and the listing names no pull request a run was started for (`pull_requests` is empty for forks and lists matching, not triggering, pull requests), so two pull requests from one branch into two bases are one group; the commit's workflow runs are listed (`GitHubTokenReads.commitWorkflowRuns`) only when a GitHub Actions check run completed without passing, a failed listing leaving every check run as reported; TAP `TODO` and `SKIP` directives are expected outcomes, excluded both when collecting failed tests and when reading them back via `CiFailureCitations` (#1110). When the early reading counted a pending check or saw no check besides the bot's own (`CiFailures.reported`), the summary's citations are read from a section refreshed after the model call (`ReviewCiReadings.refreshFailures` → `CiStatusEvaluator.checkRunFailures`, or the gate's own re-read, then `CiFailureContextResolver.refresh`, #1092), and `FindingVerificationService.floorCiCitedConfidence` lifts a low-confidence finding citing it, the round persisted again (`floorOnRefreshedCi`); the review and verifier calls keep the review-start section |
| Opt-in static-analysis section (#34): the annotations that completed check runs (a Code Scanning check such as "CodeQL", linters) attached to reviewable changed files, less an Actions job's runner notices, from the same early CI reading (`CiFailures.annotated`); one annotations page for at most `StaticAnalysisConfig.MAX_CHECKS` checks, other apps before GitHub Actions jobs; a failing run is left out only when the CI-failure section reads its annotations (matched by check-run id); review call only, no verifier evidence, so a finding raised from it stands on the diff | `review/CiStatusEvaluator`, `review/StaticAnalysisContextResolver`, `ReviewPromptAssembler.staticAnalysisSection` |
| Opt-in review learnings: recall before the call (ranked, capped section and typed selection) | `review/ReviewLearnings.recall` (reads `ReviewLearningService.listActive` once) |
| Opt-in linked-issue context: resolve the PR's linked issues, read them, extract acceptance criteria, sanitize and cap | `review/TicketContextResolver.resolve` over an `review/IssueTrackerProvider` (`review/GitHubIssuesProvider.links`: PR-body closing keywords, then `closingIssuesReferences`, then optionally the branch name), called from `ReviewOrchestrator` and handed to `ReviewPromptAssembler.assemble(ctx, req, ciFailures, linkedIssues)` |
| Fence untrusted input, build review and summary guidance, pick the system prompt | `review/ReviewPromptAssembler` (with `PromptSections`, `PromptTemplateEscaper`, `ReviewDimensionRouter`) |
| Token budget and batches | `review/DiffBudgetPlanner` (`plan`, `boundPreviousFindings`, `perCallInputBudget`) |
| Model calls: single call, batches, retries, sequential retry, truncation salvage, summary call. Before a full retry of an answer the parser refused (never a timeout, provider error, throttle or length stop), one repair call gets only that answer, fenced, the parser's error and the contract, on the lane's model; a repaired review answer is rejected when the scan of the failed answer lost its structure, or when it has fewer findings than the failed answer has titles, a title that is none of the failed answer's, one of those titles fewer times than the failed answer wrote it (#1176), or more statuses than it wrote (read by `AnswerKeys` from the elements of the findings and statuses arrays); an accepted repair gets back the file and line the failed answer wrote for each title (the n-th copy of a title paired with its n-th copy) and the id, key and status it wrote for each status position, a changed value restored and logged (`ResponseRepairService.restored`, #1322), a failed or rejected repair leaves the retry as it was, and a repaired summary answer gets the same `file_summaries` re-ask as a parsed one. A `file_summaries` string holding JSON is read as that JSON; any other string gets one re-ask for that field, keeping rows whose whole path the string names (#1079, `REVIEW_RESPONSE_REPAIR_ENABLED`) | `review/FindingPipeline.run` → `review/ai/AiReviewService` (`review`, `reviewBatch`, `summarize`, `repaired`, `withReadFileSummaries`) → `review/ai/ResponseRepairService` (`ResponseRepairer`, `SummaryResponseRepairer`, `ResponseRepairPrompts`) |
| Post-model chain, single call, in order: evidence, quote validation, framework filter, dedupe, rejection memory, verifier, remember verdicts (`FindingScreen.screenSingleCall`), then severity calibration, replied-duplicate and litigated drops, anchors and the changed file a mistyped path names (`DiffLineResolver.diffPathFor`: case, then a unique path suffix, then a unique file name; #1022, #945), then the lines the finding's `suggestion_old` quotes (`SuggestionAnchor.place`: moved there; a quote of removed lines the finding's line selects moves it to where they stood in the new file and drops `suggestion_new`, #1321; or the suggestion dropped when it cannot be placed or rewrites a table row to a different cell count; #924; a multi-line suggestion given back the replaced lines' indentation when its quote lost it the same way, `SuggestionIndent`; #1197), and the description's `file:line` mentions of the line a finding was moved off, on its quote or to the nearest commentable line: of the code spans in its clause that are on the old line or on the code the finding was moved to, and not on both, the one nearest the mention decides, and the mention stays when that one is of the old line, or on a tie; a mention without such a quote stays when another mention in the text stays and none names the new code, and is moved otherwise; so is every one of a finding a superseded run carried, whose text cites another head (`LineMentions`, `QuotedLineClauses`; #1320, #1706). Both mistakes cite a line for code it does not hold: one wrongly moved also loses the number the model wrote, one wrongly kept is a number the model miscounted. The agent prompt under a thread is written from the same description, so decide it here only | `review/FindingPipeline.runWithLedger` (the `review/FindingScreen` call), then `refine` |
| Post-model chain, multi call: per batch evidence, quote validation, framework filter, rejection memory, verifier, remember verdicts (`refineBatchOutcome` → `FindingScreen.screenBatch`); after all batches status merge, dedupe, severity calibration (#1077: so both lanes place an anchored class alike), replied-duplicate and litigated drops, anchors, the mapped path and the suggestion placement | `review/FindingPipeline.runMultiCall` |
| Per-call screen stages: one `FindingStage` per step over an immutable `ScreeningContext`; each lane is an explicit ordered stage list built in the `FindingScreen` constructor (the batch list omits dedupe), pinned by `FindingScreenTest` | `review/FindingScreen` over `EvidenceStage`, `QuoteValidationStage`, `FrameworkFilterStage`, `DedupeStage`, `RejectionScreenStage`, `VerificationStage`, `RememberVerdictsStage` |
| Verifier (each candidate carries its key, `FindingVerificationService.candidateKey`, and a verdict counts for the candidate its echoed key names: its own id when that candidate has the key, otherwise the one candidate that has it, logged as read under that number, unless a verdict whose id and key agree, or an earlier verdict read by its key, already names it (`EchoedKeys.resolve`, #1402); a verdict with no key or a key no candidate or two candidates have is ignored and logged and its candidate posts unscreened, read through one `byCandidateId` by both `apply` and the coverage count, #1322; a verdict that keeps a finding also judges its suggestion, `keep`, `replace` with corrected code or `drop`, and lists description sentences the material contradicts under `cut`; applied by `FindingRevisions`: a replacement goes into `suggestion_new` with `suggestion_old` kept, a drop clears `suggestion_new`, a cut removes only whole sentences the description holds exactly (`SentenceBreaks`: no period of an abbreviation, a capitalised title such as "Dr.", a decimal or a dotted name bounds one, and neither end inside a code span, `CodeSpans`, #1667) and never the last one, and each part fails open on its own, #1080), then the deterministic floors on its output: injection-sink risk (`floorInjectionSinkRisk`) and established-evidence confidence (`floorEstablishedConfidence`, #926/#952; a CI-cited finding the audit demoted also gets its raised risk back, paired by file, line and title) | `review/ai/FindingVerificationService`, evidence from `review/ContextEvidenceResolver` (coverage, path-scoped rules, the failing CI checks a finding cites via `CiFailureCitations`, by name or by a failing test the job log names, #1075, or by quoting an assertion of that test's body in the changed files, `TestAssertions`, #952; CommonJS `require` calls in JavaScript/TypeScript are setup, while non-JavaScript `require` checks retain their assertion role) and `review/CitedLocationResolver` |
| Last steps on every lane, including the one with no review call: the findings held to the linked issue (#1073: "the linked issue" names its number when one is linked, a quoted or named acceptance criterion the issue does not hold is cut, the finding dropped when it was its only claim, and a finding reporting an unmet criterion the issue holds is floored at medium risk and medium confidence so it keeps a thread), the always-on drop of model secret findings on lines that assign only an interpolation or a placeholder (#926; #1631: a finding is read on its own file only, so one on a path the pull request removes, or one that names no diff file, reads nothing and is kept, and so does one raised on the lines the pull request removes, as the side stored with it says or its quote standing on removed lines and on no line of the new file shows (`DiffLineResolver.raisedAnchor`, `DiffLineResolver.quotedOnRemovedLinesOnly`), since the line it cites now holds what replaced them; every finding on a workflow (a YAML file under `.github/workflows/`) that names `pull_request_target` or `workflow_run` on a line that is not a comment alone (a line led by `#`, unless the line before leaves a quote open), in an `on:` form, a list, an `if:` condition, a script's text or after a `#` a quoted scalar may hold, or holds a backslash inside double quotes, is kept, since such an event can run a pull request's code with the repository's secrets (`UntrustedTriggers`, `StandInLines.untrustedWorkflow`, read last so no other keep pays for it): the file is read whole for the words, from the diff or the head commit, and when neither shows it whole the finding is kept; the lines read are the finding's line, the lines its quote holds when located on a run holding that line, in a Dockerfile the whole instructions those lines belong to, continuations and heredoc bodies included (`DockerInstructions`; a line continues when it ends in the escape character a `# escape=` parser directive at the top of the file names, `\` when none does, either when the lines held do not show the top), and, for each name an `ARG` among them declares with no value (`ARG X`, each value-less name of `ARG X Y` or `ARG X Y=1`, its lines joined as Docker joins them; an `ARG` whose quoting is not read simply, a quote left open, a quoted name, or an escape inside quotes or before a blank, keeps the finding, and a word inside a quoted default is no name), the later instructions of its stage, up to an instruction that is a `FROM` (a `FROM` that builds on an earlier stage of the file keeps active what that stage's `ENV` instructions set from an active name, looked up in what that stage carries rather than copied, and past 64 stages that each set names the walk stops and keeps the finding; a later stage whose `ARG` declares `X` again, with or without a default and beside other names (`ARG X`, `ARG X=""`, `ARG X Y`), receives the value passed, so the walk follows `X` there too; one that runs on to another line, names its base through a variable (`FROM ${BASE}`), or may name a stage whose `FROM` the lines held do not show, reads the file at the head commit, else keeps the finding, while any stage passed carries a name on), that name `X` or a key an `ENV` or `ARG` instruction of the walk copies `X` into, whatever the key names (`ENV APP_TOKEN=${X}`, `ENV AUTH=${X}`, the space form too; a key whose value names `X`, or a key carrying it, anywhere in it but is no stand-in copy of it, `ENV AUTH="Bearer $X"`, `ENV HDR=$X<x>` (`SecretScanner.Assignment.references`), is not followed and keeps the finding, even when nothing uses it and a plain copy `ENV X=${X}` stands beside it (`StandInLines.Reading.embedsArgument`); a later instruction naming such a key uses `X`, and so does any instruction but `ARG` and `ENV` naming `X` itself, whether or not an `ENV` copies it), in one pass for every argument, and in YAML the lines indented below a valueless `env:` key, with the `run:` values of the mapping holding that key, above and below it (a step's own `run:`, a job's steps, a workflow's jobs; a step that runs an action with `uses:` passes the entries of any `env:` key read on it to that action, which keeps the finding, any other line of the mapping, such as an action's `with:` input or an entry of a nested `env:` key, that names a key or a copied variable uses it, and so does an entry of the `env:` key read that copies one under a key naming no credential, since the YAML reading follows no copy), and the value of a `run:` key; a walk reaching a line the diff does not show (the stage walk always, for a later stage may declare its argument again) reads the file at the head commit (`HeadFiles`, once per file, only then, on a count of its own over the same files read, `HeadFiles.withOwnBudget`, so neither the screen nor presence can use up the other's reads), else keeps the finding; each file is read once per review and each line parsed once (`DiffLineResolver.standInFile`, `StandInFile`). A title naming a key the finding's own line assigns names it as before (#952); one naming a key another line read assigns, or a variable a credential-named stand-in copies (`${X}`, `${X:-…}`, `${X:?…}`, `$X`, `%X%`, `${{ secrets.X }}`, `${{ env.X }}`; a `${{ vars.X }}` copies nothing the file holds, and `SecretScanner.Assignment.context` names the expression context a value reads), also needs an exposure word (`SecurityScan.EXPOSURE_WORDS`), and so does a title with a topic word when the finding's own line assigns no credential-named key, the drop then resting on other lines (`StandInLines.ownLineAssigns`). The finding is kept when a line read holds a value that reads as a credential under any key or none, whatever marks it holds, read whole, a value made of names between angle brackets and marks alone (`<GITHUB_TOKEN>`, `<DOCKER_USER>:<DOCKER_PASSWORD>`, identifier words only) being a placeholder and any other angle bracket read as a plain mark, around a word too, and after a key glued to it (`KEY=value`; a run after a key, `DB_PASS: …` or `KEY="…"`, sheds only an upper-case variable a command sets, and an ARN none), and in the pieces its `:`, `/` and other marks cut it into, at the scan's threshold and never above 3.5 (`SecretScanner.holdsWrittenOutValue`, `SecurityScan.STAND_IN_ENTROPY_BAR`), a value read whole that is an ARN or made only of lower-case words and numbers (an image reference, a host and port) being no credential, or gives a credential-named key a value with a blank in it; when a line read names a read key or copied variable as a use (any Dockerfile instruction but `ARG` and `ENV`, a workflow `run:` value, elsewhere a line that assigns no credential-named key); and when a line of the file gives a copied variable a written-out value, directly or through a variable it copies, the file read at the head commit when the diff does not show all of it, else the lines the diff shows; and when a line read beyond the finding's own gives a credential-named key a value from a source the screen does not follow, or a copy the check follows reaches one (`SecretScanner.Assignment.unfollowed`: a GitHub expression of any context but `secrets`, `vars` and `env`, such as `${{ inputs.api_token }}` or a step's output, a `{{ … }}` template, or a command, `$(…)` or one between backticks), since what that source gives, a committed default or a generated value, no line read shows; on the finding's own line such a value stands in, as it did before the screen read other lines. A form only a written-out value takes (a quoted value with a blank, `ENV KEY value`) is read only to keep a finding. A credential-named key's value holding `<` or `>` is a stand-in only when no letter or digit stands outside its angle brackets, a `<` the value's end cuts off running to that end (`SecretScanner.isBracketedPlaceholder`: `<GITHUB_TOKEN>`, `<DOCKER_USER>:<DOCKER_PASSWORD>`, the `<your` of `<your token here>`); any other such value is read as it would be with a `#` for each bracket, on the finding's own line too, where the released screen took any angle bracket for a placeholder. A YAML block scalar header (`KEY: >-`, `KEY: >2+`; `SecretScanner.BLOCK_INDICATOR` lists the forms) is written out, never a stand-in: its value is the lines below it, which the screen does not read, so a finding on the key's line is kept whatever those lines hold, a block holding only a placeholder or an interpolation included, and so is a carried one (#1729). Known limits: a title that names a credential key with an exposure word reads as a secret report even when it is a wiring claim, so "REGISTRY_TOKEN is exported to the test job only; the publish job never receives it" is dropped on a secrets-only `env:` block, by the same words that drop #1631's round-20 thread "REGISTRY_TOKEN secret exported to every step but consumed by none"; a value made only of lower-case words, each with at most four digits after it, and numbers, joined by marks, reads as a place, so a weak password of that shape under a key that names no credential does not keep the finding; a lone `user:pass` run that follows no key is read after its first part, as a `KEY:value` run is, so `curl -u user:pass` is read as `pass`; a credential-named key's value with no letter or digit outside its angle brackets stands in even when it is a real password written in brackets, and under any key so does a value of names between angle brackets joined by marks; an unquoted value is read up to its first blank, so one with a blank inside its angle brackets is read only up to that blank; a value with six or more angle brackets in a row reads, with a `#` for each, as a run of one character, a placeholder, so it stands in; once the screen's 16 head reads are spent (`HeadFileLines.MAX_FILES`), `StandInFile.whole()` falls back to the lines the diff shows, so the copied-variable check misses a written-out value on a line the diff does not show; the screen judges at most 128 KB of one file in a review, the diff's lines and the head's together (`StandInFile.JUDGED_CHARACTERS`: parsing a line and judging whether it stands in each spend its length, up to the 1000 characters the scanner reads, once), and past it a reading that needs another line is incomplete, reads no head file, and keeps its finding, so in a larger file whether a finding is dropped can depend on the findings read before it; the copied-variable check reads a file whole only up to 512 KB (`StandInFile.WHOLE_FILE_CHARACTERS`), and past it keeps the finding rather than fall back to the diff; and `isBracketedNames` and `isBracketedPlaceholder` read a value by its `char`s, so a letter outside the Basic Multilingual Plane counts as a mark), the opt-in deterministic security scan (secrets, risky IaC), then the open-thread duplicate guard (#939), then the path mentions in finding descriptions (#1076: a path no changed file, quoted text or repository file resolves is stripped, a near miss of one changed file mapped, and a path only one changed file ends with completed before quoted text is consulted, #1094, unless the patch of the finding's file writes it whole, #1180, or a code span quotes a changed line holding it as it stands, #1201; a code span quoting the finding's file with an absolute path its line does not hold gets the line's path; a suggestion naming an unresolved file it does not itself write, a glob over an absolute directory that nothing names and the suggestion does not make, or an absolute file nothing names in a directory the patches name (`createdBySuggestion`, `createsDirectory`, `absentProjectFile`), loses `suggestion_new`; the finding stays) | `review/FindingPipeline.finish` → `review/LinkedIssueCitations.apply` → `review/SecurityScan.withoutStandInSecrets` (`reportsStandInSecret` over `StandInLines`, `StandInFile`, `DockerInstructions`, `SecretScanner.assignments`) → `review/SecurityScan.merge` (rules in `SecurityRule`, detection in `SecretScanner` and `IacScanner` over `PatchLines`) → `FollowUpAnalyzer.withoutOpenThreadDuplicates` → `review/PathMentions.screen` (the repository listing is read once, on first need, through `CitedLocationResolver.Round.repositoryPaths`; unknown or truncated leaves the text) |
| Summary call, carried description gaps, reused overview, prompt-label scrub, persistence | `review/SummaryCall.withSummary` (with `DescriptionGapCarryover`, `PriorOverviewCarryover`, `PromptLabelScrubber`), `persistWithSummary`, reached from `FindingPipeline` through its `summaryCall` field: `FindingPipeline.withSummary` on every lane that makes the summary call, which hands it the withheld-material notice the review calls carried, and `SummaryCall.summarySkippedAtCallCap` straight from `runWithLedger` on the single-call lane whose `max-ai-calls` allowance the review call spent. `SummaryCall` was split out of `FindingPipeline` to keep that class under Sonar's dependency limit (java:S6539, #1787) and logs under `FindingPipeline`'s category (`SummaryCall.LOG_CATEGORY`, an explicit logger and not the `Log` facade, which would bind the lines to the new class), so the lines operators filter on kept their category. Every gap, fresh or carried, is held to the linked issue (`LinkedIssueCitations.screenGaps`, #1073, except a `Linked issue` gap naming an issue not read this round that the pull request links, or may link when the linked set is not complete (`TicketContextResolver.LinkedIssues.unread`), which is not held to the issue text but still passes every PR-text check, #1846: a `Linked issue #N` criterion of two content words or more must share at least half of them with the issue, a quoted one must be in it) and passes `DescriptionGapScreen` (a quoted claim must be in the PR text, a gap must cite the description or a linked issue, #946; an omission bullet naming files the PR text mostly names is dropped, `falseOmission`, #1074); a gap whose own words hedge it (exactly "may", "might", "could" with or without "n't", "possibly", "perhaps", "presumably", "maybe", "likely", "probably", "potentially", "seemingly", "in which case"; not inside quotes, code spans or hyphenated names, an issue's criterion, a hedge one PR-text sentence makes with the same surrounding words, or a hedge after a consequence of a mismatch naming the code) is dropped even with no PR text known (`DescriptionGapScreen.speculative`, #1127); a gap whose own words concede no mismatch ("no gap" or "no gaps" ending its phrase, "not contradicted", "matches the description", in its last clause with no exception such as "except that", "other than" or "otherwise" in its sentence and not after a negation such as "isn't"; or a closing "(disclosed)", "(already disclosed)" or "(not contradicted)", while a bare "disclosed" is no concession) is dropped even with no PR text known, as is one whose last clause only says, in its own words and not as the description's claim, that the material cannot confirm a claim or that a criterion appears addressed, with no mismatch of its own ("not the described", "omits", "unmet") in an earlier clause or before the non-assertion in the last one and no code span or file named (`DescriptionGapScreen.assertsNothing`); neither rule drops a `Linked issue #N:` gap (`DescriptionGapScreen.concedesNoGap`, #1146); on an unchanged head the call's `addressed_gaps` is ignored (#964). When the PR text changed since the round that listed the gaps, read from the `<!-- thrillhousebot:pr-text=… -->` fingerprint `ReviewPublisher.publishSummary` writes under the summary marker, only the carried linked-issue gaps are put to the call and merged with its answer; the description gaps are left for it to judge against the new text, as on a first review, and stay only if it reports them again (`Carry.asked`, #1196). A round with no summary answer still keeps them all, less an omission gap whose quoted passage the edited text now holds (`DescriptionGapScreen.omissionCovered`, #1064). A `Linked issue #N` line the PR description shows met by code the base branch holds (a passage stating the criterion, a claim that it is already met, and `path:line` or `Type.member` citations all found in the repository on lines the file holds and the pull request does not add, each cited file read once) is moved to a "Met by existing code" section at render time (`BaseCodeCitations`, over `CitedLocationResolver.Round.repositoryPaths` and `citedFileLines`, #1148, #1177); only the PR body is read for citations, never the issue text, and anything unreadable keeps the line. On an unchanged head every degraded path keeps the previous overview and `VerdictBuilder` swaps in the carried-overview banner; an answer keeps earlier file summaries and the diagram it lacks (#965). `OverviewScreen` cuts a purpose or assessment sentence stating a finding count or a change size (`CountStatements`, also run on a salvaged summary and the carried purpose), and `persistWithSummary` recounts the summary totals from the findings (#1323). After `OverviewScreen`, `PathMentions` cuts every summary sentence naming a path nothing resolves and removes such a path from the diagram (#1076); a slash-joined list of names with no file name at its end and no top-level directory of a changed or repository file as its first word (`isFull/buildBoard/boardMessage`) is not a path (`PathMentions.listsWords`, #1204), and a glob over one file stem (`c/src/dock.*`, `c/src/dock.{c,h}`) is read before the stem's trailing dot is taken off; `stem.*` is resolved by a changed file, PR or patch text, or repository file it covers, a brace list only by one of the files it lists, in that order, never mapped onto a near miss (`PathMentions.coversGlob`, #1626), then `InventedArtifacts` cuts a purpose or assessment sentence that introduces a page, screen, migration or endpoint ("a settings page") the change does not back (a page or screen: a changed path or an added line naming it; a migration: a path or line naming one; an endpoint: an added line only); a file described by its role ("the config doc") is never judged (#1090). Each purpose sentence one of these screens cuts is logged by that screen with its place, never its text (`PurposeCuts`). `OverviewScreen` (its file summaries' clauses and parts included) and the screens that split with its sentences (`CountStatements`, `PathMentions`, `InventedArtifacts`, also at a paragraph break, and `CiFailureOverview`), the summary check (`SummaryStatements`) and the cut of a citation a gap or a finding makes of a criterion the linked issue does not hold (`LinkedIssueCitations`) never end a sentence, clause or part inside a code span, so a cut takes a span whole and never leaves a backtick to pair with a later span (`review/ai/CodeSpans`, #1667). When a screen, or the summary check below, cut the sentence the paragraph opened with, what is left is opened by a lead computed from the changed files that names the main areas, only by names of at most 80 plain path characters, an underscore only between two letters or digits, with no web address, issue reference or commit-like run, and states no count (`PurposeLead`, #1626), and is a paragraph of its own when what is left opens with a block (a fence, list, heading, quote or table row); a sentence an earlier round wrote is never reused. The answered lane's screens, its check and this lead run in `PurposeLead.screenedAndOpened`, the salvaged summary's count screen in `salvagedAndOpened`, so `withSummary` depends on neither the screens nor `PurposeCuts`. The salvaged summary and a carried purpose whose lead the count screen cuts get the same; the carried one's replaced lead is logged where it is posted (`PriorOverviewCarryover.fill`). The ribbon's excerpt reads the stored purpose, so it opens with the same lead |
| Opt-in summary check (#1078, `REVIEW_SUMMARY_VERIFICATION_ENABLED`): on the answered lane only, before the prior overview is filled in (the text this answer wrote is what the check edits; a purpose or diagram the check removed is not put back by `PriorOverviewCarryover`, `SummaryCall.withoutRefilled`; on the head the previous round reviewed, that round's file summaries, `PriorOverviewCarryover.earlierFileSummaries`, ride the same call as further `R<n>` rows numbered after the answer's own and sent after its diagram lines, so the cap leaves them out first; they get only the input budget the diff leaves once the answer's own statements are sized, so they never cost those their diff evidence or their check, and they never cause a call on their own; the prompt says two `R<n>` statements can name one file and each is judged on its own; the statements, and the PR text and project stack the review fenced afresh, are sized with their fences at the fixed width (`PromptTemplateEscaper.fenceForBudgeting`, `forBudgeting`), never as drawn, so one input carries the same earlier rows on every review; and the log lists a named earlier row as not carried, apart from the cut ids; an earlier row the call names is not carried, and a row the check cut is filled only by an earlier row the call read and did not name, else it reads "Not summarized", `SummaryCall.standingEarlierRows` given to `PriorOverviewCarryover.fill`, so the carryover's "kept" log counts what is posted, #1627), one call on the concise model reads the purpose sentences, walkthrough rows and (with the diagram on) diagram lines, each by id (`S<n>`, `R<n>`, `D<n>`), against the batch texts (or the whole diff with budgeting off) packed into the per-call budget, the posted findings and the bounded PR text. An id the answer names with evidence is removed: the sentence is cut and the widest break around it kept, a line break of any kind (`\R`) counted as one, the row's file summary dropped, any diagram line drops the diagram. A purpose sentence goes only when the answer's `source` is `diff` (missing or unknown reads as `finding`), the only sentence included (`SummaryStatements.cuttable`, rc8 session 7451); rows and diagram lines go on either source. An id with no evidence, or one naming nothing, changes nothing; each cut is logged at INFO with its statement and evidence (`LogSafe.oneLine`); a purpose whose first sentence the check cut, read as the paragraph opening with a different first sentence, both read as the check splits sentences (`PurposeLead.cutLead` over `SummaryStatements.firstSentence`), gets the computed lead after the check (#1626), and one the check cut whole is that lead alone (`PurposeLead.standingAlone`, #1704), stored and posted alike, so the ribbon reads it as any one-sentence purpose and no earlier round's purpose fills in; with no changed path nothing is posted in its place; the PR text is fenced when it arrives unfenced; findings are never read back | `review/SummaryCall.withSummary` → `review/ai/SummaryVerificationService` (`SummaryVerifier`, `SummaryVerifierPrompts`), edits in `review/ai/SummaryStatements` |
| Model statuses screened as each review call returns, on every lane (single call and its salvage, each batch before scoping), before anything stores or reads them (#1322): an entry counts for the finding its echoed key names (the listing shows `(key …)` after each number; the ids are `PriorListing`'s, the effective round's findings and then the older rounds' it numbered): the finding under its id when the keys agree, otherwise the one listed finding with that key, the entry renumbered to it and logged, unless an entry whose id and key agree, or an earlier entry read by its key, already names it (`EchoedKeys.resolve`, #1402); an entry with no key or a key no listed finding or two of them have is dropped and logged and the backstop holds the finding. A `resolved` is held to the finding's file since the round that raised it (#1319, `DiffLineResolver.fileChangeSince`): it stands when the file changed, wherever in the file the fix sits (#1364), or when another file the finding names changed (`NamedFiles`, #1316), or when the finding is about the PR description and the PR text the call was given no longer holds any passage it quotes from it (`DescriptionClaims.withdrawn`, #1701: its title has the PR, or its description, title or body, stating or claiming something (`DescriptionGapScreen.namesPrText`), it quotes at least one passage that such a cue attributes to the PR text (`DescriptionGapScreen.prTextQuotes`), it has no `suggestion_new` and it is rated below high; with no PR text nothing is read; see the #1701 rule below). It is otherwise stored `unresolved`, the contradiction logged, when the file is unchanged: under `DESCRIPTION_HELD_NOTE` while the PR text still holds such a passage (`DescriptionClaims.stillHeld`), else under `CONTRADICTED_NOTE`. When that is unknown, the #1322 rule decides: it stands when the anchor left the diff (`isStillPresent` false) or the suggested fix landed (`suggestedFixLanded`), and still stands when a file the finding names changed (`NamedFiles`) or the PR text dropped what it quotes. The model's `resolved` is still needed: nothing here closes a finding on its own. Both lanes read the same unfenced, unbounded PR text (`FindingPipeline.prText`). A finding with no file cannot be model-resolved. Stored rounds are never screened | `review/ModelStatusScreen` (with `DescriptionClaims`; built for a round by `ModelStatusScreen.forRound`, kept out of `FollowUpAnalyzer` to hold that class under Sonar's dependency limit, java:S6539), from `review/FindingPipeline` (`runWithLedger`, `refineBatchOutcome`) |
| Follow-up status reconciliation, in order: supersede, decline re-check, conversation clears (a cleared finding is `resolved` once, however often the model reported it), phantom ids, stand-in closes of the effective round's findings (#1631: a finding no maintainer answered that reports a secret on lines assigning only an interpolation or a placeholder is `resolved` by its id, once, after the phantom ids are gone; an older round's is the backstop's), double-check replacement, approval backstop, still-open set | `review/VerdictBuilder.build` over `FollowUpAnalyzer` (`supersedeVanished`, `recheckDeclines`, `clearNamedInConversation`, `withoutPhantomUnresolved`, `closeStandInSecrets`, `replacedPriors`, `heldPreviousFindings`, `stillOpenFindings`), the stand-in test from `SecurityScan.reportsCarriedStandInSecret` |
| Verdict and check-run text | `review/VerdictBuilder.buildResult` |
| Inline thread or "Things to double-check": one severity × confidence table, read through `Finding.postsInline` by every surface, on the grade after the verifier's floors and the calibrator (#1077). Critical and high are inline at any confidence; medium and low go to double-check only at low confidence | `review/FindingPlacement` |
| Post review, inline comments, thread resolution. With `REVIEW_BATCHED_INLINE_REVIEW_ENABLED`, one pending review per round when `hasInlinePostCandidates` sees at least one changed-file finding that posts inline: inline threads attach through the GraphQL `addPullRequestReviewThread` mutation on the pending review's `node_id` (`ReviewThreadService.addPendingReviewThread`; the REST comment route documents no review-id input), with the same per-thread fallbacks as the REST path, then a single submit (#1434); off, each comment is its own write as before. A stranded bot PENDING review is deleted by `dismissPendingBotReviews`, which the orchestrator runs over the reviews it already listed; the publisher lists nothing again. A round that will not end in an `APPROVE` review first dismisses the bot's own `APPROVED` reviews from that same listing (`ApprovalWithdrawals.afterRound`); a push dismisses them earlier through the same walk (`ApprovalWithdrawals.afterPush`, from `ApprovalOnPush`). `ApprovalWithdrawals` is a plain class the publisher builds and owns, not a bean. So is `InlineFindingThreads`, which opens each finding's thread through its routes (its line, the removed lines it quotes, its file) on the round's pending review or as its own comment, and returns what it could not thread for the review body to list. A refused submit, or an ambiguous one (timeout, 5xx) after which `getReview` still reads `PENDING`, deletes the pending review first and then posts a review whose body lists every finding it held, like the no-inline path; an ambiguous failure whose review reads as submitted is a success, and one whose state cannot be read throws `ReviewPostException`. When the round posted its inline comments one by one (no pending review) and the review post after them fails, `StrandedThreads` settles them (#1767): after an ambiguous failure (`ReviewPostException.mayHaveLanded`) it lists the pull request's reviews, twice and `StrandedThreads.RECHECK_DELAY` (3 s) apart since a lost write can show up late (the wait is `WithdrawalTiming.pause`; `StrandedThreads` is a bean of its own, injected into the publisher, so tests build it with a timing that does not sleep), and a bot review on the round's head with a body that the round's `priorReviews` lack counts the round as posted; when both reads miss it, it deletes the comments by the ids their own posts returned (`InlineCommentResult.separateComments`; a 404 counts as deleted) and rethrows. A failed listing (first or second), a listing that misses the review at its size limit (`ReviewListing.MAX_LISTED_REVIEWS`; a walk without a `Link` header stops at page 60 and may not reach the newest reviews), a wait between the two reads that is interrupted, a failed delete, or a refusal whose comment fallback failed deletes nothing more and carries the count left (`ReviewPostException.threadsLeft`) to the failure notice. The check leans to "posted": taking another review for this one only keeps comments, while missing it would delete the threads of a review that landed. When the round's own listing failed (`ReviewContext.priorReviewsRead`, `PostReviewRequest.priorReviewsRead` false; `ReviewContextLoader.fetchPriorReviews` returns empty, not an empty list), a matching review cannot be told from an earlier round's, so it is treated like a failed read: nothing is deleted and the round fails with the count left. Never delete by finding marker. `PendingReviewGuard` is held from opening the pending review to its submit or delete, and `MaintainerReplyService` waits for it (bounded, two minutes) before a thread reply, since GitHub keeps one pending review per user. With `REVIEW_AGENT_PROMPT_ENABLED`, `AgentPromptBlock` appends a collapsed agent prompt to each inline (not file-level) finding comment (#1432), ahead of the hidden `finding=` marker so the marker stays the last one in the comment (`SuggestionFormatter.withBlockBeforeMarker`; every reader takes the last match), and a comment with no marker gets no block whose text is shaped like one; the path is posted as a name (`MarkdownSafe.codeSpan`) on both lines that give it, the repeated paragraph is cut at `MAX_PROBLEM_CHARS`, and the block is dropped when it would push the comment past `CommentBodyLimit.MAX_LENGTH`, so the cap never cuts inside `<details>`. `SuggestionFormatter` and `FollowUpDeltaSummary` share `BrandChrome` for severity pills, delta headings, and provenance/feedback `<sub>` footers (see [GitHub output visual identity](#github-output-visual-identity)). Every review-body list of unthreaded findings goes through `ReviewPublisher.appendFindingList`: indented code is fenced first (`MarkdownSafe.fenceIndentedCode`, before `prose`, so its content stays byte for byte), and the confidence-routed list names the summary only when `publishSummary` reported `SummaryOutcome.listsDoubleCheck` (an in-place edit counts, a failed or skipped write does not). A finding on a path the pull request does not change (`DiffLineResolver.isChangedFile`, over every changed file, patch or not) is listed in the review body without trying a route (#925) and does not open a pending shell in batched mode. A finding whose `suggestion_old` is on no head-side line but on lines the patch removes, selected by its line (`DiffLineResolver.locateRemovedQuote`, never by being the only match), is posted on those lines with `side: LEFT` and no suggestion block; `finding.line` stays a head-side number (#1321) | `review/ReviewPublisher`, `review/InlineFindingThreads`, `review/StrandedThreads`, `review/SuggestionFormatter`, `review/FollowUpDeltaSummary`, `review/FindingBasis`, `review/AgentPromptBlock`, `review/BrandChrome`, `review/CheckRunManager` |
| Summary comment: render over the round plus the still-open set, edit in place by marker. The heading, native GitHub Alert verdict card (`SummaryRibbon.verdictCard`), and `<sub>` footer route through `BrandChrome` (with `CiSummarySections.VERDICT` keeping alert syntax valid across CI-hold refreshes), while clean passes render a deterministic `What was checked` block from `PrSummaryGenerator.CheckedScope` with zero extra model calls (#1583, #1586). The Description vs. Implementation section names each description finding (`descriptionFindings`) instead of a boilerplate line (#964), only one that quotes or paraphrases the PR text or linked issue (`DescriptionGapScreen.echoes`, over `PrSummaryGenerator.DescriptionSources` the orchestrator hands `VerdictBuilder.build`), plus, on an unchanged head, every open finding the previous summary named there (`DescriptionGapCarryover.previousFindingReferences`, #1074). A gap restating a finding is dropped only when the first inline finding it restates is one the section names (`SummarySurfaceDeduplicator.collapse`, given `DescriptionSources.echoedBy`); otherwise the gap stays, and a later named match does not take it. Gap is compared with gap without the gap template's wording, a run of two or more `FRAME_WORDS` such as "no changed file declares any" (`gapClaim`, #1205). Two texts where only one negates and one holds every content word of the other are two claims wherever claims are compared (gap with gap, gap with finding, walkthrough clause, finding titles), and a word with an "un" prefix is not read as a negation. A pair is still one claim when one side says it with an "un" word and the other with "not" and the plain word (#1773): "other speakers stay unnotified" against "other speakers are not notified". That holds only where the plain side never writes the plain word itself, nor an inflection of it the negated side lacks (a verb both gaps share, "notifies" in each, is context), the negated side writes the plain word itself and never the "un" word in any inflection, the "un" word is a participle or adjective ending in "ed", "able" or "ible", and the "un" word and the plain word follow the same two content words where each is written as it is, with the negated side's "not" directly before the plain word wherever it is written, stop words aside (`SummarySurfaceDeduplicator.sameSubject`, `Claim.negatedAt`), since which word a negator negates cannot be told from the words. `Claim.forms` holds the content words as written, parallel to `words`, so a stop word is never a base ("units" against "its unit is not"). "Staff accounts are locked and guest accounts are unlocked" holds "locked" beside "unlocked", and "the job locks staff accounts, leaving guest accounts unlocked" holds "locks", so "staff accounts are not locked" stays a contradiction of either, and a gap listed twice is safer than two opposite claims made one. A gap crediting its claim to a review pass or a finding (`DescriptionGapScreen.creditsReview`: a review or finding noun within five words of a crediting verb in one clause the description is not said to state; "shows", "indicates" and "reveals" count only with that noun as their subject or after their "by", as in "the FindingPipeline finding shows"; a noun a "no", "not", "nor", "never" or "n't" negates, up to four words before it with no determiner but "any" and no "and" between them, is no credit, as in "no changed file or finding shows", and so is a verb such a negation binds, between the noun and the verb ("the review did not flag") or up to four words before a verb the noun follows ("wasn't flagged by the reviewer"), #1203) is rendered only while a finding of the round plus the still-open set states it, demoted ones included (`PrSummaryGenerator.backedByFindings`, #1127); a gap restating a finding the round resolved leaves, unless the two name different identifiers (`DescriptionGapCarryover.withoutResolved`, the same restatement test plus the #1383 identifier veto), and so does a gap that only says the material does not show or cannot confirm something ("(unconfirmed)", "no changed file shows", "nothing confirms") with no mismatch of its own in any clause and every code name it gives (a code span, a camel-case or snake-case name) on an added line of the pull request, comments and documentation included, a removed line not (`DescriptionGapScreen.withoutAnsweredByDiff`, over `DescriptionSources.previousFindings` and `addedCode`, #1387); the next round carries only what was rendered, and a carried `Linked issue #N:` gap leaves once its issue no longer lists the criterion, shown only when an earlier round recorded that criterion for the issue (`LinkedIssueRecords.recordedCriteria`, from the stored rounds) and the gap states it and no criterion listed now, the gap names one issue (or none and one is read), that issue is read with criteria, its list is whole (no "(N more not shown)" line, no `TRUNCATION_NOTE` anywhere in the linked-issue text), and any other gap stays (`DescriptionGapCarryover.stillListed`, #1781); a carried `Linked issue #N:` gap leaves for its issue only when the pull request links none of the issues it names: the linked set is every issue the provider found linked this round, read or not, and whether that is all of them (`IssueTrackerProvider.links` and `LinkedSet`, carried as `TicketContextResolver.LinkedIssues` and `PromptInputs.linkedIssueSet`), so a gap on a linked issue whose read failed stays, and with the set not complete (the closing references not read or not listed, more of them than the query's one page of ten holds by `totalCount`, a link past `MAX_CANDIDATES`, a provider that cannot tell; the closing references are read even when the body's links fill the issue cap) every gap stays (`DescriptionGapCarryover.stillLinked`, #1846), and a gap on an issue not read is not held to the text of the issues that were. Known limit: such a gap still passes the PR-text misquote check, so one that quotes the unread issue after a cue the screen reads as the PR's own words ("the author says '…'") is dropped as a misquote, where the same bullet on a read issue is kept. With exactly one issue linked, every criterion the round states unmet (an open finding citing the issue, an overview sentence saying it is not met, or a negated walkthrough clause, matched by content words) gets a `Linked issue #N: <criterion>` line unless a linked-issue gap names it; a line pointing at a finding replaces that finding's bullet and is not carried as a gap (`LinkedIssueCriteria`, read from `DescriptionSources.linkedIssues`, never from the claim text, #1093). The review call also judges each criterion against the diff (`linked_issue_criteria`: met, unmet or unclear, `TicketContextPrompts.REVIEW_REQUEST`). The parser reads that field apart and leniently, the pipeline records each call's verdicts on `ReviewEvidence.criterionVerdicts` before anything rebuilds the response, and the orchestrator hands them to the summary through `VerdictBuilder.LinkedIssueContext`. A criterion some call judged met is met; one judged unmet by a call and met by none gets its line even when nothing else names it: `Linked issue #N: <criterion> — unmet: <evidence>`, with `no change in the diff meets it` for no evidence. A verdict is matched to the criterion it gives word for word before the one it shares half the words of. The line is written as model text and escaped once, when the section renders it (`gapLine`); the criterion, the evidence and a walkthrough clause each keep their code spans to themselves, and evidence over 200 characters is cut between two words, or inside a long word, never inside a character, an entity or an open span (`review/ai/CodeSpans.selfContained`, `EvidenceText`). What the calls judged is also kept as data, for a pull request linked to exactly one issue; with two or more linked nothing is stored and no criterion line is added, as before. One function says which criterion a verdict or a gap speaks about (`CriterionText`), for storing, for clearing and for every decision of the round: texts are compared in a canonical form (list and task marks, a label such as "AC1:", "AC-1:", "Criterion 1 -" or "(1)", emphasis and code marks at the edges of words, typographic quotes and dashes, case, surrounding quotes and closing punctuation left out; words and digits kept, an issue reference or a number before a colon included; only the first 400 characters read); a verdict names the one criterion with its form, else the one the word rule picks when the verdict holds every number of that criterion and the two agree in negation, else none; a gap names a criterion the same way by what stands before its dash, colon or ", but", or by the whole criterion with its dash, or as the opening of exactly one criterion, four words at least, that the criterion goes on after with a blank or with a clause break and a blank ("for 1 to 14 days; snooze requests …"; never inside a number such as "1.5" nor at the period of an abbreviation or a title such as "e.g." or "Dr.", #1770). Each completed round is stored with the verdicts of that round that name a criterion, under the issue's key, the criterion as the issue lists it and the head commit the round reviewed, all filled in by the bot and never taken from a model, with the evidence cut as a line shows it (`LinkedIssueRecords.ofRound`, set once on the response in `ReviewOrchestrator`; `linked_issue_criteria[].issue` and `.head`, absent on a call's answer and on rounds stored by earlier builds). The head is kept on each verdict so that a record is self-contained and needs no second lookup to be read. Met wins inside a round, then the first evidence given; "unclear" judges nothing and changes nothing. A stored verdict speaks only for the commit it was given on: `LinkedIssueRecords.standing` (called from `VerdictBuilder` with the head under review, into `DescriptionSources.records`) gives, for each criterion the round's section lists, the newest verdict stored for that head, this round's or an earlier one's, when it is unmet. So re-reviews of one head (`/review` again, a head a force-push brought back) show the same line and count; after a push a criterion's line is there only if this round judged the criterion, as before records were kept, and nothing judged on other code is shown. A round always shows its own verdicts, whatever its head. On the head a verdict was given on, its line is shown while the round's section lists the issue and the criterion in the same canonical form (two listed criteria with one form are told apart by their text as written): not while the issue cannot be read, is unlinked or has the feature off, not for a criterion that was edited, not for one the section's size cap leaves out. `PrSummaryGenerator` renders the line unless a finding citing the issue already takes the criterion's line, whichever came first. The line ends in `<!-- thrillhousebot:gap=criterion-record v=1 -->` and is not carried as a gap (`DescriptionGapCarryover.listedGaps`); nothing in a posted comment or in the summary call's answer makes, keeps or removes a record. A gap that states a recorded criterion (`CriterionText.ofGap`: the summary call's shortened form, or a line an earlier build posted; or, for a gap without the `Linked issue #N:` opening, at least one quoted passage and every passage it quotes being the whole of that one criterion in canonical form (a quote of part of it, its first clause included, such as "Units can be registered over HTTP", is a claim of its own, since it may report another defect of the feature), and no `#number` in it but the linked one's; a number sign right after a letter or a digit of any script, a combining mark (the accent of a decomposed "café"), an underscore, "/", "." or "-" (`acme/other#291`, `other#291`, `café#291`) is another repository's issue, read from the one character before the sign. Only `#number` references are read: an issue named by a bare number ("Issue 300 requires …") or by a URL is not, and does not keep the gap; a `#number` with a blank or a bracket before it is this repository's issue, so "acme/other #300" reads as #300 and keeps the gap. What such a gap says beyond its quotes is not read either, as what a `Linked issue #N:` gap says after its criterion is not, so a gap quoting the whole criterion and adding a claim of its own gives way too; `CriterionText.ofQuotes`, #1770) gives way to the record's line; any other gap is screened and carried as before and stays beside the line. A carried gap leaves when its criterion is judged met, by `ofGap` or, as before, by half its criterion's words (`withoutMet`). A verdict gets one kind of line, the record's: one that names no criterion but restates one without one of its numbers, and holds no number the criterion lacks (`CriterionText.inOtherWords`), is stored for that criterion when it says unmet and no verdict named the criterion that round, and its line follows the same head rule; a restated "met" is not stored and clears nothing, so a loose reading can add a line for one head and never remove one. Known limits of the matching: two criteria that differ only by a number or by the order of their words are told apart only by a verdict that copies one of them, a number written as a word ("five hundred") does not match its digits, and each miss lasts for the head it happened on. A criterion the issue's author ticked (`[x]`) is judged like any other: the tick is the author's claim, and its line shows only for a verdict on the head under review. In the section the bot builds, a line of an issue's body that reads as an issue heading, or is the criteria heading with blanks of any kind around it, is set in by a blank; the section is read with the criteria heading only as the exact line the builder writes (one constant, `TicketContextResolver.CRITERIA_HEADING`) and with the builder's limits of 20 criteria and 300 characters each (`LinkedIssueCriteria.criteria`): a defence at the reader, for a section some other code wrote or changed. `EvidenceText.cut` drops the backticks of a text and cuts it as text when nothing else fits: a guard for an opening run of backticks longer than the room. Its overview sentence boundaries use `SentenceBreaks`, so common abbreviations and name titles keep a citation with its unmet criterion; punctuation inside a quoted passage never splits it. The overview's sentence on each failing CI check is computed when the summary is rendered, over the round plus the still-open set, by the same citation reading as the confidence floor; the summary call's own sentences of that kind are removed (`CiFailureOverview`, from `VerdictBuilder.buildResult`, #1075) | `review/PrSummaryGenerator` (`currentState`, `CheckedScope`), `review/SummaryRibbon`, `review/CiSummarySections`, `review/BrandChrome`, `review/ReviewPublisher.publishSummary` / `upsertSummaryComment` |
| CI hold and revisit | `review/CiHoldRegistry`, `review/CiHoldRevisit` |
| Summary purpose conformity screen (#1629): when the rendered Description vs. Implementation section lists a gap or an unmet linked-issue criterion, `PurposeConformity` cuts a closing claim only when its facts stand on their own (an unclosed parenthesis takes the sentence). Code spans are masked for clause and word checks; source-relative claims that restrict a concrete noun are not counted as separate claims in the facts, and restrictive relatives after connectors such as `such as`, `as well as`, `including`, `except`, `besides` and `like` keep their noun phrase, even for example nouns without an article. Free-relative claims include `what was asked in issue #N` and `everything/whatever the issue requires`, while sentences reporting what a source says stay. A relative clause on a generic head from a closed list (`the features`, `the requirements`, `the behaviour`/`behavior`, `the changes`, `the functionality`, with `all`, `that` or `which`, not after a partitive (`none of`, `two of`, `the majority of`, `nearly all of`), unless its quantifier is in the closed whole-list set `WHOLE_LIST_QUANTIFIERS` (`all`, `each`, `both`, `each one`, `every one`, `every single one`, `the rest`, `the whole`, `the entire set`; none of them after `not`/`nearly`/`almost`, `*` or `_` emphasis around it or not, read from the whole text, so `almost every single one of` stays; the same softeners, and Portuguese `quase`/`nem`/`não`, before the leader `all`/`todos`/`todas` keep the sentence too); Portuguese `os recursos`, `os requisitos`, `o comportamento`, `as mudanças`, `as alterações`, `as funcionalidades`, with `todos`/`todas` and `que`) restricts nothing and counts as a free relative: with no clause break the sentence goes, after a break the cut falls back to the punctuation or `but` that opens the clause, and such a claim inside the facts makes them not stand (#1845); a determiner and noun with any word between (`the billing features`) stays concrete. With `review.language: pt-BR`, common Portuguese active and passive source claims and free-relative forms are screened too, and `como`/`conforme` (also after `tal`, `bem`, `assim`, `exatamente`, `justamente`) open the claim's clause only when they lead straight into it, with verb-then-source claims (`como pede a issue #N`) read only after them; there `as` and `like` open a clause only in that position too, so the article `as` breaks nothing and is never a restrictive connector, and after a verb of explaining or showing (`explicar`, `mostrar`, `documentar`, `detalhar`, `ilustrar`, `demonstrar`, `descrever` in third person, infinitive or gerund) `como`, paired or not, asks how and leads into nothing, a negation anywhere in the clause before the lead keeps the sentence, even across an `e` or `mas` coordinating a second verb, and a cut that would leave a lone word, or in pt-BR `para` and one of the closed `PORTUGUESE_DANGLING_INFINITIVES` (`explicar`, `mostrar`, `documentar`, `detalhar`, `ilustrar`, `demonstrar`, `descrever`, `cobrir`), or a preposition contraction (`na`, `pela`, `da`, `de`, `à`, `desta`, `nesse` and the like, also before `mesma`/`mesmo`) and `forma`/`jeito`/`modo`/`maneira` running straight into the cut `como` with no punctuation between, drops the sentence (#1845); a bare article or demonstrative there is a direct object, so "Implementa o modo como a issue pede." cuts to "Implementa o modo.". When a cut would post facts, `EnglishStubs.settle` (#1862) keeps the sentence as written instead if `just`/`exactly`/`precisely` stands right before an `as` or `like` in it, if a `ContrastMarkers.ENGLISH` denier (`not`, `no`, `rarely`) stands anywhere before an `as`/`like` claim (not read in a pt-BR review, which has its own negation rule), or if the facts end on a stub (`…, and it retries`, `as strict`, `an identical manner`) but may say more. It drops the sentence only when the claim opens with `as`/`like` and a stub is all that is left, in plain words and with no list number before it: `It`/`They`/`We`/`This PR`/`This pull request`/`The change`, any of `now`/`also`/`then`/`still`/`will`/`simply`, and a verb, `verb and verb`, or a verb, at most an article and one word, and `the same way`/`manner` (also after `in`) running into the claim. A capitalized one-letter label such as `module A` is not a dangling article. If a cut would leave facts ending on a relative pronoun such as `that`, the sentence is dropped rather than posted as a fragment. Bare `body`/`title`/`description` are sources only directly after `the` or `its` unless PR/issue context names them. `without`, `instead of`, `unlike`, `rather than` and `contrary to` negate only within the claim's clause, and ASCII `--` and `but` open a clause; when the opening sentence goes, the section opens with a lead `PurposeLead` computes from every changed path, also when nothing of the purpose is left (#1844). In that last case the screen returns a blank purpose and only the section gets the lead (`PrSummaryGenerator.postedPurpose`, `PurposeLead.standingAlone`), before any CI sentence; the ribbon quotes nothing. A purpose the call left blank gets no lead, nor does one cut whole when there is no changed path | `review/PurposeConformity` (`PurposeConformityTest`), `review/PurposeLead`, `PrSummaryGeneratorTest.aPurposeClaimingTheIssueIsMetIsCutWhileARecordListsItUnmet`, `aPurposeTheScreenCutsWholeIsReplacedByTheComputedLead`, `aPurposeClaimIsCutByAnUnmetCriterionRecordedOnTheSameHeadInAnEarlierRound` |
| Summary conformity whitespace and gate | `PurposeConformity` treats Unicode separator spaces such as NBSP as whitespace in source, clause and negation matching. `PrSummaryGenerator` gates on rendered unmet lines (including criterion lines pointing at findings, which `BaseCodeCitations` never releases) and unpointed finding gaps; `PurposeConformityTest` and `PrSummaryGeneratorTest.aPointedCriterionLineActivatesPurposeConformityScreen` pin both behaviors |
| Summary conformity lexical safety | `PurposeConformity` treats only whole-request free relatives (`what`, `whatever`, `whichever`, `everything`, Portuguese `o que`/`tudo o que`/`qualquer coisa que`) and the closed list of generic heads (`GENERIC_HEADS`, `PORTUGUESE_GENERIC_HEADS`, read word by word by `GenericHeads`, the softener before them by `LAST_WORD`, #1845) as conformity claims, not person-selecting `who`/`whoever`/`quem`; a softener from a closed list (`nearly`, `almost`, `practically`, `virtually`, `mostly`, `largely`, `partly`, `partially`, `in part`, `for the most part`, `quase`, `praticamente`, `virtualmente`, `majoritariamente`, `parcialmente`, `em parte`, `em grande parte`, `na maior parte`, `em sua maior parte`; `*` or `_` emphasis may surround it) right before the lead word, its paired word included (`almost exactly as`, `quase exatamente como`), or before one `always`/`sempre` there, admits a partial match and keeps the sentence, while one that qualifies anything else (`quase toda a validação e a taxa, como a issue pede`) does not, nor does one after any free relative or generic-head phrase, softened or negated included (`almost everything the issue requires, mostly as described in the PR body`), so that sentence is dropped (`SOFTENED_LEAD`, `claimsWhole`, #1864); an `as`-lead negation, `n't` included, accepts one or two degree words between the negation and `as`: `quite`, `always`, `just`, `even`, `much`, `only`, `yet`, `altogether`, `at all` or any adverb ending in `ly` (a closed list). `so`, `very`, `too` and `that` count only in front of `much`. Any other negated predicate (`not arbitrary as described`) is left to the denier check of `EnglishStubs`. Facts that end on a negation and such a degree word do not stand, so the sentence is dropped instead of posted as `..., not just.` (#1842). A contrast marker from the closed lists in `ContrastMarkers` (`contradict`/`contradicts`/`contradicted`/`contradicting`; `differ`, `deviate`, `diverge` + `from` in the same four forms; `different`/`differently` + `from`/`than`, `the inverse of`, `the opposite of` with an optional `exact`/`direct`/`complete`, `opposite to`, `in contrast to`; with `review.language: pt-BR` also `contradizer` and `contrariar`, `diferir`, `divergir`, `diferente`/`diferentes`/`diferentemente`, `o inverso` and `o oposto`/`o exato oposto` + `de` or its contractions, `oposto`/`oposta`/`opostos`/`opostas` + `a`/`ao`/`aos`, `em contraste com`; the Portuguese verbs, deniers included, count in their third-person forms (except the simple pluperfect, as in `diferira`), infinitive and gerund, built from the stem by `arVerb` and `irVerb`, with a list of its own, `CONTRADIZER`, for the irregular `contradizer`) keeps the sentence only when nothing before it in its clause denies it (`not`, `no`, `none`, `without`, `hardly`, `nobody`, `against`, `avoid`, `prevent`, `stop`, `cease`, `keep`, `sem`, `evita` and the like, or `from` right before a marker ending in `-ing`, as in `from deviating from`) and the claim is its direct object: a free relative, `how`, a generic head, or the source itself or a lone lead word after a marker ending in a preposition. In every other case the other rules decide as if it were not listed, so `different from the old one as the issue asks` is cut to its facts, a concrete noun after a break (`…, which differs from the limit the issue requires`) is cut, and `does not differ from what …` stays because of its `not`, a known limit (#1843). `hasConcreteNounPhrase` is one regex that reads the words as a character class, not a repeated group, so long text cannot overflow the regex stack | `PurposeConformity` (`FREE_RELATIVE`, `GENERIC_HEADS`, `PORTUGUESE_LEAD`, `AS_LEAD_NEGATION`, `TRAILING_NEGATION`, `hasConcreteNounPhrase`), `GenericHeads`, `ContrastMarkers`, `PurposeConformityTest` |
| Summary purpose replacement lead paths | `VerdictBuilder` passes every path in `ReviewContext.files()` through `PrSummaryGenerator.SummaryInputs.purposePaths`, including files omitted from walkthrough rows |
| Withdrawing the bot's approval when commits are pushed | `review/ApprovalOnPush` (queued by `WebhookEvents`, run by `ReviewDispatcher`, dismissed through `ReviewPublisher.withdrawApprovalsAfterPush`, which hands the walk to `review/ApprovalWithdrawals`; a run that did not conclude waits in `review/WithdrawalRetries` and `review/WithdrawalRetryTimer` brings it back) |
| Opt-in review learnings: capture after the post, from the round's final statuses | `review/ReviewLearnings.captureSurvivingDeclines` → `review/FollowUpAnalyzer.survivingDeclines` → `review/ReviewLearningService.save` |
| `/learnings`, `/remember`, `/forget` | `webhook/LearningCommands` (routed by `CommentCommandService`; list headings and footers use `BrandChrome`) |
| Maintainer replies and mentions. A clear directive replied on a finding's thread is applied, never answered by the model: the thread is resolved and a fixed acknowledgement posted (`clearFromThread`, #1066). A `declined` directive replied on a thread is not answered by the model either (`acknowledgeThreadDecline`, #1710): the reply does not settle the finding's status by itself, so the fixed answer (`threadDeclineAck`) claims none and promises only what every review does: the next one weighs the reply as the maintainer's answer, and the summary counts a finding it keeps open (past the Key Findings cap it is not named). It does not promise a word on a decline that stands, since an older round's justified finding is neither counted nor named in the review. The directive itself counts on a thread only when a review decides whether a repeat is posted (`FollowUpAnalyzer.declinedOnOwnThread`, #1890). A thread whose root carries no finding marker gets `THREAD_DECLINE_NOT_A_FINDING_ACK`, a thread whose finding has a newer one gets `THREAD_DECLINE_RAISED_AGAIN_ACK` (the finding's status follows the newest thread's replies; an older thread's reply still keeps a repeat of a closed finding out, `dropRepliedDuplicates`), and a reply with both directives is a clear. GitHub refuses `resolveReviewThread` without the App's `Contents: Read & write`, in the `errors` of an HTTP 200: `ReviewThreadService.resolve` raises them as `GitHubGraphQLException`, and a missing permission is named to the maintainer here and on `/resolve` (#1471). `threadsByRootComment` raises the same exception for `errors` with no thread list, so a failed read is never taken for a pull request without threads: `/resolve` then says the threads could not be read, and it counts the threads it tried and GitHub left open instead of answering that there was nothing to resolve. That permission serves one other feature: the opt-in `/fix`, which pushes `thrillhousebot/fix-*` branches through `GitHubGitDataClient`; with `/fix` off the bot writes no repository content. The reply and the review accept the same lines for it (`FollowUpAnalyzer.threadLines`): the thread's line and original line, and, on a thread posted on removed lines, the finding's head-side line its marker carries (`line=`, `SuggestionFormatter.withMarkedLine`, #1360). On the PR conversation the answer is `DirectiveFeedback` over the finding rows (#1463, #1652, #1714, #1724); its rules are in "The acknowledgement on the conversation answers every directive" | `review/MaintainerReplyService`, `review/DirectiveFeedback`, `review/MaintainerReplyDispatcher` |
| On-request commands (`/describe`, `/changelog`, `/add-docs`, `/improve`, `/generate-tests`) | `review/AbstractPrSuggestionGenerator` and its subclasses (headings and footers use `BrandChrome`) |
| Opt-in `/fix` on a finding thread (#57): routed by `WebhookEvents.handleFixCommand` (pause, then write access confirmed by `ManualReviewAuthorizer.holdsWriteAccess`, never the manual-trigger allowlist, then the switch, then the 👀 ack; on a thread only the slash form runs it, `TriggerDetector.isSlashFix`, and the mention form gets the conversational reply), drafted by `review/ai/FixGenerator`, applied all-or-nothing and pushed to a `thrillhousebot/fix-*` branch through `github/GitHubGitDataClient`, the only client that writes repository content. The fix commit's subject and the fix pull request's title are fixed text the bot writes (`FixService.subjectLine`: the generic wording and the original pull request's number); the model's summary goes only into the body, through `MarkdownSafe.inline`. Do not put model text, or a name a pull request's author chose, into either: they are plain text that GitHub and Git read as written. A pull request whose head is the repository's default branch is declined before the model call, since the fix pull request would target that branch and GitHub acts on the closing keywords in its body; so is a command whose task does not name the default branch (the payload's `repository.default_branch`), since nothing then shows the base is not it. A closed or merged pull request is declined the same way, and so is a head whose repository GitHub does not name (a deleted fork has none): it is not known to be this repository. Files are decoded as strict UTF-8 (`FixService.decodeUtf8`); one that is not valid UTF-8 is never shown to the model or written, since a lenient decode replaces its invalid bytes and the whole file is written back. A file whose line breaks are all CRLF is shown with LF ones and written back with CRLF; any other file is edited as it is. When GitHub refuses the fix pull request after the branch is created (a response-carrying 4xx), the branch is deleted (`GitHubGitDataClient.deleteBotBranch`, whose path fixes the `thrillhousebot/` namespace) and a failed delete is logged; a timeout or a 5xx leaves the branch, because the pull request may already exist | `review/FixService` |

## Model-call invariants

- **Every model call holds a `ModelCallGate` slot** (`AI_MAX_CONCURRENT_CALLS`, default 16). Streamed calls
  take it in `AiReviewService`; every blocking AI service reaches the model through
  `BoundedChatModel`. `BoundedChatModelWiringTest` fails for an AI service wired any other way.
- **Every review-path call is metered by `ReviewTokenLedger`** (`REVIEW_MAX_TOKENS_PER_REVIEW`,
  default 1,000,000).
  `FindingPipeline.run` opens and clears the session entry. Streamed calls are recorded by
  `OtelObservabilityListener` through the `ReviewSessionContext` bind and gated by
  `ensureCallAllowed` in `AiReviewService`. The blocking verifier records its own usage and checks
  `ceilingReached` in `FindingVerificationService` (including its one repeat after an empty body,
  #1079), and so does the opt-in summary check in `SummaryVerificationService` and the repair call
  in `ResponseRepairService`. A new review-path call must do one or the other. The on-request commands and maintainer replies are outside the ledger: a command is
  bounded by `REVIEW_MAX_AI_CALLS`, a reply is one call, and both hold a gate slot.
- **`REVIEW_MAX_AI_CALLS` counts planned calls, not retries.** `DiffBudgetPlanner.plan` packs at
  most `max-ai-calls - 1` batches and reserves one call for the summary on both lanes. At `1`,
  `callCapLeavesNoSummaryCall()` makes the pipeline skip the summary and disclose it
  (`SummaryDegradation.SKIPPED_AT_CALL_CAP`). The commands take `max-ai-calls` minus their own
  reserved reduce calls (`AbstractPrSuggestionGenerator.maxBatches`). The token ceiling, not this
  cap, is what bounds actual spend.
- **The review call returns findings and `previous_findings_status` only**
  (`PrReviewPrompts.FINDINGS_RESPONSE_CONTRACT`). Every lane ends with the summary call
  (`AiReviewService.summarize` → `PrSummarizer`, on the `concise` model), which writes every
  summary prose field from the verified findings. It is not asked for the counts:
  `SummaryCall.persistWithSummary` recounts `total_findings` and the severity counts from the findings
  (`FindingVerificationService.recount`, #1323), and the dashboard's session total reads the
  stored severity columns, which the risk table renders. The call is skipped only at the call cap or the spend
  ceiling, and a failed, cut or skipped call leaves a counts-only summary that says so
  (`SummaryDegradation`). Do not add summary fields back to the review contract.
- **Response extraction anchors on the answer's tail.** `ReviewResponseParser.extractJson(raw,
  rootKeys)` picks the earliest root-keyed object from which the rest of the body reads as JSON
  documents to the end, and its probing is bounded by a small multiple of the body length. Keep
  that bound when you touch it. `TruncatedResponseSalvager` keeps complete elements from a cut
  body. A top-level array whose every element is finding-shaped (`isFindingArray`) is read as that
  answer's `findings` and merged with the other documents, so a later empty object cannot discard
  it (#960, `ReviewResponseParserFindingArrayTest`). Any other array, and a lone `[]`, is still
  refused.
- **A rejected API key is never retried** (#1329). `AiApiKeyRejectedException.classify` reads an
  HTTP 401 or 403 or LangChain4j's `AuthenticationException` anywhere in the cause chain.
  `AiReviewService.attemptWithRetries` throws it on the first attempt, before the repair step,
  the fallback move and any backoff wait; `ResponseRepairService` throws it instead of reading it
  as a failed repair; `FindingPipeline` fails the review on a batch's rejection instead of
  queueing its sequential retry; and `ReviewOrchestrator.failureReason` stores its fixed message
  (never the provider body, which can echo the key). The blocking verifier and summary check make
  one call and fail open as before. `max-ai-retries` defaults to 3.
- **Length stops.** A length stop with content is not retried: the identical call would be cut
  identically (#495). The response is salvaged or disclosed. A length stop with no content (the
  reasoning spent the cap) is repeated once at the effort `ReasoningRepeat.effortFor` names (#839):
  `AI_REASONING_REPEAT_EFFORT` when set; otherwise `low` with reasoning enabled, and no repeat on a
  lane already at `low` or `none` (#1173), and the lane's own effort (`low` unless set) with
  reasoning off in config, where nothing was sent and the provider default reasoned the cap away
  (#1169). A repeat at the effort the first call sent is never made. The
  streamed calls repeat in `AiReviewService.runWithRetries`; the blocking review-path calls (finding
  verifier, summary check, response repair) through `ReasoningRepeat.blocking`, which meters both
  calls and skips the repeat at the spend ceiling. The on-request commands (through
  `AbstractPrSuggestionGenerator.callAssistant`) and maintainer replies repeat through
  `ReasoningRepeat.outsideReview`, metered into a `ReviewTokenLedger.openRun` entry that covers the
  whole command or reply and is checked against the same ceiling (#1175). The effort reaches the model through the
  `ReasoningRepeat.override` thread-local, which `ReasoningStepDownStreamingModel` and
  `BoundedChatModel` apply; it is not on the `ReviewSessionContext` binding, because binding a
  blocking call would make the listener meter it a second time. `InlinedDeliberationGuard` stops a
  `none` repeat when the model writes its deliberation into the content (#893).
- **Truncations state figures.** `ResponseCaps` resolves each lane's `ResponseCap`, and
  `TruncationReport` states the licensed cap, the setting that supplies it and the billed usage. It
  names the setting as the remedy only when the stop reached the cap (#895).
- **Verifier evidence reads hunk code, not diff headers.** `+++` and `---` can begin added or
  removed code inside a hunk; only the file headings outside it are excluded (#1103).
- **The summary check fails open and never touches findings** (#1078). An error, an empty, cut or
  malformed answer, an input over the per-call budget or the spend ceiling keeps the summary as
  written. It is not a planned call: like the verifier, it is bounded by the token ceiling, not by
  `REVIEW_MAX_AI_CALLS`. Degraded summaries (counts-only, salvaged, carried) are not checked.
- **Verification fails open.** Any verifier error, cut response or ceiling skip keeps the
  candidates. `FindingVerificationService.markUnscreened` caps them at medium confidence and
  appends the unverified note (#885), and `VerificationCoverage` discloses the round's coverage. Do
  not make a verifier failure drop findings or block a review.
- **Scanner matching is bounded by compatible identities** (#1031). Model duplicates read only
  detections in the same file's three-line window, or identifiers their text names at a distant use
  site, never every detection in the file. Environment-key aliases belong only to the simple
  identifier read by a fallback expression (possibly qualified or parenthesized), or to a comment
  immediately above the declaration in the same hunk; another argument never supplies an alias
  (#1101). The generic secret rule skips credential assignments embedded in complete sample
  strings with explicit before/text-before/prefix prose in list/sample-builder positions, or
  fixture/sample/example-named assignments (#981). New forms require a bare key or one of those
  prose leaders, and whitespace only after the assignment inside the string. New exclusions
  also require a standalone literal/factory or a simple sample-named assignment/collection:
  unknown outer calls, unknown assignment targets, expressions and additional same-line
  statements and preceding sibling entries stay scanned. Closing delimiters and quoted sibling
  inputs are permitted. Unknown
  prefixes and command suffixes stay scanned even with a sample-named target; earlier bare-key list inputs
  keep their classification. Known-format credentials still match.
  IAM wildcard arrays are read in linear time with no element-count or element-width cap (#983).
  A quoted wildcard ending at a list delimiter proves the setting even when other items are
  Terraform expressions or YAML plain scalars; nested quoted stars do not prove a wildcard.
  Scalar wildcards also allow trailing Terraform `#`/`//` or whitespace-separated YAML `#`
  comments; comment text never supplies a later wildcard. The element reader keeps YAML plain
  scalar punctuation (ARN/URL slashes, non-whitespace `#`, quotes and parentheses) as text,
  consumes quoted/tagged/nested nodes without promoting their stars, and accepts block-comment
  trivia only in Terraform. An unclosed comment proves no wildcard. Environment-key aliases from the
  preceding comment preserve SQL/Lua `--`, HTML/XML/SVG `<!--`, INI/systemd-unit `;` and
  properties `!` in their file types. Systemd unit drop-in `.conf` paths also permit `;`; an
  arbitrary `.conf` suffix does not prove comment syntax. A complete standalone Python triple-quoted
  string (plain, raw or Unicode), optionally followed by a comment, can document the next declaration;
  assigned, concatenated and unclosed strings do not. Java operators and adjacent key assignments
  never supply a comment alias.
- **Deterministic scan findings skip the verifier and calibrator.** `SecurityScan.merge` runs in
  `FindingPipeline.finish`, after every verifier call and (on the single-call lane) after
  `SeverityCalibrator.calibrate`, so no model grades a pattern match, and `markUnscreened` and
  `VerificationCoverage` never see one. The grade comes from `SecurityRule`: every rule is high
  confidence (a match settles whether the pattern is on the line, so no scan finding carries the
  hedge, #921), at the risk the README's rule tables state. A model finding near a detection that
  names the same defect collapses into the scan's (`SecurityScan.duplicatesDetection`; for IaC,
  `SecurityRule.defectWords`, or a suggestion that replaces the detected line and does not
  write it again, `removesDetectedLine`, #952). A generic secret assigned to a distinctive name is also matched by
  that name at any distance, in its own file and from a doc or config file
  (`SecurityScan.namesSameSecret`, `documentsIdentifiedSecret`, #1072). Keep new deterministic
  findings on that side of the verifier.
- **`finish` is the one place every lane converges.** The single call, a salvaged cut, the
  batches and the summary-only lane all pass through `FindingPipeline.finish` before the summary
  call and persistence. A filter that must hold for every published finding (the scan merge, the
  open-thread guard) goes there, not in `refine` or the batch path.
- **A selected decline can demote only its supported policy class** (#1070).
  `ReviewLearnings.recall` returns the same ranked, credential-screened and capped list for the
  fenced prompt and `ReviewEvidence.selectedLearnings`; rows excluded by those caps cannot act on
  findings. `DeclineLearningGuard` recognizes only the complete explicit decision not to pin images
  by digest in Dockerfiles, alone or with the audited rationale that the release pipeline resolves
  every image to a digest at deploy time (optionally also stating the deployed manifest carries it).
  Policy matching preserves punctuation. Case, whitespace and one final period may vary, and the
  contraction accepts straight/curly apostrophes or the explicit `dont` spelling. The exact audited
  rationale may follow whitespace or one colon, period, comma or semicolon; other punctuation,
  qualifiers, incomplete text and other rationales abstain. It also requires a mutable-reference
  finding on the same file type, and an actual
  `FROM` or external `COPY --from=` image the finding names. The finding stays visible at low
  confidence with its learning id. Both its title and description must be complete policy-only
  forms from `DeclineLearningGuard`: the four unpinned-base-image titles and five mutable-tag or
  identical-image-content rebuild descriptions. Case, whitespace and one final period may vary;
  punctuation, negation and extra claim text are never discarded. Only the verifier's exact appended
  unverified paragraph is recognized as metadata and preserved. Unfamiliar finding wording relies
  on the model's learning assessment. Unknown or conditional premises, other classes and file types,
  current repository or applicable scoped digest requirements, and independent failure/security
  evidence are left alone. Losing identical image contents on rebuild is that policy's own
  consequence; actual functional failures and failed-check evidence still abstain. Current digest
  context retains headings, wrapped lines and implicit references across sentences. Any image
  subject (image, container, Dockerfile or base) or case-sensitive/backticked `FROM` or `COPY`
  directive together with digest/SHA wording abstains, including declarative rules without a fixed
  requirement keyword. SHA-family tokens accept numeric suffixes (SHA1, SHA512, SHA3) and normalized
  hyphenated forms, with whole-token boundaries that reject lookalike words. An applicable
  Dockerfile-scoped rule already supplies the subject, so digest/SHA wording there also abstains.
  Ordinary English "from" or "copy" and global artifact-only digest prose do not establish an image
  requirement; ambiguous image requirements conservatively abstain.
  The check runs in `finish`, after calibration and before linked-issue
  evidence floors and the deterministic scan. Scan findings never pass through it.
- **Routed and fallback calls change only the model name** (#43). `ModelRouter` decides the
  review's model once, in `FindingPipeline.run`, and notes it on the `ReviewTokenLedger` entry;
  only `AiReviewService.review` and `reviewBatch` read it and pass it to `runWithRetries` as the
  first model (every other call passes none, whatever its lane), and `AiReviewService` moves a streamed call's
  remaining attempts to `AI_FALLBACK_MODEL` after a provider failure (`isProviderFailure`) and
  keeps it there for the lower-effort repeat too. The model reaches the wire through the
  `ModelOverride` thread-local, applied by `ReasoningStepDownStreamingModel` after the effort, on
  the same provider client. Budget and generation settings stay the active model's, so
  `StartupConfigValidator` refuses a routed model whose declared input cap is below the budget.
  The blocking calls (verifier, summary check, repair, commands, replies) are never routed.
- **File triage orders the packing, nothing else** (#666). With `REVIEW_TRIAGE_ENABLED` on,
  `DiffBudgetPlanner.renderAndSize` sorts by `FileTriage`'s tier (build manifest, high-risk,
  normal, low-risk, from the routing globs) before size, so the call cap omits low-risk files
  first. It runs for the commands' batching too. Off, the sort is the #935 manifest-first one,
  unchanged. Batches still run in parallel, so the order decides what the cap leaves out, not which
  call starts first.
- **Keeping a test with its source moves files, never drops one** (#1472).
  `DiffBudgetPlanner.keepTestsWithSources` runs after first-fit has decided what is omitted, and
  keeps a `TestSourcePairs` link only while the same files still fit in no more batches than
  first-fit used.
- **Live activity events are a view, never a source** (#66). `review.phase` steps come from the
  orchestrator (`context`, `review`, `publish`) and `AiReviewService` (`verify` after the single
  review call, `summarize` at the summary call); a batched review has no `verify` step.
  `review.progress` is read off the session row after `recordModelUsage`, so it matches what the
  session stores. The reasoning stream is opt-in (`DASHBOARD_REASONING_STREAM_ENABLED`) because it
  can quote the reviewed code, and a `TokenStream` gets `onPartialThinking` only then: the
  interface's default throws.
- **AI services are stateless.** Every `@RegisterAiService` sets
  `NoChatMemoryProviderSupplier`. Review state travels in the previous-findings section, never in
  chat history.
- **Work handed to another thread carries the OpenTelemetry context** (#1263). The model-call
  spans take their parent from `Context.current()` on the thread that makes the call. The
  `@ReviewExecutor` (`ReviewExecutorProducer`) and the batch executor in
  `FindingPipeline.runMultiCall` are wrapped with `Context.taskWrapping`; a new executor on the
  review path needs the same. `ReviewDispatcher` runs each review, CI re-evaluation and approval
  withdrawal in a root span (`review`, `review.ci-recheck`, `review.approval-withdrawal`) that links to the span current at each `dispatch` it
  serves, coalesced ones and a `/review` the running review covers included, rather than continuing
  the webhook's trace: the review outlives the delivery's 200 by minutes. Links stop at
  `MAX_LINKED_TRIGGERS`; `thrillhouse.review.requests` counts every request the run serves.
- **The review executor is drained on `ShutdownEvent`, not in its disposer** (`ReviewExecutorDrain`).
  Quarkus 4 fires `ShutdownEvent` from the stop of the `io.quarkus.arc.startup-event` service, which
  starts after every `ServiceStartBuildItem` service and so stops before them, and it calls
  `Arc.shutdown()`, which destroys the CDI beans (the GitHub clients, the datasource), from the stop
  of `io.quarkus.arc.shutdown-gateway`, declared before the startup-event service and so stopped
  after it (`LifecycleEventsBuildStep`, `ArcRecorder.performShutdown`). The drain therefore runs
  while they are still open. The `@Disposes` method of `ReviewExecutorProducer` runs when the beans
  are destroyed, after the drain, and only calls `shutdownNow()`. Keep the drain on the event: an interrupted review has to record its failure
  (`ReviewOrchestrator.endUnpublishedRun` clears the interrupt flag for that, failure and
  superseded run alike, since the GitHub calls would otherwise fail on it). `REVIEW_SHUTDOWN_DRAIN_TIMEOUT` is the wait before the
  interrupt; the interrupted reviews get `ReviewExecutorDrain.FAILURE_RECORDING_WINDOW` more. Once
  the executor is shut down, `ReviewDispatcher` refuses new dispatches, and a worker starts no
  queued review or slot-waiting review: it retires after the one it is running, still taking an
  approval withdrawal that waits. `ReviewCiReadings.start` runs its read
  inline when the executor refuses it, so a review that reaches its CI re-read during the drain does
  not fail. No `quarkus.shutdown.*` property is set, so
  `/q/health/ready` does not answer 503 for shutdown: the HTTP listener closes first and the probe
  fails to connect. The platform's grace period is `stop_grace_period: 45s` in `docker-compose.yml`.

## Follow-up round invariants

Earlier rounds are read from the stored responses (`ReviewSession.aiResponseJson`), never from the
text of the bot's reviews. Finding ids are positions in the effective round, the newest earlier
round that raised findings (`FollowUpAnalyzer.effectivePreviousRoundIndex`, #455); the same number
is the `finding=N` marker on the inline comment. Positions restart at 1 every round, so since
#927 the marker also carries `key=` (8 hex digits of a SHA-256 over the finding's file, line and
title, `SuggestionFormatter.findingKey`), which makes it unique across rounds; a keyed thread
binds to a finding only by that key, whatever position it carries, and a pre-#927 marker without
one binds by its position and the finding's own content (`FollowUpAnalyzer.markerRootComment`). A
position held by another finding's comment never binds; it only keeps the title scan from binding
there (`positionMarkedOnFile`). The title scan reads only comments with no marker at all, the ones
posted before markers existed: a finding with no thread is never read as posted, or answered, on
another finding's marked thread because the two share a title (`ThreadKeyRoundTripTest`, which
also posts a finding through the publisher and finds its thread from the stored round).
`SummaryAcrossRoundsTest` and
`OpenThreadDuplicateGuardTest` drive most of the rules below through several rounds.

- **A finding still open on its own thread is never posted again, from any round** (#939).
  `buildPreviousFindingsContext` lists the older rounds' open findings that no `resolved` could
  close in an unnumbered section the model must not report on (the rest are numbered after the
  effective round, see #1316 below), and `FollowUpAnalyzer.withoutOpenThreadDuplicates` drops a restatement
  that gets through anyway, in `FindingPipeline.finish` so every lane and retry is covered. An
  older open thread is left out of that section only when it is one of the numbered findings (the
  same file, line and title), not when it reads like one: left out, the model was never told not
  to raise it again.
  `SecurityScan.merge` applies the same rule to scan detections.
- **A repeat is dropped only when this round counts its defect as open, or a maintainer's answers
  settle it** (#1890, `FollowUpAnalyzer.isAccountedFor`). The replay leaves findings open that the
  verdict does not count, and a drop against one of those counts the defect nowhere, so the round
  could approve over it. Only the stored findings that are a defect of the repeat (`sameDefect`)
  say anything of it: `sameDefect` is not transitive, so one finding can report two defects,
  replace an item for each or be replaced by a thread for each, and what became of one says nothing
  of the other. *Counted*: the open finding it repeats, or what replaced it, is left open by the
  verdict (`isCounted`). One replaced by a later round (`withoutReplacedByLaterRounds`), cleared,
  declined, reported `resolved`, fixed as suggested or closed by the stand-in rule is not; one the
  round keeps open by its status is, in spite of a reply. *Settled*: the repeat's own finding (same
  file, line and title), or what replaced it, was answered; or, for any other repeat, each stored
  finding that is a defect of it, the closed ones included, was answered, itself or through one of
  the same defect that it replaced or that replaced it (`isAnswered`). A decline holds whatever is
  pushed: a `declined` directive on the conversation or on the copy's own thread, or a stored
  `justified`, even when a later round stored `superseded` or `resolved`. A plain reply on a thread
  counts while the finding is open, since the backstop weighs it, and after that only when a round
  stored it as a decline, which happens only for a finding of the newest round that raised any. The
  model reports a cleared thread `justified` too, so a stored one is a decline only under the note
  the bot writes for one, which no status given by the model keeps (`asTheModelMayGive`), or while
  a reply that is no clear stands on the thread; otherwise it has the limits of a clear. A
  `resolved` directive holds while the files of the cleared copy, of the finding repeated and of
  the repeat, and the changed files the cleared copy's text names, are unchanged since the round
  that raised the cleared copy (`isAsCleared`), and covers no copy that appeared after it (see the
  next rule). A finding's own answer covers it at any grade; another copy's does not cover a finding
  rated for a thread and more severe than that copy.
  `/resolve` closes no finding, so its threads' findings are still counted. `SecurityScan.merge`
  asks the same of the older rounds' scan findings. Any new way for the verdict to close or leave
  out an open finding has to be read here too (`DuplicateOfClosedFindingTest`, and
  `RandomRoundHistoryTest.checkDropped` over random histories). Known limits. The guard is reached
  only through a finding no stored round closed, so one whose own decline a round recorded can come
  back when no copy of it is left open. An item is no duplicate of a finding rated for a thread, so
  one declined on the conversation and raised again as a thread, under the same file, line and
  title and at any severity, is posted. A finding for two defects raised again under its own name
  stays out once the thread that replaced it for one of them was answered. A second defect raised
  in the very round another replaces the item for both may be dropped while that other one is
  counted; it is posted when raised after that. A finding for two defects raised as an item when
  only one of the two was ever stored, and that one answered, may be dropped as a rewording of it,
  with the second defect counted nowhere: nothing stored tells the two cases apart. A reworded
  thread of a declined finding is posted, and has to be declined again, when an older finding of the
  same defect was closed without an answer. A finding raised again in the round that closes it
  gets a second thread. One cleared after its file changed comes back in every round that raises
  it.
- **A `resolved` directive on the conversation covers only what was on the pull request when it was
  written** (#1430, #1897): the copies of a finding that had appeared by then. The guard on new
  findings compared times while the verdict did not, so an old comment closed a finding raised
  again after its file changed, and the round approved over it. `ConversationComments.since` is the
  one place that compares the times. Everything that reads such a directive for a stored finding
  takes its comments from there, by the round that raised that copy, not by a later one that listed
  it: the verdict (`clearNamedInConversation`), the backstop and the guard on repeats
  (`entryFacts`), `withoutConversationCleared` and `withoutPreviouslyLitigated`. Each acts on the
  comments known to be later (`Since.after`). A reader that would close or drop something because
  nobody cleared it has to reckon with the ones that only may be later (`Since.maybeAfter`), and the
  stand-in rule (`answeredByAMaintainer`) with a clear of any time: a read that failed must not turn
  an answer into none. A `declined` directive is read from every comment: it says that the
  finding is wrong, not that the code was fixed, so it covers a copy raised later too.
  - **When a copy appeared is a time of GitHub's** (`PostedOutput.appeared`): with its newest
    thread, if opened after the round started, else with the first thing the round posted on its
    head: a thread, its review, or the comment that stands in for a review GitHub refused. Not the
    round's start: a round runs for minutes, and a maintainer who writes meanwhile means the copy
    already there. One comment then closed the old copy in that round and the new one in the next.
    A thread is there when its review was submitted (`pull_request_review_id`, `submitted_at`), not
    at its own `created_at`: batched threads are attached to a pending review nobody else can see.
    The first round's summary is posted before its review and names what to clear, so what that round
    raised counts from the summary's `created_at`. Every later round counts from its review: it edits
    the summary in place, which that time does not show, and one it posts anew may leave a finding
    out of its list. A comment written in the seconds between the two has to be written again there.
  - **The start is used only when every review and inline comment was read, each of the bot's on that
    head has a readable time, and nothing the round posted is among them.** Otherwise the time is
    unknown, and bounded: the copy was there by the start of the next round, since a pull request's
    rounds run one after the other, or by what is found of the round's own output if that is
    earlier. Before there is a next round, and with nothing found, no comment counts; a later round
    that reads more counts it. A pull request past the limit of a read (1,000 inline comments, or
    1,000 reviews, `ReviewListing.MAX_LISTED_REVIEWS`) is never read in full, and there a comment
    written after a later review always counts.
  - A round that could not read the stored rows counts no comment: only a row may tell that a review
    that was not stored raised the finding again. Its approval is held for the rows anyway.
  - The time of a comment is when it was first written (`created_at`): a directive edited into an
    old comment covers no more than that comment did.
  - A comment with no readable time covers no round: a finding left open can be cleared again. Every
    release stored the start of a review, so no stored round lacks one. A finding only its row holds
    (#1437) gets the start of the review that raised it (`UnrecordedFindings.raisedAt`), read by the
    session id on the row. A row from before that id was kept names no review, and one closed by a
    round that was not stored names that round: the comment then has to be later than the bot's last
    output on the head the finding was raised on.
  - A review that was not stored may have raised again a finding the stored rounds still hold. The
    row names that review, and its start is the one compared (`StoredRounds.raisedAgain`,
    `ReviewContext.raisedAgain`), or the old comment would close the copy the pull request shows. A
    review that only lists an open finding is no such review: it can set the row too, and leaves no
    `statushead` on it. A row from before it named a review tells of a newer copy by the head it was
    raised on (`ReviewContext.raisedHeads`), which may be the stored copy's own, reviewed again: the
    comment has to be later than the bot's last output there from before the review that first
    listed the row (`ReviewContext.raisedBefore`), or than that review's start when the read was
    not full. A stored round whose response cannot be read counts as not stored in `StoredRounds`.
    What a stored, readable round posted without raising the finding is left out (#1916): with a row
    from before v0.11.0, a comment written while a second review of the head ran was otherwise lost.
    A round's output is what the bot posted between its start and its end
    (`ReviewContext.priorRoundEnds`, `ReviewSessionPersistence.findAllPriorEndTimes`), since a pull
    request's rounds run one after the other. The end is the stored duration, taken after the review
    was posted, and never later than the next session's start, stored or not: releases before
    v0.10.0 stored the summed time of the model calls. A round with no known end, a lost one or one
    that cannot be read leaves nothing out.
  - Known limit: a review that lost both its rows and its response leaves only its thread to tell
    that it raised a finding again. A "Things to double-check" item has none, so an old comment can
    still close the older copy of one.
  - Nothing says when a finding was raised that a stored round closed for one that is not stored
    (`closedForUnstored`). `withoutConversationCleared` counts a comment for it only when that round
    recorded that a comment closed it: a round stores the closes of older findings among its
    statuses too, under id 0, with the key and the note (`ReviewResult.recordedResponse`).
    When the review that closed it first was not stored either, that round only closed it again, on
    files that may have been pushed since. The row still names the first close, so the files must be
    unchanged since that head too (`StoredRounds.firstClosedOn`, #1915): the comment is about the
    files before the push.
- **A finding cleared from the PR conversation is not raised again while its code is unchanged**
  (#1430). `FollowUpAnalyzer.withoutConversationCleared` needs the earlier finding's file, and
  every other changed file its text names (`NamedFiles`, #1316), unchanged since the round that
  raised it. A finding raised again after a change needs its own clear.
- **The still-open set is one entry per open finding, by identity** (#917, #934).
  `FollowUpAnalyzer.stillOpenFindings` is the distinct in-range `unresolved` ids plus the backstop's
  holds; the two cannot overlap because the backstop skips ids the round reported. The summary's
  counts and lists, the "Still present" count and the verdict all read this one set.
  `PrSummaryGenerator.currentState` folds a carried finding into a new one only on an exact
  re-raise (`reRaises`: same file, line and title). Do not fold by similarity.
- **The verdict is computed over the round's findings plus the still-open set** (#948).
  `VerdictBuilder.buildResult` passes both to `ReviewState.fromFindings`, so a backstop hold can
  request changes, not only downgrade an approval
  (`SummaryAcrossRoundsTest.anEarlierCriticalStillOpenRequestsChangesWhenTheNewFindingsAreLow`).
- **`ReviewResult` is built by component name** (#1546, #1738).
  `ReviewResult.builder(findings, verdict)` takes as arguments the two components that have no
  safe default: a verdict left out would read as one with every earlier round readable, and
  could approve a round that should be held. A copy goes through `toBuilder()`, so a component
  added later is carried with no change at the call site. Do not add a shorter constructor for a
  new component: give it a default in `ReviewResult.Builder` and a line in `toBuilder()`, which
  lists every component and would otherwise copy the new one as its default.
  `ReviewResultTest.aCopyThroughTheBuilderKeepsEveryComponent` fails for a component the test
  leaves at its default, so a new one cannot skip the check.
  `ReviewContextLoader.ReviewContext` follows the same rule (#1740):
  `ReviewContext.builder(files, lineResolverSupplier)` takes the two components with no value
  that means "none", every other one starts as a pull request with no earlier round, and
  `ReviewContextBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
  `DiffBudgetPlanner.BudgetPlan.builder(batches, budgeted)` (#1741) sets only what the planner
  decides: the omitted, clipped and patchless files. The slots the review pass writes while it
  runs always start empty, and the plan has no `toBuilder()`, because a copy would share those
  live slots with the plan it came from or lose what was recorded on them. A test that needs a
  plan built on a slot of its own calls the canonical constructor.
  `ReviewOrchestrator.ReviewRequest.builder(owner, repo, prNumber)` (#1742) names the pull request
  as GitHub does. The installation and repository ids are two adjacent `long`s, so each is set
  by name and `build()` throws when one was never set; a builder argument pair could be swapped
  as the constructor's could. The default branch is required the same way, because
  `resolveMissingPrDetails` never fills it: a caller that does not know it passes an empty one.
  Every other component starts as not known yet, and a description the request does not carry
  stays `null` so that `resolveMissingPrDetails` reads it.
  `ReviewResponse.Summary.builder()` (#1743) takes no argument: an empty summary is a value the
  code builds on purpose. Jackson still reads a summary through the canonical constructor and
  its `@JsonProperty` names (`ReviewResponseTest.aStoredSummaryIsReadAndWrittenBackUnchanged`).
  A copy that must not carry the addressed gaps on says so with `.addressedGaps(List.of())`, as
  `withDescriptionGaps`, `SecurityScan` and `PromptLabelScrubber` do.
  `PrSummaryGenerator.DescriptionSources.builder()` (#1756) takes no argument either: sources with
  nothing known are a value, `DescriptionSources.NONE`, and `criterionVerdicts` and `records`
  share a type, so each is set by name. `withRecords`, `withRound` and `withChecked` copy through
  `toBuilder()`, and `DescriptionSourcesBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is
  its copy check.
  `ReviewResult.TruncationDetail.builder()` (#1754) takes no argument: a detail with nothing
  uncovered is a value, `TruncationDetail.EMPTY`. Its first six components are lists of file
  names, each one clause of the posted truncation note, so a file class is always set by name.
  `TruncationDetailBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
  `PromptInputs.builder()` (#1755) takes no argument: all ten components are strings, so every
  prompt section is set by name. The record is a file of its own in `review/ai`, not a member of
  `AiReviewService`, which its builder would take one class past Sonar's coupling limit. A
  section left unset is empty, the review system prompt is `PrReviewPrompts.SYSTEM`, and the
  record stays `@TemplateData` with the component names the templates read.
  `DiffBudgetPlanner.boundPreviousFindings`, `FindingPipeline.BatchPrompts.withDiff` and
  `withSummaryInstructions` copy through `toBuilder()`, and
  `PromptInputsBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
  `ReviewPublisher.PostReviewRequest.builder(owner, repo, prNumber)` (#1753) names the pull
  request as GitHub does. The token, the head commit, the result and the line resolver have no
  default, so each is set by name and `build()` throws when one was never set. `basis` and
  `provenance` share a type, as `summaryPosted` and `summaryListsDoubleCheck` do, so each is set
  by name; left unset they are `NO_BASIS`, `NO_PROVENANCE` and false.
  `PostReviewRequestBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
  `GitHubPullRequestClient.FileDiff.builder(filename)` (#1759) names the file as GitHub does.
  The three line counts are adjacent `int`s, and the patch, the rename source and the blob SHA
  adjacent strings, so each is set by name; left unset a file has no status, no counts, no
  patch, no rename source and no SHA. The component names stay GitHub's field names.
  `FileDiffBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
  `ReviewResponse.Finding.builder()` (#1757) takes no argument: seven of the nine components are
  strings, with the risk beside the confidence, the title beside the description and the two
  suggestion fields together, so each is set by name. `toBuilder()` carries the carried record
  (`carriedId`) with the eight fields, and `with` and `carriedAs` copy through it. Two findings
  that differ only in the carried record are equal, so
  `FindingBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` compares the copy component by
  component. A step that changes a finding copies it, with `with` or `toBuilder()`; only a place
  that has no finding to start from calls `Finding.builder()`, and
  `CarriedFindingIdentityTest.noStepOfTheReviewBuildsAChangedFindingAnew` lists those places.
  Jackson still reads a finding through the canonical constructor, with `carriedId` ignored
  (`FindingBuilderTest.aStoredFindingIsReadAndWrittenBackUnchanged`).
  `ReviewResponse.builder()` (#1758) takes no argument: `findings` and `closedEarlierRound`
  share a type, so each is set by name. A step rebuilds a response by naming what it keeps, and
  what it does not name is dropped: the lanes rely on that for `closedEarlierRound`,
  `linkedIssueCriteria` and `heldForUnreadableRound`, which the model must never write
  (`ReviewResponseBuilderTest.aRebuildThatNamesOnlyWhatItKeepsDropsTheRecordsOfAStoredRound`).
  `StoredRoundRecordsTest.noStepOfTheReviewCarriesARecordOfAStoredRoundButTheListedOnes` lists
  the steps that name one of the three; the two that persist a response,
  `SummaryCall.persistWithSummary` and `PromptLabelScrubber.scrub`, name none. A step that starts
  naming one is added there with the reason it may carry it.
  `toBuilder()` is private for that reason: only `withFindings`, `withClosedEarlierRound`,
  `withLinkedIssueCriteria` and `asRecorded` copy every component, and
  `ReviewResponseBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` checks the copy through
  them. Do not make it public or add a copy that a lane's rebuild could take for a rebuild.
  `GitHubReviewClient.PullRequestComment.builder(id)` (#1833) takes the id GitHub gave the
  comment. The path and the text are adjacent strings, and the two lines adjacent `Integer`s, so
  each is set by name; left unset a comment is a thread's root with no path, no text, no author,
  no author association, no line, no original commit and no creation time. Production never builds
  one: Jackson reads it through the canonical constructor and its `@JsonProperty` names
  (`PullRequestCommentBuilderTest.gitHubsAnswerIsReadAndWrittenBackUnchanged`).
  `PullRequestCommentBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
  `GitHubReviewClient.ReviewResponse.builder(id)` (#1834) takes the id GitHub gave the review.
  The text, the state and the commit are adjacent strings, so each is set by name; left unset a
  review has no text, no state, no commit, no author and no node id. It is not
  `review.ai.ReviewResponse`, the model's answer, whose `builder()` takes no argument.
  `ReviewListing` builds one for a review read over GraphQL; every other one is read by Jackson
  through the canonical constructor and its `@JsonProperty` names
  (`GitHubReviewResponseBuilderTest.gitHubsAnswerIsReadAndWrittenBackUnchanged`).
  `GitHubReviewResponseBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
  `GitHubPullRequestClient.PullRequestDetails.builder()` (#1836) takes no argument: the title
  and the description are adjacent strings, the head and the base adjacent refs, and the three
  counts adjacent `int`s, so each is set by name; left unset the details have no title, no
  description, no head, no base, zero counts, no state and are not a draft. It is not read by
  Jackson: `GitHubPullRequestReads` builds it from hub4j's objects, as it does `FileDiff`.
  `PullRequestDetailsBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
  `GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(id)` (#1835) takes the id GitHub gave
  the check run. The name, the status and the conclusion are adjacent strings, so each is set by
  name; left unset a check run has no name, no status, no conclusion, no app, no output panel,
  no check suite, no start time and no details page. It is not `WebhookPayload.CheckRun`, the
  webhook's record. `SupersededCheckRuns.pending` copies a run through `toBuilder()`, changing
  its status, conclusion and output; every other one is read by Jackson through the canonical
  constructor and its `@JsonProperty` names
  (`CheckRunBuilderTest.gitHubsAnswerIsReadAndWrittenBackUnchanged`).
  `CheckRunBuilderTest.aCopyThroughTheBuilderKeepsEveryComponent` is its copy check.
- **A workflow run with the event `dynamic` is in no group of `SupersededCheckRuns`**
  (`Trigger.known`), like a run whose event is not known: its checks replace nothing and nothing
  replaces them. GitHub gives that event to every run it starts itself (CodeQL default setup,
  Dependabot updates), so it does not say whether a push or a schedule was behind the run, which
  the grouping relies on. The name is compared without its case: GitHub writes it in lower case,
  hub4j's constant is in upper case.
- **A clean round is held once for every stored earlier round that cannot be read.**
  `ReviewContext.priorRoundsUnreadable` reads the stored rounds from the newest back and is true
  when it meets one that is not a persisted response (`FollowUpAnalyzer.isPersistedResponse`)
  before one stored as held (`ReviewResponse.heldForUnreadableRound`, written by
  `ReviewResult.recordedResponse` and by nothing else; `ReviewResponseParser` drops the field from
  a model answer). What an unreadable round raised is not listed to the model, its statuses are
  dropped and the backstop does not replay it, so the first round that would otherwise approve is
  held for it and says so. A round that does not approve for a reason of its own is not that
  round and records nothing (`heldOnUnreadableRounds` needs a verdict that was `APPROVE`), so the
  hold waits; do not key it on "the newest round" again, which lost the hold after such a round.
  It is given once, so one bad row does not hold the pull request for as long as it is stored. A
  round whose result cannot be serialised is stored as `SummaryCall.RESULT_NOT_STORED`, which
  reads as unreadable; a session with nothing stored (a review that never reached a result) is
  left out of the history by `PRIOR_ROUNDS_QUERY` and holds nothing. The loader logs a
  WARN naming the pull request; `buildResult` holds a clean verdict at `COMMENT` and sets
  `ReviewResult.priorRoundsUnreadable` (copies of the result must carry it), which the
  summary banner, the review body, the check-run summary and `heldOnCiOnly` (no CI revisit) read.
  A first review, a readable round that raised nothing, and an unreadable round behind a round
  held for it are not this
  (`UnconfirmedDeclineAcrossRoundsTest`). A review that could not read the stored finding rows of a
  pull request reviewed before is held the same way (`openFindingsUnread`, #1437), for its own read
  alone. So is one that finds a row with no file whose round was not stored, until a push after the
  hold ("A finding with no file", below).
- **A push withdraws the bot's approval of an earlier head, with or without a review.** A
  `pull_request` `synchronize` or `reopened` event (a closed pull request's branch can gain
  commits) queues `ApprovalOnPush.withdraw` through
  `ReviewDispatcher.dispatchApprovalWithdrawal` before the pause check, the trigger filters and
  the rate window in `WebhookEvents.handlePullRequest`: those stop the review of the new head,
  which is exactly when an approval of the old one would otherwise stay. It never runs on the
  webhook thread. The pull request's worker runs it after a review in flight (so an approval that
  review posts is seen) and before the review the push queued, takes no repository slot and makes
  no model call. It does not wait for a slot either: when the worker is waiting for one with an
  earlier review (`AutoReviewSlots.acquire` has no time limit), `dispatchApprovalWithdrawal`
  wakes it (`recheckWaiters`, outside the state's monitor), `ReviewDispatcher.acquireSlot` runs
  the withdrawal and goes back to waiting (`AutoReviewSlots.Outcome.STEPPED_OUT`, then `resume`: the worker stays counted among the repository's waiters while the withdrawal runs, so a review that arrives meanwhile cannot fill the queue and have this one turned away as `QUEUE_FULL`; a withdrawal that does not return gives the place up with `leave`), and the withdrawal stays pending so it runs once
  more after that review, which is of a head from before the push and may still approve it. One that arrives after the worker took a review and before it asks for a slot runs then (`ReviewDispatcher.withdrawWhatArrivedSince`, `PerPrState.withdrawalDueBeforeReview`), with no slot held; `AutoReviewSlots` asks neither of its tests when a slot is free, so do not rely on the wait for this, and one that arrives later still waits for the review. Each attempt lists the reviews once; nothing records the bot's last verdict per pull
  request reliably (`reviewsession` has no verdict, the limiter and the CI hold are in memory), so
  do not skip the listing on such a signal. When the listing holds a standing bot approval, the head is read
  once, and the approval is kept only when it is for that head (a force-push back to the approved
  commit keeps it). The event's commit never keeps an approval by itself: a delivery can be late,
  out of order or repeated, and the worker keeps only the last withdrawal that waits, so an event
  for a commit the bot approved can be the one that runs after the head moved on. Do not skip the
  head read when the event names the approved commit. **An attempt concludes a withdrawal only by
  something established**: every standing approval dismissed; an approval of the head GitHub
  reports; no approval in a read known to be complete (`ReviewListing.read`,
  `Listed.approvalsComplete`); a closed pull request, whose approval is left alone; or a dismissal
  GitHub refused for want of permission (a 403 that is not a throttle: final for this head, logged
  once by the walk, which stops there, and never retried). Anything else throws
  `ApprovalOnPush.NotConcluded` (the credential, the listing, the by-author read at the limit, the
  pull request, any other failed dismissal). A 404 or a 422 on a dismissal is such a failure, not
  a final answer: it is about one review, or comes from a proxy during an outage, and the next
  attempt's fresh listing shows whether the review is gone or dismissed. **A read that is not
  known to be complete concludes nothing, whatever else it showed**, a refusal and a dismissal of
  everything listed included: an approval outside the listing was never read. The one exception
  is a closed pull request, which ends the matter whatever was read. The approved list's
  `pageInfo` must say there are no more; absent means unknown. A failed read is never "nothing
  to dismiss", and nothing is dismissed on the strength of one: an unreadable head dismisses
  nothing. One run is three attempts (`ReviewDispatcher.WITHDRAWAL_RETRY_DELAYS`, 2 s and 10 s, on
  the pull request's own virtual-thread worker, never with a repository slot held). A run that
  does not conclude waits in `WithdrawalRetries` and is made again by time alone, after 1, 5, 15
  and 30 minutes (`WithdrawalRetryTimer`, the pattern and tick of `DeferredReviewRelease`), then
  given up with one warning naming the pull request: five runs in a row at most, 15 attempts (only
  a run that concludes ends the count; the run before or inside a review of the old head and the
  run after it are two runs of the same count). A worker an `Error` ends reports its run once.
  A withdrawal that waited on a worker that is retired (`ReviewDispatcher.retire`) is handed to
  `WithdrawalRetries` too, not dropped. **No event
  brings a waiting withdrawal back**: do not add a retry on comments, reviews or CI events, which
  anyone who can comment could then use to make the bot call GitHub without end. A newer push
  replaces what waits with its own run; at most 100 pull requests of a repository wait, one more
  gets no later run and a warning, and nobody else's is dropped for it; a restart loses what
  waits, and nothing works it out again at start-up. What repairs an approval left that way: the
  next push and the next round that does not approve (`afterRound`), which dismiss every standing
  approval whatever its commit. A round that approves dismisses nothing: it posts a newer
  approval, which is the reviewer's latest review; do not add a dismissal there, since a post that
  then fails would leave the pull request with no approval where it had one. The dismissals go
  through `ReviewPublisher.withdrawApprovalsAfterPush` to `ApprovalWithdrawals.afterPush`, the walk
  below with `approvalWithdrawnOnPushMessage`: a fixed text, no model or user text. A failure is logged at
  warn and never stops the queued review (`ReviewDispatcher.withdrawApproval`); a rejected
  executor frees the delivery for a redelivery. The queued and the waiting withdrawals are in memory, so a restart
  loses them. When at least one approval was dismissed, `ApprovalOnPush` calls
  `AutoReviewRateLimiter.forgetCoveredHead`: the window stays, but the head its review covered is
  forgotten, so a force-push back to that commit inside the window is deferred to the window's
  end (`AutoReviewRateLimiter.hold`) and reviewed, not skipped as covered with no approval left. It
  does the same when the listing shows the covered head's approval already `DISMISSED` with none
  standing for it (`forgetCoveredHeadDismissedElsewhere`, through the overload that takes a test
  of the covered head): with GitHub's "Dismiss stale pull request approvals" on, GitHub dismisses
  the approval at the push and the bot finds nothing to dismiss. A covered head whose approval
  still stands (a dismissal that failed) or that has no dismissed review of the bot's stays
  covered. A covered head with both an old dismissed approval and a later comment-only review
  is forgotten too, since one more review is the cheaper mistake. The
  ready-for-review lift memory is separate; leave it alone there.
- **A round that does not approve withdraws the bot's standing approvals.** GitHub keeps counting
  an `APPROVED` review after its author posts a `COMMENT` one, so `ReviewPublisher.publishReview`
  calls `ApprovalWithdrawals.afterRound` before any post unless the round ends in an `APPROVE` review
  (a verdict other than `APPROVE`, or any round with findings, since those post `COMMENT`): every
  review in the run's listing that is still `APPROVED` and written by a `BotIdentity` login is
  dismissed (`GitHubReviewClient.dismissReview`), newest first, whatever head it approved. It runs
  before the round's own writes because some rounds post no review and a refused one throws. A
  refusal or failure is logged at warn and never fails the round. Only a permission refusal ends
  the walk: a 403 that is not a rate limit (`GitHubApiError.isPermissionRefusal`). Any other
  failure moves on to the next approval: a timeout, a 5xx, a 404 or 422 about the one review, or a
  429 or rate-limit 403 that `GitHubWriteRetry` gave up on. So one such failure does not leave the
  older ones counting; do not widen the stop back to every 4xx. The listing is
  `ReviewContextLoader.fetchPriorReviews`: a listing that fails is logged at warn (the round then
  dismisses nothing, because the earlier approvals could not be checked). A pull request with no
  reviews lists as empty without failing, so keep the failure at warn. Both this listing and the
  push's go through `ReviewListing`. `GitHubReviewClient.listReviews` returns at most 1,000
  reviews, and past that the newest ones (once the first page is full it reads the last page number from the `Link` header
  and walks only the pages it keeps, so a listing costs at most 14 calls with a header that is right and 61 without one, however long it is; the header is a hint and the pages decide: a page before the named last one that is not full, or a named last page that is full, sends the walk forward (bounded), so a listing under the limit is returned only when pages one to a non-full page were all read; `lastPage` finds the link whose `rel` holds `last` and reads
  `page` wherever it stands; it reads the links and each link's parameters one after the other,
  quoted values whole, so `rel=last` inside another parameter's value is not a relation, and a
  header it cannot read that way leaves the last page unknown, and when the header does not say or its read fails, the walk goes forward page by page,
  bounded, and never settles for the oldest; a page up to a known last page that does not come
  fails the listing, since reading past it or stopping at it would return a hole or a short list
  that looks whole): every inline reply adds a review, so anyone can fill a window
  from either end, and no window over everybody's reviews is enough. For a listing at the limit
  `ReviewListing` therefore asks GraphQL for the bot's own `APPROVED` reviews, and its `DISMISSED`
  and `PENDING` ones under aliases of their own so they cannot crowd an approval out
  (`reviews(author:, states:)`, filtered by GitHub, one call per `BotIdentity` login) and merges
  the ones the listing lacks into it by review id (`fullDatabaseId`, a `BigInt` that arrives as
  text; `databaseId` is deprecated, and a node with no readable id is left out with a warning), so the list stays oldest first even when the
  forward walk stopped short of the newest reviews and one of them is newer than the listing; when a login's call fails it warns,
  naming the login, and still adds what the other logins' calls returned; the listing is returned alone only when every login's call failed. The dismissed ones are there for
  `ApprovalOnPush.forgetCoveredHeadDismissedElsewhere`, the pending one for
  `ReviewPublisher.dismissPendingBotReviews` (a pending review the bot left behind is deleted
  however many reviews the pull request has; an answer without the pending list warns and keeps
  the approvals); every other reader takes only `APPROVED`
  or `PENDING` reviews, or the bot's latest. Dismissed reviews only pile up, so the pages of them
  before the newest are read too (`before:` the page's `startCursor`, at most
  `MAX_DISMISSED_PAGES` pages a login); a page there that fails, or the page limit, warns and keeps
  what was read, approvals included, and must not fail the whole read. Do not read the reviews for
  a dismissal past `ReviewListing`, and do not replace the author filter with a longer walk over
  everybody's reviews. Do not narrow the walk to the
  bot's latest review, and never dismiss a review the bot did not write. An approval the push
  already dismissed lists as `DISMISSED` and is skipped.
- **One list of open findings decides what blocks.** `WeighedFindings` folds a round's findings
  over the earlier open ones (a finding raised again is one entry, at the grade of one of its two
  copies: the one that blocks under the configured mode, else one that posts inline, else the
  more severe) and weighs them under that mode, which `currentState` takes for the same reason.
  `VerdictBuilder` takes the review state and the confidence notice from it, and the check title,
  `VerdictDigest`, the ribbon, its "Not blocking" line, the Key Findings notes and the confidence
  line read the same fold (`PrSummaryGenerator.currentState` is its listing). The earlier open
  entry it folds over is already the copy `FollowUpAnalyzer.listedAsEarlierCopy` keeps among the
  stored rounds, so a grade that blocks reaches this fold from any earlier round. A new surface
  reads it too and never filters findings by `BlockingStrictness` on its own.
- **No "no issues" wording while anything is open** (#933). Every surface reads
  `ReviewResult.unresolvedPreviousCount()`; `ReviewPublisher.noIssuesBody` leads with the
  unresolved-previous message and `LargePrNudge` stays silent.
- **A round held for its coverage alone says so** (#1813), a first review or a follow-up.
  `ReviewResult.heldOnCoverageOnly` is the one test for it: nothing new, nothing open, no check to
  name, every earlier round readable, and part of the diff not reviewed. The review body then opens
  with `ReviewResult.partialReviewHold`, the sentence the check run carries
  (`VerdictBuilder.verdictSummaryFor`); the files are named by `truncationDisclosure`, as in the
  delta section, since `truncationNotice` announces findings and a verdict below it; and the
  summary's verdict line ends with "partial review". A round with findings and a round anything else
  holds keep their text.
- **A check that has not passed is named on every surface that states a verdict, whatever else
  the round holds.** The summary comment has its CI table; the review body of a round without
  findings has `ReviewPublisher.ciHoldSection`; the body of a round with findings carries the same
  list inside its verdict block (`findingsOpening`, `VerdictDigest.with`), on the threaded body and
  on both listing bodies; and the check run's counts line is followed by the CI clause
  (`VerdictBuilder.ciBesideFindings`). A promoted double-check item is a finding of the round, so
  a "0 new" round takes the with-findings paths too. What a check did is worded by
  `ReviewResult.CiCheck.outcome` ("failed", "is pending") in the review bodies
  (`ReviewPublisher.ciSection`) and the agent section (`AgentNextSteps.appendCi`), both over
  `ReviewResult.namedCiChecks` (20 checks, names clipped to 120 characters, the rest counted).
  The review bodies write each name with `CiCheck.postedName` (a code span, or a `<code>`
  element of character references for a name holding a `|`, at most about 2,200 characters for
  one name: `BatchedInlineReviewTest.theLongestPostedCheckNamesStillLeaveTheBlockClosed`), and so does the
  agent section, whose line also stops naming at `AgentNextSteps.MAX_CI_LINE_CHARS` and counts
  the rest. The checks are counted by
  `offendingCiChecksBrief` in the check run summary; the summary comment's CI table has its own
  header and status column (`PrSummaryGenerator.appendOffendingCiChecks`). In a
  body with findings the list sits inside the verdict block because `VerdictDigest.without` drops
  that block before a later round reads the body back (#455); do not add it as a part of its own.
  A new verdict branch or body path names the checks too
  (`VerdictBuilderTest.everyCheckSummaryCountsACheckThatHasNotPassed`,
  `BatchedInlineReviewTest.assertNamesTheChecks`).
- **A review body that counts open findings names them** (#1436). `OpenFindingNames` prints one row
  per entry of `ReviewResult.openPreviousFindings()`, so the rows equal the count: under the
  unresolved-previous message, and under the delta section of a review that raised findings. Only
  `CommentBodyLimit` cuts the list, and it says how many rows it left out.
  `FollowUpAnalyzer.withoutClosedFindingNames` removes the section by its lead-in, so the
  review-body fallback never reads the rows back as findings (#455).
- **An open item listed without a thread comes with the comment that clears it** (#548).
  `OpenFindingNames.clearingInstruction` is the one sentence, under `BotIdentity.primaryMention()`,
  with both the `resolved` and the `declined` comment. A review body carries it once: in the
  verdict opening when a blocking finding has no thread, else above the listings of this round's
  unthreaded findings (`ReviewPublisher.addUnderClearingInstruction`), else at the end of the open
  list, inside its markers, when a row has no thread link. It always stands above text of
  unbounded length and the open list takes it whole or not at all, so GitHub's length cut never
  leaves a part of it; `FollowUpAnalyzer.withoutClosedFindingNames` drops it on read-back only
  whole. The summary's "Things to double-check" list ends with it unless the Agent next steps
  block, which gives both comments, is in the comment; a summary with no such list that names a
  key finding the round opens no thread for takes it above the footer
  (`ReviewPublisher.instructingOnUnthreaded`, at publish and again when a refused thread corrects
  the manifest). A check-run summary that says findings remain unresolved on a round with nothing
  new ends with it, once and last, when one of them has no thread (a double-check item, a finding
  whose thread never reached the pull request, or a status with no finding to list), and never
  when all have one (`VerdictBuilder.checkSummary`). Whether a finding carried from an earlier
  round has a thread is one lookup, `FollowUpAnalyzer.openFindingThread`: the bot's own root
  comment for it among the inline comments the round loaded. The review body's open list
  (`OpenFindingNames.threadReference`), the manifest's `thread` flag and the summary's sentence
  (`ManifestThreads.onThePullRequest`, for an entry the round did not raise) and the check
  summary all ask it, with the finding as it is posted (after `PromptLabelScrubber`). Never read
  it from the grade: a critical, high or confident finding is rated for a thread
  (`Finding.postsInline`) and has none when it was past the comment cap or GitHub refused it. **A
  read that failed is never "no thread".** `ReviewContextLoader.fetchPullRequestComments` hands
  back the read with whether it is known to be complete (`InlineComments`, as
  `ReviewListing.Listed` does for reviews): a failed read is `UNREAD`, and one that returned as
  many comments as the client walks (`MAX_INLINE_COMMENTS`) is not complete either. A thread
  that is found is a thread whatever the read left out; one that is not found is missing only
  in a complete read, and otherwise unknown (`ManifestThreads.Presence.UNKNOWN`). Unknown is
  never said to be missing: the manifest keeps `thread` a boolean (`false`) and ends that entry
  with `"threadRead":false`, and the open list's row says the threads could not all be read
  (`OpenFindingNames.THREADS_UNREAD_MARK`, for a double-check item too, which can have had a
  thread posted later). The instruction is given for it all the same, on every surface that
  gives it for a finding known to have no thread: the sentence is conditional ("To clear an
  item that has no review thread…"), it states of no finding that it has none, and on a pull
  request past the comment ceiling nothing else would ever say it. So each surface asks one
  question, whether the thread is `PRESENT`: the summary (`instructingOnUnthreaded`), the
  check summary (`leavesAnUnthreadedFindingOpen`), the body's open list and verdict block
  (`OpenFindingNames.pointsAtAThread`) and the Agent next steps block, which lists the
  `resolved` comment of each finding not known to have a thread (`AgentNextSteps.render`
  takes the same answer, never the grade). With a thread found for every listed finding no
  surface instructs: the summary drops the sentence its double-check list ends with, and the
  Agent block gives no command. Two things are left alone because they are always right:
  the block's fixed reference, which lists every command whatever is open (its `resolved`
  line says "when it has no inline thread"), and README's command table. A finding this
  review raised is never unknown: it has the thread this review opened or none
  (`OpenFindingNames.Threads.raisedNow`), so a finding past the comment cap reads "no thread"
  in the verdict block as it does in the manifest, whatever was read of the inline comments.
  `SummaryAcrossRoundsTest.everySurfaceGivesOneAnswerForAThreadFoundNotFoundAndNotKnown`
  walks them. A caller that knows there is nothing to look for (a first review,
  `CiHoldRevisit`) passes `InlineComments.NONE`; never pass an empty list for a read that
  failed. The rest of the round still reads `ReviewContext.inlineComments()` as a plain list
  and goes on without thread context after a failed read. Every summary and review is published
  with the round's diff (`ManifestThreads.announced` takes no null `lineResolver`), so a round's
  own finding is never read from the grade either. One shape is left without
  the sentence: an open list squeezed to within the sentence's own length of GitHub's limit drops
  it whole. Every posted sentence
  that names the bot takes the login from `BotIdentity` (`MaintainerReplyService`,
  `RebuttalContradiction` and `FollowUpAnalyzer` have their own, about one thread or one reply);
  none hard-codes it, and none says such a finding cannot be resolved. A mention is `@` and
  `BotIdentity.primaryMention()`, and the bot's name is `BotIdentity.displayName()` (see
  [GitHub output visual identity](#github-output-visual-identity)). `BotNameSpellingTest` fails
  on an `@` written before the brand in a string literal, and on a literal ending in an `@` that
  is concatenated or appended to anything but a `primaryMention()` read, unless it lists the case
  with a reason. A new surface that lists unthreaded findings adds the instruction too.
- **A decline is weighed, on every round it applies to** (#169, #947). One write-access reply whose
  premise the reviewed code contradicts reopens the finding (`recheckDeclines`); a second reply
  always stands. A decline on an older round's finding goes through the same test in the backstop
  (`backstopEntry`, `reopenedEarlierDecline`): held `unresolved` when contradicted or resting on
  an unconfirmed premise, otherwise `justified` with `EARLIER_ROUND_ID` (0). Id 0 maps to no
  finding, so nothing keyed by id resolves or learns from it; the standing decline instead carries
  its finding and the root of its own thread, found by marker and content
  (`ReviewResult.EarlierRound`), which `ReviewPublisher.resolveAddressedThreads` resolves and
  `FollowUpAnalyzer.survivingEarlierRoundDeclines` offers to the learnings capture (#958). The
  backstop works a standing decline out again every round, so only the round that records it counts
  and names it: the one that loaded the finding's row open (`ReviewContext.openBefore`,
  `PreviousFindingStatus.declinedSince`, #1410). The effective round's decline is kept once the
  same way: a `justified` on a finding whose row already said so (`ReviewContext.declinedBefore`)
  is dropped (`VerdictBuilder.withoutRepeatedDeclines`), since the model may report it again and
  the same directive answers again. Every surface shows
  `ReviewResult.justifiedPreviousCount`, never `previousCount("justified")`, so resolved,
  superseded, justified and still open add up to the findings carried in (`OpenSetInvariants`);
  with the rows unread, or no row, a decline is taken for an old one and not counted. An
  answered older finding about the PR description whose quoted claim the PR text no longer holds
  is numbered for the model (#1701, below), so its `resolved` closes the finding before the
  backstop records the reply as a decline; any other status leaves that standing decline. A
  finding about code is never numbered that way, so its decline keeps this re-check.
- **A finding kept open over a reply is told what settles it, never to reply again** (#963,
  #1701). An effective-round finding still `unresolved` after a write-access reply on its thread
  gets `RebuttalContradiction.unsettledReplyNote` (`FollowUpAnalyzer.explainUnsettledReplies`,
  while the re-check is enabled): the model's reason, or the content check's note when it held a
  `resolved` (`CONTRADICTED_NOTE`, `DESCRIPTION_HELD_NOTE`), under `REPLY_LEAD_IN` and ended by one
  full stop, then the exits that settle it, whatever the number of replies: changing the code
  (editing the description named first under `DESCRIPTION_HELD_NOTE`), `@thrillhousebot resolved`
  replied on its thread (`clearedOnOwnThread`), and the `declined` directive on the PR
  conversation (`declineNamedInConversation`), both under `BotIdentity.primaryMention`. The
  directives are code spans on the reason's line, so the reason is flattened to one line and each
  backtick no run of its own closes is escaped (`RebuttalContradiction.beforeACodeSpan`, over
  `CodeSpans.selfContained`): it would pair with the first directive's and `prose` would post the
  mentions guarded. A reopened conversation decline's note, which quotes the claim and the code
  line, gets the same before `conversationRecheckHint`. The reason's full stop is not doubled
  after closing quotes, brackets or emphasis markers (`endingASentence`, one pass from the end).
  A trailing `*`, `_` or `~` counts as closing emphasis only when a run of the same marker before
  it can open emphasis (a character other than a blank follows it) and the sentence end before it
  follows a letter or digit, closing quotes and brackets aside (`closesEmphasis`). So
  `java.util.*`, `src/*.java and .*` and `java.util.* and java.io.*` still get a full stop. Known
  limit: a pattern that ends in a word's `.*` after an opening marker, as in
  `Match *.java or foo.*`, reads as emphasis, as GitHub shows it, and gets none
  (`RebuttalContradictionTest.aPatternAfterAWordWithAnOpeningMarkerBeforeItReadsAsEmphasis`).
  A further reply is only weighed again: `declineContradiction` acts on a `justified` alone, so no
  rule ends this hold on a second reply, and on #1647 the model read both replies as a fix and the
  content check held the finding both times. "Reply again" is said only where a second reply ends
  a push-back: the re-check's notes (`NOTE_LEAD_IN`: `Contradiction.note`, `heldPremiseNote`,
  `unconfirmedPremiseNote`) and `conversationRecheckHint`. `KeptFindingExitsTest` takes each exit
  round after round. Known
  limits: the thread clear needs the thread its marker finds (`markerRootComment`), while the note
  is also written for one found by title alone; the conversation decline does not name a finding
  whose posted locator another finding shares (`conversationMayName`); and with the re-check off
  no note is written.
- **Only a verified writer's comment changes a finding's status.** `VerifiedWritersResolver` asks
  GitHub for the collaborator permission of each distinct comment author whose
  `author_association` could hold write access, once per review in `ReviewContextLoader.load`
  (where the installation is known), and the answer travels as `ReviewContext.verifiedWriters`.
  Every reply, clear and decline check in `FollowUpAnalyzer` reads `VerifiedWriters.isWriter`
  (`hasHumanReply`, `humanReplies`, `threadDeclineSources`, `clearedOnOwnThread`,
  `isMaintainerConversationComment`); the association alone grants nothing, since a `MEMBER` or
  `COLLABORATOR` can hold read or triage access only. A failed or impossible lookup leaves the
  author out, so the finding stays open. A model `justified` with no verified reply on the
  finding's thread goes back to `unresolved` (`withoutUnconfirmedDeclines`, run first in
  `VerdictBuilder.build` and again inside `recheckDeclines`, whether or not the re-check is
  enabled); a verified conversation decline restores it. A `justified` under a number that
  names no listed finding never reaches the verdict or the counts: `ModelStatusScreen` drops it
  when the review call returns (`UnconfirmedDeclineAcrossRoundsTest`). The reply's "no write access" label in
  the prompt is guidance, not the control. `MaintainerReplyService` acknowledges a directive by
  the same permission (`ManualReviewAuthorizer.holdsWriteAccess`), never the allowlist. Do not
  add an association-only path, or a default that treats an unverified author as a writer. The one
  exception only holds a finding open: the stand-in close of a carried finding (#1631,
  `FollowUpAnalyzer.answeredByAMaintainer` over `possibleWriters`) takes a reply or directive from
  any author whose association could hold write access as an answer, so a lookup that failed
  cannot let it close a finding a maintainer answered. It never clears, declines or closes
  anything.
- **The acknowledgement on the conversation answers every directive and decides nothing**
  (`DirectiveFeedback`, #1652, #1714, #1724). What matched is asked of
  `FollowUpAnalyzer.ConversationDirectives`, the review's own rule, for the comment and then for
  each line on its own: which stored findings stand at the place it names? One decision (`answer`)
  and one renderer say it, whatever the comment. "The next review will" is written only for what the
  review matches; the fixed text that promises it for "every finding this comment names" is posted
  only when no finding is stored or the rows could not be read. A place is a finding's when the path
  is its own, or behind `./`, `/`, `a/`, `b/` or the address of the repository's files: `docs/x.md`
  is not `x.md`, unless the review reads the line as naming it. Only a line with no finding at a
  place is read for one (`firstPlaceIn`), to say what was looked for. `directiveUses` tells which
  lines those are, and only the acknowledgement reads it; do not clear or decline from it, or loosen
  the match to make a reply simpler. A directive that names no open finding is told apart: another
  title at that `path:line` (whose finding may be matched by another directive already), a line
  number that runs on as in a range, a row that is not open (its status in words; a row does not
  keep whether `resolved` was a fix or a clear, so the reply says "fixed or cleared"), a row without
  a title (the review matches one by a description no row keeps), two rows posted as one name, the
  file only, nothing. All of that is said of a directive's own line, and of the first place on it;
  for a `resolved` directive whose line gives no place, the first line of its text that gives one
  stands for it (`lineOf`). Every other line, a reason or a note, may be plain prose about a finding
  the comment matched, so nothing is said against it (`answerAside`): it gets at most the directive
  for an open, unmatched finding whose `path:line` it opens with, after a bullet or the word. In a
  `resolved` comment, which the review reads whole, a closed finding it names is still listed. A
  list of `resolved` or `declined` items under a mention that stands alone is answered item by item
  like directives. Any other text of the author's beside that list, or an item that ends in a
  question mark, makes the comment a question for the model, which is given the open findings the
  comment names (`MaintainerReplyService.findingsNamedIn`, only for an author with write access, and
  read only when the text has a colon before a digit).
  - The directives shown stand in fenced blocks, one each, so neither the reply nor a `>` quote of
    it is one (one pasted without its fence is, as intended). Each finding is shown once, under the
    first heading that fits it. Each is written so that pasting it names its finding: the locator is
    a `codeSpan`, and the title is as stored when `proseLine` leaves it unchanged, else `inline`. A
    title or path cut to its column is never shown as one, because the review looks for the whole
    title. The line for the reason, pasted as shown, is no reason
    (`FollowUpAnalyzer.REASON_PLACEHOLDER`): the decline counts as a bare one and is not remembered
    as a learning.
  - Rows that cannot be read are not "nothing on record": the reply is the one that needs no rows,
    with a word on it. `theReplyToAGeneratedCommentSaysOfEachDirectiveWhatIsTrue` checks whole
    replies against a small model of the rows; a new kind of answer needs its case there. Someone
    without write access gets the same refusal as before, and no row is read for them.
  - Each opening of a reply is in `OutdatedOutputHider`, so the next review hides it.
- **Every finding carried in gets a status, and an earlier round's close is recorded once**
  (#957, #959, #1066). **An open finding is the unit that is listed, counted and closed**
  (`FollowUpAnalyzer.heldEntries`). Whether two findings are one defect is decided once, when the
  later one is raised: the guard drops a repeat of an open thread and a thread replaces the
  double-check item it was raised for (the four decisions and the test each one uses are listed
  under the double-check rule below), and the stored rounds carry that decision. The backstop
  merges nothing afterwards. It used to group the open findings of
  different rounds by the looser `isSameFinding` and keep one entry per group, and every one of
  these followed (ThrillhouseBot-test #292, #303): an open thread left the list for another
  thread or for an item; the same two findings were two entries while the model reported the
  newer and one once it did not, so totals fell with nothing resolved; a reply on one thread
  settled every member, a more severe one included. Do not bring a merge back at count time: two
  stored findings that restate each other (a restatement more severe than the thread it
  restates) are two entries in every round, and listing a defect twice is the safe direction.
  One stored finding raised again under its own file, line and title is one key to every replay,
  and the later copy is the one a replay keeps, so `listedAsEarlierCopy` lists the earlier copy
  while it blocks under some `BlockingStrictness` and the later does not (a HIGH raised again as
  MEDIUM and then LOW took the verdict from changes requested to a comment with nothing closed),
  or while it is a double-check item whose lower-rated copy got no thread. A re-raise at a higher
  grade is taken. The rules between two rounds are in `OpenSetInvariants`: every entry carried in
  gets exactly one status, the open total drops only by what a status closed, each displayed
  count is the number of statuses of that kind, the verdict does not fall when nothing closed, and
  the open set is the same whether the model reports a finding unresolved or says nothing.
  `SummaryAcrossRoundsTest` and `OpenSetRoundsTest` check them on synthetic rounds fed forward
  (`FollowUpRounds`) under every `BlockingStrictness`, and `OpenSetCorpusReplayTest` on every
  round of the 16 corpus pull requests against their own threads.
  `backstopEntry` gives each open finding one entry: a hold, `resolved` for a
  maintainer's clear (a conversation directive, or `@thrillhousebot resolved` replied on its own
  thread, `clearedOnOwnThread`), `superseded` when its code left the diff, `resolved` when its
  code is still there but its suggested fix landed (`suggestedFixLanded`: every line of
  `suggestion_new` minus `suggestion_old` is an added line of the file within the suggestion's
  length of where `suggestion_old` sits (`DiffLineResolver.addsEveryLineNear`), one of at least
  `MIN_FIX_LINE_CHARS`; lean to hold, a false close is worse than a missed one), `resolved` under
  `SecurityScan.STAND_IN_NOTE` when no maintainer answered it and it reports a secret on lines that
  assign only an interpolation or a placeholder (`unansweredEntry`, the rule below),
  `justified` for a conversation decline (re-checked like the effective round's), or the thread
  decline's outcome. A clear is checked before presence, so it is not swallowed by the supersede.
  The stand-in arm comes after the clear, model-resolved, vanished and conversation-decline arms
  and before the thread-reply one, so a declined or answered finding keeps its state. Each backstop
  status carries `ReviewResult.EarlierRound`; its id is relative to its own round, and
  `HeadMovedGuard` hands on findings, never statuses, so it is not carried. An entry the round
  closed keeps its close when this round's own finding replaces it (`carriedByReplacement`, #1437):
  dropped, the finding carried in left with no status. A `resolved` or `superseded` entry
  (`PreviousFindingStatus.closesEarlierRound`) also carries its own thread's root
  (`markerRootComment`: marker and own content, no reply required), so `resolveAddressedThreads`
  resolves it; it counts in `ReviewResult.resolvedPreviousCount` and `ClosedFindingNames` names it
  from the finding. Every close is counted and named, one per finding: the displayed counts are
  the statuses. The orchestrator then records those findings
  (`ReviewResult.earlierRoundClosedMembers`), with the round's stored response
  (`ReviewResponse.closedEarlierRound`, never written by the model: `ReviewResponseParser` drops
  it from every answer, and every lane rebuilds the response through `ReviewResponse.builder()`
  without naming it in `SummaryCall.persistWithSummary`), and
  `replayRounds` drops them from every later replay, so no later round resolves, names or counts
  them again (#470). The same write stores the round's final status for each of the effective
  round's findings in place of the model's (`ReviewResult.recordedResponse`, #1409): a clear,
  a supersede, a re-checked decline or a replacement the verdict applied is what later rounds
  replay, and a stored `superseded` closes like `resolved` and `justified`
  (`closesStoredFinding`) when it is the bot's own, which carries `SUPERSEDED_NOTE`. The status
  field is free text from the model, and only `resolved`, `justified` and `unresolved` are the
  model's to give: `VerdictBuilder` reads any other value, in any case or padding, as
  `unresolved` (`FollowUpAnalyzer.asTheModelMayGive`) before it is weighed or stored, so
  `superseded` comes only from the bot's own check that the code left the diff. A round stored
  by an earlier release can hold a `superseded` the model answered, under the model's note, for
  code that never left the diff; replayed as a close it took an open blocker out of every later
  round, so a stored `superseded` under any other note leaves the finding open and the backstop
  judges it by the code (`ModelGivenStatusTest`). Before #1409 a finding the code closed was
  replayed open and closed
  again the next round. Folding carried findings into a round
  (`SupersededFindingsCarryover.joined`, `joinedUnscreened`)
  keeps that round's `closedEarlierRound`. `hasSupersededPrevious` still leaves earlier rounds out, so an older close
  never re-posts the summary. Holds and standing declines are recomputed every round. The
  summary's status table counts every status.
- **An open finding is held to the stand-in rule each round** (#1631). A finding carried from an
  earlier round that reports a secret on lines assigning only an interpolation or a placeholder is
  closed as a new one is dropped (`SecurityScan.reportsCarriedStandInSecret`, over
  `reportsStandInSecret`, with the lines read once), `resolved` under `SecurityScan.STAND_IN_NOTE`,
  which `ClosedThisRound` shows: the effective round's by its id
  (`FollowUpAnalyzer.closeStandInSecrets`, after `withoutPhantomUnresolved`, so an id the model
  reported twice is closed once), so the next round's `settledPreviousIds` sees it and a later
  supersede does not count it again (#470), and an older round's by the backstop, recorded in
  `closed_earlier_round`. The effective round's step closes only a finding no newer round settled,
  that the round reports `unresolved` or not at all, and that no maintainer answered on its own
  thread, cleared or declined from the conversation (`answeredByAMaintainer`); those are left to the
  step that weighs them, so the outcome is the same whether the model reports the finding or says
  nothing. For this close any non-bot author whose association could hold write access answers,
  confirmed or not (`possibleWriters`, `VerifiedWriters.mayHoldWriteAccess`), so a permission lookup
  that failed does not let it close a finding a maintainer answered, and neither writer closes
  anything when the inline comments were not read in full (`InlineComments.complete`): a failed read
  is never "no reply". Known limit: the conversation comments carry no such signal. A read of them
  that failed, or that stopped at `ReviewContextLoader.MAX_CONVERSATION_COMMENTS`, is handed on as
  the comments it got, so a clear or decline directive it missed does not hold the close. Three
  rails hold a carried finding that a new one is not held to. No line it reads, its own included,
  gives a credential-named key a value from a source the screen does not follow, a command or an
  expression such as `${{ inputs.X }}` (`SecretScanner.Assignment.unfollowed`,
  `StandInLines.readsUnfollowedSource`): a new finding on its own line stands in on such a value, a
  carried one is held; another key's such value, `RUN_ID: ${{ github.run_id }}` beside the
  credential, holds nothing. Its line is read only where it was raised
  (`StandInLines.citedAsRaised`): never when it was raised on the lines the pull request removes, as
  the side stored with it says (`DiffLineResolver.raisedAnchor`) or its quote stands on removed
  lines alone (`quotedOnRemovedLinesOnly`); otherwise when its file is unchanged since the round
  that raised it, or when its `suggestion_old` stands exactly once in the file, read whole
  (`StandInFile.whole`), on a run holding the line (`DiffLineResolver.onlyRun`, searched once for
  each view and quote, `StandInFile.View.onlyRunOf`, so findings quoting the same lines share the
  search). A quote that stands twice, such as an `env:` key alone, a file not read whole, or one
  past `StandInFile.JUDGED_CHARACTERS` (`View.withinJudgingBudget`), holds the finding. And, in any
  file, every variable the lines read copy into a credential-named key is declared above the line
  that copies it, by a bare `ARG X` or a line on which the copy check reads an assignment to `X`,
  with every line from the first down to the copy held by the file as the copy check reads it
  (`StandInFile.whole`: the diff when it shows every line, else the file at the head commit, else
  the lines the diff shows), which is all a Dockerfile needs, as an `ARG` or `ENV` comes before its
  use; in any other file a value the copy check follows a copied variable to can stand below the
  copy and still be the one used (YAML keys come in any order, so a workflow's `env:` can follow its
  `jobs:` and a job's its `steps:`; a later definition wins in a properties file; a shell function's
  body runs after the lines below it), so once the lines read copy any variable, a secret's name
  included, the file must be read whole, the diff whole or the head file read
  (`StandInLines.copiedVariablesDeclaredInView`, `copiesFollowedPastTheView`); a declaration below
  the copy holds the finding; where the lines run unbroken from the first and where each variable is
  first declared are worked out once for each view of a file (`StandInFile.View.declarations`,
  `StandInDeclarations`), so a copy costs a lookup whatever the number of copies or findings, and
  each line is parsed through the file's budget (`View.parse`), the first it cannot parse ending the
  run as a gap does, and a view past the budget holding none, so a file past it holds the finding;
  the rail reads nothing when the reading was incomplete, whichever check runs first
  (`StandInThreadsBudgetTest`); a value an assignment reads from a `${{ secrets.X }}` or `${{ vars.X
  }}` reference, which no file declares, needs no declaration (`SecretScanner.Assignment.context`,
  read per assignment, so such a reference elsewhere on the line exempts no other copy), and one
  read from `${{ env.X }}` copies `X` as `${X}` does. A bare `ARG` that names more than one argument
  or runs on to another line declares nothing to this rail, so a carried finding on its copy is held
  while a new one is dropped. Do not apply the third rail to new findings: a new finding on `ENV
  X_TOKEN=${X_TOKEN}` with no visible declaration is dropped
  (`FindingPipelineSecurityScanTest.aModelSecretFindingOnAnInterpolationIsDroppedBeforeTheMerge`). A
  container build file named with a qualifier joined by `-` or `_` (`Dockerfile-prod`,
  `prod_Dockerfile`) is a Dockerfile to the screen and to the IaC scan (`IacScanner.isDockerfile`),
  as `prod.Dockerfile` is. The rule always runs, with the scan off too (`SecurityScan.disabled()`),
  and only closes. The `StandInThreads*Test` classes pin each case, by subject, on the fixtures in
  `StandInThreads`, and `StandInThreadsCorpusTest` replays round 20 of the corpus over the files its
  threads are on (`src/test/resources/followup/stand-in-threads.json`).
- **A previous finding's status comes from its file's content first** (#1319). The review knows,
  per prior round, which files changed since the head that round reviewed:
  `review/RoundFileChanges`, one `GET /compare/{round head}...{head}` per distinct round head
  (heads from `ReviewSessionPersistence.findAllPriorCommitShas`, at most
  `RoundFileChanges.MAX_COMPARISONS` per review), read through
  `DiffLineResolver.fileChangeSince(round, path)` with the round's position newest first. The
  comparison is three-dot, so it is read only when the head is `ahead` of the round's head or
  `identical` to it; a diverged (force-pushed) history, a failed call, a listing at GitHub's
  300-file cap and a history whose heads do not line up with its responses all answer
  `UNKNOWN`, and then everything behaves as before. A pure rename (no changes)
  is unchanged. The comparison's patches also give the lines added since a round
  (`RoundChanges.addedLinesSince`, unknown for a file listed with no patch): a re-raised finding
  is a gap its prior's fix left (`FollowUpAnalyzer.leftByFix`, #1388) only when its quote reaches
  a line added since the round that raised the prior, and a quote on older lines is dropped as a
  replied duplicate; lines not known keep the finding. The order: a file `UNCHANGED` since the raising round is open, never superseded,
  never model-resolved and never asked about (`isStillOpen`, `unchangedSince`, `hasVanished`,
  `addUnreportedVanished`), unless another changed file its title or description names (by path,
  or by a file name with an extension no other changed file shares) changed since that round
  (`NamedFiles.changedSince`, #1316): a docs-versus-code finding fixed in the document is then
  asked about and its `resolved` stands. A finding about the PR description is fixed in the
  description, not in its file: see the next rule (#1701). A present anchor is open, except that
  a model `resolved` stands on a changed file (`ModelStatusScreen`); an anchor gone with the
  suggested replacement added in the
  file is `resolved` (`replacementLanded`, `REPLACEMENT_LANDED_NOTE`), not superseded; an anchor
  gone with nothing matching is superseded, as before (the model's `unresolved` cannot keep it, its
  `resolved` closes it); a maintainer's reply or directive works as before. An older round's open
  finding that no maintainer answered on its thread is numbered for the model after the effective
  round's (`FollowUpAnalyzer.priorListing`) whenever a `resolved` could stand for it: first those
  on a changed file, then those whose file's change is `UNKNOWN` (past `MAX_COMPARISONS` heads, at
  the file cap) or that name a changed file, so every open finding of every round gets a status
  (#1316); one whose file and named files are unchanged is held without asking, unless the PR
  text no longer holds what it quotes (#1701, next rule). Its status never joins the round's
  own: `PriorListing.ofEffectiveRound` takes
  it out in `VerdictBuilder.build`, and its `resolved` reaches the backstop as an
  `EARLIER_ROUND_ID` status carrying the finding's key (`earlierRoundResolutions`), which closes
  the finding under `MODEL_RESOLVED_NOTE` and records the close with the round like any earlier
  round's close. The stored response may still hold such a status under its listing id; every
  replay maps ids onto the round it reported on and skips one past it.
- **A finding about the PR description is closed by fixing the description** (#1701). Such a
  finding sits on a line of code, but its file stays unchanged when the author corrects the
  description, so the #1319 rule above held the model's `resolved`: the finding stayed open until
  a maintainer cleared it (`@thrillhousebot resolved` on its thread) or declined it, and on an
  older round's finding any maintainer reply on its thread closed it as declined (#1647).
  `DescriptionClaims` reads a finding only when its title has the PR text stating or claiming
  something: the PR, or its description, title or body, followed by states, says, claims or
  promises, present or past, or two of those parts named together and followed by say, state, claim
  or promise ("the PR title and description say", "the PR's title and body state")
  (`DescriptionGapScreen.namesPrText`; not a linked issue, the author, a bare "description", or a PR
  that "reads" a value or a description that "reaches" a screen, which is code handling the PR
  text).
  It weighs only the passages a cue of that kind attributes to the PR text
  (`DescriptionGapScreen.prTextQuotes`, the loop `misquotes` uses over its own narrower cue list,
  `PR_TEXT_CUES`): not the author's words, which can be a thread reply, another document's
  description, or a claim verb opening a clause, all of which `CLAIM_CUES` still reads in a gap
  bullet. A code defect that cites the description as its intent states the defect in its title
  and keeps the content check. It also needs no `suggestion_new` and a rating below high; with no
  PR text it reads none. `stillHeld` is true while the text holds any passage it weighs, a one-word
  one as that whole word (`DescriptionGapScreen.holds`); `withdrawn` while it holds none and at
  least one is long enough to show it was taken out (`judged`); a quote with no letter or digit
  holds only where the text has it word for word. The text is the PR's title and description,
  without the `Title: ` and `Description:` labels `PromptSections.prContext` puts before them (a
  quote that opens with one of them is looked up without it), and the text is looked up as written
  and as GitHub shows its markup (`MarkupText`, in one pass: HTML comments out; a tag out where
  CommonMark's tag grammar reads one, each blank and each quoted value in it holding at most one
  line ending, the first character the grammar refuses or a `<` ending it; an inline or reference
  link read as its text, its text, destination or label running over at most one line ending;
  character references decoded), a passage held either way being held, so reading the markup can
  only hold more.
  - The model's `resolved` is still needed. On a file unchanged since the raising round, or whose
    change is unknown with its anchor present, `ModelStatusScreen` lets it stand when the claim is
    withdrawn and holds it under `DESCRIPTION_HELD_NOTE` while the text still holds a passage.
    After a maintainer's reply on its thread, the review body's note names editing the
    description first among the exits (see the reply note rule above).
  - An older round's such finding that no file rule lists is numbered last (`priorListing`'s
    `CLAIM_WITHDRAWN` tier, after the changed and the unknown ones, so no other id moves), answered
    on its own thread or not, and left out of the "answered in earlier rounds" section by that
    section's own identity, file and title (`withoutNumbered`), so a same-title copy on another
    line, which that section would show with the numbered finding's thread, is listed nowhere.
    Its `resolved` reaches the backstop as any older listed finding's does
    and closes it under `MODEL_RESOLVED_NOTE`, which names no reason for that, ahead of a reply's
    standing decline.
  - The loader, the pipeline and the verdict list from one text, byte for byte:
    `PromptSections.prContext` of the request's title and description. The loader builds it from
    `req`; the pipeline unfences the prompt's `prContext` (`FindingPipeline.prText`, both lanes,
    never the clipped copy `PrContextBudget.bound` makes); the verdict reads
    `VerdictBuilder.RoundSources.prText`, never the claim text, which adds the linked-issue
    section. Given different texts the ids would drift: a `resolved` under one number could close
    another finding.
  - Limits. Never closed this way: a finding whose title does not say what the PR text states (a
    bare "The description says" or "Description claims", or a word between the name and the verb, as
    in "PR description still says"), one written in another language than English (the cues read
    English only, also with `review.language: pt-BR`), one that quotes nothing a PR-text cue
    attributes (a paraphrase, a bare "the description says", a value in backticks, which is no
    quote), one whose only passages are too short to show they went (a single word, or no letter or
    digit at all: such a passage holds the finding while the title or description has it, but its
    absence withdraws nothing), one with `suggestion_new`, one rated high or critical, and one with
    no file; their exits are a maintainer's clear or decline.
    `DescriptionClaimsTest.theStatedLimitsHold` pins the title, the language, the unattributed
    quotes and the single word; `DescriptionClaimsTest.aQuoteWithNoWordTheTextLacksHoldsNothing` the
    passage with no letter or digit;
    `DescriptionFindingStatusTest.aDescriptionFindingWithSuggestedCodeOrRatedHighIsHeldToItsFile`
    `suggestion_new` and the rating;
    `ModelStatusScreenTest.aResolvedOnAFindingWithNoFileOrAnUnchangedRenameIsHeld` no file. A title
    that says what the PR text states above a quote it never held reads as withdrawn, so such a
    finding is asked about every round and a mistaken `resolved` stands; that takes two mistakes of
    the model's
    (`DescriptionClaimsTest.aPrNamingTitleThatQuotesWhatThePrNeverSaidReadsAsWithdrawn`). A code
    defect framed as the PR's claim ("Pull request states retries are idempotent but submit() is
    not", quoting "retries are idempotent") closes on a description edit and one mistaken `resolved`
    (`theStatedLimitsHold`). A claim the text still makes reads as withdrawn, so the finding closes
    if the model also reports it `resolved` by mistake, when the text makes it in other characters
    (fullwidth digits) or other words (`theStatedLimitsHold`), or writes the quoted passage in a
    rarer Markdown form that `MarkupText` reads otherwise than GitHub
    (`MarkupTextTest.theFormsReadOtherwiseThanGitHubReadsThemAreTheStatedLimits`,
    `DescriptionClaimsTest.markdownReadOtherwiseThanGitHubReadsItLeavesTheQuoteGone`): link text
    that runs over three lines or more (`[see the`, `release notes` and `dated](url)` on lines of
    their own); brackets inside link text (`[see [the notes] dated](url)`); a `[` inside a
    destination (`[dated](https://x.io/a[1])`); a destination with a line ending on each side of it
    (`[dated](`, `url` and `)` on lines of their own); a bracketed word just before a link, which
    GitHub shows as text and the link (`[x][dated](url)`, read here as one reference link labelled
    `dated`); a named reference other than `&nbsp;`, `&amp;`, `&lt;`, `&gt;`, `&quot;` and `&apos;`,
    such as the separators `&ensp;`, `&emsp;`, `&thinsp;`, `&ndash;` and `&mdash;`
    (`dated&ensp;2026-12-04`); a `<` inside a quoted attribute value
    (`dated <span title="a<b">2026-12-04</span>`); a quoted attribute value over three lines or
    more, which no tag holds here, since a quoted value ends at its second line ending
    (`dated <span title="a`, `b` and `c">2026-12-04</span>` on lines of their own); a tag in a code
    span, which is read as one, so a code span holding `<img alt="` and a later one holding `">`, on
    the same line or the next, hide the text between them; a declaration, which CommonMark reads as
    HTML (`dated <!DOCTYPE html> 2026-12-04`); and, inside an HTML block (a line opening with `<p>`,
    `<div>`, `<details>` and the like), what GitHub's HTML parser reads as a tag and the inline
    grammar refuses, such as an unquoted value holding `=`
    (`<p>Release dated <a href=https://x.io/r?v=2>2026-12-04</a></p>`, the inline side pinned by
    `a <b c=d=e> f` in `MarkupTextTest.whatOpensNoMarkupStaysAsWritten`) or an autolink-shaped
    `<https://example.com/n>`. Leaving such an autolink as written matches GitHub, which shows its
    URL, in a paragraph only. The other way, a passage around a tag reads as held, and a `resolved`
    on the finding is held, where GitHub shows no tag but one is read here: a `>` that starts a line
    in a blank between a tag's parts (`dated <b`, then `>2026</b>` on the next line), which opens a
    block quote on GitHub, closes the tag here. A quoted value whose second line starts a block on
    GitHub, such as a block quote, is read here as one value, both ways: a passage around the tag
    reads as held (`dated <span title="x`, then `> y">2026</span>`), and one on that second line
    reads as gone (`<img alt="x`, then `> dated&nbsp;2026-12-04">`). A passage a word for word
    lookup finds is held: a quote with no letter or digit is looked up as written in the title and
    description, its blanks at either end aside
    (`DescriptionClaimsTest.aQuoteWithNoWordHoldsTheFindingWhereTheTextHasItWordForWord`). A
    numbered older finding is shown without its thread replies
    (`DescriptionFindingAcrossRoundsTest.aSameTitleCopyOfANumberedFindingIsNotListedAsAnswered`),
    and its file must be wholly in a call (`scopeStatusesToBatch`), or it stays held
    (`FindingPipelineTest.anOlderDescriptionFindingsResolvedIsScopedToTheCallThatSawItsFile`). A
    model `justified` on a listed older finding is dropped, as before, so an answered one not
    reported resolved still closes as a standing decline
    (`DescriptionFindingAcrossRoundsTest.withoutTheModelsResolvedTheReplyStillSettlesItAsBefore`). A
    description finding cleared from the conversation is not raised again while its file is
    unchanged, whatever the description says later: that is the general rule for a cleared finding,
    which compares the file only (#1430,
    `ConversationClearedDuplicateTest.aClearedItemRaisedAgainOnAnUnchangedFileIsDropped`). The text
    is the one the review read when it started; nothing is stored, the rule is recomputed every
    round, and a closed finding stays closed if the description goes back to the old claim
    (`DescriptionFindingAcrossRoundsTest.aClosedFindingStaysClosedWhenTheDescriptionGoesBack`). When
    the previous-findings section passes its token share, every entry is cut to its entry line and
    then the last entries, these among them, are left out first
    (`DiffBudgetPlanner.boundPreviousFindings`,
    `DiffBudgetPlannerTest.entriesThatStillDoNotFitAreDroppedFromTheTailAndDisclosed`); a left-out
    one gets no status and stays open, as a listed one the model leaves unreported does
    (`DescriptionFindingAcrossRoundsTest.aListedFindingTheModelLeavesUnreportedStaysOpen`).
- **Every patch is parsed once, by one parser, with both sides** (#1321). `PatchIndex` is the
  only parser: `DiffLineResolver` (over `DiffIndex.ofPatches`, built once per review), the quote
  check and the framework filter (over `DiffIndex.ofFormattedDiff` of the call's own text, which
  can be clipped), `PatchLines`, `PatchCoverageResolver.addedLines` and `DiffLineNumbers.annotate`
  read its lines, and `DiffParsersAgreementTest` pins that they number every line alike. A quote
  or anchor matches a run of one hunk only, never across two. Presence
  (`DiffLineResolver.isFindingPresent`) reads the right side of the patch, then the whole head
  file of a changed file that is not removed (`HeadFileLines`, read like
  `CitedLocationResolver.readLines`, at most `HeadFileLines.MAX_FILES` per review, its own count),
  so an anchor running past the patch's three context lines is not read as gone (#1318). An
  unreadable file adds nothing. A stored finding does not record which side its anchor quotes, so
  every caller asks on the right side; `Side.LEFT` (the removal still in the patch, or the head
  file still lacking the anchor) is for the per-finding store of #1319. Do not infer the side from
  a match on removed lines: a finding on existing code that the author fixed by deleting it shows
  the same removed lines, and reading those as present would hold it open for good.
- **A "Things to double-check" item is counted once and replaced only by the same defect** (#951,
  #961). A listed-only repeat at no higher severity is dropped by the open-thread guard
  (`restatesListed`); a finding with a review thread, at any severity, or one rated the same or
  higher replaces the item (`FollowUpAnalyzer.replaces`, `replacedPriors`, `withoutReplaced`).
  The thread is the item's own, so the item is not kept beside it under "Same issue as" and counted
  twice (ThrillhouseBot-test #303, `zig/Dockerfile:2`); an item is rated medium at most
  (`FindingPlacement`), so the rating it gives up cannot hold a verdict. The thread has to exist
  (`FollowUpAnalyzer.Threads`): a stored round's finding counts when the pull request carries the
  bot's comment for it, so a lower-rated copy whose thread GitHub refused, or that fell past the
  comment cap, leaves the item listed at its own rating. Only the round being built goes by what
  it is set to post, since nothing is posted yet: `ManifestThreads.setToPost` (rated for a thread,
  on a changed file, within `maxReviewComments`), the one decision the manifest's `thread` flag,
  this replacement and the delta's "now posted as threads" line all read. A thread GitHub then
  refuses is found missing by the next round, which lists the item again. An item a later earlier
  round replaced
  leaves the backstop's open set (`withoutReplacedByLaterRounds`, #1319): held, it is not counted,
  and the defect left the counts with it (ThrillhouseBot-test #303, 21 to 19). Every such
  replacement is logged with both findings (`logCountedOnce`). An item this round's own finding
  replaces
  (`replacedThisRound`) keeps an `unresolved` status under `REPLACED_NOTE` and is listed as its
  replacement in the still-open set, so "Still present" adds up to the findings carried in and the
  summary folds it into the round's entry as open since an earlier review; the delta section does
  not count it as new (`FollowUpDeltaSummary.newFindingCount`, #969). It names the thread on its
  own line instead (`FollowUpDeltaSummary.promotedThreads`, from the statuses under `REPLACED_NOTE`),
  and a replacement that gets no thread on another (`FollowUpDeltaSummary.replacements`). The
  section renders for any round that raised a finding, new or not: a body listing only a
  replacement lost the section and the open list with it (#1831, ThrillhouseBot-test#297). The
  new-findings count says how many new findings have no thread (#1312) and names each new
  finding under it, so no count of the section stands without its list; the item's
  `finding_state` row becomes `replaced` (`FindingLedger.REPLACED`). The check run's counts line
  takes its new findings from the same place (`PrSummaryGenerator.CurrentState.newFindings`), so its
  open total and new count match the summary and the delta (#1199). The guard also drops a new
  listed item restating an open threaded finding. The summary's "Same issue as" note
  (`SummarySurfaceDeduplicator.restatedBy`) uses the same predicate, so the note and the counts
  never disagree (#972). **Four decisions ask whether two findings are one defect, and they do
  not all use one test, on purpose:**
  - *Dropping a new finding as a repeat*: of an open thread (`duplicatesOpenThread`), of a
    thread a maintainer answered (`findRepliedDuplicate`) or of a finding cleared from the
    conversation (`findClearedDuplicate`): `FollowUpAnalyzer.isRepeat`. A drop cannot be seen
    or undone on the pull request, so resemblance decides it only where a mistake cannot cost a
    blocker. A finding rated HIGH or CRITICAL is a repeat only by identity
    (`isSameByIdentity`): the same title, the same words in the same order once case and
    punctuation are set aside, on the same file within `DUPLICATE_LINE_TOLERANCE` lines; or
    the quoted code as a confirmation of the tolerant test, never alone: `isSameFinding` holds
    with all its guards, the two are within `REPEAT_WINDOW` lines, and both carry a line of
    `suggestion_old` under titles that agree (`DefectIdentity.sharesAnchor`). A shared quoted
    line by itself says nothing: `FindingPipeline.populateMissingAnchors` writes the text of
    the finding's own line into a missing `suggestion_old` before the guards run, so two
    findings on one line always share it, and so do two on lines that read the same anywhere
    in the file (a `catch (IOException e)` in `loadConfig` and one in `saveConfig`). Resemblance
    alone never decides it: two blocking defects two lines apart can
    differ by one noun ("Missing authorization check before issuing the refund", "Missing
    idempotency check before issuing the refund"), and the descriptions of two different
    defects in one file overlap as much as two wordings of one (ThrillhouseBot-test #298,
    `promote_next` and `position()`); a dropped blocker could end in an approval. The rule
    goes by the grade, not by the blocking mode. A MEDIUM or LOW finding is a repeat when
    `isSameFinding` holds (a similar title within the tolerance, or shared content) within
    `REPEAT_WINDOW` lines (nine, three times the tolerance), and beyond that only with
    `sameDefect` too (#292: a distinct finding 23 lines from the thread it was taken for). The
    window is a judgement, not derived from data: the corpus census is the same at every
    window. Either way, the title must be similar within the tolerance, or the content shared
    as `FindingDeduplicator.sharesContent` counts it (#1771), where `isSameFinding` counts every
    token. That depends on how many content words (the words `SummarySurfaceDeduplicator.claim`
    keeps) each finding has, `MIN_CONTENT_TOKENS` (eight) being enough: when both have enough, at
    least `CONTENT_WORD_OVERLAP_THRESHOLD`, 0.41, of the shorter side's content words are shared;
    when neither has, at least 0.45 of the shorter side's tokens, as before ("Unused variable
    count" reworded as "Variable count is never read", seven content words each, is still its
    repeat); when only one has, never, and the finding is posted. A short description shares
    "the", "is", "so" and "as" with any long one: "Cooldown window is hardcoded to 300 seconds…"
    on #296 `rust/src/main.rs:29` shared 17 of its 36 tokens with the placeholder-webhook thread
    two lines up, and 6 of its 21 content words, 0.29; "Cooldown is hardcoded" with six content
    words shared half its tokens. On the corpus the true repeats the token count took share at
    least 0.423 of their content words (#303 `zig/Dockerfile:2`), and the one pair that changed
    is #303 `zig/src/reading.zig:17`/`:19`, two different defects at 0.400, now two findings at
    every grade. The stop words are English, and Portuguese too (`SummarySurfaceDeduplicator.PORTUGUESE_STOPWORDS`,
    #1774) when either finding reads as Portuguese by `ProseLanguage` on its own text: the review
    language does not reach these static comparisons, so "que", "com", "como" and "para" are not
    content words in a pt-BR review, and the #1774 pair (two defects, 3 of 9 content words) stays
    two findings while a reworded copy (8 of 10) is still dropped. Whether a side has enough
    content words to be measured is counted with the English stop words alone, as before, so a
    short pt-BR pair whose Portuguese function words would take a side under eight is not sent to
    the raw token overlap, which counts them again: "Timeout fixo" (8 words) and "Porta fixa"
    (7) stay two findings. An accented letter still
    splits a word (`claim` splits on non-ASCII), so "também" leaves "tamb" as a content word. Known
    and left: two different MEDIUM or LOW
    findings inside the window that share enough content words are still taken for one (#298
    `:42`/`:34` at its posted grade); so is a different finding with just enough content words,
    eight or nine, beside a long one when a few generic stems reach 0.41 ("Cooldown hardcoded" /
    "The cooldown is a literal 300 and it is not read from the config as the others are, so
    operators lose it." beside the #296 webhook thread, 0.50); and two short different findings
    that share enough tokens. So is the one blocking pair the tolerant test and the quoted line
    both take
    for one: the two refund findings above, two lines apart, when both quote the same line (as
    on the base; without the quote, or beyond the window, both are posted).
    `sameDefect` alone, which pairs any
    two findings whose titles name one symbol and share a word, in any file, dropped 16 of the
    167 follow-up findings posted on the corpus, 15 of them other defects, one blocking. The
    census is `OpenSetCorpusReplayTest`'s guard test: one drop, the true repeat.
  - *Recalling a claim the verifier rejected on this head* (`VerifierRejectionMemory`): the
    tolerant `isSameFinding`, at every grade. It answers another question, whether this claim
    was already rejected, and a rejected claim that comes back rated higher in other words is
    still that claim; matched by identity it reached the verifier again and was posted at a
    blocking grade when that call failed open. One caller is different: a carried finding no
    call of the review got (`FindingPipeline.carriedNoCallGot`) was verified by the run that
    left it and reaches no verifier after this check, so leaving it out is a drop nothing shows.
    Two answers are asked of it, and only one drops. `FollowUpAnalyzer.isOwnRejection`
    (`withoutCarriedRejectedOnThisHead`) leaves it out: the rejected claim is a repeat as
    `isRepeat` reads one, or has the finding's title and its description, word for word,
    wherever in the file the rejected copy sat (a model anchors one claim at another line from
    round to round). `FollowUpAnalyzer.mayBeOwnRejection` (`doubtedOnThisHead`) does not: a
    rejected claim with the title alone or the description alone is how a reworded own copy
    reads, and also how another finding reads that shares a generic title or a description,
    and no text measure separates the two. Such a finding is kept and no longer stands as
    verified: it is listed as `SupersededFindingsCarryover.Outcome.UNCONFIRMED`, at low
    confidence and without its suggestion (`unconfirmedWhere`), so another finding is never dropped unseen, and a finding that was doubted does not
    return as verified: not on this commit, and not on a later one however the run ends,
    since its record loses the file SHA it was verified against (`Verified.doubted`) and no
    file then reads as unchanged for it. The doubt is written to the entry kept for the pull
    request the moment it is cast (`NotGot.doubted`), and only the doubt: a run can end with
    no write at all (its post fails, a label gate stops it), and what an unposted run ended
    with is never written back. The rejection that casts
    the doubt can be this review's own: the memory already holds what this round's verifier
    turned down when the carried findings are weighed. Under the tolerant test
    the rejection of another blocking defect a line away took the carried one out (the two
    refund findings above). The costs that remain: a carried finding whose own claim was
    rejected under another title and in other words is posted again as verified; another
    finding that shares only a title or a description with a rejected one is listed at low
    confidence, with no suggestion, for as long as the doubt is kept, which is by pull request
    and record, not by head: through later heads, until a superseded run hands the record on as
    a call of its got and screened it or does not hand it on, a review is posted, or the pull
    request is closed; and what `isRepeat`
    itself takes for one is still dropped (two MEDIUM or LOW findings under one title, or two
    blocking ones under one title within three lines). `FindingPipelineTest`, the
    `aRejection…` cases, holds both directions.
  - *Dropping a new double-check item that restates an open one* (`restatesListed`), *replacing
    a double-check item* (`replaces`) and *the "Same issue as" note* (`restatedBy`):
    `sameDefect`. These pair a listed item with one other finding and the item stays visible as
    that finding, so the anchored test that reaches across files is the right one. `replaces` also
    asks `restatesCitedLines` when the later finding has a thread (#1630, below).
  - *Counting* (`heldEntries`): no test. Nothing is merged at count time.

  The accepted cost is threads, and at a blocking grade it grows with the number of wordings:
  one defect raised six times in six wordings, in the worst of the 720 orders, ends as 2 threads
  at MEDIUM when the copies sit a line or two apart and 3 when they drift up to 18 lines; at
  HIGH or CRITICAL every wording gets its thread, 6 of 6, 8 of 8, 10 of 10, near or far
  (`OpenSetRoundsTest`); quoting the flagged line does not change that once the copies drift
  beyond the window or stop resembling each other (5 threads of 6). MEDIUM grows too once the copies drift: 4 threads for eight wordings
  and 5 for ten when they drift up to 50 lines, 2 when they stay within four lines. The cost
  is also answers: a blocking finding a maintainer declined or resolved comes back under
  another title, blocks again and needs its own answer, ten declines for ten wordings. A
  duplicate thread can be seen and answered; a dropped blocking finding is neither. A blocking
  finding with no thread (GitHub refused it, or it is only listed) that the model rewords every
  round is the same cost without the threads: nothing is dropped as its repeat, so six
  wordings are seven open entries, each listed and each holding the verdict, and none of them
  is in the prompt's list. What keeps the model from rewording an open finding in the first
  place is the prompt: an open thread is numbered for a status or is under "Still open from
  earlier rounds ... do NOT raise these again", one line per finding (`formatOpenEarlier`,
  keyed by file, line and title, so two open findings under one title on a file, or two on
  one line, are both there). A thread a maintainer answered is under "Answered in earlier
  rounds" instead, and that list still names one finding per file and title
  (`appendAnsweredEntry`). An open finding with no thread is in neither list on purpose:
  raising it again is the only way it can still get a thread.
  `DefectIdentity.sameDefect` is symmetric: in
  one file, the same title, a similar title or a title-vs-description phrase within three lines,
  the same line with two shared title words or a common identifier, or titles that restate each
  other (shared phrase and 0.75 overlap); in any file, a key or symbol named by both titles plus
  another shared title word or defect class (#956) that makes a claim (`sharesClaim`, #1634): a word
  that says where the key appears ("documented", "docs", "readme", "parsed", "defined", "read";
  `LOCATION_WORDS`) counts only when both titles deny it, by a negator before it in the same clause
  or as "undocumented", so "is not documented" and "has no docs" pair while a wrong documented
  default is kept beside "parsed and documented but never applied"; every other shared word counts,
  and the documentation class never does. The words and negators are English, so the rule is used
  only for two findings that together read as English (`ProseLanguage`, titles and descriptions);
  any others are compared on all their words, as before it. The cost, both ways: "README does not mention KEY" beside "KEY is not
  documented", or "missing from the docs" beside "undocumented", is two findings; "has no unit in
  the docs" and "has no default in the docs", or "never applied" and "the default the code applies"
  (ThrillhouseBot-test#304), still pair. Do not add a rule that a word one title denies and the
  other only says is no claim: it parted "Missing timeout on `fetchUser`" from "`fetchUser` has no
  timeout";
  in one file, the same flagged line quoted by both
  `suggestion_old`s (one of at least `MIN_FIX_LINE_CHARS` characters) with titles sharing two
  content words or a class (`sharesAnchor`, #1319: a re-raise on code a push moved); in any file,
  the same set of sites, at least three long code names (`SITE_NAME`) both name, three quarters of
  the shorter list, with titles sharing two content words or a class (`namesSameSites`, #1317); a subject that is only the class a file is
  named after (common prose) pairs only when one description also names a symbol of the other's
  title; or a description citing the other's `file:line` and naming a symbol of its title, with
  titles sharing two such claim words or a class, or two of the same identifiers. The words of a
  key both titles name are not counted (#1634: `HIVE_IDS` alone brings two, and its missing
  separator read as the loaded value nothing uses). A qualified
  citation must match its directory too; a shared basename alone cannot bind another directory
  (#1100). The arms across files never pair a finding on a test file with one on production code
  (`ReviewDiffFormatter.isTestFile`): a test double's fidelity is not the defect of the type it
  stands in for (#1198). Two
  vetoes come first: titles naming different identifiers (`namesDifferentIdentifiers`), and titles
  naming disjoint defect classes (`classesConflict`: a race is not an off-by-one, #964). A key
  named only in a description, or common title words, are not identity (`DefectIdentityTest`).
  Replacing an item asks one more test when a later round's finding has a thread, and nothing else
  asks it (`restatesCitedLines`, #1630: #303's item on `store.zig:22`, citing lines 25-31, and its
  thread on line 27). An item and a thread raised in one round both stay listed. In one file, one of
  the two cites a range of two to nine lines that holds the other's line, in a sentence that names a
  word only its own title has and by itself agrees with the other's description: both have at least
  eight content words and share `CONTENT_WORD_OVERLAP_THRESHOLD` of the shorter one's. The two whole
  descriptions agree the same way; the titles share four claim words, two thirds of the shorter
  title's (the words of a key both name and an undenied `LOCATION_WORDS` word do not count); each
  description names a word only the other's title has; and the two together read as English. Do not
  move it into `sameDefect`, where the open-thread guard, `restatesListed` and the carryover would
  drop a finding on it. A range is cited as often to compare another place, and no measure of the
  text always tells that apart: any citing sentence, of the thread or of the item, that says what is
  wrong at the other place and names the citing finding's own subject passes. The item is then
  replaced wrongly and no longer counted, so once the thread closes the review can approve with the
  item's defect unfixed. For the same reason an answer to the thread does not answer the item:
  `isAccountedFor` asks `sameDefect`, so the item is listed again when it is raised after its
  thread was declined (`DuplicateOfClosedFindingTest`). Both checks on the sentence are needed: "The credit note handler has the
  same gap (handlers.py:40-46)" fails the second, "The primary (rds.tf:30-38) does not set
  storage_encrypted either, so its disk is in clear text too" the first. Do not
  add a rule that one line of code quoted in both descriptions pairs two findings either: most
  posted pairs that quote one are different defects of that line (#292 `go/handler.go:12` and
  `:16`, a pattern that is too narrow and a failed match that drops the filter).
- **A declined scan finding stays settled while its content is unchanged** (#982). The scan reads
  no learning and is not model output, so it needs its own memory:
  `FollowUpAnalyzer.justifiedPriorFindings` hands every persisted `justified` scan finding to
  `SecurityScan.merge`, which does not raise a detection with the same file, title, anchor and, for
  a secret, the same `<!-- thrillhousebot:scan-content=v2:… -->` fingerprint (8 hex digits of an
  HMAC-SHA-256 over the rule and the stripped line, keyed from the App private key by
  `SecurityScan.fingerprintKey`, #985). A stored marker is compared only under the scheme it names
  (`SecurityScan.sameContent`): `v2:` against the posted fingerprint, and one with no scheme, which
  0.7.1 to 0.9.3 posted keyed from the webhook secret, against `Detection.earlierFingerprint`. The
  marker is public and a pull request's author chooses its input, so never key it from a secret an
  operator chooses, and never accept a fingerprint the author can compute: at 8 hex digits a
  different line that gives a declined finding's value can be searched for, which is why the
  unkeyed 0.7.0 marker is not compared and a decline recorded under it lapses once. A new scheme
  gets a new tag, and a marker whose tag this version does not know, or that holds no fingerprint,
  covers nothing: only a finding stored with no marker at all (before 0.7.0) is matched without a
  comparison, and only on an unchanged head. Each decline covers one detection (`DeclinedScanFindingAcrossRoundsTest`).
- **Summary carry-over preserves every distinct path.** `PriorOverviewCarryover` uses
  `PathIndex.contains` for coverage membership, preserving `FilePaths.same` directory-suffix
  semantics without enumerating groups of same-named files (#1104).
- **Every surface counts the previous findings from one place** (#1319). The summary's status
  table, the delta section, the review body's closed names and the check run read
  `ReviewResult.previousCount` (`resolvedPreviousCount`, `supersededPreviousCount`,
  `unresolvedPreviousCount`), which counts the statuses, and `justifiedPreviousCount`, which counts
  a decline only in the round that records it (#1410): every finding that leaves the open set
  is counted, so the displayed counts are never short of what left.
  Superseded is its own count, never folded into resolved; the delta names it on its own line
  (`SUPERSEDED_COUNT`, only when non-zero, so a round without one renders as before) and
  `FollowUpDeltaSummary.endOfSection` reads the section with or without it (#1318). A double-check
  item this round's finding replaced is counted as still open, not new, and the match is logged
  (`FollowUpAnalyzer.logPromotion`): that is what posts two threads under "New findings this
  round: 1" on ThrillhouseBot-test#295 and #296 (#969, #1312). `Pr1315ReplayTest` replays #1315's
  four rounds and checks that the surfaces agree each round.
- **Follow-up counts and closures use one review outcome** (#1117). The delta
  (`REVIEW_FOLLOW_UP_SUMMARY_ENABLED`, on by default) is a body section, replacing the default
  closed-names section rather than creating a separate comment.
  The review retains its verdict and definite-refusal fallback; first reviews, a successful
  `/summary` and zero movement add no delta. Its coverage/verification notice is not repeated.
  Direct publisher callers and disabled/failed enrichment still name closures by default.
  `FollowUpAnalyzer` removes the delta's bounded counts/closed-name section from fallback prior
  context, preserving subsequent findings; leading delta status prose is never a prior finding.
- **The bot reads its own posted text back by marker, never by English wording** (#1260), so a
  heading, lead-in or prefix can change (a rewording, a configured language) without a later round
  losing it. `review/ReadBackMarkers` holds them: `STATUS` opens a status review body (one with no
  finding of its own), whose findings-like rows are never prior findings;
  `PREVIOUS_START`/`PREVIOUS_END` bound the delta and closed or open finding names inside a body
  that also carries this round's findings; `GAPS` sits above the Description vs. Implementation
  heading; `GAP_FINDING` and `GAP_CRITERION_FINDING` end a bullet that names a finding; `FOOTER`
sits above the summary's footer rule, whose text follows the branding settings, so the clearing
sentence `ReviewPublisher` adds above the footer is placed by it. A reader
  takes a bullet marker only at the end, so a bullet quoting one in code is not mistaken for it
  (model text is escaped everywhere else and cannot spell one). Each marker carries `v=1`, and a
  section closes with its own name. Comments posted before the markers are still read by their
  English wording: keep those paths, and give any new read-back a marker.
  A reader takes a marker only where the bot writes it, because code is posted as it came and a
  changed file can hold a marker line: the summary's diagram, a quoted block in a finding's
  description and a suggestion are all fenced text the bot did not write. The readers of
  a marker on a line of its own take it outside fenced blocks only, through `PostedFences.inCode`:
  `CiSummarySections.replace`, `DescriptionGapCarryover.gapsHeadingLine`,
  `ReviewPublisher.footerLineAt` (the footer the clearing sentence goes above; a summary with no
  marker outside code takes the sentence at its end), `AgentNextSteps.embedAfterHeading` and `FollowUpAnalyzer.withoutClosedFindingNames` (its
  markers, the closing one of the previous-findings section included, its list lead-ins, the
  delta heading and the clearing sentence). A new reader of a marker line must. `PostedFences` does not work out how GitHub nests blocks: it
  reads the one form the bot's writers post a block in (a run of three or more backticks and at
  most a language tag, content with no run as long, the same run alone), and a tilde fence for
  comments from before that form. `PostedFencesTest` drives the writers against it, so a writer
  that posts fenced text another way fails there. Where the readings could differ a line counts
  as code: the marker is not found and the reader does what it does without one. The lines a
  summary opens with are read from its top and nowhere further down (`ReadBackMarkers.header`:
  the summary marker, `pr-text`, `head`, the manifest), and a comment is the summary only when its
  first line is the summary marker, or, before 0.7.0, when its first line of text under the
  quoted notices is the heading (`ReviewContextLoader.isBotSummaryComment`). A model's reply is
  posted so that it cannot be that comment: a heading that opens it is written as text
  (`MaintainerReplyService.notTheSummary`).
  A few shapes are read as they are and must stay fixed, or gain a marker first: the inline
  comment header in both its forms (`" — " + title + "**"` and the branded `" · **" + title +
  "**"`, each read by `FollowUpAnalyzer.bodyCarriesOwnContent`), the printed
  `path:line — title` row (`PRINTED_SEPARATOR`, `namesLocator`), the markers `SuggestionFormatter`
  writes, the scan's titles and `PROVENANCE` line, which are its findings' identity
  (`SecurityRule.fromTitle`, `SecurityScan.raisedByScan`), and the `Linked issue #N:` opening of a
  gap, which the prompts ask the model for, `LinkedIssueCriteria` writes and
  `DescriptionGapCarryover.linkedIssueGap` parses (the carry-over, `stillLinked`, `stillListed`,
  `named`, `withoutMet`). The last two stay in English whatever language a review is written in.
- **The summary comment is found by its marker every round** (`<!-- thrillhousebot:summary -->`
  on its first line, or the plain heading as the first line of text for summaries from before
  #868), never by an id held in memory, so a restart loses nothing. The branded summary opens with
  the marker too, so the mascot heading is no anchor of its own: a comment that carries either
  heading further down is not the summary (`ReviewContextLoader.isBotSummaryComment`), and a
  maintainer reply that opens with the marker or the heading is posted with it as text
  (`MaintainerReplyService.notTheSummary`). An unchanged body is not rewritten; a failed edit posts a new comment.
- **The summary carries a machine-readable manifest of the open findings** (#1433).
  `ReviewPublisher.publishSummary` writes one hidden line under the summary marker, after the
  `pr-text` fingerprint: `<!-- thrillhousebot:findings v=1 head=<sha> [...] -->`
  (`FindingsManifest.render`, over
  `PrSummaryGenerator.currentState(PromptLabelScrubber.scrub(result), strictness)`,
  so it lists exactly the set the summary renders and its `key` equals the inline marker's, which is
  computed over the scrubbed title). It is a view, never a source of truth: nothing reads it back.
  Entries hold identifiers and enums only (`key`, `file`, `line`, `risk`, `confidence`, `status`
  always `open`, `thread`, `hasSuggestion`, `carried`), most severe first; no title, description
  or suggestion enters it. The line is a published contract, and `docs/VERSIONING.md` holds its one
  rule: a reader passes over header attributes and entry members it does not know, so adding
  one is compatible and keeps `v`; removing one, renaming one or changing its type raises
  `v`. `head=<sha>` in the header and `threadRead` in an entry were added under that rule.
  `thread` stays a boolean, true only for a thread that was found; `"threadRead":false` ends
  an entry whose thread could not be told and is absent otherwise, so the entries of a
  manifest with complete reads are the released ones byte for byte
  (`FindingsManifestThreadTest.theEntriesOfAPostedManifestWhoseThreadsAreKnownAreTheReleasedEntriesByteForByte`).
  `thread` comes from `ManifestThreads.announced`, which applies the
  rules `postInlineComments` posts by: a round finding that posts inline, on a path
  `DiffLineResolver.isChangedFile` accepts, within `maxReviewComments` in posting order, matched by
  key; a carried finding has a thread when the pull request carries the bot's comment for it
  (`ManifestThreads.onThePullRequest`). The summary is written before the review, so
  `announced` can only say which threads the round expects: it cannot know a post GitHub refuses,
  nor that `postInlineComments`, which counts the cap in landed threads, then gives the freed slot
  to a finding past the cap. `postReview` therefore returns the threads that landed
  (`ManifestThreads.PostedThreads`; none when a batched review was never submitted), and when they
  differ from the announced ones `ReviewPublisher.correctManifest` rewrites the line in a second
  summary edit. The edit goes only to the comment this round's `publishSummary` wrote (or found
  already current), by the id the publisher keeps from then until the review has posted, and
  replaces only the exact line it wrote there. Another run's summary is never touched, even one
  carrying the same line: a round whose summary was not written (a blank one, a failed post) holds
  no id and edits nothing, and so does one whose comment is no longer the newest summary. The id
  is only for this edit; the summary itself is still found by its marker. A round that posted as
  announced reads and writes nothing, and a failed edit is logged and never re-posts the summary.
  The webhook's `review.open_findings` is built from the same `PostedThreads`
  (`ManifestThreads.openFindings`). A review
  post that throws leaves the announced line. The path is the only free text and is escaped so it
  can never write `-->`; the line stays one line. An empty set renders `[]` (so "nothing open" differs
  from a comment older than the manifest), and a set over `MAX_ENTRIES` entries or
  `MAX_ARRAY_CHARS` rendered characters (the path has no length bound) is cut with `omitted=N` in
  the header. `v=1` is a contract version (#1379, #1378): a field removed or renamed bumps it. The
  line is written outside `PromptLabelScrubber.scrubMarkdown`, so the scrub cannot rewrite it.
- **Closed this round** (#1449, `REVIEW_SUMMARY_CLOSED_LIST_ENABLED`): `PrSummaryGenerator` only
  marks the place with `ClosedThisRound.ANCHOR`; `ReviewPublisher.publishSummary`, which has the
  reviewed head, replaces it with the list or removes it. It names what `ClosedFindingNames` names,
  and shows a status note only when it is one of the bot's fixed sentences: a new deterministic
  closure note joins that set in `ClosedThisRound.render`.
- **Agent next steps** (#1442, `REVIEW_AGENT_NEXT_STEPS_ENABLED`, on by default): when on,
  `ReviewPublisher.publishSummary` writes a hidden `<!-- thrillhousebot:head=… -->` line after the
  `pr-text` fingerprint, then embeds `AgentNextSteps.render` directly under the summary heading
  (after the ribbon when there is one) in the scrubbed markdown, the heading found as a whole line
  in its plain or branded form outside every fenced block (`PrSummaryGenerator.headingEnd`) — head change vs the prior
  summary's marker, open count, offending required-check names, situation-specific hints and a fixed
  ThrillhouseBot command cheat sheet (self-sufficient without repo AGENTS.md); no model call and no
  second manifest. Banners prepended above the heading stay above it, and command placeholders such
  as `<path>` stay inside code spans, because GitHub drops them as HTML anywhere else. The scoped
  command hints (re-review, per-finding `resolved`) render only when CI is green (#1442); otherwise
  the only hint is to fix CI first.
- **A run whose head moved stands down before its first write** (#704, #806) and hands its
  verified findings to the next run through `SupersededFindingsCarryover`, so two runs never edit
  the summary at once and nothing is posted against a diff that changed. This is `HeadMovedGuard`,
  run by `ReviewStandDown` before `LabelGateGuard`; the orchestrator only closes out the session.
  The next run adds the carried findings whose code its diff still holds to its own findings,
  ahead of the screens, never to the previous ones: no reader has seen them, so they have no
  thread, status or "still open" count (#1411). Who answers for a carried finding is asked of
  the finding, not of its file (`SupersededFindingsCarryover.received`): the review call whose
  text carries every line the finding quotes screens and verifies it like its own, and what
  that call's screens or verifier turn down is not posted. The lines a call got of a file are
  read from the section the formatter wrote for it, where its header opens a line, against the
  file's own patch (`ReviewDiffFormatter.sentPatch`). A file name is the author's text. These
  places write it on one line (`nameOnOneLine`): the diff sections, the not-included notice,
  the summary overview and its directory breakdown, and what `CitedLocationResolver` tells the
  verifier. A name that holds line breaks cannot write a header, a fence or a line of its own
  there; use the same call when another place writes a file name into model text. A file whose name holds a line break is
  written under a name another file can have, so nothing is read as sent of it. A finding
  whose code no call got (the file was clipped to fit the budget, cut at the line cap, left
  out past it, its call failed or no call was made) was verified against an older head, so it
  stands as the earlier review left it only while its file has the blob SHA it had then
  (`Verified.fileSha`, from the pull request's file listing, no extra call); any change to the
  file, or an unknown SHA, posts it with low confidence and without its suggestion. Low
  confidence cannot hold approval, except under strict mode, like any low-confidence
  high-severity finding. A fix in another file (a caller) leaves it standing: the accepted
  limit of a finding this run could not read. Both joins split on `received` alone, never on
  what the screens left. No call screens a finding no call got, so the last step holds it to
  what holds any finding (`FindingPipeline.carriedNoCallGot`): one the pull request already
  answered is left out (the replied-duplicate, conversation-cleared and litigated-anchor
  filters), and so is one whose claim the verifier rejected on this commit, in this review or an earlier one
  (`VerifierRejectionMemory`, #711; matched as its own rejection, `isOwnRejection`), while
  one a rejection only may be the own copy of is listed as not confirmed (`mayBeOwnRejection`). Both are asked of the finding at the grade it was
  verified with; one on a changed file is lowered only after them, when it joins. A finding of this run has passed this run's screens and
  verifier and stays, with one exception: where it is the same defect on the lines of a
  carried finding no call got, one of the two is posted, and it is the carried one only when
  that one stands on an unchanged file and this run's is at low confidence.
  A carried finding has its record's identity on it for the whole run
  (`ReviewResponse.Finding.carriedId`, set when it is placed, never read from or written to
  JSON, and no part of `equals`, `hashCode` or `toString`). **A step that changes a finding
  builds the result with `Finding.with` or a copy through `toBuilder()`, never with
  `ReviewResponse.Finding.builder()` or `new ReviewResponse.Finding(...)`**: a finding built
  from nothing has no identity, and the summary would then count a posted finding as left out
  (`CarriedFindingIdentityTest` lists the three places that make a finding from nothing).
  What became of each record is read at the end, off the findings the review ended with
  (`NotGot.outcomeOf`), never from a finding's title, line or grade, which later steps
  change. A run that is superseded hands each finding on as one record (`Verified`: the
  finding, its file's SHA, the head it was verified on, and an identity kept for as long as
  it is handed on). A carried finding it posted without a call that got its code (noted on
  `NotGot`, kept on the `Carried` the run took, so one `Carried` instance serves one run and
  `take` gives each run a copy with empty notes) is handed on as it was verified, whatever
  this run posted it as, because that is what one round could show; every other finding is
  handed on as this run left it, with this head; one its verifier turned down is not handed
  on. The entry always replaces the pull request's earlier one, never adds to it, and a run
  that stands down with no finding removes it. The entry stays until a review of the pull
  request is posted (`ReviewStandDown.published`) or the pull request is closed, whichever
  head the next review is of. Only a run that stands down for a moved head replaces the
  entry (`stash`). A run that ends with no review posted for any other reason (a label gate,
  a failure before or after its review calls) leaves the entry as it found it but for the
  doubts it cast on carried findings: each is written to the entry when it is cast
  (`NotGot.doubted`), and the doubted record loses its file SHA and nothing else. A doubt is
  kept by pull request and record, not by head, so it outlives a replaced head: every later
  review lists the finding unconfirmed unless one of its calls reads the finding's code, and
  the doubt goes only when a superseded run hands the record on as a call of its read and
  screened it, or does not hand it on, or with the entry (a posted review, a closed pull
  request). Nothing else writes back what that run's checks made of it: the findings it
  ended with do not say which carried findings it dropped for good and which it raised again
  itself, and those of its own are gone with it. Accepted for that reason: a carried finding such a
  run's verifier rejected can still be posted by a later review no call of which gets its
  code, when that review is of another head and the finding's file is byte for byte the file
  it was verified on. Two verifier passes disagreed on identical code, and the review holds
  rather than drops. On the same head the rejection is remembered and the finding is left
  out (`VerifierRejectionMemory`, above). Of two findings a superseded run ended with that
  are one in file, line, title and quote, the one of the higher risk is handed on, then of
  the higher confidence, then the first. The summary's scope note names the head
  each finding was verified on and puts each record in exactly one count (`Outcome`): put
  through this review's own checks and posted, posted as the earlier review left it on an
  unchanged file, listed at low confidence (said only of a finding whose final confidence is
  low), posted with a grade a later step set (its risk or its confidence differs from what
  it joined with; a reworded title or description does not count), left out (raised again
  here, turned down by a check, or already answered), or dropped because the diff no longer
  holds its code. A finding listed as not confirmed keeps its low confidence through the
  linked-issue step (`NotGot.unconfirmedKeptLow`): `LinkedIssueCitations` raises a finding
  that reports an unmet criterion to medium for a finding a call verified, and what a
  finding says does not confirm one no call read. That step may still change its risk, and
  the CI-cited floor applied after the model call (`floorOnRefreshedCi`) still lifts one
  that cites a check that failed on this commit, which is CI's measurement, not its words. The
  note must never claim a check no call made.
- **The label gates read the labels the pull request carries now, not only the payload's** (#1021).
  Dependabot labels a pull request a second or two after opening it, so `WebhookEvents` reads
  them from the API on `opened`, `reopened` and `ready_for_review` (payload fallback on a failed
  read), `LabelGateGuard` re-reads them before an automatic run's first write, after the head
  guard (fail open, like the head guard), and `CiHoldRevisit` before posting a held approval (fail
  closed: the hold stays). All three go through `PullRequestLabelGate`, which reads nothing when
  no label gate is configured, and skip a manual `/review` (`HeldVerdict.manualTrigger`).
- **The limits on automatic reviews ship switched on.** A pull request author needs no write
  access to start a review, so `AUTO_REVIEW_MIN_INTERVAL`, `AUTO_REVIEW_MAX_CONCURRENT_PER_REPO`,
  `AUTO_REVIEW_MAX_QUEUED_PER_REPO`, `REVIEW_MAX_TOKENS_PER_REVIEW` and `AI_MAX_CONCURRENT_CALLS`
  all default to a non-zero value, declared on `ThrillhouseConfig` and in `application.properties`
  alike (`CostLimitDefaultsTest`); `0` stays the operator's way to turn one off. `ready_for_review`
  lifts the window once per head (`AutoReviewRateLimiter.clearForReadyHead`, which remembers the
  last eight heads of a pull request). An automatic review
  takes its repository's slot in `ReviewDispatcher.reviewWithinRepositoryLimit` and returns it
  however the review ends; it waits on its own worker, so a queued review is never dropped, and
  the rate window is read again once the slot is held. A manual review takes no slot, and a
  newer request for a pull request whose review is waiting replaces it (`recheckWaiters`), so a
  `/review` is never held behind the queue. A throttled
  or queue-full review is a decision and `dispatch` still returns `true`: `false` is only for
  a rejected executor, because it rolls the delivery's dedupe slot back.
- **A limit delays the review of a new head instead of dropping it, within the store's bounds.** A
  bot approval of the previous head would otherwise stay on code nobody read. Every place the rate window or the queue limit
  turns an automatic review away (`WebhookEvents.heldByRateWindow`,
  `ReviewDispatcher.skippedAsThrottled`, `deferQueueFull`) keeps it in `DeferredReviews` when its
  head is not the one the last automatic review covered (`AutoReviewRateLimiter.hold`, which
  reads the clock and the window once, so a caller never asks twice about one event), and
  records a skip for the head already reviewed and when the store refuses, which includes a
  hand-back that failed for an hour (`DeferredReviewRelease.release`). The store holds one
  request per pull request (the latest wins), at most 10,000 and at most 1,000 of one repository
  (a full repository queue sends the rest of a burst here, so one repository could otherwise take
  every place), and gives up on a head that keeps
  coming back for an hour. An entry keeps what names the review and never the description
  (`DeferredReviews.Held`: at most `MAX_HELD_CHARS`, 2,048 characters of text, so 4 MiB for one
  repository's 1,000 entries; a request with more is refused like one with no place): the request
  handed out carries a `null` description, and `ReviewContextLoader.resolveMissingPrDetails` reads
  title, description and base when the review starts, keeping the head the request names. Do not
  add a field to `Held` that `chars` does not count (`HeldReviewMemoryTest` walks the entry). "Latest" is decided by where the request comes from: an event's request
  goes in through `defer` and replaces the entry, while a request the dispatcher's worker puts
  back goes in through `requeue`, which leaves a different head an event
  deferred in place, because that request can be older than the push that arrived while it waited. `DeferredReviewRelease` runs one timer for all of them and hands a due
  request to `dispatchDeferred`, so it is serialized, takes a slot and has the window read again
  like any other. Between `takeDue` and the hand-back an event can replace or remove the entry, so
  the release never calls `forget` or `requeue`: it goes through `DeferredReviews.handBack`,
  `dropHandedOut` and `waitAgain`, which act only while the entry is still the one handed out and
  otherwise leave the request superseded, with nothing put back, removed or counted. `handBack`
  calls `dispatchDeferred` inside the store's update of that entry, and `dispatch` forgets the
  entry before it queues, so a request handed back late cannot replace a newer push already queued
  for the pull request's worker. **A head is reviewed once, whoever asked.** `ReviewOrchestrator.review`
  returns the head it posted a review of, which for a manual `/review` is known only then (its
  request names none). `ReviewDispatcher.afterPosted` drops the entry held for that head
  (`DeferredReviews.reviewed`), and after a manual review also the request queued behind it for
  that head (`PerPrState.dropQueuedFor`) and makes an open rate window cover the head
  (`AutoReviewRateLimiter.coverHead`: the deadline does not move and no window is opened, so a
  manual review still never delays an automatic one). The automatic review a manual one makes
  unnecessary is counted once as `ALREADY_REVIEWED`, whether it waited in the store, in the
  queue or in both; `dropQueuedFor` clears what was counted for the dropped request, and a
  `/review` that had been replaced in the queue by that request is answered
  (`RunningReviewCoverage.notifyPosted`). Every one of these compares commit ids;
  a review of another head, one that was not posted and one that reports no head change nothing.
  An entry goes on close or merge, on a newer automatic dispatch, on
  an event for the head already reviewed, on a posted review of its head, on an event the
  pause or trigger filters reject, on `converted_to_draft` when drafts are skipped (a recorded skip when the review
  had not started), on a hand-back
  that finds the pull request paused or that the executor refuses (recorded skips), when the
  review is about to start and the pull request is a draft while drafts are skipped (a recorded
  skip), and at
  shutdown; a restart loses them all. Handing an entry out does not remove it: unless one of those
  removes it, it stays, counted towards the 10,000, for an hour after its first hand-out.
  **A held review that was handed back is still a held review until it starts.** It can wait
  again, behind another review of its pull request or for a repository slot, so
  `ReviewDispatcher` keeps it marked: `PerPrState.heldQueued` while it is queued (set by
  `dispatchDeferred`, never on a state that was retired under the caller) and
  `PerPrState.heldInHand` once the worker took it. They are two marks on purpose: a newer head
  can be held back and handed back while the worker still has the older one in hand, and it
  must not take over that one's mark.
  **One method rules a pull request's unstarted held review out: `ReviewDispatcher.ruleOut`.**
  Call it for every reason a pull request stops being one to review: closed or merged (the
  dispatcher observes `PullRequestClosure`), converted to a draft that is skipped, paused by an
  event or by the `/pause` command (`CommentCommandService.handlePause`), filtered out, back on
  a head the window already covers (`holdForRateWindow`). It asks the store and the worker's
  mark both, always, because the mark must not depend on the entry: the tick gives a
  handed-out entry up after an hour and the review can wait longer. A review that still waits
  in the store, or is on its way from it (`Pending.handedBack` is false until the dispatcher
  took it), is dropped with its entry; one the dispatcher took is stopped on its worker
  (`ruleOutHeld`, asked of every state: states are kept by name, and a repository renamed
  mid-flight has two), by installation, repository and number. Do not remove an entry for such
  a reason anywhere else, with two exceptions that act on one entry only and must stay that
  way. `DeferredReviewRelease.handBack` drops and counts the entry it is handing back when it
  finds the pull request paused (`dropHandedOut`: only that entry, so a head kept after a
  `/resume` that raced the lookup is not lost with it). An event for the head the window covers
  (`ruleOutForCoveredHead`) forgets the entry as before and stops a review the dispatcher took
  only when it is of that same head: a delivery can be late or out of order, so it does not
  prove the pull request left another head, and a review that starts on a head the pull
  request has left stands down by itself. **A held review that ends without running is counted as skipped exactly
  once**: by the event when it records a skip of its own (`ruleOut(scope, pr)`), by `ruleOut`
  with the caller's reason when the event records none (draft conversion, closure as
  `PULL_REQUEST_CLOSED`, `/pause`), by the worker for a draft found at the start, and by the
  worker under the limit's reason when a limit turns it away and no review is left waiting.
  Not counted, because not skipped: a review a newer request of its own pull request replaced
  (`replacedByANewerRequest`, asked before a limit's skip is recorded), and a queued held
  review an event had already ruled out when a manual review of its head is posted
  (`DroppedQueued.ruledOut`).
  The worker takes the review off the mark in one step with reading it
  (`PerPrState.leaveHeld`: as it starts, when a limit turns it away, and in a `finally` for
  every other end, an `Error` included), so an event either stops the review before that or
  finds nothing and counts nothing. A handed-back review a limit turns away again goes back to
  its own entry and to no other (`DeferredReviews.waitUntil` and `waitAgain`, not `requeue`,
  which is for a request an event dispatched): `HandedOut.SUPERSEDED` means a newer head waits
  in its place, `GONE` that the pull request has no entry, which for a review nobody ruled out
  means it was given up, and is counted. The draft is read from GitHub in one place, `ReviewDispatcher.heldMayStart`: on
  the pull request's own worker, once the review has its slot and the rate window let it pass,
  once per held review that gets that far (`HeldReviewDraftCheck`: one credential and one read
  of the pull request, repeated once by the client on a rejected credential; nothing when
  drafts are reviewed). The repository slot is held during the read, so a slow read delays the
  repository's other reviews by that one read and nothing more. A read that fails lets the
  review start; an event that ruled the pull request out stops it whatever the read said. **`DeferredReviewRelease.release` makes no GitHub
  call**: it is one loop over every due review of every repository, so a read there that is
  slow or fails for one pull request would delay all the others. It reads the pause from the
  database and queues the review; do not add a GitHub read to it. No event causes a read or
  brings a held review back: only the tick does, every 5 seconds, and a head a full queue or
  the window turns away comes back after 30 seconds or at the window's end, for an hour at most.
  A new drop path for automatic reviews must defer the same way.
- **Nothing is written for a commenter before the write-access check.** `WebhookEvents`
  authorizes a command (`ManualReviewAuthorizer`) before the 👀 reaction and before the paused or
  closed notice, and drops a refused command without calling `CommentCommandService`, whose
  handlers check again. `/help` from a commenter without write access passes once per pull request
  per `HelpReplyLimiter.WINDOW`.
- **The webhook entry is the Quarkiverse GitHub App extension's route**, set to the same `POST
  /api/webhook` path via `quarkus.github-app.*` (aliased to the `GITHUB_APP_ID` /
  `GITHUB_PRIVATE_KEY` / `GITHUB_WEBHOOK_SECRET` variables, checked equal by
  `WebhookEntryConfigTest`). The extension verifies the `X-Hub-Signature-256` over the raw body
  (only in prod — dev and test skip it), parses the delivery and hands `WebhookEvents` a raw
  `GitHubEvent`; the observers re-bind its `getParsedPayload()` with the project's Jackson into
  `WebhookPayload` and route exactly as the former hand-rolled controller did. Every listener
  method declares event/action qualifiers and takes only the raw event, so a delivery builds no
  hub4j payload and no installation client on the ack path; `WebhookEventsObserversTest` pins the
  wiring (a lost qualifier silently drops deliveries). An action the extension has no qualifier
  for is named with `@RawEvent(event, action)` on an observer of its own, as `converted_to_draft`
  is; `WebhookDraftConversionDeliveryTest` posts that delivery to the route, because a test that
  calls the observer method passes whether or not the action is delivered. The dedupe, the dispatch-rejected
  rollback and the duplicate-skip recording lived with the routing. HTTP corner cases come from
  the extension's `Routes`: missing mandatory headers `400`, signature mismatch `400`, signed
  non-JSON body `500`, accepted delivery `200` with an empty body (`NativeImageIT` pins these).
- **App authentication goes through the extension's application client** (#1314). `GitHubAppApi`
  binds its `CONNECTOR` while it asks `GitHubClientProvider` for that client, and
  `FailFastGitHubCustomizer` installs it. That class stays the only `GitHubCustomizer` bean: the
  extension uses one only when exactly one exists, so a second switches both off without an error
  (`GitHubAppAuthWiringTest` pins it). `GitHubAppConnector` keeps the REST clients' contract that
  `GitHubTokenRefresh` and the installation handling read: `ClientWebApplicationException` for a
  refusal, `ProcessingException` for a transport failure, no response body in a message, one
  attempt. `GitHubAppCredentialInterceptor` rewrites the configured key and strips the App ID for
  the extension, so a form the start-up check accepts works for the signer too.
- **A read made with a token from `GitHubAuthClient` keeps that token** (#1314). `GitHubTokenReads`
  builds hub4j with the caller's `Authorization` header, never an installation client from
  `GitHubClientProvider`, which reaches the whole installation. It uses `GitHubAppConnector`, and
  its listings keep the page bounds the REST clients had. The two multi-page listings that are
  repeated (`installationRepositories`, `repositoryLabels`) keep the pages already read in one
  `PagedWalk` per call, so a repeat asks only for the page that failed (#1849). The retry stays
  around the whole walk, never around a page, or a long listing would gain three waits a page. For
  `installationRepositories` the attempts and the one credential swap are so counted over the
  listing. For `repositoryLabels` the server-error repeats are, and each of them starts the
  throttle count and the swap over, as for every `GitHubIdempotentRetry.retrying` call. After a
  swap the walk's client sends the replacement for the pages that follow, which is the one case
  where a client changes its token. Label listings of one repository share that client, so a walk
  writes only a credential it was not given before, and only over the one its failed request was
  sent with: a repeat after a wait must not put back a rejected header, nor a late swap replace a
  newer token (`GitHubListingResumeTest`).
- **Every outbound call ends within a time limit, the response body included.** A JDK
  `HttpRequest.timeout` and a REST client's read timeout both stop at the response headers, and the
  extension's hub4j connector and GraphQL client set none. What bounds what:
  - The shared `HttpClient` bean is a `config/BoundedHttpClient`: `send` ends within the request's
    own timeout, or `HTTP_REQUEST_TIMEOUT`, to the last byte. Dashboard sign-in and sign-out use it
    with `HTTP_REQUEST_TIMEOUT`; `WebhookDelivery` with `NOTIFICATIONS_WEBHOOK_TIMEOUT` per attempt,
    so a receiver that sends 2xx headers and then stalls is a timeout and is retried with the same
    delivery id.
  - `FailFastGitHubCustomizer` puts `BoundedGitHubConnector` (`HTTP_REQUEST_TIMEOUT` per request)
    on every client the extension builds, the ones that mint installation tokens included.
  - The GitHub REST clients get `GitHubRestClientOptions`: a connection with no byte in either
    direction for the global `quarkus.rest-client.read-timeout` is closed. Each REST client
    interface carries `@RegisterProvider(GitHubRestClientOptions.class)`, which the build reads,
    so nothing is looked up by name in the native binary; a new client needs the same line, and
    `GitHubRestClientOptionsTest.everyGitHubRestClientCarriesTheOptions` fails without it. Never
    make it a global `@Provider`, the model's client streams.
  - A blocking call with no limit of its own runs inside `config/BoundedCall.within`, and the
    caller closes what the call reads: the body of an `ArtifactZipFetcher` download (two minutes),
    and the extension's GraphQL client in `GitHubIssuesProvider` (one `HTTP_REQUEST_TIMEOUT` for
    the token, the extension's check of it and the query). A stall inside the extension's check
    ends the wait at the limit, but the client the extension was building is out of reach and
    its connection stays open until the peer closes it.
  - `config/OutboundTimeouts` refuses a start with `HTTP_CONNECT_TIMEOUT`, `HTTP_REQUEST_TIMEOUT`
    or `quarkus.rest-client.read-timeout` at zero or below.

  `StalledGitHubWiringTest` and `GitHubStub.silent()`/`stalledBody()` are the pattern for the test:
  a stub that never answers, and one that stalls after the headers.
- **Only a call that is safe to run twice is repeated on a server error** (#1799). A 502, 503,
  504 or a 500 with no body (`GitHubApiError.isTransientServerError`) is repeated for the reads
  that go through `GitHubIdempotentRetry.retrying` (the GET default methods of the REST clients,
  the `GitHubTokenReads` reads a review makes, and `GitHubGraphQLClient.execute`), which wraps
  `GitHubTokenRefresh.retrying` and leaves throttles and the credential swap to it, and for the
  writes that set a state through `GitHubWriteRetry.callIdempotent` (the comment edit
  `updateComment`, the `minimizeComment` mutation), whose loop asks
  `GitHubIdempotentRetry.serverErrorDelay`. `execute` serves queries and `resolveReviewThread`; a mutation that
  creates content runs `executeOnce` inside `GitHubWriteRetry.call`. Every content-creating POST
  keeps `GitHubWriteRetry.call` and its one attempt on a 5xx, and `GitHubTokenRefresh.retrying`
  never repeats one, since it also runs check-run and reaction POSTs; opt a call in at its call
  site, never there. The repeat uses `GitHubWriteRetry`'s bounds (four attempts,
  `Retry-After` honoured, else 5, 10, 15 seconds, a wait cut to 30 seconds) and never holds the
  pacer. `GitHubIdempotentRetry.retrying` then adds a jitter (`GitHubTokenRefresh.jittered`, at most
  20 percent of the wait or one second, whichever is smaller, #1867): it is added after the cut, so a wait can
  last just under 31 seconds, and the jittered wait is the one charged to the budget and logged. A
  `Retry-After: 0` stays zero. `callIdempotent` adds none: it takes a pacer slot again before each
  repeat, which spaces the writes of one process (unless `GITHUB_WRITE_MIN_INTERVAL` is `0`), and
  `GitHubWriteRetry.TOTAL_BUDGET`, the default of `GITHUB_WRITE_MAX_WAIT`, stays exact for writes. A
  review round runs inside one `GitHubWriteBudget` ledger (`ReviewOrchestrator.review`), which its
  publication, approval withdrawals and hiding rejoin, so its read and write waits share
  `GITHUB_WRITE_RETRY_BUDGET`. An approval withdrawal run (`ReviewDispatcher.runWithdrawal`) opens
  one ledger, from `WithdrawalTiming.retryBudget`, over all of its attempts, listing included. The
  round's early CI reading runs on another thread and joins the round's ledger through
  `GitHubWriteBudget.carrying`. A read on any other thread (`CiHoldRevisit`, commands) is bounded
  per call only. `WebhookEvents.routeEvent` runs inside
  `GitHubWriteBudget.withoutServerErrorWaits`, so a read on the delivery's thread keeps one
  attempt. A timeout is not repeated. The same calls, and only them, are sent once more at once
  when GitHub closed the pooled connection before answering (#1851,
  `GitHubIdempotentRetry.closedConnectionRepeat`): a `ProcessingException` around a plain
  `IOException` whose message is Vert.x's `Connection was closed`, raised sooner after the send
  than `GitHubRestClientOptions.silenceLimit()` (a throttle wait or token swap before the send does
  not count), since a later close may be the client's own idle close ending a stall. The repeat is an attempt, needs the review's budget open and is never
  made on the delivery's thread. `ClosedConnectionWiringTest` and `ClosingGitHub` pin it against a
  loopback server that drops a reused connection.
- **A write whose answer is lost may be posted again (known limit, not fixed).** A timeout, a
  reset or a 5xx after GitHub applied the write looks like a write that never happened. The
  publisher's fallbacks then post again without looking for the first: a failed inline comment is
  posted again without its suggestion and then as a file-level thread
  (`InlineFindingThreads.postFindingCommentRoutes`, `postFileLevelComment`). A check run whose
  creation answer is lost is never concluded (`ReviewOrchestrator.review` keeps no id, and
  `handleReviewFailure` updates only a known one). The review submit is the exception: it reads
  the review's state back. So is a review post that follows
  inline comments posted one by one: it reads the pull request's reviews back (`StrandedThreads`,
  #1767). So is the summary edit (#1799): `ReviewPublisher.upsertSummaryComment` posts a new
  summary only when the bot can no longer edit the comment: GitHub answers the edit with a 404 or
  410 (a deleted comment) or a 403 that is not a rate limit (`GitHubApiError.isPermissionRefusal`,
  such as a summary another configured bot login posted, which every later round would find
  again); a 5xx, a throttle the retry gave up on, a 422 or a timeout is rethrown and posts
  nothing, since the comment is still there and editable.
  `ReviewOrchestrator.publishSummaryBestEffort` then returns `SummaryOutcome.FAILED` (`standsIn`
  and `listsDoubleCheck` false, as `NONE`, so the review posts and its suppression is unchanged),
  and the review body carries `ReviewPublisher.SUMMARY_NOT_UPDATED_NOTICE`
  (`PostReviewRequest.summaryNotUpdated`, in `reviewNotice`, which every review body takes). The
  round then holds no summary in `summaryOfRound`, so `correctManifest` edits nothing.
- **Where hub4j has no method, `GitHubAppConnector` covers it** and its Javadoc links the upstream
  issue: the redirect of an artifact or job-log download is handed back, never followed
  (hub4j/github-api#2351), and a user token's installation repository listing is sent to the user
  endpoint (hub4j/github-api#2352). Drop each once its issue is resolved. The renamed repository's
  `301` (`GitHubInstallationClient`) and a user's installation listing (`GitHubUserClient`) stay on
  trimmed REST clients.
- **A pull request read is one `GitHubPullRequestClient` call** (#1314). The interface keeps the
  records, the rejected-credential retry and the repository-relative path check;
  `GitHubPullRequestReads` makes the single attempt through hub4j. Take the repository from
  `GitHubTokenReads.repository`, which reads it once per credential: calling
  `getRepository` directly doubles the requests of a loop over files.

## Prompts

### Structure

- Every system prompt carries `PrReviewPrompts.ENGLISH_PROSE_RULE` (#1467): a model told nothing
  about language can switch on its own. A new system prompt appends it and joins the list in
  `PromptLanguageRuleTest`. The one exception is `review.language` (#1624): when a repository sets
  it, the review and summary calls' user message ends with `PrReviewPrompts.reviewLanguageSection`,
  which overrides the rule for their prose and keeps the parser lead-ins in English. Their system
  prompts still carry the rule, and no other call gets the section: the verifier, the summary
  check, the repair call (a repaired answer may come back translated into English), the
  generators and the reply call write English, and so does the bot's fixed text (#1256–#1259).
  A screen that reads that prose must read each supported language or be listed as English-only
  in the README's `review.language` entry: `LinkedIssueCitations`, `CountStatements` and
  `PurposeConformity` read Portuguese too when the setting is `pt-BR` (#1653), a decomposed accent matching the precomposed
  letter (the citation patterns compile with `CANON_EQ`; the count screen keeps a combining mark
  on the token and folds it off before the lists; `PurposeConformity` composes a Portuguese
  purpose once where it starts reading, #1815; the language gate composes the mark onto the letter
  before the marker lists), and read an English review exactly as
  before, so the setting is passed to them from `ReviewContext.reviewLanguage()`, never assumed;
  `OverviewScreen`, `InventedArtifacts`, `PromptLabelScrubber` and `DescriptionClaims` (its
  `DescriptionGapScreen.namesPrText` and `prTextQuotes` cues) read English only: a finding about
  the PR text written in Portuguese keeps the content check on its file (#1701).
  `PromptLanguageRuleTest` pins the section and that no system prompt carries it.
- A prompt names what the model is given in words the pull request's author would read without
  noticing, because a model that explains itself copies its instructions' wording into what it
  posts: "the diff", "the reviewed code" (the review call, where `CORE_IDENTITY` defines it once as
  the diff and every section shown with it), "the list of changed files" and "the findings" (the
  summary call), and "a file not included in this review" for one whose content was not sent.
  Never "the material", "withheld", "the computed findings" or "the changed-file list", and the
  second call is "the verifier", as the posted summary calls it, never "the audit pass".
  `PromptVocabularyTest` reads every `*Prompts` class in `review.ai` and fails on such a wording;
  the list is `PromptVocabulary` (test code). `AssembledPromptVocabularyTest` holds the review and
  summary prompts to it as they are sent, with every optional section on, so a sentence the
  assembler adds is read too, and `FindingPipelineTest` does the same for the pipeline's notices.
  The verifier and the summary check are exempt (`PromptVocabularyTest.NOT_POSTED`): their answers
  are verdicts, ids and logged reasons, never posted prose, and a test pins the fields of those
  answers so a new one is traced first.
- A label the model returns in a structured field stays (`G<n>` in `addressed_gaps`, finding ids
  and keys, the summary check's `S<n>`, `R<n>`, `D<n>`). A call whose answer is posted and whose
  prompt hands it a label, or asks it to echo ids or labels in a field, carries a rule on prose a
  reader sees: the review call `NO_INSTRUCTION_NAMES_RULE` and `NO_INPUT_NARRATION_RULE` around
  its sentence on the confidence field, the summary call `SUMMARY_READER_RULE`, which also says
  that the lead-ins and gap labels that call is asked to write stay. `PromptVocabularyTest` finds
  such calls by their `*SYSTEM` constants. When a prompt word shows up in posted text, reword the
  prompt; do not add a phrase rule to `PromptLabelScrubber`, which rewrites ordinary sentences
  about the author's code as readily as copied ones.
- The values a prompt lists are the values the code reads: `PromptContractValuesTest` takes the
  statuses, criterion verdicts, risk and confidence levels, the gap label prefix and the field
  names from the code and fails when a prompt lists anything else.
- `PrReviewPrompts.SYSTEM` is the core (`CORE_IDENTITY`, `CORE_FINDING_FIELDS_AND_SEVERITY`,
  `CORE_SELF_CHECK`, `FINDINGS_RESPONSE_CONTRACT`) plus ten `DIMENSION_*` blocks. Correctness,
  security and regressions are always on (`ReviewDimension.alwaysOn`).
- `ReviewDimensionRouter` picks each call's blocks when `REVIEW_DIMENSION_ROUTING_ENABLED` is on
  (off by default, and then every call sends `SYSTEM` byte for byte). The routed prompt comes from
  `PrReviewPrompts.reviewSystemPrompt(Set)`, with the core first so providers can cache the
  prefix. The verifier's carve-outs follow the same switch:
  `FindingVerificationService.verifierSystemPrompt` routes them by the files its candidates are
  anchored in (`ReviewDimensionRouter.dimensionsForPaths`).
- The review call's one template variable is the `PromptInputs` record, bound as
  `@V("inputs")` on `PrReviewer.reviewStream` (#993); `PrReviewPrompts.USER` reads its components
  as `{{inputs.diff}}` and so on. The record is `@TemplateData` so the native image resolves them
  without reflection. The system prompt reaches the model the same way
  (`@SystemMessage("{{inputs.reviewSystemPrompt}}")`, null reads as `SYSTEM`). The assembler sets
  the whole PR's prompt, the planner sizes the overhead from it, and the pipeline narrows it per
  batch. A batch's prompt is never larger than the PR's.
- A new dimension needs a block, a `ReviewDimension` constant, a router rule and a must-find eval
  case: `EvalCorpusTest.everyRoutedDimensionHasAMustFindCase` fails without one.

### Adding a context section to the review call

Two patterns. Pick the first unless the section must sit somewhere else in the user message.

1. **Trailing-guidance slot (the default).** Review-only guidance and data ride
   `PromptInputs.repoInstructions`, which `ReviewPromptAssembler.assemble` builds with
   `combineSections` (mock fidelity, bug-fix efficacy with linked issue text, config-key context,
   heuristic failure modes, patch coverage, then CI failures, static analysis, linked issues and
   learnings in that fixed order, then repo instructions). The four opt-in sections arrive together
   as one `ReviewPromptAssembler.TrailingContext` passed to `assemble(ctx, req, extra)`; add a
   component there rather than another overload. Add a static `…Section` method that returns `""`
   when there is no data and emits the guidance constant only together with its fenced data (see
   `patchCoverageSection`, `ciFailuresSection`, `learningsSection`). Every batch carries the slot,
   and `DiffBudgetPlanner.plan` already counts it as shared overhead
   (`DiffBudgetPlannerTest.ciFailuresLinkedIssuesAndLearningsTogetherAreAllChargedToTheSharedOverhead`).
   No new record component of `PromptInputs` or planner change is needed. Guidance for the
   summary call goes in `summaryInstructions` instead, which `SummaryCall` counts when it clamps
   the summary input.
   A section can ride both slots with a different request in each: the linked-issue section
   (`linkedIssuesSection`) gives the review call `TicketContextPrompts.REVIEW_REQUEST` and the
   summary call `TicketContextPrompts.SUMMARY_REQUEST`, each with its own fence, and the CI-failure
   section gives the summary call `PrReviewPrompts.CI_FAILURES_SUMMARY_REQUEST`
   (`ciFailuresSummarySection`, #922); the sentence it asks for is replaced by a computed one (`CiFailureOverview`, #1075).
   That sentence ties a failing check to a finding only on what the finding says
   (`CiFailureCitations.overviewSentences`), one failing test at a time (`explaining`): a test is
   tied to the one finding that names it or quotes its assertion, and to none when several do
   (entries with the same file, title and description are one finding, `sameFinding`); a
   finding that names only the check is named when no finding cites a test. A clause that names
   the test and calls the failure another finding's (`SET_ASIDE`, phrases that name a report or a
   finding, never a bare adverb) cites nothing, and neither does a finding that states no failure
   and uses a pass word anywhere outside the failing test's own name (`PASS_WORDS`,
   `FailingTest.without`: only a name that is one identifier is taken out, and only as written,
   never its words as prose, a phrase of ordinary words, a subtest or a parameter). Do not add exceptions for a supposed or
   conditional pass ("may pass
   only if"): every word list tried tied some finding that says the test passes, so such a
   finding stays untied (go ThrillhouseBot-test#304, pinned).
   The sentence never depends on the order of the findings, and nothing is tied by what a
   finding is about: a wrong tie sends the reader to the wrong finding, a missing one only
   leaves out a link.

   A section triggered by the diff text cannot be decided in the assembler: with budgeting on
   (the default) `ReviewContextLoader` leaves `ctx.diff()` empty. Decide it per batch in
   `FindingPipeline.BatchPrompts.forBatch`, as `heuristicFailureModesFor` does. That addition is
   not in the planned overhead, so keep it a small fixed constant the token safety margin absorbs.
2. **A new template variable (lockstep).** A section that needs its own `{{#if}}` block in
   `PrReviewPrompts.USER` changes all of these in one diff: the prompt constant (read as
   `{{inputs.<component>}}`), a `PromptInputs` component (with its default in
   `PromptInputs.Builder` and its line in `toBuilder()`), `ReviewPromptAssembler.assemble`, and
   the sum in `DiffBudgetPlanner.sharedOverhead`. Add the variable to
   `AiServicePromptRenderingTest`, including the byte-for-byte rendering check.

The verifier does not see review-call context. If a finding raised from the new section must
survive verification, attach the supporting material per finding through
`ContextEvidenceResolver` (#475).

### Where prompt overhead is estimated

A prompt constant or section left out of these sums lets an "in-budget" call overshoot the real
input limit:

- `DiffBudgetPlanner.plan(List, PromptInputs)`: the review call (system prompt, `USER`, fence
  scaffolding and every non-diff section).
  `PromptBudgetCheck` sizes an empty review through the same sum at startup
  (`DiffBudgetPlanner.sharedOverheadTokens` over `ReviewPromptAssembler.assembleEmpty`) and warns,
  never refuses, when it plus the previous-findings limit and an allowance for the description (the
  review call does not bound it) leaves nothing for the diff (#1852). Keep it on that path:
  `PromptBudgetCheckTest` compares its figure with the overhead the planner logs. It observes the
  start after `StartupConfigValidator`, so a refused start is reported once, and it must not call
  the network or let a failed estimate stop the start.
- `SummaryCall.clampOverview` and `SummaryCall.budgetedFindingsJson`: the summary call
  (`SUMMARY_SYSTEM`, `SUMMARY_USER` and its sections).
- `AbstractPrSuggestionGenerator.sharedPromptOverhead` / `planBatches`: the on-request commands.
  A command with an extra per-call section passes it as `extraPerCallSections`.

The verifier does no budget arithmetic of its own. `PrContextBudget.bound` caps the author's PR
text on that call (#736). Size fences with `PromptTemplateEscaper.fenceForBudgeting()`, never a
live `fence(...)` (#604), and text that arrives already fenced with
`PromptTemplateEscaper.forBudgeting(text)`, one slot at a time: it gives every fence the escaper
drew in it (a line of its own closed later by the same line), whole block or embedded section,
the same fixed width, and leaves the text between as written, so a fence-shaped line a pull
request writes inside a fence cannot inflate a budget (#1627). `DiffBudgetPlanner` (the shared overhead and the previous-findings bound), the
commands' shared overhead (`AbstractPrSuggestionGenerator.sharedPromptOverhead`, the
instructions slot), `PrContextBudget.bound`, the summary call's clamps
(`SummaryCall.clampOverview`, `budgetedFindingsJson`) and the summary check size that way, so
what fits one call does not depend on the draw. A bound decides and cuts on that same measure and checks the
result whole: `DiffBudgetPlanner` counts each kept previous-findings line with the line break that
joins it, then sizes the assembled block and drops tail lines until it fits; `PrContextBudget.bound`
sizes each candidate inside its fence, checks the block with its notice, and under a cap too small
for the fences and notice keeps them around an empty body as a documented floor.
`boundPreviousFindings` has the same floor (#1637). Either way a block bounded again under the same
budget is returned as it is: it is within the cap, or it is exactly the floor (`isFloor`,
`PREVIOUS_FINDINGS_FLOOR`). Under a smaller budget the second bound reads the notice as part of the
block and does not see its fence, so never bound a block for one budget and then for a smaller one.

### Guards

- **`@UserMessage` stays on the method, never a parameter.** On a parameter,
  quarkus-langchain4j sends only that parameter and drops every other `@V`. Every AI service
  carries a comment saying so. `AiServiceUserMessagePlacementTest` checks the placement
  structurally (one test per service), and `AiServicePromptRenderingTest` renders the services
  through the real template engine and asserts each `@V` arrives. Add a new service or variable
  to both.
- **Prompt-content tests pin guidance** that specific issues fought for:
  `PrReviewPromptsContentTest`, `FindingVerifierPromptsContentTest`,
  `PrImproveAssistantPromptsContentTest`, `UnitTestAssistantPromptsContentTest`,
  `TicketContextPromptsContentTest`, `SummaryVerifierPromptsContentTest`,
  `ResponseRepairPromptsContentTest`. Update a pin
  deliberately when you reword it. Never delete one to make a build pass. `PromptVocabularyTest`
  holds every prompt to the wording rule under Structure above.
- **The eval corpus is the recall gate.** `src/test/resources/evalcorpus/` holds labeled cases:
  `verifier` and `generator` cases for the review prompts, and `summary` cases (#920) that run
  the summary call through `AiReviewService.summarize` (one call, or one call and its #1169 repeat;
  a sample that needed any other call fails, `EvalCallRecorder`) and expect a description claim
  back as a gap and nowhere it reads as implemented (`claim-gapped`), or, for a claim the
  changed-files evidence can carry, not as a gap (`claim-not-gapped`), and `summary-verification` cases (#1078) that run the summary check over a
  written summary and expect the statements their keywords name to be cut and the kept ones to
  stay (`contradicted-cut`), or nothing cut (`nothing-cut`), and `repair` cases (#1079) that run
  the repair step over a failed answer and expect each keyword title back as one finding
  (`repaired`) or each keyword path back as one file summary (`file-summaries-read`).
  `EvalCorpusTest` validates the schema and routing coverage in every build. The live
  `PromptEvalTest` is tagged `eval`, runs only with `-Peval`, skips itself without
  `QUARKUS_LANGCHAIN4J_OPENAI_API_KEY`, and fails without
  `QUARKUS_LANGCHAIN4J_OPENAI_CONCISE_API_KEY` (the summary, verifier, summary check and summary
  repair calls use the `concise` client, whose key is the test profile's dummy otherwise; the
  review call and the review repair use the main key):
  `QUARKUS_LANGCHAIN4J_OPENAI_API_KEY=… QUARKUS_LANGCHAIN4J_OPENAI_CONCISE_API_KEY=… ./mvnw test -Peval -Dtest=PromptEvalTest`.
  The suite fails at the first call the provider refuses for its key, including one that failed
  open, as `EvalCallRecorder.onError` records it (#1329). Run it before
  shipping a change to `PrReviewPrompts` or `FindingVerifierPrompts`, with
  `REVIEW_DIMENSION_ROUTING_ENABLED=true` too when routing is involved, and with
  `-Deval.only=summary-verification` before shipping a change to `SummaryVerifierPrompts`, and
  with `-Deval.only=-repair` before shipping a change to `ResponseRepairPrompts`. Without
  a key, say in the PR that it was not run.

## Untrusted data

- **Fence all model-visible external text.** That covers the diff, PR title and body, base
  comparison, project stack, changed tests, previous findings, linked issue text, CI output,
  static-analysis annotations, coverage data, config-key snippets, and maintainer-authored
  instructions (global and path-scoped). Use `PromptTemplateEscaper.fence`, which wraps text in
  per-call CSPRNG fence lines and passes it byte-exact, and give it a heading in the prompt that
  calls it untrusted data.
  `escape` / `neutralizeMarkers` only rewrite legacy markers. They are not an injection defense.
- **Linked issues are read, never written, and their text is untrusted.** An
  `IssueTrackerProvider` only reads: no comment, label or state change on the issue, ever
  (`GitHubIssuesProviderTest.onlyReadsNeverWrites`). PR-body fence indentation uses absolute
  four-column tab stops, including list padding and blockquote delimiters; only the indentation
  comparison resets after a quote marker (#1032). Only issues of the PR's own repository are
  read. Issue title and body are attacker-editable, so `TicketContextResolver` strips them with
  `CiFailureContextResolver.clean`, clips them and caps the section, and the assembler fences it
  in both calls. An acceptance criterion the change does not address is a summary
  `description_gaps` entry (`Linked issue #N: …`), never a finding: a finding claims a defect on
  a changed line, a missing criterion is scope. A finding the review call does raise against a
  criterion (the changed code contradicts it) is held to the issue text deterministically
  (`LinkedIssueCitations`, #1073). A numbered attribution reads only that issue's body; explicitly
  plural attributions read the named bodies, and unnamed ones read the full linked-issue section
  (#1109), except that in a pt-BR review an unnamed citation reads the issues written in its
  language when that language is known. Each citation pass shares advancing cue/source/sentence searches and quote-position
  indexes; it does not reread every preceding quote or absent-pattern suffix for each cue. Quote
  indexes preserve Unicode guards and prefix-only quote boundaries. Cuts remain sequential and
  recheck the changed text's attribution; this does not bound whole-string cut copying as linear.
  The gaps are not turned into findings. The bug-fix efficacy section drops its own copy
  of the issue text when the linked-issue section is present.
- **Sanitize model and GitHub text before logging it.** Wrap every such value in
  `LogSafe.oneLine` at the point where the accessor is read. `LogSafeInvariantTest` derives the
  untrusted accessors from the `*Response` records in `review.ai` and fails on a log call that
  splices one in, directly or through a same-file local. It cannot follow a value across a method
  boundary, so wrap early. `%d` numbers are exempt.
- **Text screens preserve code and ordinary claims.** `PromptLabelScrubber` keeps the case of a
  recovered compound identifier and removes "confirmed" only when it labels findings, never as
  the verb in "Tests confirmed findings" or "This confirmed findings" (#1098, #1102). Standalone
  labels after bullet, asterisk emphasis and arrow prefixes still clean up; a formatted subject
  keeps its verb. Its whole-text restart pass and `PathMentions` share `MarkdownFences`:
  backtick and tilde blocks close only at a run of their own marker at least as long as the opener
  and at its quote depth; list prefixes are recognized, and mixed, shorter or quoted markers inside
  a block and unclosed blocks stay byte-exact (#1099, #1111). Inline-span probing stops at the next
  marker or newline instead of rereading the line's tail for every span. `CountStatements` cuts a
  purpose or assessment sentence stating a finding count or a change size, from `OverviewScreen`,
  the salvaged summary and the carried purpose (`PriorOverviewCarryover.previousOverview`, so the
  carried-overview banner still matches); a size needs a hyphenated unit, a signed figure or a
  framing word ("across", "touches", an opening parenthesis), so "caps the table at 50 files" stays,
  and the computed CI sentence is never cut (#1323). `OverviewScreen` keeps
  count conjunctions with their clause while screening compound or approximate review counts,
  preserves real file roles using the same numbers, and treats "cf." as an abbreviation before a
  ticket key (#1105, #1106). `DescriptionGapScreen` matches a quoted compound identifier to
  possessive prose such as "server's URL" while still rejecting unsupported quotes (#1108).
  A carried-gap label joined to a word inside a parenthetical takes its part of the
  parenthetical with it (`DescriptionGapLabels.labelInAPhrase`, parts split at commas, semicolons
  and spaced dashes); a part set off by a separator stays (#974, #1095). A label rewritten in place
  after a possessive or "the"/"this"/"that" drops the referent's article
  (`DescriptionGapLabels.withoutBareLabels`, #1398). A gap's notes about its own listing
  are cut by `GapListingNotes`, from `DescriptionGapLabels.stripAll`, which every summary built and
  every gap read back goes through: only in a parenthetical ("already listed, not repeated here") and
  as a closing "and stays open" right after a claim's fault, since elsewhere the same words may be the
  gap's one reason; a phrase that may be about the code, or stands in a code span or double quotes,
  stays (#1772).
  `PathMentions` never cuts a name out of a code span in a finding's description, only a
  span that fills a parenthetical. `PriorOverviewCarryover` replaces a purpose paragraph led by a size
  statement (`sizeOnly`: the first sentence's leading clause, followed by nothing or a side note that
  opens with "with", "plus", "including" or "also", then any later sentence, the computed CI
  sentence aside) on an unchanged head (#1095).
- **Text the bot posts to GitHub** goes through `review/MarkdownSafe`, not `LogSafe`. A model
  field never reaches a comment raw: one line goes through `inline` (or `proseLine` / `proseCell`
  when its code spans should render), markdown of its own (a description, a status note, a reply)
  through `prose`, a value inside a code span through `inlineCode`. Besides the block break-outs,
  these guard every possible mention (`@&#8203;name`; an `@` after a letter or digit is an email
  and stays, and so does one after a `/` in an `http(s)://host.tld/` address that
  `MarkdownProse.url` or `angleAutolink` accepts, which is narrower than what GitHub links on
  purpose: `www.` forms, `_ * ~ & $` and `)` end or disqualify it), and `prose` escapes tag and comment openers, turns a `suggestion` fence into a plain
  block and closes an unclosed fence. `MarkdownProse` rewrites rather than screens: a guess at what
  is code that differs from GitHub's reading posts a mention untouched, so fenced blocks are
  emitted at the top level under a fence longer than their content, code spans count only when
  they close on their own line, and a span holding a `|` that no backslash escapes is posted as a
  `<code>` element with every ASCII character that is no letter, digit or space as a character
  reference and an empty `<span>` after each `@` (`MarkdownProse.codeElement`). GitHub ends a
  table cell at a pipe before it reads a span, so such a span is code in a paragraph and text in a
  row, and whether a line is a row depends on GitHub's block parser (a numbered item that is no
  `1`, a line indented four columns and a quote inside a list item all continue a paragraph and
  can head a table). Three attempts to decide that here each missed real tables, so it is not
  decided: the element is the same code in a paragraph, a list item, a quote, a heading and a
  cell, reads nothing inside it and cuts no cell. Do not add table detection back.
  `MarkdownProseTest.noLineCutAtItsPipesLeavesAnythingLive` holds the property that makes the
  question moot (no line of a posted text, cut at its pipes, leaves a mention, tag or comment),
  and `MarkdownProseRendered.json` holds texts with what `prose` posts and the code GitHub's
  markdown API rendered from it, which the test compares with the code each text was written
  with and that nothing live was rendered; render again before updating the file. `prose` keeps
  a code element only when `MarkdownProse.CODE_ELEMENT` accepts it, which is exactly what
  `codeElement` writes (each reference in its one spelling, the `@` reference always followed by
  the empty `<span>`, never empty; `onlyWhatCodeElementWritesIsACodeElement` holds the two to
  each other), and `unguarded` reads only such an element back as the span, outside backtick
  spans. It reads a span padded with one blank at each end, or written under more backticks than
  it needs, back in its shortest form, and a control character, or a format character other than
  a joiner (a direction mark, a zero-width space), in a span holding a pipe is not posted: GitHub
  keeps a direction mark in the element, where it turns the text after it. A piped span on a line GitHub reads as indented code shows the element's source text;
  `prose` cannot know that reading, and no line of the 16 corpus pull requests has the shape.
  The same holds for fenced blocks: whether a block left inside a list item, under a marker or
  at some indentation is still a block depends on GitHub's reading of the lines around it (an
  empty list item cannot open under a paragraph; a line of a wide space or a form feed is text,
  not a blank line), and a block read as text posts its content as prose. So every fenced block
  `prose` passes on is posted one way, whatever it was nested in: the opening and closing lines
  at the first column, an empty line written before the opening one and after the closing one,
  the content dedented, and the list marker that held nothing but the block not posted (a
  marker alone on the line under a paragraph is a heading underline). Do not place a block
  under a marker again. `whatWasInsideAFenceIsInsideATopLevelFence` holds the property and
  `MarkdownFenceRendered.json` the rendered proof. Where this class decides that a line is
  blank it asks for spaces and tabs only (`blank`), as GitHub does; Java's `isBlank` and `\s`
  also accept characters GitHub reads as text.
  Known limits of how exactly a block is carried over, all of them posted guarded and none of
  them new: with two list markers before a fence (`- - ```…`) the line is not read as a fence,
  so the block's lines are posted as prose with their backticks escaped; in the bullet path an
  indented block that holds a fence opener indented two columns takes that line as content; a
  closing run is accepted at any indentation and behind quote markers, so a block can close
  earlier than GitHub would close it and the rest is posted as prose; in the bullet path a
  vertical tab inside a code line becomes a line break (`\R`); and a content line indented with
  a tab loses the columns the tab spans beyond the fence's indentation.
  `ReviewPublisher.appendFindingList` puts a blank line between its bullet and the description,
  so no description can go on with the bullet's paragraph and make it a heading or a table's
  header (`UnthreadedBulletRendered.json` holds the rendered proof); the description's lines are
  indented two columns by the caller, which keeps its blocks, fenced ones included, inside the
  list item. A text handed to `prose` is always posted after a blank line.
  A carriage return ends a line
  as a line feed does, and every other backtick becomes `&#96;`. A name the bot did not write (a
  changed file's path, a CI check's name) is posted as a code span, never joined in raw:
  `MarkdownSafe.codeSpan`, and `ReviewResult.CiCheck.postedName` for a check. A name holding a `|`
  is the same `<code>` element instead: checked against GitHub's renderer, that form reads no
  mention, issue or commit reference, address or email and cuts no table cell (a backslash does
  not stop `\#12`, `GH\-12` or a commit id). A posted name holds no control or format character
  (a zero-width space, a soft hyphen, a byte order mark, the marks that turn the direction of
  the text), no tag character (U+E0000–E007F) and no combining mark without a character before
  it, so a name copied from a comment is the name it shows. A joiner (U+200C, U+200D) between
  two visible characters stays, since a path in a script that needs one is another path without
  it; at an end of the name or beside a blank of any kind it goes. A name with nothing a reader
  can see, blanks of any kind and the letters that show as blanks (U+115F, U+1160, U+3164,
  U+2800) included, reads `(unnamed)`. The unthreaded-findings bullet
  (`ReviewPublisher.appendFindingList`) posts its path the same way; `listingKey` is the start
  of that name (`codeSpanStart`), and `listingKeys` adds the key a path holding a `|` had
  between backticks, which `OutdatedOutputHider` still accepts. The Agent next steps block
  (`AgentNextSteps`) posts each finding's `path:line`, in its row and its `resolved` command, the
  Basis block (`FindingBasis`) a rule's glob and the rules source, and the merge risk section
  (`MergeRiskSection`) each area name the same way (#1665), as does
  `DirectiveFeedback.ack` for each finding it lists. What the block posts is what a
  maintainer's `resolved` or `declined` comment is read against: `namingText`
  reads a code element back as the span it stands for, and `FollowUpAnalyzer.Locator` holds a
  finding's `path:line` both as written and as `codeSpan` posts it (no invisible character), so
  a command copied from the comment's source or from the rendered page names its finding. The
  directive token is looked for in the text before that read-back (`directiveText`, sharing
  `quotedTextBlanked(withoutMentionGuard(body))` with `ConversationDirectives.of`), so a
  directive quoted inside a code element stays a quote and `@` followed by U+200B matches alike in
  recognizer and parser. `FollowUpAnalyzer.ConversationDirectives` partitions one conversation
  comment across both `resolved` and `declined` directives together: each `declined` directive
  owns only its own naming and reason lines, a comment with only `resolved` directives reads the
  whole body, and in a mixed comment `resolved` reads everything except the `declined` directives'
  own naming and reason lines (`withoutDeclines`), so findings listed above a `resolved` mention
  still clear while a `resolved` directive does not leak into a preceding `declined` reason; when
  the same finding is named by both verbs in one comment, `declined` wins (so it still reaches
  re-check rather than closing unconditionally), and `DirectiveFeedback.ack` applies the same rule. Two findings of the
  stored rounds with different paths or lines whose locators post as one name
  (`sharedAcrossRounds`; the model path takes them
  through `FollowUpAnalyzer.PreviousRound.over`, the backstop and the two re-raise filters
  directly, `DirectiveFeedback.ack` over every ledger row) are named by no conversation directive
  and stay held, whichever round each was raised in; only a reply on a finding's own thread
  clears it then. `inline`, `proseLine` and
  `proseCell` are for prose: a link, an image, a web address and an issue reference stay
  markdown in them, so a name posted on its own does not go through them. The summary's sentence
  on each failing check (`CiFailureCitations.overviewSentences`) is the bot's own text: a
  check's name, a failing test's name and an untitled finding's `file:line` are code spans in
  it and a finding's title goes through `inline` inside its quotes. `CiFailureOverview.apply`
  hands the sentences back beside the summary call's purpose (`Overview`), never inside it, and
  `PrSummaryGenerator.appendPrPurpose` writes `inline(purpose)` and then the sentences as they
  are. Do not join them earlier, and do not tell them apart at render by the sentence's
  opening words, which a purpose can hold itself. The ribbon's excerpt
  (`SummaryRibbon.excerpt`) reads the call's purpose alone, so it shows nothing when the
  purpose held only the call's own remark on CI (`OverviewCiNamesTest`). The basis block of a
  finding that cites a failing check (`CiFailureCitations.citedNames`, `annotatedLocations`)
  writes its names with the same writer; the block is posted under the description through
  `prose`, which keeps a name written that way. The bot's own text,
  the `@thrillhousebot` hints included, is never passed through these. Text read back from a posted
  comment and compared with a model's (`DescriptionGapCarryover.listedGaps`,
  `FollowUpAnalyzer.namingText` and its title scans) accepts the posted form.
- **Installation tokens are minted for one repository.** `GitHubAuthClient.getAuthHeader(id,
  repository)` is what work on a repository uses; the one-argument form reaches the whole
  installation and is for the callers `InstallationTokenScopeInvariantTest` lists. A mint that is
  refused is never retried wider, and a 401 refresh re-mints the same scope. The GitHub App
  extension's `GitHubClientProvider` mints its own installation-wide tokens. A call made with a
  caller's token goes through `GitHubTokenRefresh.retrying` (alone or inside `GitHubIdempotentRetry.retrying`) or
  `GitHubWriteRetry.call`/`callIdempotent`, which send the replacement once GitHub has rejected
  that token. On a REST client the annotated method is
  one attempt named `...Once` and callers use the default method beside it.
  `CallerTokenRoutingInvariantTest` checks the name, that the default method exists and passes
  the routed `credential`, and that no other class calls the single attempt; a caller that routes
  one itself is listed there with the reason.
- **Metrics carry no repository, pull request or login.** `GET /metrics` is unauthenticated
  (`ReviewSkipEmitter`); such detail belongs in the log line.
- **Review learnings are maintainer text and stay data.** `ReviewLearningService.save` refuses
  credential-shaped text (`LearningText.containsCredential`) and flattens the rest
  (`LearningText.normalize`); `ReviewLearnings.select` screens again before replay, and
  `ReviewPromptAssembler.learningsSection` fences the list under `PrReviewPrompts.LEARNINGS_REQUEST`.
  `LearningCommands` echoes learnings back only inside inline code spans.
- **Only a decline that survived the re-check becomes a learning.** Capture reads the round's
  final statuses (after `FollowUpAnalyzer.recheckDeclines`), and
  `FollowUpAnalyzer.survivingDeclines` also refuses any reason that
  `RebuttalContradiction.assertsRefutablePremise` flags, a decline that stood only by the
  second-reply escape hatch, a decline without a reason, and every decline while
  `REVIEW_DECLINE_RECHECK_ENABLED` is off (`StartupConfigValidator` refuses that combination).
  Never widen capture to 👍/👎 or bare replies: a wrong learning suppresses a valid finding on
  every later pull request (PR #160).
- **Learnings are scoped per installation and repository.** Every `ReviewLearningService` read
  and write filters on both (`listForAudit` is the dashboard's repo-access-checked exception), and
  `retract` treats an id from another repository as not found.
- **Bound combining marks before a `\b` pattern reads an added line.** `java.util.regex` steps
  back over a run of combining marks at every place it tries `\b`, so a long run costs its length
  squared whatever the pattern is. `IacScanner`, `HeuristicCodeDetector` and
  `ConfigKeyContextResolver.extractTokens` match on `CombiningMarks.bounded` text (runs cut to 30
  marks); a new reader of added lines whose patterns use `\b` does the same. Bound the copy that is
  matched only: a scan hit, an anchor, a fingerprint and a redaction literal keep the line as the
  patch holds it. No line is skipped for its length by this, so a finding on a minified line stays.
  Text that reaches many readers is bounded where it enters instead, so no reader needs a call of
  its own: the pull request's title and description (`ReviewOrchestrator.ReviewRequest`'s
  constructor, and `WebhookPayload.PullRequest`, `WebhookPayload.Issue` and
  `GitHubPullRequestClient.PullRequestDetails` for the paths that read those instead),
  CI output and linked-issue text (`CiFailureContextResolver.clean`), every comment and review body
  (the constructors of `WebhookPayload.Comment`, `GitHubCommentClient.IssueComment`,
  `GitHubReviewClient.PullRequestComment` and `ReviewResponse`), and the prose of a model's answer
  (the constructors of the `ReviewResponse` records, after JSON decoding, so a run written as
  `\u0301` escapes is cut too, and on an answer read back from an earlier round; a reply in
  `MaintainerReplyService`). Those go to prompts, notifications, the dashboard and posted
  comments, so a run over 30 marks is cut there too. A new record that carries such text bounds it
  in its constructor, and `UntrustedTextBoundTest` walks a parsed answer for a string field that
  does not.
  **A text read back is cut, and a path is held as written, so the two are compared in one
  form.** A path names a file to GitHub and is never cut; a comment, a review body or a
  directive that holds it comes in with a run of combining marks longer than
  `CombiningMarks.MAX_RUN` cut short. There are two ways to bring the sides together, and
  each comparison takes one. What is looked for in a text read back goes through
  `ReadBack.of` as its last step, after any rendering: every `path:line` looked for in a
  comment is a `FollowUpAnalyzer.Locator`, made only from a path and a line (the conversation's clear and decline
  directives, a directive on a finding's own thread, `DirectiveFeedback`), and the key of a
  listed bullet by `ReviewPublisher.listingKey` (`OutdatedOutputHider`). Or the reader takes
  the text as GitHub holds it: `GitHubCommentClient.IssueComment.rawBody` (never read from
  JSON) is for the edit in place of the bot's own summary, whose cut copy does not contain
  the manifest line the bot wrote, is never equal to a new render, and written back names
  another file. `ReviewPublisher`'s three edits take it (`correctManifest`, the
  unchanged-body check in `upsertSummaryComment` and `refreshCiState`), and nothing matches
  a pattern on it. The summary's own named findings (`PrSummaryGenerator.descriptionFindings` over
  `DescriptionSources.previouslyNamed`, read back from the previous summary) are looked up
  the same way. A locator that is a key between two held values (`DirectiveFeedback.locator`)
  is not a read-back comparison and stays as written. These are the comparisons known today,
  not a closed list: a new reader that looks for a held value in a text read back uses one
  of the two and adds its case to `ReadBackPathFormTest` (the previously-named lookup's case
  sits with that section's tests, in `DescriptionSectionScreenTest`). That class also holds the structure in place: the two lookups of a
  `path:line` in a comment and the naming test built on them take a `Locator` and no
  string, and a `Locator` has one private constructor and one factory, so no caller can
  look for a path it joined itself. The known cost: two paths that
  differ only past the mark bound read as one in a clear or decline directive and in a
  listing key, so a directive naming one names the other too.
  Four fields of a model's answer stay as written, because they are matched line by line against
  the diff or committed as code and cutting them would lose findings on a line that holds such a
  run: a finding's `file`, `suggestion_old` and `suggestion_new`, and a file summary's `path`. A
  `/fix` answer's edits stay as written for the same reason (`FixResponse.FileEdit`'s `file`,
  `search` and `replace`: matched against the file and committed), while its summary and notes
  are cut. No
  word-boundary pattern was found reading them as fields; a reader that needs one bounds its own
  copy, as `LearningText.containsCredential` does for a learning's path. A description is cut and
  is compared with the diff too: where code it cites is looked up in the patch, both sides are
  compared cut (`FindingQuoteValidator.descriptionCitesAbsentCode`), and a new comparison of prose
  with patch text does the same. `BugFixContextResolver`,
  `FindingFeedbackCaptureService.isNotUsefulReply` and `RebuttalContradiction.heldPremiseNote`
  (reviewed code) bound their own copy too.
  The bound is a property of the text as it came in, and code that takes characters out from
  between two runs joins them. Whatever shortens text and hands it to a pattern or to another
  reader cuts the result again: `InventedArtifacts.plain` (code-span and emphasis marks),
  `FindingVerificationService.withoutUnverifiedNote`, `PrSummaryGenerator.sanitizeDiagram`
  (backticks). A step that replaces with a space or a word, removes only at the start or the end,
  or removes once (`replaceFirst`) cannot build a run longer than two kept ones and needs nothing.
  The other records that hold such text follow the same rule: `review/Finding`, the verifier's and
  the command assistants' answers (`ModelRecordBoundTest` builds every record of a model's answer
  and fails for a text field that is neither cut nor listed there as code),
  `GitHubCommentClient.IssueDetails` and `CommentVisibilityService.Entry`.
- **A clause that settles is read once.** `InventedArtifacts.invents` asks, for each artifact a
  sentence introduces, which clause its lead ends in. `Clauses` reads on from the last settled
  break (`Opening.SETTLED`), and a break's own segment is read only as far as its words reach
  (`Words.of`), so a sentence of clauses that settle costs its length. A break settles when it
  starts a clause (a hard break with a word after it; a comma, colon or dash whose segment holds a
  negation, a subject or auxiliary word, or a verb) and the lead cannot still close a short
  parenthetical: when the lead's last comma or dash is followed by nothing, or by one run of
  letters, digits, apostrophes and full stops that reaches the artifact, a longer lead can take
  that mark and the artifact out together, so such a lead settles nothing
  (`endsInOpenParenthetical`). A sentence that is one long clause, with no settling break, is still
  read again for each artifact: the cost grows with the square of its length and is bounded by the
  summary's output limit, at single-digit seconds. `InventedArtifactsAnswersTest` holds the class
  to answers recorded from the class as it was before clauses settled
  (`invented-artifacts-answers.tsv`), and reads one long sentence of settling clauses under a
  ceiling that fails when breaks stop settling. A change to how a clause is read changes the
  recorded lines with it.
- **An anchor or quote from the model is matched without backtracking into it.**
  `RedactedAnchor` matches piece by piece rather than with a compiled pattern, finds a text
  piece's occurrences in one pass, and has each piece read only the stretch of the line it can
  start and end in. What the pieces read is counted (`LineMatcher.read` returns it) and a line
  is given up past 64 readings of it and the piece then being read (`MAX_READINGS`; one piece
  more when the anchor is read two ways, which share the cap), so the cost of one line never follows the anchor's size. That is
  the bound for one anchor line on one line: a search tries the anchor's first line on every
  line it reads (a patch's, and a head file's when the patch does not hold the anchor), and a
  finding is searched for in several places, so the cost per finding is that bound times those.
  A quote that matches every line but its last at every start costs about the lines searched
  times its own lines per search, bounded by the file and not by the quote's length or the
  number of findings (in a reviewer's probe, 20 findings each quoting 500 lines over a
  120,000-line file took about 13 s): `DiffLineResolver.locateQuote` pays it over the patch's
  right side on every call, `CitedLocationResolver.locateQuote` over a head file of up to 512 KB
  (`MAX_FILE_BYTES`), and the stand-in screen's `DiffLineResolver.onlyRun` once per file view
  and quote over the whole file, the patch's lines when they are all of it, else a head file of
  up to 512 KB, searched only within `StandInFile.JUDGED_CHARACTERS`, a count of characters to
  which an empty line adds nothing.
  Text and a redacted value end in one place, so a line of any number of redacted values is
  read once (a cap on the pieces instead made a line of 22 or more values unmatchable, #932
  again). Key material markers that share one base64 run can use the readings up, and the scrub
  does write such a line: it replaces a private key's body line wherever it occurs, also inside
  a longer run. So giving a line up is not an answer of "absent": `Read.gaveUp` says so,
  `DiffLineResolver.isFindingPresent` holds a finding as present when a line was given up and
  no line matched, and `locateQuote`, `locateRemovedQuote` and `resolveSuggestionRange` place
  nothing when any line of the search was given up, also when another line matched: that line
  is not known to be the only one. The consequence of holding: such a finding stays open after
  its line is removed for as long as a line of the same costly shape remains in the file. It
  is cleared the way any held finding is: a maintainer resolves or declines it, or the model
  reports it resolved in a round where its file changed since the round that raised it. Do not count across
  lines: a budget shared by the lines of a search made the answer depend on where the line
  stood and read a present finding as gone. The tests assert these counts, not elapsed time.
  A line equal to the anchor line matches before any marker is read (a diff can hold a marker
  as text; a line that holds marker text beside a scrubbed value is still not matched), and a
  marker's length counts characters (code points), as `SecretScanner.redact` writes it; an
  anchor whose shown prefix holds a character of two UTF-16 units is also read the way v0.9.3
  wrote it, in units, and a scan finding is known again under the title either form gives;
  `DescriptionGapScreen.needle` writes each stem ending so no letter is read twice. Both are held
  to the patterns they replaced by generated-input tests; keep those when changing either.
- **A detected secret is never echoed.** Only `SecretScanner.redact` output (first characters and
  length) goes into a scan finding's title and description, and a secret finding has no
  `suggestion_old`, because the anchor is persisted with the session and shown on the dashboard.
  `SecurityScan.Scrubber` replaces every verbatim occurrence of a matched value in the same
  response's model findings, status notes and summary before it is persisted, posted or handed to
  the summary call. It runs on every review, whatever `REVIEW_SECRET_SCAN_ENABLED` says (#1958):
  the setting decides only whether the scan raises findings. `CredentialRedactions` collects the
  values, in more forms than the rules match, and never raises one. A marker it writes stands for
  characters that are no quote and no blank, so `RedactedAnchor` still finds the line: a value
  holding either gets one marker for each run between them. A `suggestion_new` that holds a marker is never
  committable (`Finding.hasSuggestion`). `SecurityScan` logs counts only. The cross-round `scan-content` marker (#982)
  holds 8 hex digits of an HMAC-SHA-256 over the rule and the line, keyed so a reader cannot
  test a guess against it (#985), never the line itself. Never log,
  persist or post `SecretScanner.Hit.literal()`, and keep test credentials generated at run time
  (`FakeCredentials`), never as literals.
- **A reader of changed files or of file content goes through the withheld list** (#1959).
  The content of a file on `REVIEW_WITHHELD_FILES`, or on a repository's `review.withheld-files`,
  never reaches a model. The list is matched without regard to case (`WithheldFiles.compiled`
  lowers the patterns and `Globs.withholds` the path; `ignored-files` keeps its matching). A list
  of changed files is passed through `WithheldFiles.Globs.screen` where it is loaded and before
  anything else reads it: `ReviewContextLoader.load` and its base comparison, `SoftLoaders.files`
  for the commands and `/fix`, `MaintainerReplyService.fetchDiff`. A new load of changed files
  does the same, and takes its list from `ReviewDiffFormatter.withheld(repoSettings)`. A screened
  file is marked `FileDiff.withheld()` and its patch holds the hunks and the side of each line
  with no text, so the line numbers still resolve and nothing can be read;
  `ReviewDiffFormatter.formatFileSection` writes a note for it. A new reader of a file's content
  at a commit asks before it reads, by the list and by either name of a withheld file the pull
  request renames, which a path alone does not show (`WithheldFiles.Screened.refuses`,
  `WithheldFiles.namesOf`): `HeadFileLines`, `CitedLocationResolver.Round.fetch`,
  `ConfigKeyContextResolver` (its `skipped` predicate) and `FixService.loadContext` do, also for a
  file the pull request does not change. The diff hunk GitHub sends with a review comment is
  content too, and so is what the bot wrote on such a thread before the file was on the list:
  `MaintainerReplyService.threadFile` decides for a thread, listing the pull request's files for
  the rename case, and counts a thread whose file is not known as one only while a list is in
  force. A listing that fails closes: the reply is written without the thread's code and says so
  (`FILES_NOT_LISTED_NOTE`), a mention's named findings all lose a model's title, and `/fix`
  makes no model call (`FixService.filesNotListed`, through `SoftLoaders.listedFiles`). The instructions file and the project stack pass through `Globs.instructions` and
  `Globs.projectStack`. The one thing of such a file that is used for a prompt is the names of
  the keys its added lines assign, to look their definitions up (`Screened.withKeyNames`, #108).
  **Stored findings are content.** A round stored before a file was on the list, or before the
  upgrade, can quote it. Wherever a stored finding or a comment of the bot's is rendered for a
  model, one on a withheld file goes through `WithheldFiles.forPrompt` or `commentForPrompt`: its
  place and grade, and its title only as a fixed rule wrote it (a secret rule's without first
  characters, length and key name), else `UNNAMED_FINDING`. The key printed beside a numbered
  entry stays the finding's own. Today that is `FollowUpAnalyzer.appendNumberedEntry`,
  `formatOpenEarlier`, `appendAnsweredEntry` and `appendReplies` (through
  `ReplyThreads.withheld`), `UnitTestGenerator.priorFindings`, `FixService.findingBody`,
  `MaintainerReplyService` (the root comment, the bot's replies, `DirectiveFeedback.openNamedIn`),
  `ReviewLearnings.entry` (the title of a finding declined on such a file), and the review-body
  fallback, which the loader leaves out beside a withheld changed file. Findings carried from a
  superseded run are not reduced: they are this process's own, raised under the list in force. A new
  renderer of stored findings joins this list.
  **The bot's own checks.** Only they read the files as GitHub gave them
  (`ReviewContext.scanFiles()`): `SecurityScan` for the scrub, the secret rules and the two
  `SecurityRule.Category.WITHHELD_FILE` rules, which are always on. No finding on a withheld file
  holds a value, a redacted form, a key name or an anchor: a secret rule's finding there is
  titled by the rule alone (`secretFindingOnWithheldFile`), and two of one rule on one file are
  told apart by line and fingerprint. The fixed rule is quiet only about the lines a secret rule
  reported, so a file can carry the secret rules' findings and one of the fixed rule's. Never
  pass `scanFiles()` or `ReviewContext.withheld().originals()` to anything that renders, logs or
  sends text. A check that decides by what a line says leaves a finding on such a file alone
  (`DiffLineResolver.isTextWithheld`), as the stand-in screen does.
  **Coverage.** A pull request whose every reviewable file is withheld makes no model call
  (`FindingPipeline.checkedWithoutModel`) and is not approved (`ReviewResult.onlyWithheldFiles`,
  which no CI reading lifts). A withheld file GitHub gave no diff content for, not removed and not
  reported by the key file rule, was read by nothing: `SecurityScan.withheldCoverage` classes it
  as unread and `VerdictBuilder.build` adds it to the files without diff content, which hold the
  approval. GitHub gives a binary file, and a file whose mode alone changed, the shape of an
  empty one (no patch, no line added or removed) under any name, so such a file is empty and no
  gap only when its blob is Git's empty one (`SecurityScan.EMPTY_BLOB`); with any other blob
  name, or none, it is unread. A file on `REVIEW_SECURITY_SCAN_SKIPPED_FILES` is no gap and is named as not checked.
  **A repository's list survives a failed read.** `RepoSettingsResolver` keeps the list it read
  last for each repository and gives it when the config cannot be read or parsed, is over 1 MB or
  has no content (`Fetched.NOT_GIVEN`), or gives `review` as anything but a mapping; only a 404
  ends it. A later name of the chain read after one that could not be adds its list to the one
  kept and replaces nothing (`afterAnUnreadName`); the result is cached for the negative TTL
  when the earlier name was only not given, a lasting state, and not at all after a failed read.
  With none kept, `RepoSettings.withheldFilesUnread` is set and the scope note says that the
  repository's own list could not be fully read. Every other repository setting still fails soft, and a caller that
  catches a failure of the resolver asks `afterFailedRead` (`SoftLoaders.repoSettings`).
  `WithheldFilesEndToEndTest` reads the requests the packaged application makes to its model,
  with the scan off and on, and each command's test checks what its assistant is called with
  (`CredentialFiles`). The note a model reads follows the prompt wording rule: "not included in
  this review", never "withheld".
- **The bot's own mention goes into code spans unescaped, and the start-up check is what makes
  that safe.** `@` and `BotIdentity.primaryMention()` are written into code spans without
  `MarkdownSafe` (the clearing instruction, the Agent next steps block, the notes and replies
  about `resolved` and `declined` comments). `config/BotLoginCheck`, run by
  `StartupConfigValidator`, refuses a `GITHUB_BOT_LOGINS` entry that is not ASCII letters,
  digits, hyphens and underscores with an optional `[bot]`, so no login holds a backtick, a pipe
  or another character a span or a table reads. A change that lets another character into a
  login escapes those places first. Where the mention stands outside a span, an underscore at
  either end of it can pair with another underscore of the same paragraph as emphasis, across a
  line break too. One at its start opens the emphasis: `- @_acme resolved src/x_y_.java:3` shows
  `acme resolved src/x_y` in italics. One at its end closes an earlier opener:
  `- see _this from @acme_ now` shows `this from @acme` in italics. GitHub issues no login that
  starts with an underscore, and the check refuses neither form. The refusal gives the
  entry's position among the non-empty entries (SmallRye drops an empty list item before the
  check sees the list, so a count of what the operator wrote is not available) and shows the
  entry with every character outside printable ASCII as its code point (`<U+00A0>`), then
  through `LogSafe.oneLine`.

## GitHub output visual identity

Any change touching user-facing GitHub comments (PR summary, inline findings, follow-up delta,
structured command replies, and generator output) must preserve these invariants (#1582–#1588):

- **Single source of visual chrome (`review/BrandChrome`).** Every structured comment heading,
  native GitHub Alert card, monospace severity/status pill, and `<sub>` footer must go through
  `BrandChrome` (`heading`, `botHeading`, `summaryHeading`, `alertCard`, `pill`, `severityPill`,
  `summaryFooter`, `displayName(BotIdentity)`), resolved from config via
  `BrandChrome.from(ThrillhouseConfig)` or `BrandChrome.from(ThrillhouseConfig.BrandingConfig)`.
  Never hardcode `🤖`, `<img ...>` mascot tags, or `devops-thiago.github.io` URLs directly in
  renderers (`PrSummaryGenerator`, `SummaryRibbon`, `FollowUpDeltaSummary`, `SuggestionFormatter`,
  `AbstractPrSuggestionGenerator` and its subclasses, `CommentCommandService`,
  `LearningCommands`). The bot's name has one implementation, `BotIdentity.displayName()`:
  `ThrillhouseBot` (`BotIdentity.DEFAULT_DISPLAY_NAME`) when the primary mention is the slug of one
  of `BotIdentity.DEFAULT_LOGINS`, otherwise that mention with its first letter upper-cased
  (`Acme-reviewer` for `acme-reviewer[bot]`). `BrandChrome.displayName(BotIdentity)` only adds the
  same fallback for a missing identity. Two headings are fixed
  read-back forms and keep `ThrillhouseBot` under a custom name, because a later round finds them
  by exact match: the summary heading (`PrSummaryGenerator.SUMMARY_HEADINGS`, written with
  `summaryHeading((String) null)`) and the follow-up delta heading
  (`FollowUpDeltaSummary.DELTA_TITLE`, read by `isDeltaHeading`). Every other heading, footer
  and sentence that names the bot, the summary footer and `/improve` included, uses the
  configured name; the summary footer is found by `ReadBackMarkers.FOOTER`, never by its text.
  Markdown prose takes the name through `BrandChrome.proseName`: escaped by
  `MarkdownSafe.inline`, and each underscore escaped too, because a login may hold one and an
  underscore at an end of the name pairs with another underscore of the sentence as emphasis.
  The summary footer and a heading without the icon escape the name's underscores the same way;
  a heading with the icon is an HTML block, which markdown does not read and where a backslash
  would show, so it keeps the name as written. Plain text keeps the name as `displayName()` gives
  it (the `/fix` commit message, the description of a label the bot creates), and the chat
  headlines of the outgoing webhook escape it as their format escapes text: Slack leaves an
  underscore as it is (how Slack shows one at an end of the name is not checked), Discord puts a
  backslash before it. `BotNameEscapingTest` renders each
  markdown text of the census that names the bot under `acme_[bot]`, and `FixServiceTest` each
  `/fix` reply that needs the files or the model's answer: a bare `displayName()` at any place
  markdown takes the name today fails one of them, and a new text that takes the name joins
  `markdownTexts` there or those `/fix` cases. A name that opens with a vowel letter takes
  "an" (`BrandChrome.withArticle`). A text a later round reads back takes the name too: the
  notices `OutdatedOutputHider` finds by their opening (the last item of this section), and the
  lead-ins behind a read-back marker (the closed and still-open lists, the CI-hold lead-ins of a
  no-issues body), which a later round finds by the marker; the English lead-ins stay as
  constants for bodies posted before the markers. These spellings of the brand are the same on
  every installation: those two headings, the tagline "Everything's coming up Thrillhouse!", the
  check name `ThrillhouseBot Review`, the outgoing webhook's `X-Thrillhousebot-*` headers, its
  payload's `bot.name` and its User-Agent (`ThrillhouseBot/<version>`), the
  `thrillhousebot/fix-*` branch namespace, the `<!-- thrillhousebot:... -->` markers, the config
  keys, the environment variable names, the metric and cookie names, the fence around untrusted
  prompt data, the documentation site's addresses, the model prompts ("You are ThrillhouseBot",
  which change only with an evaluation run), the error the bot logs when it cannot start, and
  the product's config file the ignore-glob note names. `BotNameSpellingTest` holds the sources
  under `src/main/java` to these rules, and each exception it lists gives its reason:
  - A spelling of the brand in a string literal or text block is the tagline, a machine form in
    its shape (a key or file name, a marker, the branch namespace, a metric or cookie name, an
    environment variable, a header or a site address) or a listed exception. `ThrillhouseBot`
    itself is listed, in the forms above and the English lead-ins only. An `@` before the brand
    is always a listed exception, and so is a default slug or login written out, which is listed
    with the code around it.
  - A literal ending in an `@` that is concatenated or appended to an operand reads
    `primaryMention()`, as written or through a `MarkdownSafe` escape, or is listed.
  - Outside `BotIdentity`, only listed statements reach the shipped identity in these forms: a
    read of `DEFAULT_LOGINS` or `DEFAULT_DISPLAY_NAME`; `BotIdentity.from(null)`,
    `BotIdentity.from(List.of())` or `BotIdentity.of()`; `new BotIdentity(`; `displayName`,
    `summaryHeading` or `summaryFooter` given a literal `null`, cast or not, as first argument, or
    `botHeading` given one as second. Listed today: `BrandChrome`'s two fallbacks, the `/help`
    fallback, `PrSummaryGenerator`'s test constructors and its summary heading, and the product's
    name `OutdatedOutputHider` also finds a notice by.
  - Outside `BotIdentity`, no statement upper-cases a mention (a `primaryMention()`,
    `mentionNames()`, `logins()` or `botLogins()` read, a variable assigned one with no semicolon
    between, or a name that says it holds a mention) by a call or a method reference to
    `toUpperCase`, `toTitleCase` or a listed helper. Every String method the test finds
    upper-casing one of its String parameters is a listed helper.
  - Three summary comments as `ReviewPublisher.publishSummary` posts them (a round with findings,
    the same without the agent block, and a clean round), each with the optional sections its
    `SURFACES` row requires, the review failure notice, and the texts `BotNameReplies` renders
    (the command replies and notices, each command's paused notice, the `/resolve` outcomes,
    `/learnings`, the suggestion commands, the `/fix` replies, the maintainer acknowledgements and
    status notes, the dismissal reasons, the chat headlines, the labels, the file-level finding
    note, the review bodies, those that list findings no thread holds among them, and the failure
    notices of a review cut on a length limit or over the context window) are rendered under both
    default logins and a custom one. Every name on them is the installation's display name, `@`
    and its primary mention, a machine form or a fixed form of that surface. A custom login's
    slug written in another case, or with whitespace, `.`, `_`, `-` or nothing between its words,
    is flagged; one joined by another character, such as `acme/reviewer`, or escaped inside its
    word, such as Discord's `Acme\-reviewer`, is not read, and machine forms of the default
    slugs, such as `thrillhouse_bot`, are allowed. A new surface that names the bot joins the
    `SURFACES` table.
  - What the guard lets through is listed under "Known limits" in the test's class comment.
- **GitHub Alert verdict mapping (`SummaryRibbon.alertKind` / `verdictCard`).** Wrap the summary
  verdict ribbon in a native GitHub Alert via `BrandChrome.alertCard(BrandChrome.AlertKind, List)`
  followed by a blank line so subsequent Markdown does not stay inside the blockquote:
  - `REQUEST_CHANGES`, or any verdict whose line counts a blocking finding (the count
    `WeighedFindings.blocking` gives under the configured `BlockingStrictness`) → `[!CAUTION]`
    (`AlertKind.CAUTION`); a `COMMENT` that says "2 blocking" is drawn as blocking
  - Failing or unreadable CI (`offendingCiChecks` with `isFailing`, `ciUnreadable`), truncated
    diff, or file gaps (`truncation.hasFileGaps()`) → `[!WARNING]` (`AlertKind.WARNING`)
  - Clean `APPROVE` with no open findings (`!round.hasIssues()`) → `[!TIP]` (`AlertKind.TIP`)
  - `COMMENT` with nothing blocking, pending CI hold, or any other comment → `[!IMPORTANT]`
    (`AlertKind.IMPORTANT`, purple brand signature)
  - **`CiSummarySections.refresh` invariant:** on a CI-held round, `SummaryRibbon` wraps the
    alert card inside `CiSummarySections.VERDICT` (`<!-- thrillhousebot:ci-verdict -->` …
    `<!-- /thrillhousebot:ci-verdict -->`). When CI transitions, `CiSummarySections.refresh`
    rewrites that section using `SummaryRibbon.verdictCard(ci, SummaryRibbon.verdict(ci, ci, 0))`
    so the updated comment preserves valid blockquote alert syntax and all `<!-- thrillhousebot:ci-*
    -->` markers.
- **Zero third-party asset CDNs and air-gapped / white-label safety.** Only the already-hosted
  `https://devops-thiago.github.io/ThrillhouseBot/icon.png` (`BrandChrome.ICON_URL`),
  `https://devops-thiago.github.io/ThrillhouseBot/` (`BrandChrome.SITE_URL`), and
  `https://devops-thiago.github.io/ThrillhouseBot/commands/` (`BrandChrome.COMMANDS_URL`) are
  permitted; never add `img.shields.io` or any external badge/image host. Every external icon tag
  and documentation link must honor `REVIEW_BRANDING_ICON_ENABLED`
  (`thrillhousebot.review.branding.icon-enabled`, default `true`) and
  `REVIEW_BRANDING_SITE_LINKS_ENABLED` (`thrillhousebot.review.branding.site-links-enabled`,
  default `true`). With both off (`BrandChrome.PLAIN`), headings fall back to `#... 🤖 ...` and
  footers omit `<img>` and external links, keeping output clean in air-gapped GHES and white-label
  deployments (#1487).
- **Strict separation of presentation from machine readers.** Internal readers
  (`ReviewContextLoader.isBotSummaryComment`, `FollowUpAnalyzer`, `CiSummarySections`,
  `AgentNextSteps`) and external agent contracts (`FindingsManifest`, `AgentNextSteps`) rely on
  `<!-- thrillhousebot:... -->` HTML markers (#1260). The summary is recognised only by
  `SUMMARY_MARKER` on its first line (or, for a summary from before #868, the plain heading as its
  first line of text), never by a heading on any other line, the mascot heading included. Where a
  position is still read from a shape, the shape is fixed and matched in both its plain and its
  branded form, the branded one with its `<img>` tag and `<h2>` element as `BrandChrome` writes
  them: the summary heading a section is placed under (`PrSummaryGenerator.SUMMARY_HEADINGS` /
  `headingEnd`, a whole line outside every fenced block), the delta heading
  (`FollowUpDeltaSummary.isDeltaHeading`), and the inline comment header
  (`FollowUpAnalyzer.bodyCarriesOwnContent`, both `" — " + title + "**"` and
  `" · **" + title + "**"`). A new branded form of such a shape joins its reader in the same
  change; a new read-back gets a marker instead. Keep hidden markers at
  their required positions (`SUMMARY_MARKER` at the top, `finding=` last after any
  `AgentPromptBlock` or `<sub>` provenance/feedback block). Route all untrusted or model-supplied
  text embedded in chrome through `MarkdownSafe` (`MarkdownSafe.inline` for headings, display names,
  and provenance cues; `MarkdownSafe.codeSpan` inside `BrandChrome.pill` and for every name in
  the `What was checked` block, the repository instructions path and the dimensions, as for any
  name the bot did not write; `MarkdownSafe.proseLine`
  for every line inside `BrandChrome.alertCard`; `MarkdownSafe.oneLine` for `summaryFooter` extra
  segments). Optional inline footers (`AgentPromptBlock`, `SuggestionFormatter.FEEDBACK_CUE`,
  `SuggestionFormatter.withProvenance`) must check `CommentBodyLimit.MAX_LENGTH -
  AgentPromptBlock.MARKER_RESERVE` before appending so truncation never splits `<details>` or drops
  the finding marker.
- **Deterministic trust cues without extra model calls.** Inline provenance (`FindingBasis.provenance`
  via `SuggestionFormatter.withProvenance`) and the clean-pass `What was checked` block
  (`PrSummaryGenerator.CheckedScope`) are built solely from deterministic pipeline state and must
  never trigger additional model calls (#1586). The provenance cue is the Basis block's companion:
  `ReviewOrchestrator` passes it only under `REVIEW_SHOW_EVIDENCE`, like the block, and it states
  only what the block and the description do not (a linked issue whose criterion the finding
  cites and the issue holds, `LinkedIssueCitations.citesLinkedIssue` counting only a `MATCHED`
  citation). The verifier's verdict, the cited check and the scoped rules are the block's lines,
  with the outcome and names it gives them, and a scan finding's description keeps
  `SecurityScan.PROVENANCE` visible (`SecurityScan.postedDescription`), which names the scan as
  its source and is what `SecurityScan.raisedByScan` reads on a later round; a cue never repeats
  or rounds them up (#1662).
- **i18n readiness.** Keep fixed UI labels (verdict labels, pill text, `<sub>` footers, provenance
  tags, `What was checked` labels) short, deterministic, and cleanly parameterized so they remain
  ready for future `MessageKey` / `BotMessages` localization (#1255–#1259); never couple machine
  read-back parsers to localized presentation text.
- **Minimal operational notices stay un-chromed.** Do not wrap short one-line operational replies
  (`/pause`, `/resume`, closed-PR notice, disabled/no-output notices, thread-resolution notices,
  failure notices) in heavy `BrandChrome` headings, alert cards, or footers.
  `OutdatedOutputHider` matches their exact openings to hide superseded notices cleanly: the fixed
  ones in `OutdatedOutputHider.NOTICE_OPENINGS`, and each one that names the bot, which the
  notice's producer builds with the hider's own function of the name, under the installation's
  name and under `ThrillhouseBot`, the name every notice carried before notices named the
  installation's bot.

## GitHub addresses

- `GITHUB_URL` is the one setting that moves the bot to another GitHub.
  `config/GitHubAddressInterceptor` derives an unset or blank `GITHUB_API_URL` and
  `GITHUB_GRAPHQL_URL` from it. Its priority keeps it inside SmallRye's expression interceptor,
  which resolves `${...}` only through the interceptors below it.
- A new client takes its address from `thrillhousebot.github.*`: a REST client uses the
  `github-api` or `github-graphql` config key, and no source spells out a `github.com` URL
  (`GitHubAddressSourcesTest`). `GitHubAddressWiringTest` runs each existing client against a stub.
- Credentials go only to `https` addresses. A new property that holds a GitHub address belongs in
  `config/GitHubAddressCheck`, which `StartupConfigValidator` runs ahead of the other start-up
  observers. `http` passes on a loopback host in Quarkus's test launch mode and nowhere else.
- The listener serves plain HTTP only when `ALLOW_PLAIN_HTTP=true`
  (`thrillhousebot.listener.allow-plain-http`); `config/PlainHttpInterceptor` answers
  `quarkus.http.insecure-requests` from it, and `config/ListenerSettings` stops a start with no
  certificate and no plain HTTP. The `%dev` profile and the test properties set it, so
  `./mvnw quarkus:dev` and `@QuarkusTest` keep using plain HTTP; a packaged build and the images do
  not. `PlainHttpDefaultTest` pins the shipped default and `HttpsListenerTest` boots with a
  certificate.

## JSON mappers

- The code uses Jackson 3 (`tools.jackson`); the annotations stay in
  `com.fasterxml.jackson.annotation`. Jackson 2 is still on the classpath through LangChain4j:
  do not import `com.fasterxml.jackson.databind` or `.core`, an `ObjectMapper` of that package is
  not a bean.
- Never write `new ObjectMapper()`. `config/JsonMappers` holds the settings every mapper shares
  (declaration-order properties, enums by name, no failure on trailing text or on `null` for a
  primitive, 1000 levels of nesting) and applies them to the injected mapper; code that is not
  handed that one calls `JsonMappers.create()`, and a test calls `TestMappers.strict()`, which
  also fails on an unknown property. The nesting limit sits on the `JsonFactory` a mapper is built
  on, so code with a factory of its own passes that builder through `JsonMappers.configure` too.
  `JsonNode.toString()` keeps Jackson's limit of 500: write a model's node with the mapper.
- A Jackson failure is a `JacksonException`, which is unchecked: a `catch (IOException e)` no
  longer catches it. On a `JsonNode`, `asString()` throws for an object or an array; pass a
  default (`asString("")`) where the value comes from a model or a repository file.

## Native image

- The production image is GraalVM native. A class Jackson binds by reflection (a record the bot
  deserializes or serializes, a REST client DTO) needs `@RegisterForReflection`. See
  `review/ai/ReviewResponse` and `github/GitHubLabelClient.Label`. Code that only needs a fixed
  wire shape can build it on Jackson's tree model instead and need no metadata
  (`notification/NotificationPayloads`).
  Quarkus registers by itself only what a REST method declares as its return or body type, not a
  record behind a `Response`, a `Map<String, Object>` or an `ObjectMapper` call.
  `nativeimage/JsonReflectionRegistrationTest` reads the arguments of the calls that hand a value
  to `Response` or Jackson, or store one in a collection such as a `Map<String, Object>`, and
  fails on a type of the project that is not registered (#1881). It is a guard, not a proof: the
  Javadoc of `JsonBoundTypes` lists what it misses. To list what a build registers without a
  native toolchain, run `./mvnw package -DskipTests -Dquarkus.native.enabled=true
  -Dquarkus.native.sources-only=true` and read `META-INF/native-image/reflect` in the runner jar
  under `target/native-sources`.
- Classes holding a static `SecureRandom` are initialized at run time
  (`quarkus.native.additional-build-args` in `application.properties`). Add a new one there.
- Classpath resources read at run time must be listed in `quarkus.native.resources.includes`
  (e.g. the jtokkit BPE table `TokenCounter` loads).
- The binary keeps the builder JDK's blocked-certificate list, and runtime security properties
  such as `com.sun.net.ssl.checkRevocation` have no effect on it. Until a Mandrel release ships
  the CVE-2026-91403 list, the `native` profile mounts `src/main/docker/security/blocked.certs`
  over the builder's copy, `Dockerfile.multistage` copies it in, and the `native-build` job
  checks its fingerprints are in the binary (#1215). Remove all three once Mandrel carries it.
- `nativeimage/NativeImageIT` (under `src/test/java/`) is a `@QuarkusIntegrationTest` that
  failsafe runs against the native binary under `-Pnative` (#671): boot past
  `StartupConfigValidator`, readiness over PostgreSQL, and webhook HMAC and Jackson binding.
  `NativeRuntimeConfig` passes the required settings as system properties, since the test
  `application.properties` never reaches the `prod` binary. The binary is built for PostgreSQL,
  so the run needs `DATABASE_URL` and `QUARKUS_DATASOURCE_USERNAME` / `PASSWORD` in its
  environment (the `native-build` CI job runs a service). Locally, without a native toolchain,
  the same suite runs against the JVM jar: `./mvnw package -DskipTests` then
  `./mvnw failsafe:integration-test failsafe:verify -DskipITs=false`. Keep the cases off every
  path that calls GitHub or the model.

## Tests

- **Summary declaration evidence excludes literal bodies.** `ChangeSymbols` treats complete quoted
  words and backtick or dollar substitutions as shell words before a heredoc. Spaces and equals
  signs inside those atoms are not assignment syntax;
  assignments and bare parenthesized/braced groups retain their code controls. The lexical prefix
  facts and suffix end are shared per line, so many candidate operators do not rescan the prefix
  or allocate whole suffixes. Keep spaced/unspaced parity and long-input controls when changing
  this reader.
- **`restart/RestartEndToEndTest`** packages the application and runs it as a process against a
  loopback GitHub and model, so a test can stop it with `SIGTERM` or `SIGKILL` and start it again
  on the same database (#1879). It costs one packaging for the class and no Quarkus test profile.
  `FakeGitHub` keeps what the bot posts; its log is `target/restart-bot/bot.log`.
- **Streaming test doubles** live in `src/test/java/.../review/ai/`, one `TokenStream` per shape:
  `FakeTokenStream` (fixed payload), `CompleteOnlyTokenStream`, `DelayedChunkTokenStream`,
  `ErrorTokenStream`, `PartialThenErrorTokenStream`, `LateErrorTokenStream`, `HangingTokenStream`,
  `PartialHangingTokenStream`, `OrphanedTokenStream`, `OrphanedAfterCompleteTokenStream`,
  `OrphanedAfterErrorTokenStream`, `TruncatedTokenStream` (length stop, including
  `reasoningExhausted`), and `ControlledTokenStream` (finished by hand, counts streams in flight).
  Reuse one before writing a new one.
- `StreamingChatModelListenerOrderingTest` pins the LangChain4j ordering the ledger relies on:
  the listener's `onResponse` runs before the stream's completion handler.
- Test behavior, not implementation. Prefer package-private seams to reflection on private
  members (see CONTRIBUTING.md).
- **Fuzz targets** are Jazzer `@FuzzTest` methods under `src/fuzz/java`, a second test source root
  (`build-helper-maven-plugin` in `pom.xml`). They are kept out of `src/test/` because OpenSSF
  Scorecard's Fuzzing check skips every path under it, and each takes a `FuzzedDataProvider`,
  whose import is the line that check looks for. `./mvnw verify` runs them as plain tests over
  the empty input and the seed files in
  `src/test/resources/<package>/<Class>Inputs/<method>/`. `.github/workflows/fuzz.yml` runs each
  one in fuzzing mode on a schedule; locally:
  `JAZZER_FUZZ=1 ./mvnw test -Djacoco.skip=true -Dtest='<Class>#<method>' -Djazzer.max_duration=2m`
  (one target per run, and JaCoCo off because both agents instrument the classes). A finding is
  written to the target's inputs directory as `crash-<hash>`; commit it with the fix and it is a
  regression test from then on. A target asserts what the parser promises (no exception, bounds
  on the result), not only that the call returns.

## Persistence

Flyway owns the schema (#22). The scripts in `src/main/resources/db/migration` run at boot in
every profile, and Hibernate only validates the entities against them
(`schema-management.strategy=validate`). An entity change therefore needs a new migration
`V<n>__<what>.sql`; without it the suite fails at boot, because tests build their in-memory H2
schema (PostgreSQL mode) from the same scripts. Never edit a released migration. Keep the SQL
portable between PostgreSQL and H2, and give a new NOT NULL column on an existing table a
default or a backfill in the same script. A database from before Flyway is baselined at V1, the
v0.8.0 schema (`SchemaMigrationTest`). From 1.0.0 until 2.0.0 a migration only adds (new tables,
nullable or defaulted columns, indexes); a drop, a rename or a narrower type waits for 2.0.0
(`docs/VERSIONING.md`, "Database changes in 1.x"). A migration, or a setting the bot does not start
without, also goes into the next release's part of `docs/UPGRADING.md`; such a setting goes into
`adds` in `scripts/upgrade/baselines.mjs` too, or the upgrade test fails. When the bot changes a
stored row at start-up on purpose, `CHANGES` in `scripts/upgrade/upgrade.mjs` says so.

`webhook_delivery` and the dashboard login tables (below) are the tables not
scoped by installation and repository; every other stored row is scoped by
installation id and numeric repository id (`github/RepoScope`,
#1220), taken from the signed webhook payload, and every reader takes a `RepoScope` (or, on the
dashboard, the `RepositoryScope` ids). Never add a reader that matches the `owner/repo` string
alone: a rename changes it, and the same name can exist under another installation. Rows from
before #1220 are filled at startup by `dashboard/ScopeBackfill`; one it cannot match keeps null
ids and is never read, except a legacy pause, which `PrPauseService` honors by its exact name.
A matched name is not proof that a row belongs to the repository (a rename or a transfer keeps
its creation date), so a session is filled only when `ScopeBackfillCommits` finds its reviewed
commit in that repository, and feedback and learnings only when every earlier session of their
pull request was filled for it; never fill a legacy row on the name and dates alone. The
startup maintenance passes (`InterruptedSessionReconciler`, `SessionCostBackfill`, and
`InterruptedSessions.since` for the interrupted ones) read every
session by design. The repository configuration caches are keyed by installation too.

Entities: `ReviewSession` (dashboard), `PausedPr` (webhook), `FindingFeedback` (review, table
`finding_feedback`, 👍/👎 signals), `ReviewLearning` (review, table `review_learning`, #38),
`FindingState` (review, table `finding_state`, #1319), `SeenDelivery` (webhook, table
`webhook_delivery`, #1374), `DashboardSessionRow` (dashboard, table `dashboard_session`, #23) and
`DashboardSocketTicketRow` (dashboard, table `dashboard_socket_ticket`, #23).

`webhook_delivery` is not scoped by installation and repository: a row is only a
GitHub-generated delivery id and two times, nothing reads it by repository, and it is deleted
once it expires. `WebhookDeduplicator` keeps an atomic in-memory `compute` as the fast path and
the in-process arbiter; a repeat sighting keeps the first claim's expiry, so the memory window and
the row's `expiresat` run from the same moment. Only the sighting that wins it claims the id in the table
(`SeenDeliveries.claim`: delete the id's expired row, then `INSERT … ON CONFLICT DO NOTHING`, so
of two instances exactly one inserts). An id another process claimed is not kept in memory, so
`forget` after a failed dispatch (which deletes the row) is never shadowed by a stale memory
entry. Every database failure falls back to the memory verdict, and neither `isDuplicate` nor
`forget` throws. `DeliveryPurge` deletes expired rows at startup and hourly, in bounded batches.

The dashboard login tables (#23) are not scoped by installation either: a row is one login or one
WebSocket ticket, not review data. `dashboard_session` is keyed by the SHA-256 of the opaque
session id — the raw id is never stored in the clear — and holds the login's GitHub token AES-256-GCM encrypted
with `DASHBOARD_SESSION_KEY` (`dashboard/SessionCipher`), bound to the row's own hash, so a
ciphertext copied into another row does not decrypt. `dashboard_socket_ticket` is keyed by the
SHA-256 of the ticket and holds the session id encrypted the same way, because only the hash is
stored elsewhere and redeem must hand back the raw id. `DashboardSessionStore`'s public API grew:
new public `isLive` and `trackLive`, every call that reads or writes the database can throw
`dashboard/DashboardSessionStoreException` (`isLive` and `endRejected` never do),
ids over 128 characters read as missing, and oversized names and avatar URLs are replaced; kept
are the TTLs, the random ids and the single-use redeem. Every REST read (`findSession`) goes to
the database, so a logout on any replica ends REST
access at once. The per-event session check (`isLive`, reached through the validator's
`isSessionOpen`) is memory only and never blocks: it reads the entries a live WebSocket handshake
recorded (`trackLive`), which hold no token and no raw id, only the hash, the expiry and when the
database last confirmed them. The store re-checks those entries against the database every 5 s
(`DashboardSessionStore.reconfirm`), in batched queries (500 sessions each) on its own virtual-thread executor,
independent of GitHub — so a logout on another replica stops live events on this one within about
5 s. If the database cannot be read for 30 s, live events stop until it answers; the events sent
in between are not replayed, the page must be reloaded. A re-check round stuck on a hung
connection is interrupted after 30 s, so one slow read cannot freeze the replica's live events.
Repeated failures log at most one WARN per 30 s (`dashboard/WarningRateLimit`). A row that fails
to decrypt (rotated key, tampering) reads as signed out and is left for the purge, which deletes
it when it expires — a replica holding the wrong key during a rotation must not delete every
session for all replicas; rotate the key on all replicas together, and rotating signs everyone
out. A logout whose delete fails marks the replica's open entry unconfirmed (`isLive` answers
false at once) and keeps any tombstone; the next re-check re-opens the entry when the row
survived, or tombstones it when the row is gone. A session whose token GitHub rejected is ended
only through `DashboardSessionStore.endRejected`, which never throws: when its delete fails it
tombstones the replica's entry (so the session's sockets on this replica stop at once and are
closed at their next access re-check), logs one
rate-limited WARN, and leaves the row for a later check of that session or the purge; other
replicas learn of it when their cached GitHub answer expires (`DashboardAccessChecker`). The key is required at boot while dashboard OAuth login is enabled
(`StartupConfigValidator`). Every read, delete and insert of the two repositories carries a 5 s query
timeout. Reads are
`@Transactional` so a reused thread's session cannot answer from its first-level cache, and
`findSession` and `trackLive` block on JDBC — never call them on an event-loop thread; the
WebSocket handshake's ticket redeem and session checks run on a worker thread for the same
reason. `DashboardSessionPurge` deletes expired rows at startup and every 15 minutes, in bounded
batches. A store failure never reaches the broadcast path, which reads memory only; the re-check round
and the 25 s access re-check (which keeps the last scope) read it as "could not check": live events
keep flowing for up to 30 s past the last confirmation, then stop until a re-check round
succeeds (reload the page after such a pause); the warning is rate-limited. On REST paths the
store throws
`dashboard/DashboardSessionStoreException`, mapped to a 503 without the cause's detail by
`DashboardSessionStoreExceptionMapper`.

**A review a restart interrupted is run again once** (#1879, `review/InterruptedReviewRerun`). Only
the category `interrupted_shutdown` (or `interrupted_after_posting`) makes a session one, so a run
the drain interrupted must be recorded with it whatever call it was cut off in
(`ReviewOrchestrator.stoppedByShutdown`), and nothing else may write it. The claim is the re-run's
own session row, written before it does any work: `InterruptedSessions.claim` derives its
`public_id`, which is unique, from the interrupted session's. Do not move the claim to where the
re-run is only planned: a GitHub outage would use it up, and a review waiting for a slot would lose
it to the next restart. `startedby` (`ReviewStart`, V8: `event`, `command`, `restart`) keeps a re-run
from being run again and a command's re-run bypassing the filters; `ReviewRequest.rerunOf` carries
the interrupted id there, through `DeferredReviews` too. `ReviewDispatcher.ruleOut` stops a re-run
that has not started (`PerPrState.rerunUnstarted`), one of a command only for a pause or a closure.
The orchestrator reaches all of this through `ReviewStandDown`, not through a field of its own: it
is at Sonar's limit of dependencies. A leftover check run ends as a success only when it links to
the session whose approval was posted (`LeftOverCheckRuns`): another pull request can have the same
head. One that links to a session still to be looked at is left to it, so the order changes nothing,
and one GitHub failed to conclude is tried again apart from the re-run. A review of this process is
told by its stored session (`InterruptedSessions.createdSince`), never by GitHub's time against this
host's while the check run has a link. List check runs for this with
`getNamedCheckRuns`: the plain listing gives only the newest of a name. The bounds (24 hours, 20 a start, 2 seconds
apart) are constants. The start must stay free of GitHub calls and of the wait for them.
**A review writes its result to its row before its first post** (`InterruptedRounds.storeResult`),
and every review settles the interrupted ones before it (`InterruptedRounds.settle`) before
`ReviewContextLoader` reads the earlier rounds. The stored result alone proves nothing: only the
bot's own review of that head, submitted while the session ran, or its comments carrying the
findings' keys, on that head and posted while it ran, make it an earlier round
(`PRIOR_ROUNDS_QUERY`). A key alone proves nothing: a finding raised again has the key of the thread
an earlier round opened and closed. The run opens at the `started_at` of the review's own check run,
GitHub's own time and after everything earlier reviews posted, a CI-held approval included; without
a check run that links to the session (no `DASHBOARD_URL`) it opens at the session's start by this
host's clock, with no allowance. Only its end, where the next review started, allows a minute
(`InterruptedRounds.CLOCK_DIFFERENCE`).
A verdict GitHub refused is found by the marker its comment opens with
(`ReadBackMarkers.REFUSED_REVIEW`), not by its visible text. With no verdict, only the findings that
have a thread are kept. A read that fails there fails the review: going on could approve over
threads it does not know of. Keep a new write to the pull request after `storeResult`.

A `ReviewSession` row's `status` (`completed`, `completed_degraded`, `failed`, `superseded`,
`skipped`), `failurecategory` (`notification/FailureCategory`, V7), `degradedreasons`
(comma-joined `review/DegradationReason`, V7), `errorMessage` and `durationMs` are the review's
final outcome (#1372), shared with `observability/ReviewOutcomeMetrics`
(`thrillhouse.reviews.total`, `thrillhouse.review.degradations`) and
`notification/NotificationPayloads`, written only by its terminal transition
(`ReviewOrchestrator.applyReviewResult` / `applyReviewFailure` / `closeStoodDownSession` /
`closeSupersededWhileLoading`, #1417): `durationMs` is the elapsed time from the session's
`timestamp`, and a completed row (clean or degraded) has no `errorMessage`.
`ReviewSessionPersistence.PRIOR_ROUNDS_QUERY` selects both `completed` and `completed_degraded`
so degraded rounds stay in follow-up history while `failed`, `superseded`, `skipped` and
`in_progress` stay excluded, but for a `failed` row with the category `interrupted_after_posting`;
`DashboardResource` aggregates cost/token/completed stats across
both completed statuses while keeping `superseded` and `skipped` out of `failedReviews`.
Per-call writes from `OtelObservabilityListener` through
`ReviewSessionUpdater` add tokens and cost (`recordModelUsage`) and count a failed call
(`recordFailedModelCall`, column `failedmodelcalls`, V5); they never set the status, category,
message or duration, so a retried call cannot fail a review that completes, and a late write
cannot reopen a finished row. A row left `in_progress` by a restart is closed as `failed` /
`interrupted_shutdown` by `InterruptedSessionReconciler` (recording `INTERRUPTED_SHUTDOWN` on
`ReviewOutcomeMetrics`) and keeps `durationMs` 0.
`ReviewSession.aiResponseJson` is more than a dashboard field: it is the record every follow-up
round reads its earlier findings and statuses from, so a change to the stored `ReviewResponse`
shape must still parse the rows already stored. A learning is never deleted
by the bot: `ReviewLearningService.retract` clears `active` and records who and when, and
`dedupKey` makes a re-reported decline or a redelivered `/remember` idempotent.

`finding_state` holds one row per finding of a pull request, keyed by the marker key
(`SuggestionFormatter.findingKey`). `FindingLedger` decides what a round writes, without the
database; `FindingStates` reads and writes the rows; `FindingStateLifecycle` closes, reopens,
sweeps and deletes them. The rows are inputs, not the status source: statuses are still
reconciled from the stored responses, and the rows add the blob SHA a file had when a finding was
raised (`StoredRoundChanges`, ahead of `RoundFileChanges`), the side and own-round match of its
quote (`DiffLineResolver.isFindingStillPresent`), whether a round moved anything
(`FindingStates.Pending.moved`), and the open findings no stored round accounts for (below).
Nothing may reference a row: the sweep deletes them. A thread id is recorded the round after it is
posted, from the review comments, with the commit it was posted on.
`EarlierRounds.read` is the one place a round reads the stored rounds, the rows and the review
comments together; it is apart from `ReviewContextLoader` to keep that class under Sonar's
dependency limit (java:S6539) and logs under its category (`EarlierRounds.LOG_CATEGORY`).

**A row is open exactly while the rounds count its finding** (#1437). `FollowUpRounds` checks it
after every round of every multi-round test, and `RandomRoundHistoryTest` over seeded random
histories with up to two failures, whose oracle is what each round told the pull request: it also
checks why each finding was closed, which threads were handed on, and that every finding the model
raised is posted, counted under the finding it repeats, or answered by a maintainer (#1890). A round's threads, rows and response are written in three
steps that can fail apart, so the next round makes up for any of them. **What came last is read from
`statusround`, never from a commit**: it is the review session that last set the row or raised its
finding again (an open row is updated on a re-raise too; a close written late names the round that
closed the finding, not the one that wrote it, and a round that opens a closed finding again
without raising it leaves the one that closed it), and sessions are ordered by id as
`PRIOR_ROUNDS_QUERY` orders them. One head is reviewed more than once and a force-push brings an old
one back, so a head proves no order. Where the order is not known (a row from before V9, ids that
could not be read) the finding is read as open.

- The round that closes a finding resolves its thread and writes its row, in that order
  (`ReviewOrchestrator`: `ReviewPublisher.resolveAddressedThreads`, then `FindingStates.save`). The
  thread step (`AddressedThreads`) takes every finding the round closed as `resolved`, `justified`
  or `superseded`, whichever round raised it (#1761): the effective round's `superseded` was left
  out, and its thread stayed open with nothing logged. A thread of either stays open on a file
  GitHub lists without a diff (`AddressedThreads.withoutDiff`): there the diff does not show whether
  the code is gone. It logs the finding keys whose threads it resolved, never their text, and one
  line with the `path:line` and status of each finding it closed and found no thread for; a retry
  adds nothing to that line. An older round's finding is
  tried only through the thread root its status carries, so every close of one has to pass it
  (`conversationDeclineEntry` did not). `RandomRoundHistoryTest` checks that no closed finding
  keeps an open thread.
  A close whose thread may still be open (a failed or cut-off read of the comments, a failed or
  throttled call, a resolve GitHub did not confirm) is written with a null `statushead`
  (`FindingLedger.Status.unfinished`), and the next round tries the thread again. A refusal that
  would be repeated, such as a missing permission, is not tried again, and a read cut off at the
  comment limit, which every read is, gets one more look and no more. Only the round that closed the
  finding warns about it. A later round is handed only the threads that were open at the close
  (`StoredRounds.openedBeforeClose`: `created_at` before the closing round started). One opened
  since is the finding raised again, maybe by a round that was killed and stored nothing, so it is
  never resolved for the old close, nor is one whose time is not known.
- A row write that was lost leaves an open row whose finding a stored round closed. No later round
  gives that finding a status, so `LeftOutRows` writes the close and hands on its thread, when the
  closing round ran after `statusround` (`StoredRounds.unwritten`). An item the stored rounds held
  open until a later one's finding replaced it is marked `replaced` under the same condition, with
  no thread handed on. Neither counts as moved.
- A response that was not stored, or can no longer be read, leaves open rows the stored rounds do
  not count. `UnrecordedFindings` hands each to the follow-up in a round of its own, put after the
  stored ones as the newest, so nothing they say closes or replaces it, under
  `ReviewResponse.unrecordedFindings`: never under `findings`, whose positions are the ids stored
  statuses use, and never stored. The replays then list, count and close it as any older round's
  finding, and the round that raises its replacement marks it `replaced`. When that round could not
  write the row, both stay listed: a later round cannot tell it from one that never knew the item.
  The first round to hand a finding on warns, the rest do not.
- The row is all that is left of such a finding after it was closed, too, so
  `StoredRounds.leaveToRow` hands on three kinds of closed row the stored rounds neither count nor
  closed since: one a maintainer's reply closed and no round has read, one resolved by a round that
  was not stored, and one a maintainer declined, in every round, since a decline of an older finding
  is weighed again each time and stored as no close. The reply is then read, the status recorded and
  a re-raise dropped as for a stored finding; without that the next round posted it again on a
  second thread. `dropRepliedDuplicates` reads the finding from its row in that round and from
  `closedEarlierRound` in the ones after (`FollowUpAnalyzer.closedForUnstored`: closed there while
  no stored round held it open), and `withoutConversationCleared` does the same for a clear on the
  conversation that the closing round recorded, while the file is unchanged since that round.
  `LeftOutRows` never finishes the first kind: a round that
  gave it no status could not read the rows.
- Rows that cannot be read are not "none": on a pull request reviewed before, a round that finds
  nothing else holds its approval and says so, as for a stored round that cannot be read
  (`ReviewContext.openFindingsUnread`, `priorRoundsUnreadable`).
- A finding the backstop closed for the effective previous round (`closedEarlierRound`, when the
  model said nothing of it) is settled too (`settledPreviousIds`). It was shown to the model again,
  an `unresolved` opened its row after the thread was resolved, and the next round that said nothing
  dropped it from the count: a row open for good with no write lost.
- `@thrillhousebot resolved` replied on a finding's newest thread closes the row with the thread,
  outside a round (`FindingStates.closeByReply`), also unfinished: the next round reads the same
  reply and records the close, which counts as moved, or opens the row again when it cannot confirm
  the author.
- `/resolve` resolves threads and closes no finding: it names none and gives no reason, so the rows
  stay open and the next review counts and checks each finding. Its log names the keys.

A finding with no file is counted, with an open row, only while the round that raised it is the
effective previous one and the model reports it: `FollowUpAnalyzer.findingKey` gives it no key, so
no older round's replay and no backstop holds it. When a round does not count it, that round marks
its row `superseded`. One whose round was not stored cannot be handed on, and nothing can show that
it was dealt with: `ModelStatusScreen` holds a model's `resolved` on a finding with no file, no
directive can name it and it has no thread. So each review holds its approval for it, the way it does
for an unreadable round, logs its key, and leaves its row open (`UnrecordedFindings.unplaced`). A
push ends that, once a stored review that would otherwise have approved held on an earlier head
(`StoredRounds.heldOnAnotherHead`, read from `heldForUnreadableRound`): that review counts nothing
for the finding, may approve, and marks the row `superseded`. A review of the same head never ends
it. This is the one open row that is not counted, and the one hold that outlives its round, so the
review says that it lasts until a push (`ReviewContext.heldUntilPush`,
`ReviewResult.priorRoundsNotice`).

The known limit of all of this: a round of which neither the rows nor the response was stored leaves
nothing here that says what it raised. Its threads stay open, and a later round never resolves them
for an earlier close.

## Why-nots

| Rejected alternative | Why |
|---|---|
| Default chat memory on AI services | Every call shared one memory id, so each review resent the previous reviews' prompts and answers (#584). |
| Retrying a length stop that produced content | The identical call is cut identically; salvage what completed instead (#495). |
| Stepping reasoning down one tier on an empty length stop | Tiers barely move reasoning length on the measured provider, so the cap burned twice. The repeat goes straight down (#839). |
| Repeating at `none` by default when reasoning is enabled | `glm-5.3-flash` ignores `none`: 5 of 6 repeats spent the cap again, while at `low` all 6 answered. The repeat goes out at `low` unless `AI_REASONING_REPEAT_EFFORT` says otherwise (#1173). |
| Repeating at `none` when reasoning is off in config | `glm-5.3-flash` ignores `none` and spent the 8192-token concise cap again, while at `low` it answered in under a thousand tokens. With nothing sent, the repeat sends the lane's effort instead (#1169). |
| Turning effort on for a model once a cut call shows it reasons by default | The first cut call per model and process is still billed in full, and it adds mutable state. The step-down log line tells the operator to set `AI_REASONING_ENABLED=true`, which removed every cut in the eval (#1174). |
| Sending the concise effort even with reasoning off | A provider or model that does not accept `reasoning_effort` would reject every call; only the repeat of a call that already failed sends it (#1169). |
| Summary fields on the review call | The hottest call paid input for the summary spec and output for the object, a response cut at its cap lost the summary, and the counts described unverified findings. Now a dedicated summary call on both lanes (#664). |
| Sizing each batch from its own routed prompt | Circular (prompt depends on files, files on budget). The PR-wide prompt bounds every batch (#665). |
| Reading the answer from the first bracket or the last fence | Deliberation brackets and fenced excerpts ahead of the answer lost findings, and split answers span fences (#894, #805). |
| Budgeting from a live random fence | Its token width varies, so plans were not reproducible and tests flaked (#604). |
| Dropping findings when the verifier fails | Loses the reviewer's work to an outage. Keep them, marked unverified and capped at medium (#623, #885). |
| Putting deterministic scan findings through the verifier | The verifier sees the same diff the pattern read, so it can only demote or drop a certain match, and a fail-open round would mark it unverified (#60). |
| Showing a follow-up only the effective round's findings | Once a round raised anything new, the older rounds' open findings were no longer listed, and the next `/review` posted most of them again beside their open threads (#939). |
| Folding carried findings that read alike into one summary entry | An open HIGH or CRITICAL dropped out of the counts and Key Findings while "Still present" still counted it, and the survivor could be the lower severity (#934). Carry by identity. |
| Computing the verdict from the round's new findings and the model's `unresolved` ids | Findings only the backstop held could downgrade an approval but never request changes, so a round listing an open CRITICAL ended as COMMENT (#948). |
| Letting any maintainer reply settle an older round's finding | The model reports only on the effective round, so a wrong "cannot run concurrently" reply on an older finding removed it with no re-check (#947). |
| Letting a later named finding take a gap whose first match the section does not name | On round 19 react #300's weekly-booking criterion would have collapsed onto a config-table finding it shared only the `SLOT_HOLD_TIMEOUT` key with. That unrelated finding would have been named and the criterion still lost (#1205). |
| Dropping every frame word from a gap before comparing it with another gap | A frame word on its own is often the claim's own, as "file" is in "the JSON audit file". Only runs of two or more are template wording (#1205). |
| Matching double-check items by proximity and shared wording | A finding about one config key replaced the open item about the key on the next row (#961). `DefectIdentity` requires an anchored match and vetoes different identifiers. |
| Relying on learnings or the model to keep a declined scan finding settled | The scan reads neither, so the decline lasted one round and the next round requested changes on the same head (#982). |
| Caching the native toolchain image between CI runs | The build runs in Quarkus's pinned Mandrel builder image (`quarkus.native.container-build`, as the release does); a `docker save` tarball of it restores no faster than a pull from quay.io. Maven's repository is cached (#671). |
| Waiting out a rate-limit reset inside a read (the client library's default sleeps up to an hour) | It held the review's dispatcher slot for the whole window. A read is repeated at most three times, and only over a named wait of 30 seconds or less or a fallback backoff of seconds; a longer named wait fails the read and the check run says so (#25). The 30 seconds are checked on the wait GitHub named, before its jitter, so a wait at the cap is still jittered and lasts under 31 seconds; it is never shorter than named (#1848). |
| A call-graph taint pass in `LogSafeInvariantTest` | Measured: 31 extra reports, sampled ones were name collisions with impossible fixes (#764). |

## CHANGELOG and docs

- Add entries under `## [Unreleased]` only, in the matching `### Added` / `### Changed` /
  `### Fixed` subsection, in the existing style (bold one-line lead, issue number in parentheses,
  then why). Never edit a released section. On a merge conflict keep both sides' entries.
- The `released-history` check compares `CHANGELOG.md` byte for byte from the first heading of
  a tagged version to the end of the file: a pull request cannot change, remove, reorder or add
  to the released text, and a new release section goes above it. That lock is exact. Above it
  the check applies best-effort rules against text that would change how the released part is
  shown; they are not a Markdown parser, are not complete, and a reviewer still reads that diff.
  In practice: put any `<` that stands before a letter in backticks on its line (generics,
  placeholders, `x<y`, tags), put such code before any link or URL on its line, use no fenced
  block, no `[name]: URL` definition and no heading that starts with a tagged version
  (see CONTRIBUTING.md, "Released history is read-only").
- When changing `scripts/released-history/check.mjs`: do not add an exemption that depends on
  reading inline Markdown. Each one so far was got around by something read before it (a table
  cell, an address in angle brackets, a link's destination). A new way around the rules is
  closed by refusing more lines, not by reading more of them.
- Update `README.md`, `.env.example` and `docs/` in the same PR when operator-visible behavior or
  configuration changes. A new config key also goes through `ThrillhouseConfig` and, if it has a
  valid range, `StartupConfigValidator`.
- `docs/GITHUB_ENTERPRISE.md` (also a docs-site page) is the GitHub-side setup for an organization.
  Update it when the supported GitHub hosts, the app's permissions or events, the installer's
  target, the bot-login handling, the check-run name or how required checks are read change.
- `docs/CONFIGURATION.md` and the README's most-used settings table (between the
  `config-reference:essentials` markers) are generated by `ConfigReferenceTest` from
  `ThrillhouseConfig` and `application.properties`; never edit them by hand. The first paragraph
  of a property's javadoc is its published description, written for operators, with other settings
  named by their environment variable and no `{@link}`; later paragraphs are maintainer notes. A
  variable only `application.properties` reads (a Quarkus or LangChain4j key behind an alias) is
  described by `# doc:` lines directly above the key. A missing description fails the test.
  Regenerate with `./mvnw test -Dtest=ConfigReferenceTest -Dconfig-reference.write=true`.
- This repository's own review instructions are `.github/thrillhousebot.md`. It is first in
  `InstructionsResolver`'s fallback chain, so the bot does not read this file when reviewing
  this repository.
