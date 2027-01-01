# Architecture
<!-- docs:architecture:start -->

How the bot is put together and what happens between a GitHub event and a posted review.

ThrillhouseBot is a Quarkus application that runs as a GitHub App. GitHub sends a webhook when a
pull request changes or someone comments a command. The bot reviews the change with an
OpenAI-compatible model, posts the result as a PR review, a summary comment and a check run, and
streams progress to a dashboard. Class names below are under
`src/main/java/dev/thiagogonzaga/thrillhousebot/`. The engineering rules behind this design
(invariants, where each stage lives, rejected alternatives) are in
[AGENTS.md](https://github.com/devops-thiago/ThrillhouseBot/blob/main/AGENTS.md).

## Components

```mermaid
flowchart LR
    subgraph GH[GitHub]
        EV[PR events, comments, CI results]
        API[REST and GraphQL API]
    end

    subgraph BOT[ThrillhouseBot]
        WH[webhook/<br/>WebhookEvents]
        DSP[review/<br/>ReviewDispatcher]
        RO[review/<br/>ReviewOrchestrator]
        FP[review/<br/>FindingPipeline]
        AI[review/ai/<br/>AiReviewService]
        PUB[review/<br/>ReviewPublisher]
        FIX[review/<br/>FixService, opt-in]
        DASH[dashboard/<br/>broadcaster and REST]
        NOTE[notification/<br/>ReviewNotifier]
    end

    LLM[(OpenAI-compatible<br/>model endpoint)]
    DB[(PostgreSQL<br/>H2 in dev)]
    UI[frontend/<br/>Next.js dashboard]
    HOOK[(Outgoing webhook<br/>opt-in)]

    EV -->|POST /api/webhook| WH --> DSP --> RO
    RO --> FP --> AI --> LLM
    RO --> PUB --> API
    RO <-->|context reads| API
    RO <-->|review sessions,<br/>earlier rounds| DB
    RO --> DASH -->|WebSocket| UI
    RO --> NOTE --> HOOK
    WH -->|/fix on a finding thread| FIX
    FIX --> LLM
    FIX -->|branch, commit, fix PR| API
```

The `github/` package handles app authentication and installation tokens (through the Quarkiverse
GitHub App extension's application client) and GitHub API calls for pull request files, reviews and
review comments, issue comments, check runs, labels, reactions, thread resolution over GraphQL, the
instructions file and the repository settings file. Workflow run, artifact, installation
repository and label listings, pull request details, files, comparisons, file contents and trees,
artifact and job log download addresses, and a dashboard user's repository listing go through
hub4j with the token the caller holds (`GitHubTokenReads`, `GitHubPullRequestReads`). Where hub4j
has no method, the connector under it covers the call; the renamed repository's redirect and a
user's installation listing stay on REST clients.

Every GitHub address comes from `GITHUB_URL` (default `https://github.com`).
`config/GitHubAddressInterceptor` derives the REST and GraphQL addresses from it when
`GITHUB_API_URL` and `GITHUB_GRAPHQL_URL` are unset: `api.github.com` for github.com,
`api.<sub>.ghe.com` for a GHE.com host, and `<GITHUB_URL>/api/v3` and `<GITHUB_URL>/api/graphql`
for GitHub Enterprise Server. `GitHubAddressCheck` refuses at startup an address that is not
`https` or that carries a user name or password, and links the bot posts are built from the same
setting (`GitHubUrls`).

Every GitHub call has a time limit that covers the response body as well as the headers. The
hub4j clients' connectors (`BoundedGitHubConnector`, built on `config/BoundedHttpClient`, and
`GitHubAppConnector`) end each call within `HTTP_REQUEST_TIMEOUT` (default `10s`), from sending to
the last byte of the body. The REST clients close a connection that has carried nothing for
`quarkus.rest-client.read-timeout` (`GitHubRestClientOptions`). An artifact or job log download
has two minutes for its body once the headers arrive (`BoundedCall`). Model calls and outgoing
notifications have their own limits (`AI_TIMEOUT`, `NOTIFICATIONS_WEBHOOK_TIMEOUT`). The bot does
not start with a time limit of zero or below (`OutboundTimeouts`).

A rate-limited GitHub call is repeated (`GitHubTokenRefresh.retrying`, and `GitHubWriteRetry` for
the comment and review writes), except the reads made through hub4j's `GitHubClientProvider`. A
read or an edit that is safe to run twice is also repeated on a server error, or when GitHub had
closed the pooled connection (`GitHubIdempotentRetry`). A write that creates a comment or a review
is not repeated on a server error, since it may have landed. The waits of one review share
`GITHUB_WRITE_RETRY_BUDGET` (default `5m`).

## Request flow

```mermaid
flowchart TD
    GH[GitHub event] -->|HMAC check, delivery parse<br/>Quarkiverse GitHub App| WH[WebhookEvents]
    WH -->|pull_request: pause, trigger filters,<br/>auto-review window| DSP
    WH -->|/review: write access, 👀, pause, open PR| DSP
    WH -->|other commands: write access, 👀| CMD[CommentCommandService]
    WH -->|mention or reply to a finding| REP[MaintainerReplyDispatcher]
    WH -->|/fix on a finding thread:<br/>write access, pause, 👀| FIX[FixService]
    WH -->|check_suite or status| CIR[CI-hold recheck]
    WH -->|200 OK| GH
    CIR --> DSP
    DSP -->|after synchronize or reopened| AOP[ApprovalOnPush<br/>withdraws approvals of older heads]
    DSP[ReviewDispatcher<br/>one worker per PR, coalesces] --> RO[ReviewOrchestrator.review]
    RO --> CTX[ReviewContextLoader<br/>and CI, linked issues, learnings]
    CTX --> PLAN[ReviewPromptAssembler<br/>DiffBudgetPlanner]
    PLAN --> FP[FindingPipeline<br/>review, verify, scan, summary]
    FP --> VB[VerdictBuilder<br/>reconcile earlier rounds, verdict]
    VB --> HM{Head moved?}
    HM -->|yes| SKIP[Check run skipped,<br/>findings handed to the next run]
    HM -->|no| PUB[Summary comment, review,<br/>check run, thread resolution]
    PUB --> POST[Feedback, learnings, labels,<br/>session saved, notification]
```

The Quarkiverse GitHub App extension verifies the signature and parses the delivery inside its
route; `WebhookEvents` then drops a redelivered delivery id, routes the event and returns before
any review work starts. Only cheap gates run on the request thread: the pause lookup, the trigger
filters, the write-access check for a command (bounded by `MANUAL_TRIGGER_AUTH_TIMEOUT`, default
`5s`) and then the 👀 reaction (bounded by `ACK_REACTION_TIMEOUT`, default `3s`). The check comes
first: a command from a commenter it refuses is dropped with no reaction and no reply. No
installation client is built on the ack path: the observers receive the raw event only.

| Event | What it starts |
|---|---|
| `pull_request` `opened`, `reopened`, `synchronize`, `ready_for_review` | An automatic review, unless the PR is paused, filtered out by the `WEBHOOK_*` trigger settings (drafts, labels, base branches), or reviewed less than `AUTO_REVIEW_MIN_INTERVAL` ago (default `1m`; `0` turns the window off). A new head pushed inside that window is kept (`DeferredReviews`, the latest head only) and reviewed when the window closes, unless a restart or the store's bounds lose it. `ready_for_review` clears the window once per head commit. `synchronize` and `reopened` also queue the withdrawal of the bot's approval of an earlier head. |
| `pull_request` `converted_to_draft`, `closed` | `converted_to_draft` drops a review a limit held back when drafts are skipped. `closed` (and `reopened`) update the stored findings' retention ([Stored finding state](#stored-finding-state)). |
| `issue_comment` with `/review` or `@thrillhousebot review` | A manual review. It bypasses the trigger filters and the rate-limit window, and needs write access. On a closed or merged PR it posts a notice instead of reviewing. |
| `issue_comment` with another command | For a commenter with write access, the command: `/help`, `/summary`, `/describe`, `/changelog`, `/add-docs`, `/improve`, `/generate-tests`, `/resolve`, `/pause`, `/resume`, `/learnings`, `/remember`, `/forget`. `/summary` runs a review that posts the summary comment when the PR has none, and otherwise replies that it is already there. Anyone else gets only `/help`, once per pull request per hour (`HelpReplyLimiter`). |
| `issue_comment` mentioning the bot without a command | A conversational reply in the PR conversation. No 👀 reaction. |
| `pull_request_review_comment` | A reply in the review thread when it mentions the bot, and finding-feedback capture when it answers a finding. `/fix` on a finding thread starts a fix pull request for a commenter with write access when `REVIEW_FIX_ENABLED` is on ([Fix pull requests](#fix-pull-requests)). |
| `check_suite` `completed`, `status` | A recheck of any verdict held on pending CI for that commit. |
| `installation`, `installation_repositories`, `repository` | Updates of what the bot may serve: an uninstalled or suspended installation, repositories added or removed, a renamed or transferred repository. No GitHub call before the acknowledgement. |

`ReviewDispatcher` keeps one worker per pull request on the review executor. A request that
arrives while a review of the same PR runs replaces any request already waiting, so only the
newest head is reviewed next. A manual `/review` first reads the head: if the running review
already covers that commit, the command acknowledges it without queuing another run. A moved
head or a failed head read queues a run. When a manual review is posted, the automatic request
queued behind it for the same commit is dropped, and a command that request had replaced in the
queue gets a reply: a `/review` that the review just posted covers it, a `/summary` that it was
not run and can be asked for again (`RunningReviewCoverage.notifyPosted`). A CI-hold recheck runs once no review of that PR is queued.
A `synchronize` or `reopened` event also queues the withdrawal of the bot's approval of an earlier head
(`ApprovalOnPush`): the worker runs it after a review in flight and before the review the push
queued, and it runs even when the pause, a trigger filter or the rate window stops that review.

## A review, step by step

`ReviewOrchestrator.review` runs one round:

1. Create the `ReviewSession` row and broadcast `review.started`. Register the head with
   `CiHoldRegistry` and create the "ThrillhouseBot Review" check run as `in_progress`, linked to
   the session on the dashboard.
2. Load the context (`ReviewContextLoader.load`):
   - the PR files, filtered by the deployment's and the repository's ignore globs;
   - `.github/thrillhousebot.yml` (ignore globs, path-scoped instructions, the coverage artifact
     name, the review language and the check-run failure threshold);
   - every earlier round of this PR, read back from the stored `ReviewSession` responses;
   - on a follow-up, the review comments and the PR conversation;
   - the instructions file (the first of `.github/thrillhousebot.md`,
     `.github/copilot-instructions.md`, `CLAUDE.md`, `AGENTS.md`, `AGENT.md`), existing labels,
     project stack, linked bug-fix issue text, config-key definitions and, when enabled, patch
     coverage.
3. Read the opt-in context sections: CI failures (`CiFailureContextResolver`), static analysis
   (`StaticAnalysisContextResolver`), linked issues (`TicketContextResolver`) and review learnings
   (`ReviewLearnings.recall`, returning the same bounded selection for the prompt and the
   deterministic decline-policy check).
4. Assemble the prompt inputs (`ReviewPromptAssembler.assemble`) and plan the calls
   (`DiffBudgetPlanner.plan`). The CI reading for the verdict runs in parallel: from step 2 when CI
   context is on, from here otherwise.
5. Run the model calls and the finding chain (`FindingPipeline.run`).
6. Refresh CI if the first reading would hold approval. With CI-failure context enabled, also
   refresh when checks were pending or none had appeared at review start. Add newly failed checks
   to the summary context and apply the confidence floor to findings citing them, then build the
   verdict (`VerdictBuilder.build`).
7. Check that the round may still post (`ReviewStandDown.beforeFirstWrite`, which runs the
   `PrePublishGuard`s in order and stops at the first that stands the round down). Read the PR
   head again (`HeadMovedGuard`): if it moved during the round, mark the check run `skipped`, hand
   the verified findings to the next review of the pull request (`SupersededFindingsCarryover`,
   which keeps them until a review is posted, whichever head it is of) and stop. Then, for an
   automatic run with a label gate configured, read the PR's labels again (`LabelGateGuard`): if
   a gate now rejects the PR, mark the check run `skipped` and stop. A failed read of either lets
   the round post. A round that took findings from a superseded review and ends here, or
   fails, leaves them for the next review as it found them.
8. Publish the summary comment, delete a pending review the bot left behind, and post the PR review
   with its optional delta section. A round that will not end in an approving review first
   dismisses the bot's earlier approvals (`ApprovalWithdrawals.afterRound`). Then conclude the
   check run.
9. Run the post-result steps. Each may fail without undoing the review: resolve the threads of
   addressed findings, hide the bot's outdated output (`OutdatedOutputHider`), capture finding
   feedback, capture review learnings, apply or suggest labels, record the findings' states, save
   the session and broadcast `review.completed`, send the outcome notification.

A failure before anything was published marks the check run `failure` and posts a short notice on
the PR. For a cut response or a context-window rejection the notice names the cap and the setting
to change; otherwise it suggests `/review`. The session is saved as failed and the failure
notification is sent. A head that moved while the context loaded is not a failure: the check run
is marked `skipped`, no notice is posted, and the queued run for the new head replaces it.

```mermaid
sequenceDiagram
    participant GH as GitHub
    participant TB as ThrillhouseBot
    participant DB as Database
    participant AI as Model endpoint

    GH->>TB: webhook (PR push or /review)
    TB-->>GH: 200 OK
    TB->>DB: create review session
    TB->>GH: create check run (in_progress)
    TB->>GH: PR files, comments, instructions, settings
    TB->>DB: earlier rounds of this PR
    opt CI gating or CI context on
        TB->>GH: check runs and statuses on the head
    end

    alt Diff fits one call
        TB->>AI: review call (live tokens to the dashboard)
        opt Findings and verifier on
            TB->>AI: verifier call
        end
    else Large diff
        par Each batch
            TB->>AI: batch review call
            opt Findings and verifier on
                TB->>AI: verifier call for the batch
            end
        end
    end
    Note over TB: Security scan and open-thread guard
    TB->>AI: summary call (concise model)
    Note over TB: Reconcile earlier findings and build the verdict

    TB->>GH: read the head again
    alt First round or /summary
        TB->>GH: post the summary comment
    else Follow-up round
        TB->>GH: edit the summary comment in place
    end
    opt Round does not approve
        TB->>GH: dismiss the bot's earlier approvals
    end
    TB->>GH: inline comments, then the PR review
    TB->>GH: conclude the check run
    TB->>GH: resolve threads of addressed findings
    TB->>GH: hide outdated bot output
    TB->>DB: save the finding states and the result
```

## Model calls

A review normally makes at least two model calls: one or more review calls, then one summary call.
Each review call that returned findings adds a verifier call.

| Lane | When | Calls |
|---|---|---|
| Single call | The reviewable diff fits one call | Review call, verifier call if it found anything, summary call |
| Multi call | Token budgeting split the diff into batches | One review call per batch, in parallel; one verifier call per batch with findings; one summary call |
| Summary only | Every reviewable file was over the per-call budget or had no patch text | The summary call only. The files are disclosed by name. |

Token budgeting is on whenever `REVIEW_MAX_INPUT_TOKENS` is above `0` (default `48000`).
`DiffBudgetPlanner` then packs files into at most `REVIEW_MAX_AI_CALLS` − 1 batches (default 6
calls) and reserves one call for the summary. At `REVIEW_MAX_AI_CALLS=1` the single-call lane skips
the summary call and says so in the summary. When there is more than one batch, a test file is moved
into the batch of the source file it names (`FooTest` with `Foo`, `foo.test.ts` with `foo.ts`) where
that fits without adding a batch or leaving out another file.

The review call (`PrReviewer`) returns findings and the status of each earlier finding, nothing
else. The summary call (`PrSummarizer`) writes every summary field (purpose, description gaps, file
walkthrough, labels, diagram) from the verified findings and the list of changed files. The summary,
the verifier and the conversational replies run on the `concise` model binding, with their own
output cap (`REVIEW_CONCISE_MAX_OUTPUT_TOKENS`, default 8192) and reasoning setting.

Review and summary calls stream from the provider. Only the single-call review streams tokens to
the dashboard; a batch emits `review.batch` progress events instead. Batches run on virtual
threads. A batch that failed for a reason other than a cut response, a context-window rejection,
a rejected API key or the spend ceiling is retried once, one batch at a time, after the parallel
pass.

A failed call attempt is retried with backoff, up to `thrillhousebot.review.max-ai-retries`
attempts (default 3). A provider rejecting the API key (HTTP 401 or 403) is not retried and does
not move to `AI_FALLBACK_MODEL`: the call fails at once, and the review fails with a reason that
says the key was rejected. A response cut at its length cap is not retried, because the same call would
be cut the same way: the findings completed before the cut are kept and the affected files are
disclosed. A length stop with no content (reasoning used the whole cap) is repeated once at a
lower effort: `low` when reasoning is enabled (no repeat on a lane already at `low` or `none`),
the lane's effort (`low` unless set) when it is off in config and the provider default reasoned the
cap away, or `AI_REASONING_REPEAT_EFFORT` when set. The blocking review-path calls (the
finding verifier, the summary check, response repair) repeat the same way, and so do the
on-request commands and maintainer replies, whose calls are metered per command or reply.
Each call is bounded by `AI_TIMEOUT` (default 300 s).

`AI_MAX_CONCURRENT_CALLS` caps model calls in flight across the process (default `16`; `0` means no
cap); a call past the cap waits for a slot. `REVIEW_MAX_TOKENS_PER_REVIEW` caps the tokens one
review may spend across all its calls, retries, verifier and summary included (default `1000000`;
`0` means no cap). Once it
is reached, the remaining batches are disclosed as not reviewed and the summary falls back to
counts.

## The finding chain

`FindingPipeline` runs the model's findings through a fixed chain before anything is published.

On the single-call lane (`FindingPipeline.refine`), in order (steps 1 to 7 are `FindingScreen`,
which both lanes share):

1. Remove the line numbers a finding's quotes copied from the numbered diff (`CopiedLineNumbers`).
2. Attach evidence for findings that cite code outside the diff (`ReviewEvidence`).
3. Check that quoted code exists (`FindingQuoteValidator`).
4. Drop known framework false positives (`FrameworkFalsePositiveFilter`).
5. Merge duplicates (`FindingDeduplicator`).
6. Drop what the verifier already rejected on this head (`VerifierRejectionMemory`).
7. Verify (`FindingVerificationService`), then remember its verdicts against the findings sent.
8. Fill missing code anchors.
9. Calibrate severity (`SeverityCalibrator`).
10. Drop restatements of findings a maintainer already answered, and of findings argued out on
    earlier rounds.

On the multi-call lane each batch runs steps 1 to 4, 6 and 7 in its own thread. Once every batch
has finished, the pipeline merges the statuses the batches reported and runs steps 5, 8, 9 and 10
over the combined findings, so both lanes calibrate severity before a finding is placed inline or
under "Things to double-check".

`FindingScreen` is a chain of stages. Each of steps 1 to 7 is a `FindingStage`
(`CopiedNumberStage`, `EvidenceStage`, `QuoteValidationStage`, `FrameworkFilterStage`,
`DedupeStage`, `RejectionScreenStage`, `VerificationStage`, `RememberVerdictsStage`) that owns
only its own collaborator and maps one immutable `ScreeningContext` (the call's response, its quote source and
prompt inputs, the plan, the evidence resolver, and the evidence and verifier candidates the
stages produce) to the next. The constructor builds one explicit ordered list per lane; the batch
list is the single-call list without `DedupeStage`. `FindingScreenTest` pins both orders.

Every lane then reaches `FindingPipeline.finish`. It joins the findings a superseded review
handed over, then runs, in order: the narrow Dockerfile image-digest decline check over the
selected learnings, the linked-issue evidence floor, placeholder-secret screening, the
deterministic security scan merge, the guard that drops a new finding restating one still open on
its own thread from any earlier round, and path-mention screening. The decline check keeps covered
findings at low confidence and abstains on current digest requirements or independent
failure/security evidence. The issue floor runs after it, and the scan never passes through it.
The summary call runs after that. Carried description gaps are merged into its result, prompt
vocabulary is scrubbed from the response (`PromptLabelScrubber`) and the response is stored on the
session. When a screen or the summary check cuts the first sentence of the purpose, `PurposeLead`
opens what is left with a sentence built from the changed files' areas, so the paragraph and the
ribbon's excerpt of it do not start mid-thought.

### Verification

The verifier (`FindingVerifier`, on the concise model) gets the diff and each candidate finding,
and confirms, downgrades or drops it. It is on by default (`REVIEW_VERIFIER_ENABLED`). Before the
call, a deterministic pass drops findings that retract themselves and demotes hedged blocking
claims. That pass still runs with the verifier off.

The same call judges each kept finding's suggested fix and its side claims (`FindingRevisions`).
For a suggestion the verdict says `keep`, `replace` with corrected code, or `drop`: a replacement
takes the place of `suggestion_new` and leaves `suggestion_old`, so the suggestion is still placed
on the lines it quotes, and a drop removes `suggestion_new` and keeps the finding. Sentences of
the description that the material contradicts are listed under `cut` and removed when the
description holds them exactly as whole sentences, never the last one. A missing, unknown or
malformed part changes nothing.

Verification fails open. An error, an empty or cut response, or a call skipped at the spend
ceiling keeps the candidates. Those findings are capped at medium confidence and say in their text
that they were not verified, so under the default blocking strictness they cannot request changes
on their own. The summary states how much of the round was verified (`VerificationCoverage`).

### Summary verification

With `REVIEW_SUMMARY_VERIFICATION_ENABLED` (off by default), `SummaryVerificationService` makes one
call on the concise model (`SummaryVerifier`) after the summary call. It sends the summary's
purpose sentences, walkthrough rows and diagram lines, each with an id, together with the diff the
review calls read, the findings the round posts and the PR text. The answer names the ids the
material contradicts, each with its evidence, and `SummaryStatements` removes them: a sentence is
cut, a row loses its file summary, and any named diagram line drops the diagram. An entry with no
evidence is ignored. Each entry names its source, the diff or a finding. A purpose sentence is
cut only on evidence from the diff; a missing or unknown source counts as a finding. When every
purpose sentence is cut, the paragraph is the sentence `PurposeLead` builds from the changed files.
The check runs on that round's new summary text, before earlier overview text fills missing
fields. On the head the previous round reviewed, that round's walkthrough rows go into the same
call after the new text: a removed row takes the earlier row for its file only when the call read
that row and did not name it, and an earlier row the call names is not carried. Removed sentences
and diagrams are not filled back in. Each removal is logged with its statement and evidence.
Errors, empty, cut or malformed answers, and input or spend limits keep the summary unchanged. The
check never changes findings.

### Response repair

When the parser refuses a review or summary answer, `AiReviewService` hands it to
`ResponseRepairService` before the full retry (`REVIEW_RESPONSE_REPAIR_ENABLED`, on by default).
One call (`ResponseRepairer` on the active model for a review answer, `SummaryResponseRepairer` on
the concise model for a summary answer) gets the failed answer, fenced, the parser's error and the
response contract, and the result is read by the same parser. A repaired review answer is rejected
if it loses a title, including any repeated occurrence, introduces a new title, or contains
more previous-finding statuses than the failed answer. Timeouts, provider errors, throttles and length
stops never reach the repair. A failed or rejected repair leaves the retry loop as it was. A summary
answer whose `file_summaries` is a string holding JSON is read as that JSON; any other string gets
one re-ask for that field, and only rows whose path is in the string are kept. The finding
verifier makes its call once more when the first returns no body. Each call records its usage on the
token ledger, is skipped at the spend ceiling and holds a model-call gate slot.

### Deterministic security scan

With `REVIEW_SECRET_SCAN_ENABLED` or `REVIEW_IAC_SCAN_ENABLED` (both off by default),
`SecurityScan.merge` reads the added lines of every reviewable file (`PatchLines`) with a fixed
rule list. `SecretScanner` matches credential formats, private keys, JWTs and credential-named
assignments whose value passes an entropy threshold (`REVIEW_SECRET_SCAN_ENTROPY_THRESHOLD`,
default 3.5). `IacScanner` matches admin ports open to the internet, public S3 buckets, wildcard
IAM, privileged pods, host namespaces, a final Dockerfile stage running as root and disabled
encryption. `SecurityRule` holds each rule's severity and title. A `thrillhousebot:allow-secret` or
`thrillhousebot:allow-iac` comment on the line or the line above suppresses a match, and the
summary's review-scope note counts the suppressed lines and names the first 30 by `path:line` and
marker (`SecurityScan.formatWaivers`). The note reuses the scan the merge ran
(`SecurityScan.scanOnce`). `REVIEW_SECURITY_SCAN_SKIPPED_FILES` excludes fixture paths.

`SecurityScan` also scrubs what the review writes, whatever those two settings say, and reads the
files `REVIEW_SECURITY_SCAN_SKIPPED_FILES` excludes from the rules for it. `CredentialRedactions`
collects the credentials of the patches, reading more forms than the rules do since it raises
nothing: values without quotes in configuration files, `.netrc` passwords, passwords in URLs and npm
tokens, on removed and context lines too. The merge replaces them in the findings and status notes,
and `FindingPipeline` does the same to the summary the summary call wrote.

### Files whose content is withheld

`REVIEW_WITHHELD_FILES` and a repository's `review.withheld-files` name files whose content is never
sent to a model (`WithheldFiles`, held by `ReviewDiffFormatter`), matched without regard to case.
Each place that loads a list of changed files passes it through `WithheldFiles.Globs.screen` first:
the review (`ReviewContextLoader.load`, and its base comparison), the commands and `/fix`
(`SoftLoaders.files`) and a reply to a mention (`MaintainerReplyService.fetchDiff`). A withheld file
is replaced by a copy whose patch keeps the hunks and the side of each line and no text, so nothing
that works from the list can send it. `ReviewDiffFormatter.formatFileSection` writes its path,
change type and line counts with a note in place of the patch. The readers of file content at a
commit ask before they read (`HeadFileLines`, `CitedLocationResolver`, `ConfigKeyContextResolver`,
`FixService`), by the list and by either name of a withheld file the pull request renames
(`WithheldFiles.Screened.refuses`), and a reply on a thread of such a file is sent without the diff
hunk GitHub attaches to the comment. To know such a file under the name a rename gave it, a reply
on a thread makes one extra read of GitHub, the pull request's files
(`MaintainerReplyService.threadFile`), whenever a list is in force and the thread's path is not on
it. When that read fails the reply is written without the thread's code and ends with a line that
says so, and `/fix`, which reads the thread's file by its path, makes no model call and asks to be
run again (`FixService.filesNotListed`). What earlier rounds stored or posted about such a file is
listed for a model by its place and, for a finding of a fixed rule, the rule's title
(`WithheldFiles.forPrompt`, `commentForPrompt`).

The files as GitHub gave them stay in `ReviewContext.withheld()` for the bot's own checks.
`SecurityScan` reads them for the scrub, for the secret rules when those are on (whose findings on
such a file name the rule only), and for two rules that are always on
(`SecurityRule.Category.WITHHELD_FILE`): a key file the pull request adds, and an added line that
writes out a credential which no secret rule reported (`CredentialRedactions.added`). Their
findings go through `SecurityScan.merge` like any scan finding. A withheld file GitHub gave no diff
content for, which no rule reported by name, was read by nothing (a file with no line added or
removed counts only when its name is a key file's, which may be binary): it holds the approval and is
named with the files without diff content (`SecurityScan.withheldCoverage`, from
`VerdictBuilder.build`). A pull request whose every reviewable file is withheld makes no model call
(`FindingPipeline.checkedWithoutModel`) and is held from approval
(`ReviewResult.onlyWithheldFiles`).

A repository's list is read with its other settings. When that read fails, or the file does not
parse, is over 1 MB or gives `review` in a shape that is no mapping, `RepoSettingsResolver` gives
the list it read last for the repository. A later name of the chain read after one that could not
be adds its list to the one kept and replaces nothing; that result is cached briefly when the
earlier name was there and not given, and not at all after a failed read. The list is kept in memory for up
to `MAX_KEPT_WITHHELD_LISTS` repositories, and the resolver marks the settings when it has none
(`RepoSettings.withheldFilesUnread`), which the summary's scope note states. Only a config that is
absent ends the list kept.

The merge runs after verification, so no model grades a pattern match and the verifier's
fail-open marking never applies to one. A model finding that reports the same defect nearby is
dropped in favour of the scan's, and so is a model secret finding that names the identifier a
generic secret rule matched, at any distance in the same file or in a documentation or
configuration file of the PR. Every matched value is replaced in the remaining findings, status
notes and summary before anything is stored or posted. A secret finding shows only the value's
first characters and length and carries no code anchor, so the value reaches no comment, log line,
stored session or dashboard view.

The scan also tracks its own findings across rounds:

- A detection that matches a scan finding still open from an earlier round is not raised again,
  unless this round closes that finding.
  The scan reports that finding `unresolved` while it still matches and `resolved` once it does
  not.
- A detection that matches a scan finding a maintainer declined (a round recorded it `justified`)
  is not raised again while the content is the same: same file, title and anchor, and for a secret
  the same line, compared through a short HMAC, keyed from `GITHUB_PRIVATE_KEY`, kept in a
  hidden `thrillhousebot:scan-content` marker in the finding's text. A new value on that line is
  raised again.

## Follow-up rounds

A round is a follow-up when an earlier round of the PR was stored. It reads the earlier findings
from the stored responses, never from the text of the bot's earlier reviews.

### What the model is shown

Finding ids come from one round: the newest earlier round that raised any findings. Its findings
are listed by number with their thread replies, and the model reports a status for each:
`resolved`, `unresolved` or `justified`. Findings a newer round already settled are left out.

Findings the rounds before that one left open, each on its own thread, are listed in a separate
unnumbered section that the model is told not to raise again or report on. Findings from older
rounds that a maintainer answered are listed the same way. An older round's open finding that a
`resolved` could close (its file changed, its change is unknown, or a file it names changed) is
instead numbered after the effective round's findings and gets a status
(`FollowUpAnalyzer.priorListing`). Without these sections, a round after
one that raised something new would see the older open findings as never reported and post them
again.

### Reconciling statuses

`VerdictBuilder.build` turns the model's statuses into the round's final statuses, in this order:

1. A decline needs a maintainer behind it. A `justified` on a finding whose thread has no reply
   from an author with confirmed write access (`VerifiedWriters`, the collaborator permission
   resolved once per review in `ReviewContextLoader`) goes back to `unresolved`; a decline
   directive from such an author on the PR conversation restores it in step 3. This runs whatever
   `REVIEW_DECLINE_RECHECK_ENABLED` says.
2. A finding whose targeted code left the diff becomes `superseded`, unless the head is the one the
   finding was raised on. Only the bot writes that status. The model may answer `resolved`,
   `justified` or `unresolved` for a previous finding; any other value is read as `unresolved`
   before it is weighed or stored. A `superseded` the model wrote in a round stored by an earlier
   release does not close the finding either: the code is checked again.
3. A maintainer's decline is checked against the code (`REVIEW_DECLINE_RECHECK_ENABLED`, on by
   default). When the only write-access reply on a thread rests on a premise the reviewed code
   contradicts, the finding goes back to `unresolved` for one more round. A second reply always
   stands. A finding without a thread is declined or cleared from the PR conversation with
   `@thrillhousebot declined <path>:<line> — <title>` or
   `@thrillhousebot resolved <path>:<line> — <title>`.
4. An `unresolved` id that is repeated or names no finding is dropped, so nothing is counted twice.
5. A "Things to double-check" item (a low-confidence medium or low finding, listed in the summary
   without a thread) is replaced when this round or a later one raises the same defect and either
   posts it as a thread, at any severity, or rates it at the same or higher severity. The thread has
   to be on the pull request: a copy whose thread was refused or fell past the comment cap leaves
   the item listed. The round that raises the copy goes by what it is set to post (rated for a
   thread, on a changed file, within the comment cap). A thread also replaces an item some lines
   away in the same file, under a reworded title, when their titles and descriptions agree and one
   of the two cites a range of up to nine lines that holds the other, in a sentence that states the
   defect there and names its own subject (findings in English only). No other repeat check uses
   that rule, since a finding can also cite lines only to compare them. A comparison that says what
   is wrong at the other place and names the citing finding's subject still replaces the item by
   mistake. The item is then no longer counted, and the review can approve once the thread closes.
   An item and a thread raised in one round both stay listed. The open-thread guard drops a new
   finding only when it is certainly a repeat of an open thread at no higher severity, and the test
   differs by grade. A HIGH or CRITICAL finding is a repeat only by identity: the same title (the
   same words in the same order, whatever the case and punctuation) within three lines in the same
   file; or a finding the MEDIUM rule below already takes for the open one, within nine lines, that
   also quotes the same line of code under a title that agrees. A quoted line is never enough alone
   (two findings on one line always quote the same code), and resemblance is never enough alone,
   because two blocking defects can differ by one word of their titles. A MEDIUM or LOW finding is a
   repeat on a similar title within three lines, or on shared content within nine lines, in the same
   file, and further away only when it is also the same defect by the test below. The nine lines are
   a judgement, not a measured value. The cost is accepted: a blocking defect the model raises again
   in new words gets a thread for every wording (six wordings, six threads; ten, ten) and, after a
   maintainer declined it, comes back under the new title to be answered again. Six wordings of a
   MEDIUM one end as two or three threads. A duplicate thread can be seen and answered; a dropped
   blocking finding is neither. The prompt lists the open threads as not to be raised again, which
   is what keeps the model from rewording one. A repeat is dropped only when this round counts its
   defect as open, in the finding it repeats or in the copy that replaced it, or when a maintainer
   answered it. A repeat of a finding that is closed, or that this round closes or records as
   declined, is otherwise posted and counted. Raised again under its own file, line and title, the
   answer to that finding or to the copy that replaced it is enough; any other repeat needs an
   answer to each finding it repeats, those already closed included. One finding can report two
   defects, and an answer to one of them does not settle the other, provided an earlier round raised
   that other one on its own. Such a finding, raised again under its own name, stays out once the
   copy that replaced it for one of the two was answered. A `declined` directive, on the
   conversation or on the copy's thread, holds whatever is pushed, and so does a decline an earlier
   round recorded; a `resolved` directive holds while the file of the cleared copy and the repeat's
   own file are unchanged, and one on the conversation covers no copy that appeared after it was
   written. A plain reply on a thread that has since closed counts only when a round recorded it as
   a decline. An answer covers its own finding at any severity, and another copy only while that
   copy is not posted as a thread at a higher one. An item declined on the conversation and raised
   again as a thread is posted all the same, since an item is no duplicate of a finding that gets a
   thread. Same defect means, in the same file, the same title, a similar title within three lines,
   the same line with shared title words or a common identifier, or titles that restate each other;
   in any file, both titles naming the same key or symbol plus another shared word or defect class
   (a restatement on the paired doc or code file), or one finding citing the other's `file:line` and
   code under a title that shares more with it than one key's own words. In those two cases a word
   that says where the key appears ("documented", "docs", "parsed", "read") counts only when both
   titles deny it ("is not documented", "has no docs"); findings that do not read as English are
   compared on all the words of their titles. So a gap that one title puts another way ("README does
   not mention KEY" beside "KEY is not documented") is listed twice, and two gaps in one place ("has
   no unit in the docs", "has no default in the docs") are still taken for one. Two titles that name
   different identifiers, or different defect classes (a race and an off-by-one), are never the same
   defect. The summary's "Same issue as" note on a double-check item uses the same test, and so does
   the check whether a finding carried over from a superseded run was raised again.
6. The approval backstop replays every earlier round, oldest first. It keeps open each finding that
   no round closed and the model did not report on, as long as its code is still in the diff.
   Each open finding is one entry: it is listed, counted and closed on its own, and nothing is
   merged at this step. A finding raised again under its own file, line and title keeps the grade
   that blocks: a lower re-raise does not take an open blocker out of the verdict. A reply or a
   `resolved` on a thread settles that thread's finding only. A later repeat of an answered
   or cleared finding is not posted again when it is certainly that finding by the same rule as
   the open-thread guard: a MEDIUM or LOW repeat by resemblance within nine lines is dropped, a
   HIGH or CRITICAL one is posted unless it has the same title within three lines, or resembles
   the finding within nine lines and quotes the same code. A
   finding with no thread stays open until it is cleared by name on the PR conversation or its
   code changes. Two stored findings that restate each other (a restatement rated higher than the
   thread it restates is posted on purpose) are two entries in every round. A
   decline on a finding from an older round is weighed as in step 3: the finding stays open when
   the decline is contradicted or rests on an unconfirmed premise, and otherwise counts as
   justified without holding anything open; its thread, found by marker and content, is resolved
   and the decline is offered to the learnings capture. Every other older-round finding still gets
   a status: superseded when its code left the diff, resolved when its suggested fix landed beside
   the flagged line, and resolved or justified when a maintainer
   cleared or declined it on the PR conversation. A `resolved` comment there closes only copies
   that were on the pull request when it was written, by GitHub's times for the thread, the review
   and the comment; a `declined` one covers later copies too.
   Holds and standing declines are evaluated again on later rounds. An earlier finding closed this
   round is recorded once with its finding identity in the persisted response (#1066), so the next
   round does not report that closure again. Those recorded closes contribute to the resolved count
   and names in the review outcome, including its opt-in delta section.

The still-open set is the `unresolved` findings plus the backstop's holds, one entry per finding.
That one set feeds the summary's counts and lists, the "Still present" count and the verdict.

### The summary comment

The summary is one comment per pull request, marked with `<!-- thrillhousebot:summary -->`. The
first round posts it. Every later round finds the newest bot comment whose first line is the marker
(or, for summaries posted before 0.7.0, whose first line of text is the summary heading) and
replaces its body. A comment that only quotes the marker or the heading further down is not the
summary, and the hidden lines inside a summary are read where the bot writes them, never from a
block of code the summary quotes. An unchanged body is
not rewritten. A new comment is posted when the old one was deleted or the bot may not edit it, and
when `/summary` asks for one and there is none. When the edit fails for another reason, such as a
GitHub outage, the old comment stays and the round's review says that the summary could not be
updated for its head (#1799). Under the marker, a hidden `<!-- thrillhousebot:findings v=1 head=<sha> [...] -->`
line names the reviewed commit and lists the open findings the summary renders (key, file, line, risk, confidence, thread,
suggestion, carried, and `threadRead` on an entry whose thread could not be looked for) for other tools to read; the bot never reads it back (`FindingsManifest`).
On its own opt-in, the outcome webhook sends the same entries (`OpenFindings`).

The rest of the summary is built from what the round already holds, with no extra model call. Each
part has its own setting, and all are on by default:

| Part | Class | Setting |
|---|---|---|
| Ribbon under the title: verdict as a GitHub Alert, open findings by severity, change facts, the purpose's first sentence, estimated review time | `SummaryRibbon` | `REVIEW_SUMMARY_RIBBON_ENABLED`, `REVIEW_SUMMARY_IMPACT_LINE_ENABLED`, `REVIEW_SUMMARY_REVIEW_TIME_ENABLED` |
| Review confidence, a 1 to 5 score with the reason that caps it; it changes neither verdict nor check run | `ReviewConfidence` | `REVIEW_CONFIDENCE_ENABLED` |
| Folded sections, the sections kept open, and a file count above which the Changed Files table is left out | `SummaryLayout` | `REVIEW_SUMMARY_COLLAPSE_ENABLED`, `REVIEW_SUMMARY_OPEN_SECTIONS`, `REVIEW_SUMMARY_WALKTHROUGH_MAX_FILES` |
| Folded Merge Risk section: risk level, affected path prefixes, size of the change and open findings | `MergeRiskSection` | `REVIEW_SUMMARY_MERGE_RISK_ENABLED`, `REVIEW_SUMMARY_MERGE_RISK_MIN_FILES` |
| Folded list of the findings the round closed | `ClosedThisRound` | `REVIEW_SUMMARY_CLOSED_LIST_ENABLED` |
| Next steps for coding agents | `AgentNextSteps` | `REVIEW_AGENT_NEXT_STEPS_ENABLED` |
| Note on a large pull request that came back clean | `LargePrNudge` | `REVIEW_LARGE_PR_NUDGE_ENABLED` |
| Footer with the dashboard session link and the reviewed commit | `PrSummaryGenerator` | `REVIEW_SUMMARY_DEEP_LINKS_ENABLED` |

After a review is posted, `OutdatedOutputHider` minimizes the bot's older reviews, summaries and
status notices (`REVIEW_HIDE_OUTDATED_ENABLED`). Nothing is deleted, and a request for changes
that still stands stays visible.

Because the edit replaces the whole body, each round renders the PR as it stands. The risk counts,
Key Findings and "Things to double-check" cover the round's new findings plus every earlier finding
still open, tagged as open since an earlier review. Description gaps the previous summary listed
are passed to the summary call (`DescriptionGapCarryover`). On a changed head, the call can mark
a gap addressed. On an unchanged head, that answer cannot clear a gap. When the PR description
changed since the summary that listed the gaps, only the linked-issue gaps are carried and put to
the call. The description gaps are judged again against the new text, as on a first review, and
stay only if the call reports them again. A round with no summary answer keeps them all, except a
quoted omission the edited description now contains.
The current round's matching finding replaces its gap entry, and gaps tied to an issue that is no
longer linked are removed. When the summary call returns no overview on an unchanged head, the
previous round's overview is reused (`PriorOverviewCarryover`).

The comment keeps no history of its own. Each round's review and inline comments record that
round. The delta section (`REVIEW_FOLLOW_UP_SUMMARY_ENABLED`, on by default) lists
what changed since the last round inside that review, replacing its default closed-names section.
A thread the round posted for a finding that was only a "Things to double-check" item before is
counted under still open, as that item, and named on a line of its own; the new-findings count says
how many new findings went only under "Things to double-check" (#1312). Neither changes a count.
The new findings are named under their count, as the closed ones are.
One review notification therefore carries the verdict, counts and closed identities. A definite
review refusal keeps the same body in the existing comment fallback; an ambiguous failure does
not risk posting it twice. An explicit `/summary` that posts its summary adds no delta section.

### Stored finding state

Each finding also has a row in `finding_state` (#1319), keyed by the key its thread marker carries
(`SuggestionFormatter.findingKey`, over its file, line and title), so a re-raise of the same
finding updates its row. `FindingLedger` works out what a round writes, and `FindingStates` stores
it:

- A round's own findings get an open row each, with the code they quote, the side of the diff the
  quote was on (`RIGHT`, or `LEFT` for a finding about removed code), whether the quote was there
  in that round, the file's blob SHA at the round's head, and the head itself.
- A previous finding's status (`open`, `resolved`, `justified` or `superseded`) is written only
  when it differs from the stored one, with the head of the round that changed it. A "Things to
  double-check" item that this round's own finding raised again is `replaced`: that finding usually
  comes back under another key, and its row is the open one from then on (#1312).
- A finding's thread is recorded once it has one, with the commit it was posted on. A
  "Things to double-check" item has no thread until a later round posts it inline.
- A pull request reviewed before the table existed gets rows from its next round: each previous
  finding that round gives a status, with nothing known about how it was anchored.
- Each row keeps the review session that last set it or raised its finding again (`statusround`),
  since a commit does not say which of two reviews came last.
- A finding with no file has a row while the round right after the one that raised it counts it.
  Once a round no longer does, the row is `superseded`: no older round's finding is held without a
  file. When the round that raised it was not stored, no review can check it, so each holds its
  approval and says so. A push after such a hold ends it.

A row is open exactly while the rounds count its finding (#1437). When one of a round's writes is
lost, the next round makes up for it:

- A finding whose row is still open gets the close of a round that ran after the row was last set
  (`LeftOutRows`).
- A closed finding whose thread could not be resolved is stored with no `statushead`, and its
  thread is tried again (`AddressedThreads`). A thread opened after the close is never tried.
- An open row of a finding the stored rounds do not count, because its round was not stored or
  opened it again after a close, is counted and checked again as an older round's finding
  (`UnrecordedFindings`). When the order is not known, the finding is read as open. A maintainer's
  reply on such a finding's thread is read the same way, so it is not posted again.
- When the rows cannot be read, a review that finds nothing else holds its approval and says so.

A maintainer's `@thrillhousebot resolved` reply that resolves a thread closes the row at once, and
the next review records the close. `/resolve` closes no row: it resolves threads, and the next
review still counts and checks each finding. The log of each of these names the finding keys.

The next round reads the rows before the earlier rounds' statuses are reconciled
(`StoredRoundChanges`). A finding whose file has the same blob SHA at this head as at the round that
raised it is unchanged, and stays open without a call to GitHub, unless its title or description
names another file that changed since that round (`NamedFiles`): the model is then asked about it
and its `resolved` stands; where no row knows the file, the comparison of the two heads decides
(`RoundFileChanges`). A finding about the PR description is one whose title says what the PR or its
description, title or body states or claims, or what two of them state together. It is fixed in the
description, not in its file. Once the PR text no longer holds any passage the finding quotes as the
PR's (one of them at least two words long, or one name that runs words together), the model is asked
about it, whichever round raised it and whether or not its thread has a reply, and its `resolved`
stands. While the text holds one, the finding stays open (`DescriptionClaims`, #1701). Presence is
checked on the side the quote was on, and a finding whose quote did not match even in the round that
raised it is not read as gone only because it still does not match, while its file is still in the
pull request (#1318).

The rows also decide whether a round moved anything. A follow-up round that raised no new finding
and changed no stored status neither lets the summary stand in for the round nor adds the delta
section; the summary may still be edited in place, which notifies nobody. A pull request with no
rows always counts as moved, as before. A round that posts a thread for an earlier double-check
item moves that item's row to `replaced`, so it counts as moved and its delta names the thread.

The rows' lifecycle (`FindingStateLifecycle`):

- `pull_request` `closed` (a merge included) starts the rows' retention period; `reopened` clears
  it before any pause or trigger filter ends the handling, and the findings carry on.
- A daily sweep, also run at startup, deletes the rows of pull requests closed longer than
  `FINDINGS_RETENTION` ago (30 days by default). It then asks GitHub about up to 50 pull requests
  whose rows no round wrote or sweep checked for a day, least recently first, and closes the rows of those GitHub reports closed or no
  longer serves (404, 410), so a missed `closed` delivery does not keep rows forever. Any other
  failure leaves the rows open.
- Uninstalling the App deletes the installation's rows; suspending it does not.
- A renamed or transferred repository keeps its rows under the new name.

Nothing else references the rows: finding feedback, learnings and review sessions keep their own
copy of what they need.

### Threads

After the review is posted, `ReviewPublisher.resolveAddressedThreads` resolves the review thread of
every finding the round closed: `resolved`, `justified`, or `superseded` because its code left the
diff, whichever round raised it. A finding cleared from the PR conversation gets a short reply on
its thread first. The log names a closed finding with no thread by its `path:line` and status.

## Verdict and check run

The review state is computed over this round's findings plus the still-open set, so an earlier
critical finding that is still open requests changes even when every new finding is low.

| State | When | Check run |
|---|---|---|
| `REQUEST_CHANGES` | A finding blocks under `REVIEW_BLOCKING_STRICTNESS` | `failure` |
| `COMMENT` | Findings remain but none blocks, or APPROVE was held back | `neutral` |
| `APPROVE` | Nothing open and nothing held it back | `success` |

`REVIEW_BLOCKING_STRICTNESS` decides what blocks: `balanced` (default) blocks on a critical or high
finding with high confidence, `strict` on any critical or high finding, `lenient` only on a
critical finding with high confidence. APPROVE drops to COMMENT when an earlier finding is still
`unresolved`, when files went unreviewed, or when CI holds it.

The table shows the check run under the default `REVIEW_CHECK_FAIL_ON=blocking`. With `medium` or
`any`, or `review.check-fail-on` in the repository's settings file, the check run also ends
`failure` for open findings below that bar, and its title names the threshold (`CheckFailOn`). The
review state does not change.

`REVIEW_CI_GATING` decides how CI counts. `strict` (default) holds approval while a required check
is pending, failing, missing or unreadable; `warn` approves and notes the CI state; `off` ignores
CI. When pending CI was the only thing between the round and APPROVE, the verdict is held in
`CiHoldRegistry` and the check run ends `neutral`. The `check_suite` or `status` event that reports
the head green then posts the approval (`CiHoldRevisit`) without another model call. The same
events rewrite the CI lines of the summary comment: the checks still holding it, or the approval
once it is posted.

An approval is given for one head, so the bot withdraws approvals that no longer apply
(`ApprovalWithdrawals`). A round that does not end in an approving review dismisses the bot's
standing approvals before it posts. A `synchronize`, or a `reopened` on another head, dismisses
them at once, whether or not a review of the new head follows (`ApprovalOnPush`), without a model
call. Only the bot's own approvals are touched. A withdrawal after a push that could not finish
(a failed read or dismissal) is tried again after 1, 5, 15 and 30 minutes (`WithdrawalRetries`,
`WithdrawalRetryTimer`). A permission refusal (a 403 that is not a rate limit) is final for that
head and is logged.

A follow-up round with no new findings but earlier findings still open says how many remain
unresolved instead of calling the PR clean, and lists them: one row per finding counted, by
`path:line` and title, linked to its thread or marked as having none (`OpenFindingNames`). A
round, first or later, held only because part of the diff was not reviewed says that in the check
run's sentence. With the
delta section on, a review that raises findings lists the open ones too. Findings are posted as individual inline comments, with
a committable suggestion where the range resolves. A comment GitHub refuses is retried without the
suggestion, then as a file-level comment. Low-confidence medium and low findings go to the
summary's "Things to double-check" list instead. The review body lists them too, and every other
finding without a thread, with the confidence note and with indented code fenced inside its bullet;
it names the summary only when this round's summary comment was written with those items. At most `thrillhousebot.review.max-review-comments` (default 50)
findings are posted inline. With `REVIEW_BATCHED_INLINE_REVIEW_ENABLED` (on by default), the round
opens one pending review, attaches every inline comment to it (GraphQL `addPullRequestReviewThread`)
and submits it once with the verdict. When the submit is refused, or fails without an answer and
the review is still pending, the pending review is deleted and a separate review lists every finding
it held. A maintainer-reply thread write waits, for at most two minutes, until the pending review is
submitted or deleted. With `REVIEW_AGENT_PROMPT_ENABLED`, each inline finding comment ends with a collapsed
"Agent prompt" block built from the finding already posted, with no model call. With
`REVIEW_SHOW_EVIDENCE`, `FindingBasis` prints under the description the covering path-scoped rules,
the cited failing check and where it annotated the finding's file, the verifier's outcome
(recorded per finding through `FindingEvidence.outcomes`) and the demoting review learning; names,
paths, ids and fixed phrases only, plus the `#` heading a scope's rules open with, in a code span
and cut to 80 characters.

### Visual identity and presentation

The bot's structured comments share `review/BrandChrome` for headings, pills, GitHub Alert cards
and `<sub>` footers, with no third-party badge service. Its users are the summary heading and
footer (`PrSummaryGenerator`), the ribbon's verdict card (`SummaryRibbon`), the delta section
(`FollowUpDeltaSummary`), inline findings and their footers (`SuggestionFormatter`), the
on-request command replies (`AbstractPrSuggestionGenerator`) and the `/help` and `/learnings`
replies. `REVIEW_BRANDING_ICON_ENABLED` turns off the mascot icon and
`REVIEW_BRANDING_SITE_LINKS_ENABLED` the links to the project site, for air-gapped or
white-label deployments. A clean review shows a `What was checked` block
(`PrSummaryGenerator.CheckedScope`) built without a model call.

Machine readers (`ReviewContextLoader`, `FollowUpAnalyzer`, `CiSummarySections`,
`AgentNextSteps`, `FindingsManifest`) find the bot's text by its `<!-- thrillhousebot:... -->`
markers (the summary by the marker on its first line, whatever heading it carries). The few fixed
shapes they still read, such as a heading's position, are read in both their plain and branded
forms. Short one-line notices (`/pause`, `/resume`, closed pull request, disabled or no output)
carry no chrome, so `OutdatedOutputHider` can recognize them. The full contract is in
[AGENTS.md](https://github.com/devops-thiago/ThrillhouseBot/blob/main/AGENTS.md#github-output-visual-identity).

## Context sections

These sections ride the review call's trailing guidance, fenced as untrusted data, so every batch
carries them and `DiffBudgetPlanner` counts them as shared overhead. The summary and verifier
calls do not get them unless stated. All are off by default.

| Section | Setting | Source |
|---|---|---|
| Patch coverage | `REVIEW_PATCH_COVERAGE_ENABLED` | `PatchCoverageResolver` reads the CI coverage report and lists the changed lines no test covers. |
| CI failures | `REVIEW_CI_CONTEXT_ENABLED` | `CiStatusEvaluator`'s early reading of the head. `CiFailureContextResolver` renders the failing checks, one annotations page each (runner notices dropped), and the failing tests named in up to two failing Actions job logs, plus a job-log tail with `REVIEW_CI_CONTEXT_INCLUDE_LOGS`. The review call and the summary call both get it, each with its own request. Pending checks contribute a count only; when one was pending, the check runs are read again after the model call and a check failed since is added to the section the summary's CI sentence is computed from, and the CI-cited confidence floor is applied again over it (#1092). |
| Static analysis | `REVIEW_STATIC_ANALYSIS_ENABLED` | The same early reading: `CiStatusEvaluator` also keeps the completed check runs that report annotations (`CiFailures.annotated`). `StaticAnalysisContextResolver` reads one annotations page for up to five of them, other apps before GitHub Actions jobs, and keeps those on a reviewable changed file less an Actions job's runner notices, so Code Scanning alerts and linter annotations reach the review call. With `REVIEW_CI_CONTEXT_ENABLED` on, a failing run whose annotations the CI-failure section reads (a detailed one) is left to it, matched by check-run id. No evidence is attached for the verifier (#34). |
| Linked issues | `REVIEW_TICKET_CONTEXT_ENABLED` | `TicketContextResolver` over `GitHubIssuesProvider`: PR-body closing keywords, then GitHub's closing references, then optionally the branch name. Same-repository issues only, read and never written. The summary call gets it too and lists unaddressed acceptance criteria as description gaps, never as findings. |
| Review learnings | `REVIEW_LEARNINGS_ENABLED` | `ReviewLearnings` ranks the repository's active learnings by how close their file is to the changed files, and caps them in count and characters. The same typed selection feeds the prompt and the narrow Dockerfile image-digest decline check; excluded rows do not affect findings. |

Learnings are captured after a review is posted. `FollowUpAnalyzer.survivingDeclines` keeps only
the `justified` findings whose decline the re-check ran against and whose every reason rests on no
premise the code could refute. The author's write access is confirmed before
`ReviewLearningService` writes a `review_learning` row, scoped to the installation and repository,
and `LearningText` refuses credential-shaped text. `/learnings`, `/remember` and `/forget` list,
add and retract rows. Retracting only clears `active`, so the dashboard's audit view keeps the
history.

### Review dimension routing

The review call's system prompt (`PrReviewPrompts`) is a core plus ten dimension blocks.
Correctness, security and regressions are always on. With `REVIEW_DIMENSION_ROUTING_ENABLED` off,
the default, every call carries all ten. With it on, `ReviewDimensionRouter` picks each call's
blocks from its files' kinds (documentation, configuration or infrastructure, script, source,
test) and two probes over the patch (API or list code, mocks or stubs). An unrecognized file type
brings every block in. The core comes first, so it is the prefix a provider's prompt cache can
match across calls. The verifier routes its own carve-outs by the files its candidates are in.

### Repository configuration

`.github/thrillhousebot.yml` holds a repository's own ignore globs, path-scoped review
instructions, the name of its coverage artifact and its review language (`RepoSettingsParser`).
It is read from the default branch and cached for five minutes. Its ignore globs add to the
deployment's list: a repository can narrow its review scope but cannot bring back a file the
deployment excludes. A missing or invalid file is logged and skipped. A glob that matched no
file in the repository is disclosed in the summary when the repository tree can be read in full.
`review.language` (`ReviewLanguage`: English by default, or `pt-BR`)
adds an instruction to the review and summary prompts to write their prose in that language. JSON
keys, enum values, code, suggestions and the fixed lead-ins the bot's parsers read stay in
English. An unsupported value falls back to English with one warning.

## Coverage disclosures

A file the review never read does not pass silently. A file with no patch text, a file that fit no
batch, a file skipped at the spend ceiling and a file whose batch failed are named in the summary
and withhold APPROVE. A cut response keeps the findings completed before the cut. A summary call
that fails, is cut, or is skipped at a cap leaves a counts-only summary that says so.

## Concurrency and in-memory state

Reviews, CI rechecks, comment commands, `/fix` runs, replies and notification deliveries share one
virtual-thread executor with no size limit. Load is bounded by per-PR serialization in
`ReviewDispatcher`, the per-repository slots for automatic reviews (`AutoReviewSlots`: a review past
the running limit waits on its worker, one past the queue limit is set aside), the model call cap and
GitHub write pacing. A review the rate window or a full queue holds back is kept in `DeferredReviews`,
one per pull request, at most 10,000 and at most 1,000 of one repository, and one timer (`DeferredReviewRelease`, every 5 seconds)
dispatches it again once it is due. The store is in memory, so a restart empties it; a review it
refuses (at either limit, or for a head still coming back an hour after its first hand-out) is
skipped and counted.

| Limit | Setting | Default |
|---|---|---|
| Time between automatic reviews of one PR (`AutoReviewRateLimiter`) | `AUTO_REVIEW_MIN_INTERVAL` | `1m` |
| Automatic reviews of one repository running, and waiting (`AutoReviewSlots`) | `AUTO_REVIEW_MAX_CONCURRENT_PER_REPO`, `AUTO_REVIEW_MAX_QUEUED_PER_REPO` | `4`, `50` |
| Model calls in flight, process-wide (`ModelCallGate`) | `AI_MAX_CONCURRENT_CALLS` | `16` |
| Planned calls per review | `REVIEW_MAX_AI_CALLS` | `6` |
| Tokens per review (`ReviewTokenLedger`) | `REVIEW_MAX_TOKENS_PER_REVIEW` | `1000000` |
| Spacing between content-creating GitHub writes, and the longest wait (`GitHubWritePacer`) | `GITHUB_WRITE_MIN_INTERVAL`, `GITHUB_WRITE_MAX_WAIT` | `1s`, `90s` |

The following state lives in memory, per process, and is lost on restart:

| State | Effect of losing it |
|---|---|
| Per-PR queue and coalescing (`ReviewDispatcher`) | A queued review does not run; the next push or `/review` starts one. |
| Reviews a limit held back (`DeferredReviews`) and the per-repository queue (`AutoReviewSlots`) | Those heads are not reviewed until the next push or `/review`. |
| Approval withdrawals waiting to be tried again (`WithdrawalRetries`) | An approval that could not be dismissed stays until a later push or round withdraws it, or a person dismisses it. |
| Verdicts held on CI (`CiHoldRegistry`, up to 256 PRs) | The approval is not posted when CI turns green; `/review` posts it. |
| Findings handed over by a superseded run (`SupersededFindingsCarryover`) | The next round finds them again from the diff. |
| Verifier rejections per head (`VerifierRejectionMemory`) | A rejected finding can go through the verifier again. |
| The auto-review window | An early push can be reviewed. (Webhook delivery ids are also kept in `webhook_delivery`, so a redelivery is still dropped after a restart.) |
| Caches: installation tokens, instructions file, repository settings, project stack, dashboard access | Read again from GitHub. |

Dashboard login sessions are not in this table anymore: they are stored in PostgreSQL
(`dashboard_session` and `dashboard_socket_ticket`, #23), so a restart keeps logins and a request or
socket can land on any replica sharing the database. Every REST lookup reads the database, so a
logout on any replica ends access at once. The live WebSocket connections are the memory side: each
replica re-checks the sessions of the connections opened on it against the database every 5 s, in
batched queries (500 sessions each) off the event path, so a logout on another replica stops live events there within
about 5 s. If the database cannot be read for 30 s, live events stop until it answers, and the
events sent in between are not replayed, so reload the page.

The summary comment is found by its marker each round, not by an id held in memory, so a restart
does not lose it. On shutdown `ReviewExecutorDrain` waits `REVIEW_SHUTDOWN_DRAIN_TIMEOUT` (default
`30s`) for the reviews still running, then interrupts them and leaves them 10 seconds to record
their failure. On startup `InterruptedSessionReconciler` marks every session still
`in_progress` as failed, and [the interrupted reviews run again](#interrupted-reviews). Most of
this state is per process, so the bot is designed to run as a
single replica; webhook delivery dedup and dashboard login sessions work across instances.

### Interrupted reviews

A review the shutdown drain or a crash cut off leaves a session with the category
`interrupted_shutdown`. `InterruptedReviewRerun` takes the ones of the last 24 hours, 20 at most,
from a timer that starts with the application, so neither the start nor readiness waits for it.
Each is judged by `InterruptedReviewCheck` against the pull request as it is now, and one that is
to run again goes through `ReviewDispatcher.dispatchRerun` like any other review.

- **Once.** The re-run writes its session row before it does anything else. Its public id is
  derived from the interrupted session's, and the column is unique, so a second row cannot be
  written (`InterruptedSessions.claim`). The row says `restart` in `startedby`, and such a session
  is never run again.
- **Nothing twice.** A review stores its result before its first post. `InterruptedRounds.settle`
  then asks GitHub which part of an interrupted review's result is there: the bot's review of that
  head, the comment that carries one GitHub refused, or its inline comments carrying the findings'
  keys, each posted while that review ran. That part becomes an earlier round
  (`interrupted_after_posting`) of whatever reviews the pull request next, re-run or not.
- **The check run** a killed review left in progress is found by name, app and start time, and
  concluded (`LeftOverCheckRuns`): as its posted verdict says only when it links to that review's
  session, since two pull requests can have one head, and as cancelled otherwise.

## Persistence

| Entity | Table | Holds |
|---|---|---|
| `ReviewSession` | `ReviewSession` | One row per review round: PR, head commit, model, tokens, cost, elapsed time, failed model calls, finding counts, status, failure category, degradation reasons, what started it, and the final response (`aiResponseJson`) that later rounds read their earlier findings from. |
| `PausedPr` | `PausedPr` | PRs paused with `/pause`. |
| `FindingFeedback` | `finding_feedback` | 👍/👎 reactions and reply signals on findings. See [Finding feedback](https://devops-thiago.github.io/ThrillhouseBot/feedback/). |
| `ReviewLearning` | `review_learning` | Review learnings, scoped to installation and repository. A retracted row stays, with `active` cleared. |
| `FindingState` | `finding_state` | Each finding of a pull request and its status across rounds. See [Stored finding state](#stored-finding-state). |
| `SeenDelivery` | `webhook_delivery` | Webhook delivery ids seen within `WEBHOOK_DEDUP_TTL`, so a redelivery after a restart or on another instance is dropped. Only the id and two times; expired rows are purged hourly. |
| `DashboardSessionRow` | `dashboard_session` | One dashboard OAuth login (#23): keyed by the SHA-256 of the session id, with the login's GitHub token AES-256-GCM encrypted under `DASHBOARD_SESSION_KEY`, profile fields and expiry. A restart keeps logins and every replica on the database reads the same rows; expired rows are purged every 15 minutes. |
| `DashboardSocketTicketRow` | `dashboard_socket_ticket` | One single-use WebSocket ticket (#23, #1223): keyed by the SHA-256 of the ticket, holding the session id encrypted under `DASHBOARD_SESSION_KEY`. Redeemed at most once, across replicas. |

Production uses PostgreSQL (`DATABASE_URL`); dev mode and the tests use in-memory H2 in PostgreSQL
mode. Flyway runs the scripts in `src/main/resources/db/migration` at boot, and Hibernate only
validates the entities against the result. A database created before migrations were adopted is
baselined at V1, the v0.8.0 schema.

New rows carry the GitHub App installation id and GitHub's numeric repository id from the signed
webhook payload (#1220), and reads match both (`RepoScope`). A renamed repository keeps its rows;
a same-named repository under another installation, or one deleted and re-created, never matches
them. Rows stored
before v0.9.0 lack those ids. At startup, `ScopeBackfill` matches each `owner/repo` to the App's
installations and their repositories, following GitHub's redirect for a renamed one. It considers
only rows stored after the matched repository was created, since older ones belong to a deleted
repository of the same name. A rename or a transfer keeps the creation date, so that alone does
not tell the repository from a deleted one whose name it took: a review session is filled only
when the commit it reviewed is found in the matched repository (`ScopeBackfillCommits`, at most
100 lookups per start, stopping early on a throttle or repeated failures and starting none after a
minute), and feedback and learnings only when every session of their pull request stored before
them was filled for that repository. A row it cannot match keeps a null scope and is never read,
except a pause, which is still honored and lifted by its exact name so that a pause a maintainer
asked for is not silently dropped. The two startup maintenance passes,
`InterruptedSessionReconciler` and `SessionCostBackfill`, read every session by design.

## Dashboard and notifications

The dashboard backend (`dashboard/`) serves the Next.js static export under `/dashboard/`, a
GitHub OAuth login whose tokens stay on the server, REST endpoints under `/api/dashboard`
(installations, sessions, costs, tokens, feedback, learnings, summary) and a WebSocket at
`/ws/dashboard`. Quarkus also serves the App install page (`/install.html`), which reads the GitHub
host to create the App on from `GET /api/install/github` (`InstallResource`). The
WebSocket carries `review.started`, `review.phase`, `review.stream`, `review.reasoning`,
`review.batch`, `review.progress`, `review.retry`, `review.completed`, `review.failed`,
`review.superseded` and `review.skipped` events,
and replays an active session's events to a client that connects late; of the two text streams,
`review.stream` and `review.reasoning`, only the latest event is kept, since each carries the
text's tail. `review.phase` names the step a review is on: `context` and `review` from
`ReviewOrchestrator`, `verify` once the single review call answers and `summarize` when the
summary call starts, both from `AiReviewService`, then `publish`. A batched review checks each
batch's findings as the batch finishes, so it reports `review.batch` progress and no `verify`
step. `review.progress` is the review's spend so far: `OtelObservabilityListener` sends it from
the session row once a call's usage is added there, so it counts every call the review made, the
verifier's included. `review.reasoning` comes from the review call's thinking callback, only with
`DASHBOARD_REASONING_STREAM_ENABLED` on, which also sets `returnThinking` on the streaming model
so the provider's `reasoning_content` reaches that callback. Each is an ordinary `SessionEvent`,
so a relay between replicas (#24) carries it unchanged. A browser cannot send a header the server can read per
WebSocket connection, and the endpoint configuration is shared by every handshake, so the socket
authenticates with a single-use ticket in its query string: the page fetches it from
`POST /api/auth/socket-ticket` with its session cookie just before connecting, the ticket expires
after 30 seconds, and `onOpen` redeems it once. Check runs and comments link to
`/session/<public id>`, a random id rather than the database id, so links cannot be enumerated
(`SessionLinkResource`). It redirects a login that may read the session to the session page, and
anyone else to the sessions list.

Every endpoint and the WebSocket are scoped per repository (#1221). `DashboardAccessChecker`
asks GitHub with the login's own GitHub App user token: `GET /user/installations` for the App's
installations the user can access, and `GET /user/installations/{id}/repositories` for the
repositories they can read in each. The answer, a `RepositoryScope` of installation ids to
repository ids and names, is cached per token for five minutes. While GitHub cannot be asked,
the login keeps the last answer GitHub gave for up to 30 minutes, or is denied when there is
none, and GitHub is asked again at most once a minute; a token GitHub rejects ends the
dashboard session. With
`account-owner` set, only that account's installation is kept. Session lists, paging totals,
costs, tokens, the summary, feedback and learnings are filtered in the query by one
`(installationId, repositoryId in …)` term per installation, so a row with no ids is never
served and an empty scope matches nothing; `?installation=` narrows to one installation,
`?repository=` naming a repository outside the scope answers 403, and a session id from one
answers 404, the same as a missing id. Skip counters are kept per installation and summed only
over installations whose installation-wide views the login may see: its own personal account, or
an organization it is a member of (`GET /orgs/{org}/memberships/{user}` with the installation token,
which needs Organization → Members: read and is granted only on an active membership; a 403 logs
the missing permission once). A WebSocket connection
reads its scope from memory on every event; a 25-second timer of its own, which runs whatever
`WEBSOCKET_KEEPALIVE_MS` is, re-resolves it on a virtual
thread, never the event loop or a review thread, and closes the connection once nothing is
readable or the session has ended.

Acting is separate from viewing: `github/RepositoryPermissions` grants it to admin and write, read
from the collaborator-permission `permission` field (GitHub reports maintain, and a custom role
built on write, as `write`), and `/review`, decline learnings and
finding feedback all use it. The dashboard has no endpoint that changes state.

With `NOTIFICATIONS_WEBHOOK_URL` set, `ReviewNotifier` posts each final outcome (completed,
completed with a degradation, or failed) once, as JSON, Slack or Discord, off the review thread. Requests can be signed with
HMAC-SHA256 and are retried on timeouts, 429 and 5xx. A superseded run and the approval posted
when held CI turns green send nothing.

Traces, token counts and cost come from OpenTelemetry. Every exported span, metric and log record
carries `service.instance.id` (`HOSTNAME`, else a random id per start; `OTEL_RESOURCE_ATTRIBUTES`
can set it, as comma-separated `key=value` pairs), so instances exporting to one backend keep
separate series. Security reports follow
[SECURITY.md](https://github.com/devops-thiago/ThrillhouseBot/blob/main/SECURITY.md).

## Conversational replies

```mermaid
sequenceDiagram
    actor Dev
    participant GH as GitHub
    participant TB as ThrillhouseBot
    participant AI as Model endpoint

    Dev->>GH: mentions @thrillhousebot or replies to a finding
    GH->>TB: webhook (issue_comment or pull_request_review_comment)
    TB-->>GH: 200 OK
    Note over TB: Async, after a write-access check
    alt resolved or declined directive
        TB->>GH: fixed acknowledgement (the next review reads the directive)
    else only a list of resolved or declined items under the mention
        TB->>GH: fixed reply with the directives to paste
    else question
        TB->>AI: reply call (concise model)
        TB->>GH: reply in the thread or a PR comment
    end
```

In the PR conversation the acknowledgement answers each directive from the stored findings: matched,
another title at that line, a range of lines, no longer open (with its status), only the file known,
or nothing on record. For what did not match it shows directives to paste, in code blocks. It changes no finding.

`REVIEW_CONVERSATIONAL_REPLIES_ENABLED` (default on) controls these replies. A thread reply sends
the model the finding, its diff hunk and the thread. A mention in the PR conversation sends the
diff, filtered by the ignore globs, and, when its author has write access, the open findings it
names by `path:line`.

## Fix pull requests

`/fix` (`REVIEW_FIX_ENABLED`, off by default) asks the bot to write the change for one finding.
It is posted as a reply on the finding's thread by a commenter with write access, on a pull
request that is not paused. `FixService` runs on the review executor. `FixGenerator`, on the
active model, returns verbatim search-and-replace edits over the pull request's current files, at
most `REVIEW_FIX_MAX_EDITED_FILES` (default 10). The bot applies them, commits the result to a
`thrillhousebot/fix-*` branch through the Git Data API (`GitHubGitDataClient`, which needs the
contents write permission) and opens a pull request against the reviewed pull request's branch. A
person reviews and merges it. A pull request from a fork is declined, since the bot can only push
to the repository it is installed on, and so is a closed or merged one. With the setting off, `/fix` gets a reply saying so.

## Packages

| Package | Responsibility | Notable classes |
|---|---|---|
| `webhook/` | The webhook entry: the Quarkiverse GitHub App extension verifies the signature and parses deliveries, then applies trigger filters, pause state and the auto-review window, drops redeliveries, checks a commenter's write access before acking a command with 👀, routes commands and replies, starts CI-hold rechecks | `WebhookEvents`, `WebhookDeduplicator`, `SeenDeliveries`, `DeliveryPurge`, `TriggerDetector`, `ReviewTriggerFilter`, `ManualReviewAuthorizer`, `AckReactionService`, `HelpReplyLimiter`, `CommentCommandService`, `LearningCommands`, `PrPauseService` |
| `review/` | Everything from "a review was requested" to "the result is on GitHub": dispatch, context, prompt assembly, budgeting, the finding chain, the security scan, follow-up reconciliation, verdict, publishing, CI gating, learnings, replies, the on-request commands and the opt-in `/fix` pull request | `ReviewDispatcher`, `ReviewOrchestrator`, `ReviewContextLoader`, `ReviewPromptAssembler`, `DiffBudgetPlanner`, `FindingPipeline`, `FindingScreen`, `SecurityScan`, `FollowUpAnalyzer`, `VerdictBuilder`, `ReviewPublisher`, `FindingsManifest`, `PrSummaryGenerator`, `SummaryRibbon`, `BrandChrome`, `CiStatusEvaluator`, `CiHoldRevisit`, `DeferredReviews`, `ApprovalOnPush`, `OutdatedOutputHider`, `TicketContextResolver`, `ReviewLearnings`, `MaintainerReplyService`, `FixService` |
| `review/ai/` | The LangChain4j layer: AI service interfaces and prompts, streaming and retries, response parsing and salvage, the verifier, the token ledger and the call gate | `AiReviewService`, `PrReviewer`, `PrSummarizer`, `FindingVerifier`, `FindingVerificationService`, `ReviewResponseParser`, `ReplyAssistant`, `ModelCallGate`, `ReviewTokenLedger`, `FixGenerator` |
| `github/` | GitHub REST and GraphQL clients, hub4j reads and their bounded transport, Git Data writes (blobs, trees, commits and refs, used only by `/fix`), app auth, write pacing and retry, web links, the instructions file and repository settings | `GitHubAuthClient`, `GitHubReviewClient`, `GitHubCheckRunClient`, `GitHubTokenReads`, `GitHubAppConnector`, `GitHubWritePacer`, `GitHubWriteRetry`, `GitHubIdempotentRetry`, `GitHubUrls`, `InstructionsResolver`, `RepoSettingsResolver`, `ReviewLanguage`, `ReviewThreadService`, `GitHubGitDataClient` |
| `observability/` | Metrics export and the OpenTelemetry resource | `PrometheusMetricsResource`, `ReviewOutcomeMetrics`, `ServiceInstanceResource` |
| `dashboard/` | OAuth sessions (stored in PostgreSQL, #23), per-repository access, the WebSocket broadcaster, review session persistence, dashboard REST, session links and the install page's host | `AuthResource`, `DashboardResource`, `DashboardAccessChecker`, `DashboardSessionStore`, `DashboardSessionValidator`, `DashboardSessionPurge`, `SessionEventBroadcaster`, `SessionLinkResource`, `InstallResource`, `ReviewSession`, `ReviewSessionPersistence`, `InterruptedSessionReconciler` |
| `notification/` | The opt-in outgoing review-outcome webhook | `ReviewNotifier`, `NotificationSettings`, `NotificationPayloads`, `WebhookDelivery` |
| `config/` | Typed configuration, startup validation, GitHub address derivation, outbound time limits, the review executor, the HTTP client, model settings, bot identity | `ThrillhouseConfig`, `StartupConfigValidator`, `GitHubAddressInterceptor`, `BoundedHttpClient`, `BoundedCall`, `ReviewExecutorProducer`, `ActiveModelSettings`, `BotIdentity` |
| `frontend/` | The Next.js dashboard, built to a static export and served by Quarkus | — |

## Adding an AI provider

There is no provider-specific code. The model is reached through LangChain4j's OpenAI-compatible
client, so a new provider is configuration: point `AI_BASE_URL` and `AI_MODEL` at it. Add a
`thrillhousebot.ai.pricing.<model>.*` pair for cost tracking (without it the bot warns once and
marks sessions "no pricing" instead of `$0`). Optionally set `thrillhousebot.ai.models.<model>.*`
for the model's input cap and generation parameters, and `AI_REASONING_ENABLED` /
`AI_REASONING_EFFORT` when the model supports reasoning. See the
[provider table](https://devops-thiago.github.io/ThrillhouseBot/providers/) and the
[configuration reference](https://devops-thiago.github.io/ThrillhouseBot/configuration/).
<!-- docs:architecture:end -->
