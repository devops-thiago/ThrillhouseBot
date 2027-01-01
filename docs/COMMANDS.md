# Commands

<!-- docs:commands:start -->
Comment one of these on a pull request. Each also has a mention form, such as
`@thrillhousebot review`. The bot reacts with 👀 to acknowledge a command from
someone allowed to use it and does the work in the background. A command from
anyone else gets no reaction and no reply. A plain `@thrillhousebot` mention with no
command word gets a written answer instead.

| Command | What it does | Access |
|---|---|---|
| `/help` | List the commands | anyone |
| `/review` | Run (or re-run) a full review. On a closed or merged PR it replies with a notice and runs nothing; reopen the PR to review it. | write |
| `/summary` | Post the PR summary when the PR has none, for example after it was deleted. If one is already there, the bot replies that it did nothing. | write |
| `/describe` | Suggest a PR title and description, as a comment to copy in. The PR is never edited. | write |
| `/changelog` | Draft a CHANGELOG entry (Added, Changed, Fixed, Security…), as a comment to copy in | write |
| `/add-docs` | Suggest doc comments for the symbols the PR changed, as committable suggestions | write |
| `/improve` | Suggest improvements across the whole PR, as committable suggestions | write |
| `/generate-tests` | Propose unit tests for the changed code, one code block per test file | write |
| `/fix` | Replied on a finding thread: draft the fix, commit it to a `thrillhousebot/fix-*` branch and open a PR targeting the reviewed PR's branch. Opt-in (`REVIEW_FIX_ENABLED=true`), off by default. | write |
| `/resolve` | Resolve the bot's open finding threads | write |
| `/pause` | Silence the bot on the PR | write |
| `/resume` | Re-enable the bot on a paused PR | write |
| `/learnings` | List what the bot remembers about this repository, with ids and source links | write |
| `/remember <text>` | Remember a convention for later reviews of this repository | write |
| `/forget <id>` | Retract one remembered learning | write |
| `@thrillhousebot resolved <path>:<line> — <title>` | Close an earlier finding that has no review thread (see [Clearing a finding with no thread](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#clearing-a-finding-with-no-thread)), or, replied on a finding's own thread, close that finding and resolve the thread | write |
| `@thrillhousebot declined <path>:<line> — <title>` | Decline an earlier finding that has no review thread, or one the review keeps open after a reply on its thread, with the reason on the following lines (see [Declining a finding with no thread](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#declining-a-finding-with-no-thread)) | write |

**Access.** Every slash command except `/help` needs write access to the
repository, or a login listed in
`THRILLHOUSEBOT_REVIEW_MANUAL_TRIGGER_ALLOWED_LOGINS`, because the commands spend
the operator's AI budget. `/fix` and the `resolved` and `declined` directives
always need write access, confirmed with GitHub's collaborator-permission answer
for the comment's author (write, maintain or admin); the allowlist does not
extend to them. The comment's `author_association` is only a first check: an organization
`MEMBER` or an invited `COLLABORATOR` who has read or triage access cannot close
or decline a finding. `/help` is open to anyone, but for a commenter without
write access the bot answers it once per pull request per hour and ignores the
repeats.

**Directives.** `@thrillhousebot resolved` and `@thrillhousebot declined` are
not slash commands and have no `/` form. Posted on the PR conversation, they are
applied by the next review, not straight away. The bot replies at once to say
what that review will evaluate, and when the comment names no `path:line` it
says that nothing will be cleared. Replied on a finding's own thread, `resolved`
resolves the thread at once and needs no `path:line`, and `declined` is weighed
by the next review as the maintainer's answer (see [Clearing a finding with no
thread](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#clearing-a-finding-with-no-thread) and
[Declining a finding with no thread](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#declining-a-finding-with-no-thread)). A
trailing question mark (`@thrillhousebot resolved?`) makes it a question, which
changes nothing. `resolved` is not `/resolve`: `/resolve`
resolves review threads and closes no finding, so the next review still counts
and checks each one.

**Learnings.** `/learnings`, `/remember` and `/forget` work only when the
deployment sets `REVIEW_LEARNINGS_ENABLED=true`; otherwise the bot replies that
learnings are off. `/learnings` lists up to 30 entries.

**Pause.** While a PR is paused, pushes are not reviewed and mentions get no
answer. A push still dismisses an approval the bot gave an earlier commit.
`/review`, `/summary`, `/describe`, `/changelog`, `/add-docs`, `/improve` and
`/generate-tests` reply with a short paused notice and do nothing else, and so
does `/fix` posted as a PR comment; a `/fix` replied on a finding thread gets no
answer. `/help`, `/resolve`, `/resume` and the learnings commands keep working.
`/pause` also drops a review that was kept for later (see
[Limits on automatic reviews](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#limits-on-automatic-reviews)) and had not
started; `/resume` does not bring it back, as it brings back no push that
arrived during the pause. Comment `/review` after `/resume` to review the
current commit.

**Batching.** `/describe`, `/changelog`, `/add-docs`, `/improve` and
`/generate-tests` read the whole change set, not the first
`REVIEW_MAX_DIFF_LINES` of it. The changed files are packed into batches that
each fit `REVIEW_MAX_INPUT_TOKENS`, with one model call per batch, and a run
never makes more than `REVIEW_MAX_AI_CALLS` calls. `/describe` and `/changelog`
merge the per-batch results with one extra call, which they spend only when the
PR needed more than one batch. `/add-docs`, `/improve` and `/generate-tests`
merge their results locally. Any file the budget could not cover is named in a
partial-coverage note. Nothing is ever committed.

**`/add-docs`** proposes doc comments for the public symbols the PR changed, in
each file's language and following the repository instructions. Each one is a
`suggestion` block on the symbol's declaration (spanning the whole signature
when it wraps), so applying it only inserts docs. When a multi-line declaration
cannot be pinned to one diff hunk, the bot posts the drafted docs as a note
instead. Turn it off with `REVIEW_ADD_DOCS_ENABLED=false`.

**`/improve`** proposes better code even when nothing is broken: better
naming, dead or duplicated code, simpler control flow, missing error handling,
avoidable work in loops, and gaps in the tests for the change. `/review` looks
for defects; `/improve` does not. Each improvement whose quoted code matches
the diff is posted inline as a `suggestion` block; the rest are listed as
copy-paste blocks in the run's summary comment. Turn it off with
`REVIEW_IMPROVE_ENABLED=false`.

**`/generate-tests`** proposes unit tests in the framework the project already
uses. A new test file has no diff line to anchor a suggestion to, so each test
file is posted as a code block headed by its path. Proposals from different
batches are merged by path. Turn it off with
`REVIEW_GENERATE_TESTS_ENABLED=false`.

**`/fix`** is experimental, opt-in and off by default. Reply `/fix` on a review finding's
thread and the bot drafts the change that resolves that finding, across several
files when needed. It commits the change to a bot-owned `thrillhousebot/fix-*`
branch and opens a pull request that targets the reviewed PR's branch, so merging
the fix PR updates the original PR. The fix PR and its commit are attributed to
the bot, name the user who asked, link the finding thread and carry an
AI-generated disclaimer. Their title and commit subject are fixed text naming the
original PR ("proposed fix for a review finding on pull request #N"); the model's
summary of the change appears only in the fix PR's description. Nothing lands
until a person merges it, in line with the
[advisory stance](https://github.com/devops-thiago/ThrillhouseBot#responsible-use-and-security).

A fix is applied whole or not at all. When its edits no longer match the files
(for example after a new push), the bot abandons it and replies; it never applies
part of it. A fix may edit at most `REVIEW_FIX_MAX_EDITED_FILES` files (default
`10`), never writes under `.github/`, to a `CODEOWNERS` file or to a file that is
not valid UTF-8 text, and keeps a file's CRLF line breaks. It is not available on
a PR from a fork (the bot can push branches only to the repository it is
installed on; a PR whose head repository GitHub no longer names counts as one),
on a closed or merged PR, or on a PR whose branch is the repository's default
branch. If GitHub refuses to open the fix PR, the bot deletes the branch it
pushed. `/fix` written as a PR conversation comment gets a short note on how to
use it, and on a thread only the slash form runs it: `@thrillhousebot fix …`
there gets a conversational reply. Turning it on needs `REVIEW_FIX_ENABLED=true`
and the GitHub App's Contents: Read and write permission. Each run spends AI
budget and pushes a branch, so it needs write access; the manual-trigger
allowlist does not admit it.
<!-- docs:commands:end -->
