<p align="center">
  <img src="icon.png" alt="ThrillhouseBot" width="80" />
</p>

# ThrillhouseBot

> **"Everything's coming up Thrillhouse!"**

<p align="center">
  <a href="https://github.com/devops-thiago/ThrillhouseBot/actions/workflows/ci.yml"><img src="https://github.com/devops-thiago/ThrillhouseBot/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="https://codecov.io/gh/devops-thiago/ThrillhouseBot"><img src="https://codecov.io/gh/devops-thiago/ThrillhouseBot/branch/main/graph/badge.svg" alt="Coverage" /></a>
  <a href="https://sonarcloud.io/dashboard?id=devops-thiago_ThrillhouseBot"><img src="https://sonarcloud.io/api/project_badges/measure?project=devops-thiago_ThrillhouseBot&metric=alert_status" alt="Quality Gate" /></a>
  <a href="https://securityscorecards.dev/viewer/?uri=github.com/devops-thiago/ThrillhouseBot"><img src="https://api.securityscorecards.dev/projects/github.com/devops-thiago/ThrillhouseBot/badge" alt="OpenSSF Scorecard" /></a>
  <a href="https://www.bestpractices.dev/projects/13330"><img src="https://www.bestpractices.dev/projects/13330/badge" alt="OpenSSF Best Practices" /></a>
  <a href="https://github.com/devops-thiago/ThrillhouseBot/releases"><img src="https://img.shields.io/github/v/release/devops-thiago/ThrillhouseBot" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/devops-thiago/ThrillhouseBot" alt="License" /></a>
</p>

ThrillhouseBot is a GitHub App that reviews pull requests. It is built with
Quarkus and distributed as a GraalVM native binary. It sends diffs to an
OpenAI-compatible chat API, including local models served by Ollama. The model
you configure determines which languages it can review.

See [how it compares](docs/COMPARISON.md) to CodeRabbit, PR-Agent and Copilot
code review.

**[📖 Documentation](https://devops-thiago.github.io/ThrillhouseBot/)**: setup
guide, configuration reference, architecture, comparison, and the hosted
[GitHub App installer](https://devops-thiago.github.io/ThrillhouseBot/install.html).

<p align="center">
  <img src="docs/assets/pr-approval.png" alt="ThrillhouseBot approving a clean pull request" width="800" />
</p>

<p align="center">
  <img src="docs/assets/dashboard-overview.png" alt="Dashboard overview: review counts, total cost, and top model" width="800" />
</p>

## Features

<!-- docs:features:start -->
- Reviews diffs for correctness, security, regressions, stale comments and code quality, and tags every finding `critical`, `high`, `medium` or `low`
- Splits large diffs into batches reviewed in parallel within a token budget; lists files that exceed the budget or have no reviewable patch
- Inline suggestions you can apply with one click
- A second pass checks findings, suggested fixes and contradicted description sentences against the diff; an optional summary check screens summary statements too
- Follow-up reviews track whether earlier findings were fixed, declined or are still open, and re-check a maintainer's decline against the code
- One summary comment per pull request, edited in place every round, with a verdict ribbon, a risk breakdown, a changed-files walkthrough and every finding still open
- Comment commands (`/review`, `/summary`, `/describe`, `/changelog`, `/add-docs`, `/improve`, `/generate-tests`, `/resolve`, `/pause`, `/resume`, `/help`, with learnings on `/learnings`, `/remember`, `/forget`, and the opt-in `/fix`) and conversational replies to `@thrillhousebot`
- Auto-review triggers: skip drafts, gate on labels or authors, filter by base branch, space out reviews of one PR (`AUTO_REVIEW_MIN_INTERVAL`) and limit how many run per repository
- Maintainer 👍/👎 reactions and "not useful" replies are recorded as [finding feedback](https://devops-thiago.github.io/ThrillhouseBot/feedback/)
- Optional review context, each off by default: the issues a PR links and their acceptance criteria, failing CI checks and test names, patch coverage from your own coverage report, and review learnings (maintainer declines and `/remember` conventions from earlier reviews of the same repository)
- Optional deterministic scan of added lines for leaked credentials and risky Terraform, Kubernetes, CloudFormation and Dockerfile settings, with no model call and every matched secret redacted
- Optional per-call review dimension routing, which sends each call only the review rules its files need
- Optional outgoing notification when a review completes or fails: JSON, Slack or Discord, HMAC-signed, metadata only unless you opt in
- Per-repository instructions in `.github/thrillhousebot.md` (falling back to Copilot, Claude and Agents files) and per-repository ignore globs, path-scoped rules and review language in `.github/thrillhousebot.yml`
- Optional reasoning-effort setting and per-model generation and budget caps
- Live dashboard (Next.js) with a WebSocket activity feed, cost charts and token tracking
- OpenTelemetry traces, token histograms, cost counters, latency and review-outcome metrics, exported over OTLP and scrapeable in Prometheus format at `/metrics`
<!-- docs:features:end -->

## Provider support

<!-- docs:providers:start -->
ThrillhouseBot works with any endpoint that implements the OpenAI
chat-completions API. Set `AI_BASE_URL` and `AI_MODEL` for your provider:

| Provider | `AI_BASE_URL` | Example `AI_MODEL` |
|---|---|---|
| DeepSeek | `https://api.deepseek.com/v1` | `deepseek-chat` |
| OpenRouter | `https://openrouter.ai/api/v1` | `openai/gpt-4o-mini` |
| Alibaba Cloud (Model Studio) | `https://dashscope-intl.aliyuncs.com/compatible-mode/v1` | `qwen-plus` |
| OpenAI | `https://api.openai.com/v1` | `gpt-4o-mini` |
| Hugging Face Inference Providers | `https://router.huggingface.co/v1` | `openai/gpt-oss-120b` |
| NVIDIA (build.nvidia.com) | `https://integrate.api.nvidia.com/v1` | `meta/llama-3.3-70b-instruct` |
| Ollama (local) | `http://localhost:11434/v1` | `llama3.2` |

For Hugging Face, `AI_API_KEY` is an access token with the "Make calls to
Inference Providers" permission. A free Hugging Face account includes no
monthly credits, so requests need purchased credits or a PRO, Team or
Enterprise plan; see the
[Inference Providers pricing](https://huggingface.co/docs/inference-providers/pricing).
NVIDIA has a free tier, useful for trying the bot. `AI_API_KEY` is a key from
build.nvidia.com, and the free tier is limited to about 40 requests per minute,
so set `AI_MAX_CONCURRENT_CALLS` (default `16`) low, for example `2`. Check each provider's
current terms; both change them.

Ollama's cloud endpoint (`https://ollama.com/v1`) limits how many requests one
account has in flight and refuses the rest with `timed out waiting for a
concurrent request slot`. Reviews of different pull requests run in parallel and
a large pull request sends its batches at once, so set `AI_MAX_CONCURRENT_CALLS`
to the number of concurrent requests your plan allows. Calls past it wait for a
slot instead of being refused, and a refusal that still gets through is retried
after 30 seconds.

DeepSeek is the default provider. Set `AI_BASE_URL`, `AI_MODEL` and `AI_API_KEY`
to use another provider.
<!-- docs:providers:end -->

## Commands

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
| `@thrillhousebot resolved <path>:<line> — <title>` | Close an earlier finding that has no review thread (see **Clearing a finding with no thread** under Configuration), or, replied on a finding's own thread, close that finding and resolve the thread | write |
| `@thrillhousebot declined <path>:<line> — <title>` | Decline an earlier finding that has no review thread, or one the review keeps open after a reply on its thread, with the reason on the following lines (see **Declining a finding with no thread** under Configuration) | write |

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
by the next review as the maintainer's answer (see **Clearing a finding with no
thread** and **Declining a finding with no thread** under Configuration). A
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
[Limits on automatic reviews](https://github.com/devops-thiago/ThrillhouseBot#limits-on-automatic-reviews)) and had not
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

**`/fix`** is opt-in and off by default. Reply `/fix` on a review finding's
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

## Quick start

### Prerequisites

- [Docker and Docker Compose](https://docs.docker.com/compose/install/)
- An API key for any [OpenAI-compatible provider](#provider-support)

### 1. Create the GitHub App

Follow [GitHub App setup](#github-app-setup) below. You get an App ID, a
private key, a webhook secret and an OAuth client ID and secret.

### 2. Clone and configure

```bash
git clone https://github.com/devops-thiago/ThrillhouseBot.git && cd ThrillhouseBot
cp .env.example .env
```

Fill in `.env`:

| Variable | Value |
|---|---|
| `GITHUB_APP_ID` | GitHub App settings → About |
| `GITHUB_PRIVATE_KEY` | The `.pem` from generating a private key, on one line with newlines as `\n`, unquoted |
| `GITHUB_WEBHOOK_SECRET` | The webhook secret you set |
| `GITHUB_CLIENT_ID` | App settings → Identifying and authorizing users |
| `GITHUB_CLIENT_SECRET` | App settings → Identifying and authorizing users |
| `DASHBOARD_SESSION_KEY` | Generate one with `openssl rand -base64 32`. Required whenever `GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET` are both set |
| `AI_API_KEY` | Your AI provider's API key |

### 3. Start the bot

```bash
docker compose up -d
```

This starts the bot and a PostgreSQL database. The bot listens on
`http://localhost:8080`; put your reverse proxy in front of it. The Compose
file sets `ALLOW_PLAIN_HTTP=true` for that layout; without a proxy, give the
bot a certificate instead (see [TLS](#tls)). Set `DB_USER`
and `DB_PASSWORD` in `.env` before you expose the database, or `DATABASE_URL`
to use a managed PostgreSQL. The server has to be PostgreSQL 16 or later: the
bot refuses to start against an older one.

## GitHub App setup

Create the GitHub App before starting the bot; its credentials go in `.env`.
A self-hosted instance signs API calls with your own App private key and
receives webhooks from GitHub on your host, so each deployment creates its own
GitHub App.

### Option A: manifest install (recommended)

1. Open the hosted installer at
   [devops-thiago.github.io/ThrillhouseBot/install.html](https://devops-thiago.github.io/ThrillhouseBot/install.html),
   enter the public hostname the bot will run on, and click
   **Create ThrillhouseBot GitHub App**. For local development with
   [Smee.io](https://smee.io/), enter your Smee channel URL: the webhook is then
   registered at the channel root, and the smee client forwards it to the bot's
   local `/api/webhook`. After registration GitHub redirects to
   `http://localhost:8080` with the one-time code, never to smee.io.

   The installer has optional fields for custom setups:

   - **App name** (default `ThrillhouseBot`) sets the GitHub App name. GitHub
     derives the App slug from it; when the slug differs from the default
     (`thrillhousebot` / `thrillhouse-bot`), set
     `GITHUB_BOT_LOGINS=<slug>[bot]` in `.env` (multiple logins are
     comma-separated) so loop protection, `/resolve` and summary deduplication
     recognize the bot's own activity.
   - **Webhook host** overrides the public HTTPS host (or Smee channel URL)
     where GitHub delivers `/api/webhook`.
   - **Dashboard / OAuth callback host** overrides the host used for the App
     URL, setup redirect and OAuth callback (`/api/auth/callback`), useful
     when the dashboard stays private behind Cloudflare Access or Tailscale.
   - **Organization** registers the App under that organization instead of your
     personal account.
   - **GitHub address** (default `https://github.com`) takes a plain
     `https://host` and changes where the manifest is sent. For another address
     the page also shows the `GITHUB_URL` line to set in the bot's `.env`, from
     which the bot derives its API addresses. Other addresses have not been
     tested on a real GitHub Enterprise instance
     ([#1487](https://github.com/devops-thiago/ThrillhouseBot/issues/1487)).

   <details>
   <summary>Offline alternative: serve the installer locally</summary>

   Replace every `<your-host>` in `manifest.json` with your public hostname (no
   trailing slash) — or fill both **Webhook host** and **Dashboard / OAuth
   callback host** on the installer page — and serve the repository root:

   ```bash
   java -m jdk.httpserver -p 8081
   ```

   Then open [http://localhost:8081/install.html](http://localhost:8081/install.html) and click
   **Create ThrillhouseBot GitHub App**.

   </details>

2. On the confirmation page, note the **App ID**, generate a **private key** and
   create a **webhook secret**. Copy the **Client ID** and **Client secret** from
   *Identifying and authorizing users* (used for dashboard login).
3. Install the app on your account or organization and copy the values into
   `.env`. You can also generate `.env` from the manifest conversion response:

   ```bash
   gh api --method POST /app-manifests/<code>/conversions \
     | java scripts/GenEnv.java --host <your-host>
   ```

   When webhooks and the dashboard use separate hosts, pass the **dashboard
   host** to `--host`, which sets `DASHBOARD_URL`. An explicit `https://` is
   kept. `http://` is kept only for the loopback hosts `localhost`, `127.0.0.1`
   and `[::1]`, which also default to it when given without a scheme
   (`localhost:8080`). If the App slug differs from the default
   (`thrillhousebot` / `thrillhouse-bot`), the script also writes
   `GITHUB_BOT_LOGINS=<slug>[bot]`. It also writes a new random
   `DASHBOARD_SESSION_KEY`, which dashboard login needs, and leaves `AI_API_KEY`
   and `DB_PASSWORD` for you to fill in. It overwrites an existing `.env`, so
   running it again on a bot in use rotates the key and signs every dashboard
   user out.

   For an app registered on another GitHub address, ask that GitHub for the
   conversion and pass its web address, so the `.env` gets `GITHUB_URL`
   (`gh` must be signed in there: `gh auth login --hostname <github-host>`).
   The address must be `https`, or the script writes no `.env`:

   ```bash
   gh api --hostname <github-host> --method POST /app-manifests/<code>/conversions \
     | java scripts/GenEnv.java --host <your-host> --github-url https://<github-host>
   ```

> Once the bot is running, `install.html` on its own URL
> (`https://<your-host>/install.html`, or `http://localhost:8080/install.html`)
> detects the URL and builds the manifest for you. It has the same optional
> fields; left empty, its GitHub address is the one the bot is configured with.

### Option B: manual registration

| Setting | Value |
|---|---|
| Webhook URL | `https://<your-host>/api/webhook` |
| Webhook secret | Random string |
| Repository permissions | Pull requests: R/W, Checks: R/W, Contents: R/W (thread resolution and the opt-in `/fix`), Issues: R/W, Actions: Read, Commit statuses: Read |
| Organization permissions | Members: Read (shows installation-wide dashboard counters to organization members) |
| Subscribe to events | Pull request, Issue comment, Pull request review comment, Check suite, Status, Repository |
| Identifying and authorizing users | Enabled (for dashboard login) |
| Callback URL | `https://<your-host>/api/auth/callback` |

Contents R/W is needed to resolve review threads: GitHub refuses to resolve one
without it, although its documentation does not say so, so `/resolve` and a
`resolved` reply on a finding's thread need it. The opt-in `/fix` also uses it to
push its `thrillhousebot/fix-*` branch. With `/fix` off the bot writes no file,
commit or branch. An app registered with Contents: Read keeps reviewing, but
cannot resolve its own threads or run `/fix`; change it under **Settings → Developer
settings → GitHub Apps → your app → Permissions & events → Repository
permissions**, then accept the new permission on each installation.

### Public webhook, private dashboard

In a homelab or private-network setup you do not need to expose the dashboard on
the public internet:

- **Public host (tunnel or reverse proxy):** expose only
  `POST /api/webhook` to GitHub (`https://<webhook-host>/api/webhook`). GitHub
  signs every delivery with `GITHUB_WEBHOOK_SECRET`, and the bot verifies the
  HMAC signature before processing.
- **Private host (Cloudflare Access, Tailscale, VPN or internal proxy):** serve
  the dashboard and register `https://<dashboard-host>/api/auth/callback` as the
  App's OAuth **Callback URL**. Set `DASHBOARD_URL=https://<dashboard-host>` in
  `.env` (or pass `--host <dashboard-host>` to `scripts/GenEnv.java`).
- **Keep `/metrics` private:** when `PROMETHEUS_METRICS_ENABLED=true`,
  `GET /metrics` needs no login, so it belongs behind the same private gate as
  the dashboard.
- **Custom App name/slug:** if you set a custom **App name** in the installer,
  keep `GITHUB_BOT_LOGINS=<slug>[bot]` in `.env` (`scripts/GenEnv.java` writes
  it automatically) so loop protection, `/resolve` and summary deduplication
  recognize the bot's own comments.

## Configuration

<!-- docs:configuration:start -->
Configuration comes from environment variables (see `.env.example`). The short
names (`AI_*`, `REVIEW_*`, `WEBHOOK_*`, …) are explicit aliases. Any other
`thrillhousebot.*` key can be set through the standard Quarkus mapping:
uppercase, with `.` and `-` replaced by `_` (`thrillhousebot.review.ignored-files`
→ `THRILLHOUSEBOT_REVIEW_IGNORED_FILES`).

The optional review context, the security scan, dimension routing and outgoing
notifications are off by default. The summary and comment layout features are on
by default, and each can be switched off. A feature with bounds validates them at
boot while it is on.

### Most-used settings

<!-- config-reference:essentials:start -->

| Variable | Purpose | Default |
|---|---|---|
| `AI_API_KEY` | API key for the AI provider. Required. | _(none)_ |
| `AI_BASE_URL` | OpenAI-compatible base URL of the AI provider. | `https://api.deepseek.com/v1` |
| `AI_MODEL` | Chat model name. It also selects the model's entry in the per-model settings and the pricing map. | `deepseek-chat` |
| `GITHUB_APP_ID` | GitHub App ID, from the App's settings page. Required. | _(none)_ |
| `GITHUB_PRIVATE_KEY` | GitHub App private key (PEM), on one line with each newline written as `\n`, unquoted. Required. | _(none)_ |
| `GITHUB_WEBHOOK_SECRET` | The GitHub App's webhook secret, used to check each delivery's HMAC signature. Required. Use a long random value; one shorter than 16 characters logs a warning at start. | _(none)_ |
| `GITHUB_CLIENT_ID` | OAuth client ID for dashboard login, from the GitHub App's settings. Leave it and `GITHUB_CLIENT_SECRET` unset to disable login. | _(none)_ |
| `GITHUB_CLIENT_SECRET` | OAuth client secret for dashboard login, from the GitHub App's settings. | _(none)_ |
| `DASHBOARD_SESSION_KEY` | Base64 of a 32-byte key used to encrypt at rest the GitHub token each dashboard login holds and the session id inside a WebSocket ticket. Required while dashboard OAuth login is enabled (`GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET` are set); generate one with `openssl rand -base64 32`. Rotating it signs every user out at their next request. More than one replica is not supported yet; if you run several anyway, rotate it on all of them together, so none is left reading sessions with an old key. | _(none)_ |
| `DASHBOARD_URL` | Public dashboard URL, used for the OAuth callback and the session links posted to GitHub and in notifications. While it is unset or names a loopback or unspecified host, no session link is posted. | `http://localhost:8080` |
| `DATABASE_URL` | JDBC URL of the production database (`jdbc:postgresql://db:5432/thrillhouse` in Docker Compose). | `%prod`: `jdbc:postgresql://localhost:5432/thrillhouse` |
| `REVIEW_CI_GATING` | How CI affects approval: `strict` holds approval while required CI is pending, failing or unreadable; `warn` approves and notes the CI state; `off` ignores CI. See [CI gating](https://github.com/devops-thiago/ThrillhouseBot#ci-gating). | `strict` |
| `REVIEW_BLOCKING_STRICTNESS` | Which findings request changes: `balanced`, `strict` or `lenient`. See [Blocking strictness](https://github.com/devops-thiago/ThrillhouseBot#blocking-strictness). | `balanced` |
| `REVIEW_MAX_INPUT_TOKENS` | Input-token budget per call for reviews and the batched commands; larger PRs are split into batches. Capped by the model's `max-input-tokens` (see the per-model settings). `0` disables budgeting. | `48000` |
| `REVIEW_MAX_AI_CALLS` | Most AI calls per review (batch calls plus the summary call) and per command run (batch calls plus, for `/describe` and `/changelog`, the merge call). At `1`, a review that makes its review call has none left for the summary and posts a counts-only summary that says so. Verifier calls are not counted. | `6` |
| `WEBHOOK_SKIP_DRAFTS` | Do not auto-review drafts; the PR is reviewed once marked ready (`ready_for_review`). | `false` |
| `WEBHOOK_REQUIRED_LABELS` | Comma-separated labels; auto-review only PRs carrying at least one (case-insensitive exact match). Unset means no label is required. | _(none)_ |

<!-- config-reference:essentials:end -->

Docker Compose also reads `DB_USER` and `DB_PASSWORD` (both `thrillhouse` by
default) for the bot and the PostgreSQL container.

Every setting, with its type and default, is listed in the
[configuration reference](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION.md),
which is generated from the code. The sections below explain the features those
settings control.

### AI call budget

A review makes a review call, which returns findings and the status of earlier
findings, and then a summary call, which writes the PR summary (purpose,
description gaps, file walkthrough, labels) from the verified findings and the
list of changed files. `REVIEW_DIAGRAM_ENABLED=true` also asks it for a Mermaid
control-flow diagram of the change; it is off by default, because only the
diagram's syntax and file paths are checked unless `REVIEW_SUMMARY_VERIFICATION_ENABLED` is on. The summary call does not carry the diff, so it
is small. When the review call reports findings, a verification call re-sends
the diff with the candidate findings, so a review with findings sends the diff
roughly twice, before retries. Output tokens and the other context add to that
cost. A large PR makes one review call and one verification call per batch,
then one summary call.

At `REVIEW_MAX_AI_CALLS=1` the summary call is skipped after a review call. A
review whose every file exceeded the budget makes no review call and still gets
its summary.

`REVIEW_VERIFIER_ENABLED=false` skips the verifier: cheaper, with more false
positives. A deterministic hedging guard still runs. The verifier fails open: if
it errors, returns an empty or cut response, or is skipped at
`REVIEW_MAX_TOKENS_PER_REVIEW`, the findings it did not rule on are still
posted, each with its confidence capped at medium and a line saying it was not
verified. Under `balanced` strictness such a finding cannot request changes on
its own. The summary states how many findings went unverified.

Each inline finding comment includes a collapsed **Agent prompt** block built
from the title, description and suggestion already there. It makes no model
call, and file-level threads do not get it. `REVIEW_AGENT_PROMPT_ENABLED=false`
(default `true`) leaves it out.
The description is repeated up to 1,000 characters, and a comment the block
would push past GitHub's size limit is posted without it.

Each finding's inline or file-level comment includes a **Basis** block under its
description (`REVIEW_SHOW_EVIDENCE`, default `true`): the path-scoped rules covering
the file, each with the heading its `instructions` open with when they open with
a Markdown `#` heading, the failing check the finding cites with up to three places where that
check annotated the finding's file, what the second pass did with it, and the
review learning that demoted it. A line is left out when the review has
nothing for it. It says what the review had, not what the model was thinking, and
makes no model call. With it on, a small line above the comment's hidden marker
also says what the block does not: that the finding quotes or names a criterion
its linked issue holds. A finding the deterministic scan raised says so in its
description. With it off, the line is not printed.

The bot opens one pending pull request review per round, attaches each inline
finding to it and submits it once. Set `REVIEW_BATCHED_INLINE_REVIEW_ENABLED=false`
(default `true`) to post each inline comment on its own.
If GitHub does not take the submit, the pending review is deleted and a separate
review lists its findings by file and line. A reply in a finding's thread waits
until the pending review is submitted or deleted, for at most two minutes.

`REVIEW_SUMMARY_VERIFICATION_ENABLED=true` adds one call after the summary call.
The summary call does not see the diff, so it can describe something the change
does not do. This call gets the summary's sentences, walkthrough rows and
diagram lines with the diff and the findings, and names the statements they
contradict. A named sentence is cut, a named row shows "Not summarized", and a
named diagram line drops the diagram. A "What this PR does" sentence is cut only
on evidence from the diff; a finding alone is not enough. If the check cuts them
all, the section holds one sentence built from the changed files instead. When
the commit is the one the previous round reviewed, that round's walkthrough rows
are checked in the same call. A previous row the call names is not used again. A
row removed this round is replaced by the previous round's row for its file only
when the call read that row and did not name it; otherwise the file shows "Not
summarized". A removed sentence or diagram is not restored from the previous
round. Each removal is logged at INFO with the statement and the evidence.
Findings are never changed. It fails open: an error, a cut answer or the spend
ceiling leaves the summary as written.

With `REVIEW_RESPONSE_REPAIR_ENABLED` (on by default), an answer that is not
valid review JSON gets one repair call before a full retry. It gets only the
failed answer, the parser's error and the response shape, and returns the same
content in that shape. The repair runs on the model that wrote the answer and
sees no diff. A repaired review answer must preserve every title from the
failed answer, including repeated titles. It rejects new titles and a
previous-finding status count greater than the failed answer's. If the repair
errors, is cut, does not parse or fails those checks, the full retry runs as
before. A summary answer that
wrote `file_summaries` as a string holding JSON is read as that JSON; any other
string gets one small call that asks for that field alone, and only rows whose
path is in the string are kept. A finding verification call that returns no
response body is made once more before the findings are kept unverified. These
calls are not counted by `REVIEW_MAX_AI_CALLS`; they record their usage against
`REVIEW_MAX_TOKENS_PER_REVIEW` and are skipped at that ceiling.

The spend ceiling ships at `1000000` tokens, about one and a half times what a
full review uses at the default budget (six calls of up to 48,000 input and
8,192 output tokens, plus a verifier call per batch, is roughly 620,000 before
retries). If you raise `REVIEW_MAX_INPUT_TOKENS` or `REVIEW_MAX_AI_CALLS`, raise
`REVIEW_MAX_TOKENS_PER_REVIEW` with them; the bot logs a warning at startup when
the planned input alone is above the ceiling. `0` turns the ceiling off.

### Limits on automatic reviews

Anyone who can open a pull request on a repository starts automatic reviews, so
the bot bounds them without any setting:

| Limit | Setting | Default | `0` means |
|---|---|---|---|
| Time between automatic reviews of one PR | `AUTO_REVIEW_MIN_INTERVAL` | `1m` | review every event |
| Automatic reviews of one repository running at once | `AUTO_REVIEW_MAX_CONCURRENT_PER_REPO` | `4` | no limit |
| Automatic reviews of one repository waiting for a slot | `AUTO_REVIEW_MAX_QUEUED_PER_REPO` | `50` | no limit |
| Tokens one review may spend | `REVIEW_MAX_TOKENS_PER_REVIEW` | `1000000` | no ceiling |
| Model calls in flight, whole process | `AI_MAX_CONCURRENT_CALLS` | `16` | no limit |

- **Interval.** For this long after an automatic review of a PR is posted, no
  other automatic review of that PR starts. A push inside the window is kept
  instead of skipped: the bot holds the latest head and reviews it when the
  window closes, so several pushes in a row cost one review. The cases where a
  kept review does not run are listed below this list. A reopen or a repeated
  ready-for-review of the commit that was just reviewed is skipped
  (`reason=RATE_LIMITED`). A longer window saves more model spend and makes a
  new head wait longer for its review and check run. Marking a draft ready is
  reviewed inside the window once per head commit, so converting a PR to draft
  and back does not start another review of the same commit.
- **Per repository.** When four automatic reviews of a repository are running,
  the next ones wait for a slot, one per pull request, so a burst (a dependency
  bot opening a dozen pull requests) is reviewed a few at a time and nothing is
  lost. Past fifty waiting reviews a new one is set aside and asks for a place
  again every 30 seconds, for up to an hour. It is skipped
  (`reason=REPOSITORY_QUEUE_FULL`) when the queue stayed full that long, or at
  once when it cannot be set aside (see below).
- **Manual commands.** `/review` and `/summary` need write access, so they
  ignore the interval, take no slot and never wait.

These limits are kept in memory in the one bot process and reset on restart.
A review still waiting for a window to close or for a place in the queue is
forgotten by a restart; the next push or a `/review` reviews that PR. The bot
keeps such a review for at most 10,000 pull requests at a time, and for at
most 1,000 of one repository, counting one for an hour after it was first
started. Past either, a push held back for another pull request is skipped at
once, with `reason=RATE_LIMITED` for the window and
`reason=REPOSITORY_QUEUE_FULL` for the queue. A kept review is also given up,
and counted as skipped, when the same commit is still being turned away an hour
after its first start, when the executor refuses it as it comes due, when the
PR was paused while it waited (`reason=PAUSED`), when the PR was closed or
merged while it waited (`reason=PULL_REQUEST_CLOSED`), when a manual `/review`
of the same commit was posted first (`reason=ALREADY_REVIEWED`), or when the PR
was converted to a draft while it waited and drafts are skipped
(`reason=DRAFT`; marking the PR ready reviews it). A kept review that a newer
push of the same PR replaces is not counted: the newer push is reviewed.

### Reviews a restart interrupts

A review that is still running when the bot stops, whether on `SIGTERM` past
the drain time (`REVIEW_SHUTDOWN_DRAIN_TIMEOUT`, default `30s`) or in a crash, is
run again after the next start, once
(`REVIEW_RERUN_INTERRUPTED_ENABLED`, default `true`). Only an interruption
counts, never a review that failed for another reason, and only one from the
last 24 hours; at most the 20 newest are looked at, two seconds apart. A re-run
that is interrupted too is not run a third time.

The pull request is read first. It is left alone when it was closed, merged or
paused, when GitHub refuses to show it (the App was uninstalled or suspended, or
the repository is gone), or when any review of it started since. An automatic
review also passes the draft, label, author and base-branch filters again and
waits for a free review slot like any other. A `/review` keeps bypassing them.
Commits pushed while the bot was down are part of the re-run: it reviews the
current head.

What the interrupted review had already posted is not posted again. A verdict
that reached the pull request stands, and nothing is re-run unless commits were
pushed since. Findings already posted as review threads count as an earlier
round's, so the re-run posts only the others. A check run left in progress is
concluded as cancelled, or, when `DASHBOARD_URL` is set, as the posted review
says.

If GitHub cannot be read, the bot tries again for about 40 minutes. After that,
or at once when GitHub refuses, the review is counted as skipped
(`reason=INTERRUPTED_NOT_RERUN`), and the next start tries again within those
24 hours. Set `REVIEW_RERUN_INTERRUPTED_ENABLED=false` to leave interrupted
reviews to the next push or `/review`. A review that was only waiting for its
turn when the bot stopped is not run again.

### Dimension routing

Every review call carries a system prompt made of a core plus ten review
dimension blocks, about 11,000 tokens. With
`REVIEW_DIMENSION_ROUTING_ENABLED=true`, each call carries only the blocks its
files can use. The router reads each file's kind (documentation, configuration
or infrastructure, script, source, test) and probes its patch for API or list
code and for mocks. Correctness, security and regressions are always included,
an unrecognized file type brings in every block, and a batch of mixed files
gets the union. The verifier's dimension rules follow the files its candidates
are in. Each call's choice is logged at INFO with the file that brought each
block in.

In measurements, a documentation-only call drops about 27% of the prompt, a
source-only call 19–22% and a configuration-only call 17%; a call mixing source,
tests, configuration and documentation carries every block. The budget planner
sizes batches from the PR's routed prompt, so a PR with no configuration, test
or API code fits more diff per call. Every routed prompt opens with the same
~7,000-token core, so a provider's prompt cache still matches across batches and
reviews. With routing off, the prompts are unchanged from earlier releases.

### Model routing and fallback

Every review call goes to `AI_MODEL` unless one of two optional models is set.

- `AI_ROUTING_LOW_RISK_MODEL` reviews low-risk pull requests with a cheaper
  model. A pull request touching an `AI_ROUTING_HIGH_RISK_PATHS` file
  (workflows, SQL, migrations, `auth/`, `security/` and Dockerfiles by default)
  is never low risk, even when that file also matches a low-risk glob. Otherwise
  it is low risk when every reviewable file matches `AI_ROUTING_LOW_RISK_PATHS`
  (docs, text and lockfiles by default), or when it changes at most
  `AI_ROUTING_LOW_RISK_MAX_CHANGED_LINES` lines (default `100`; `0` routes by
  paths alone).
  The decision is made once per review and logged at INFO; only the review calls
  are routed, while the summary call, the verifier and the commands keep their
  models.
- `AI_FALLBACK_MODEL` takes over a review or summary call after an attempt fails
  with a provider error (HTTP 5xx, an unknown model) or a rate limit. The
  call's remaining retries go to the fallback model, with no 30-second throttle
  wait before the first one.

Both models are sent on the same provider (`AI_BASE_URL`, `AI_API_KEY`) by
overriding the request's model name, and cost is recorded under the model that
answered, so add a pricing entry for each. They run under `AI_MODEL`'s token
budget and generation settings: the bot refuses to start when either names
`AI_MODEL` itself, or declares a per-model `max-input-tokens` below the
review's effective per-call budget. A routed model with neither a per-model nor
a pricing entry is logged as a startup warning, so a typo in its name shows at
boot rather than as failed reviews.

### File triage

A pull request too large for one call is split into batches, and
`REVIEW_MAX_AI_CALLS` caps how many there are. By default, build manifests are
packed first and then the largest changes, so the cap leaves out the smallest
files, whatever they are. With `REVIEW_TRIAGE_ENABLED=true`, files are packed by
review priority instead: build manifests, then files matching
`AI_ROUTING_HIGH_RISK_PATHS` (under the new or the old name), then the rest,
then files matching `AI_ROUTING_LOW_RISK_PATHS`, the larger change first within
each. A high-risk glob wins over a low-risk one, as for model routing. When the
cap leaves files out, the low-risk ones go first, and they are named in the
summary as before. The globs are the same ones model routing reads, and
triage works whether or not a low-risk model is set. No model call is made.

### Per-model AI settings

Model-specific settings live under `thrillhousebot.ai.models.<model>.*`, keyed by
the `AI_MODEL` value like the pricing map. Only the active model's entry is
read, so you can keep entries for several models and switch `AI_MODEL` freely:

```properties
# Input hard cap. The effective review budget is min(REVIEW_MAX_INPUT_TOKENS,
# cap); models without an entry get a 128000 cap.
thrillhousebot.ai.models.deepseek-chat.max-input-tokens=64000
# The model's total context window. On a shared window the prompt and the
# completion are both charged to it, so boot fails when max-input-tokens +
# max-output-tokens do not fit inside it. Omit it and the ceiling isn't checked.
thrillhousebot.ai.models.deepseek-chat.context-tokens=128000
# Per-model overrides of REVIEW_OUTPUT_BUFFER_TOKENS / REVIEW_TOKEN_SAFETY_MARGIN
thrillhousebot.ai.models.deepseek-chat.output-buffer-tokens=8192
thrillhousebot.ai.models.deepseek-chat.token-safety-margin=0.9
# Generation parameters, sent on every chat call when set
thrillhousebot.ai.models.deepseek-chat.temperature=0.2
thrillhousebot.ai.models.deepseek-chat.top-p=0.95
thrillhousebot.ai.models.deepseek-chat.max-output-tokens=8192
thrillhousebot.ai.models.deepseek-chat.frequency-penalty=0.1
thrillhousebot.ai.models.deepseek-chat.presence-penalty=0.1
thrillhousebot.ai.models.deepseek-chat.seed=42
# Set true only when the provider bills the response outside the context
# window (1M in with 384K out on top, rather than 384K carved out of the 1M).
# It switches off both the reservation and the context-tokens ceiling.
thrillhousebot.ai.models.some-separate-budget-model.separate-output-budget=true
```

- **`max-input-tokens` is a cap, not the budget.** `REVIEW_MAX_INPUT_TOKENS`
  stays the spend setting; the per-model value keeps it inside the model's real
  window. To go beyond 128k on a large-context model, raise both. Startup logs a
  warning when the cap lowers your budget.
- **The review prompt has to fit too.** What a call may use is
  `max-input-tokens × token-safety-margin − output-buffer-tokens`, and the fixed
  review prompt takes about 13,000 tokens of it before any diff. A 128k model
  with 96,000 tokens reserved for output keeps 19,200, which is too little. See
  [Startup checks](https://github.com/devops-thiago/ThrillhouseBot#startup-checks)
  for the warning.
- **`context-tokens` is the window.** On a shared window the provider charges
  the prompt and the completion to one context, so boot fails when
  `max-input-tokens + max-output-tokens` exceeds it, or when the effective
  budget plus the largest response cap in play (`max-output-tokens` or
  `REVIEW_CONCISE_MAX_OUTPUT_TOKENS`) does. Without it, an impossible pair shows
  up only when the provider rejects every call for length. It is optional.
- **`max-output-tokens` vs `output-buffer-tokens`.** `max-output-tokens` is the
  response cap sent to the provider; `output-buffer-tokens` only reserves room in
  the input budget. On a shared window the buffer must be at least the output
  cap, or boot fails, so set both when you cap output.
- **`separate-output-budget`** (default `false`) says whether the response
  allowance sits on top of the input window. Left off, the budgeter reserves
  `output-buffer-tokens` from the input budget and the completion counts against
  `context-tokens`. Set it `true` only for a model whose provider documents a
  separate response allowance: the reservation and the ceiling are then
  dropped. Getting it wrong is costly either way. A 384000-token cap on a 1M
  window wrongly marked shared costs about 40% of every call's diff budget, and a
  shared model wrongly marked separate loses every guard and has its calls
  rejected, which is how `deepseek-v4-flash` shipped its wrong pair. Check the
  provider's documented window first.
- **The `concise` model.** The summary call every review ends with, the
  verifier and replies run on a second binding, the `concise` named model
  (`quarkus.langchain4j.openai.concise.*`). It uses the same provider,
  credentials and model through the same `AI_*` variables and the active model's
  temperature settings, but has its own response cap,
  `REVIEW_CONCISE_MAX_OUTPUT_TOKENS` (default `8192`), and its own reasoning
  effort, `AI_REASONING_EFFORT_CONCISE` (default `low`). The review call and the
  command generators, whose output grows with the diff, stay on the default model
  and its `max-output-tokens`.
- **Reasoning effort is per lane.** Reasoning tokens count against the response
  cap, so a high effort on the `concise` model can use the whole allowance and
  leave no answer; the verifier then keeps its findings unverified. Raising
  `REVIEW_CONCISE_MAX_OUTPUT_TOKENS` only shifts the odds. Keep
  `AI_REASONING_EFFORT_CONCISE` low and spend effort on `AI_REASONING_EFFORT`.
- **Reading a cut response.** When a review, summary, verifier, summary-check
  or repair call spends its whole cap reasoning and returns no answer, it is
  repeated once at a lower effort, and the summary's scope note says so. A
  command such as `/describe` or a reply to a maintainer gets the same one
  repeat, skipped once that command or reply has spent
  `REVIEW_MAX_TOKENS_PER_REVIEW`. With
  `AI_REASONING_ENABLED=true` the repeat sends `low`, and a lane already at
  `low` or `none` is not repeated. With it off, nothing was sent and the
  provider's default effort applied, so the repeat sends the lane's effort
  (`low` unless set). `AI_REASONING_REPEAT_EFFORT` sets the repeat's effort in
  both cases; set it to `none` for a provider that honors `none`. A model that reasons by default, such as
  `glm-5.3-flash`, can hit this on most concise calls and bill the cap each
  time, so set `AI_REASONING_ENABLED=true` for such a model. Measured on
  `glm-5.3-flash`, 9 of 12 summary and summary-check calls were cut at the
  8192-token cap with it off (94,533 output tokens in all) and none with it on
  (6,982). A line logged for a cut call with reasoning off says the same. If a `none` repeat writes its
  deliberation into the response instead, it is stopped once 8,000 characters
  arrive with no JSON object opened, so the cap is not billed twice. On any
  `finish_reason=length` stop, the log line, the failed check run and the PR
  notice give the `max_tokens` the request carried, the setting that supplied it
  (`max-output-tokens`, or `REVIEW_CONCISE_MAX_OUTPUT_TOKENS` on the concise
  lane), and the completion and prompt tokens billed. They advise raising the
  setting only when the billed completion reached it; a stop short of the cap is
  a provider-side limit, and lowering the reasoning effort is the other lever.
  When the provider reports no usage, the notice says so.
- **Quote model names that contain `.`, `/` or `:`**
  (`thrillhousebot.ai.models."gpt-5.5".…`), as in the pricing map. In a
  properties file a colon also needs a backslash (`"qwen3\:32b"`).
- **The environment variable follows how the key is written**, not which
  characters the name has. Every character of the name that is not a letter or
  a digit becomes `_`.
  - Quoted key: two underscores on each side of the name. `"gpt-5.5"` is set by
    `THRILLHOUSEBOT_AI_MODELS__GPT_5_5__MAX_INPUT_TOKENS=256000`.
  - Unquoted key: one underscore on each side. `deepseek-v4-pro` is set by
    `THRILLHOUSEBOT_AI_MODELS_DEEPSEEK_V4_PRO_MAX_INPUT_TOKENS=1000000`.

  `application.properties` ships empty stubs for known models so the
  [Quarkus env mapping](https://quarkus.io/guides/config-reference#environment-variables)
  can resolve them. The `deepseek-*` and `gpt-4o*` keys are unquoted there and
  the others are quoted. For a model it does not list, add an empty
  `thrillhousebot.ai.models."<model>".max-input-tokens=` line (external
  `application.properties` or `-D`) and use two underscores, even when the name
  has only hyphens. Do not add a quoted line for a model the file already writes
  unquoted: the two forms of one name together can stop the start
  (`SRCFG00050`). Startup logs a warning for a variable that sets nothing, but it
  can miss one, such as a variable for a plain name like `gpt5` that no key lists
  and the bot does not call.
- **`seed`** asks for repeatable sampling on providers that support it; others
  ignore it. For more repeatable reviews, lower `temperature` first.
- **`top_k`** is not part of the OpenAI-compatible API, so it cannot be set.
- **Validation.** At boot, `temperature` must be in `[0, 2]`, `top-p` in
  `(0, 1]`, penalties in `[-2, 2]` and token counts positive. A bad value in any
  entry, even an inactive model's, fails startup with the key named.

### Blocking strictness

`REVIEW_BLOCKING_STRICTNESS` decides which findings turn the review into
`REQUEST_CHANGES` and fail the check run. Other findings are posted as comments
with a neutral check.

The review says which of the two it is. A change request opens with how many
findings block, names each one with its thread and says how to clear it; the
listings below that hold nothing blocking are folded. A comment review that has
findings opens by saying that nothing in it blocks the merge, and adds when an
earlier change request of the bot's still stands. With
`REVIEW_BATCHED_INLINE_REVIEW_ENABLED` off, a comment round whose findings all got
threads and that has nothing else to say posts no review body, as before.

| Mode | Blocks merge when |
|---|---|
| `balanced` (default) | CRITICAL or HIGH risk at HIGH confidence |
| `strict` | CRITICAL or HIGH risk at any confidence |
| `lenient` | CRITICAL risk at HIGH confidence |

For security-sensitive repositories, use `strict`, so a CRITICAL or HIGH finding
cannot pass as a comment because its confidence was lowered. Under `strict`, the
verifier's confidence demotions and the medium cap on unverified findings no
longer prevent a block; only a lower risk or a dropped finding does. Stay on
`balanced` if you want those demotions to keep speculative findings
non-blocking.

Strictness affects only the verdict. Where a finding is posted is separate: a
LOW-confidence finding at MEDIUM or LOW risk goes to the summary's
"Things to double-check" list instead of an inline thread, while CRITICAL and
HIGH findings stay inline at any confidence. Placement reads the finding's final
grade, after the verifier and the deterministic confidence floors, the same way
on every review lane.

The check run's title says the verdict, so a pull request's check list shows why
a check is red or grey: `Changes requested: 2 blocking findings`,
`3 findings, none blocking`, `Approved ✅`, or what held the approval, such as
`Held: required checks not green`. The check's name stays
`ThrillhouseBot Review`.

### Check-run failure threshold

`REVIEW_CHECK_FAIL_ON` decides which open findings fail the
`ThrillhouseBot Review` check run without changing the pull request review event
(`COMMENT` vs `REQUEST_CHANGES`):

| Value | Check concludes `failure` when |
|---|---|
| `blocking` (default) | The review is `REQUEST_CHANGES` |
| `medium` | The review is `REQUEST_CHANGES`, an open finding's confidence-weighted grade is `MEDIUM` or higher (see [Blocking strictness](#blocking-strictness)), its risk is unknown, or an earlier finding is still unresolved but the bot has no record of it to list |
| `any` | The review is `REQUEST_CHANGES`, any finding is open (new or from earlier rounds), or an earlier finding is still unresolved but the bot has no record of it to list |

A review with nothing open or unresolved does not fail the check at any setting,
even when CI gating holds its approval. A repository can
override this setting in `.github/thrillhousebot.yml` under
`review.check-fail-on` (see
[Repository configuration](https://github.com/devops-thiago/ThrillhouseBot#repository-configuration)).
Because that file is read from the repository's default branch, a pull request
cannot loosen the threshold for itself.

With `medium` or `any`, the check title names the threshold, so a failed check
on a review that is not `REQUEST_CHANGES` shows why.

### CI gating

With `REVIEW_CI_GATING=strict`, a review that finds nothing while a required
check is pending, failing or unreadable ends as `COMMENT` with a neutral check
run instead of `APPROVE`. CI is read while the model call runs and, if that
reading would hold approval, again after it, so a check that finished in the
meantime counts. A verdict with findings is not held, since CI would not change
it. Its review body still lists the checks that failed or are pending, and its
check run summary gives how many did, as those of a round without findings do.
Both say when the CI status could not be read.

A GitHub Actions check that was cancelled or failed is judged by a newer check
of the same name, when another run of the same workflow and event, for the same
head repository, head branch and commit, ran one after it. This happens with
`concurrency` and `cancel-in-progress`, and when a workflow starts again on the
same commit. The newest such check decides.

- A failed check is replaced only by a check that started after it. It is left
  out when that newer check succeeded, or failed itself and counts in its
  place. While the newer check is still running the older one counts as
  pending. If the newer check was skipped, ended neutral or was cancelled, the
  failure still counts.
- A cancelled check is left out as soon as a check of that name ran after it:
  one that started after it, or one that a later-started run ran itself.
  GitHub stamps a job that never started with the time it was cancelled, which
  can be after its replacement started.
- After "Re-run failed jobs", the jobs that were not run again keep their
  earlier checks. Those started before their run's new start, and they replace
  nothing: not a failure, and not a cancelled check that another run reported
  since.
- While a run that started later is still going on without a check of that
  name, the older check counts as pending. This holds when that run started
  after the newest check of that name, or at the same moment.
- When no check of that name ran after it, a failed check still counts as
  failing. A cancelled check is left out only if no later-started run has a
  check of that name at all and the one that started last ended in success or
  failure, because a job cancelled before its matrix expanded reports under
  another name in the newer run; if that check is required, it then counts as
  pending until it reports.

Of two runs that started at the same moment, the one created later is the later
one. When a time that would decide is missing or tied, nothing is replaced. A
check that nothing replaced counts as before. So does a check from an app other
than GitHub Actions, and a check of a run that GitHub lists without its event,
head repository (a fork that has since been deleted), head branch or start time.
Two pull requests from one branch into two base branches share their runs on a
commit, because GitHub's run listing does not say which pull request a run was
started for. Only the newest 100 workflow runs of a commit are read, so a check
replaced further back than that counts as before too. The same goes for a check
of a run that GitHub starts itself, such as CodeQL default setup or a Dependabot
update: its event is always `dynamic`, which hides what really started it.

The hold is not final. The bot subscribes to `check_suite` and `status` events,
and when CI reports on the held head it re-reads the CI gate and nothing else.
If the required checks are green, it posts the `APPROVE` the review earned and
concludes its check run `success`, with no model call. If a check failed, the
hold stays and the check run says so; a re-run that turns green lifts it. A push
replaces the hold, because the new head gets its own review. Held verdicts are
kept in memory, so after a restart a held PR needs a manual `/review`.

Apps registered before these events were in the manifest must subscribe by hand:
**Settings → Developer settings → GitHub Apps → your app → Permissions & events
→ Subscribe to events** (under the organization's settings for an
organization-owned app), tick **Check suite** and **Status**, and save. The
existing `Checks: Read & write` and `Commit statuses: Read` permissions cover
both.

### Earlier reviews that cannot be read

A follow-up review checks what the earlier reviews of the pull request raised,
using the results the bot stored for them. If results are stored and none of
them can be read, the bot cannot tell what is still open, so a review that
finds nothing ends as `COMMENT` instead of `APPROVE`. The summary, the review
body and the check run say why, and the bot logs a warning. A first review is
not affected, and neither is a pull request with at least one earlier review
the bot can read, including one that found nothing. The held review is stored
like any other, so the next review has a readable one to work from; check the
earlier review threads yourself before merging.

### Withdrawing an earlier approval

The bot approves one commit. When commits are pushed to a pull request it
approved, it dismisses that approval at once, with a message saying that
commits were pushed after it and naming the new head as not reviewed yet. This
happens on the push itself, with no model call, whether or not the new head
will be reviewed: it also covers a draft, a pull request a label, author or
branch setting excludes, a paused one, and a push the rate window or a full
queue holds back. If the review of the new head approves, the bot approves
again, so a pull request that stays clean shows a dismissal followed by a new
approval for each push. A force-push back to the commit the bot approved
dismisses nothing while that approval stands.

GitHub also keeps counting a reviewer's approval after the same reviewer posts
a later `COMMENT` review. So when a review does not end in an approval, the bot
first dismisses every approval it still has on the pull request, with a message
naming the head it just reviewed. This covers a review with findings, one with
an earlier finding still open, a CI hold and a partly reviewed diff. An
approval held on CI is dismissed too and comes back when the checks turn green.

Only the bot's own approvals are dismissed, never a person's or another app's,
and a review that approves again dismisses nothing.

The call needs the `Pull requests: Read & write` permission the App already
has. On a protected branch, GitHub's API reference says the caller must also be
a repository administrator or on the rule's "Restrict who can dismiss pull
request reviews" list, so GitHub may refuse the dismissal there. The bot then
logs a warning naming the review, goes on to review the new head as usual, and
the old approval stays until someone dismisses it. If you see that warning, add the App
to the rule's list. A dismissal that fails for another reason (a timeout, a
rate limit, a review GitHub no longer has) is logged with a warning that says
so, and the bot goes on to its older approvals.

Each push costs one request that lists the pull request's reviews, one more
that reads the pull request when the bot has an approval to withdraw or its
own approvals could not all be read (a closed pull request ends the matter
either way), and one per approval dismissed. The dismissal runs after a review of the same pull request
that is already in progress. The approval stays only when the bot cannot
withdraw it: it never received the push event, it restarted before the queued
dismissal ran, the repository's account was removed from
`GITHUB_ALLOWED_ACCOUNTS` after the approval (its events are then ignored), it
could not list the pull request's reviews (logged as a warning), or GitHub
refused the dismissal. Reopening a pull request whose
branch gained commits while it was closed dismisses the approval the same way.

A dismissal on a push also makes the bot forget that it reviewed the approved
commit within `AUTO_REVIEW_MIN_INTERVAL`. So if the branch is then moved back
to that commit inside the window, the commit is reviewed again when the window
closes and can be approved again, instead of being skipped as already reviewed.
Where the bot's approval counts towards a required review, also turn on
"Dismiss stale pull request approvals when new commits are pushed" in the
branch protection rule or ruleset, so GitHub drops it on the push whatever
happens to the bot.

### Hiding outdated output

After each posted review, the bot tidies up what it wrote before
(`REVIEW_HIDE_OUTDATED_ENABLED`, default `true`). It minimizes these as outdated,
and a reader can still expand every one of them:

- earlier reviews that have a body;
- summary comments other than the newest;
- status notices and command acknowledgements posted before the review started,
  such as a failure notice or the answer to `/resolve`;
- the root comment of a thread whose finding is addressed when GitHub would not
  resolve the thread.

The same tidy-up follows an approval that was held back for CI and posted once it
turned green. The newest summary, the newest review, a request for changes that
still stands, the newest review body that describes a still-open finding in full,
open threads, answers to `/describe`, `/help` and other requests for content, and
everything other people wrote stay as they are. A refusal from GitHub is logged
with its reason and the review is unaffected.

### Summary comment

The summary keeps its long sections folded: **Changes Overview**, **Changed
Files** and **Previous Findings Status** open on a click, with their counts in
the line you click, and so does **Risk Assessment** when there is no critical or
high finding. A line above the folded file table names its first files. The key
findings and the checks that are not green are never folded, and a green CI adds
no section. Set `REVIEW_SUMMARY_COLLAPSE_ENABLED=false` to keep every section
open, `REVIEW_SUMMARY_OPEN_SECTIONS` to a comma-separated list of sections
that should start expanded (`<details open>`: `changes-overview`,
`changed-files`, `risk-assessment`, `previous-findings`, `double-check`,
`what-checked`), or `REVIEW_SUMMARY_WALKTHROUGH_MAX_FILES` to omit the
**Changed Files** table with a one-line note when the pull request's changed
files (the total in **Changes Overview**, reviewed or not) exceed that limit.

A ribbon under the title answers the first questions without scrolling: what the
review posts (**Approve**, **Comment** or **Request changes**), how many open
findings block the merge, the open
findings by severity with the double-check, description-gap and security-scan
counts, whether tests were touched, whether this is a first review or a
follow-up, whether the PR is over the large-PR thresholds, and the first sentence
of what it does. The blocking number is the one in the check run's title and the
review body: all three read one list of the open findings. When findings are
open and none blocks it reads `none blocking`, as the check title does. When a
critical or high finding does not block, a **Not blocking** line counts those
findings by what keeps them from blocking, their confidence or the severity the
[blocking mode](https://github.com/devops-thiago/ThrillhouseBot#blocking-strictness)
blocks on, and states that mode's rule; each such row under **Key Findings**
says the same. A finding raised again by a later round is listed once, at the
grade of one of its two copies: the one that blocks under the configured mode,
else one whose grade is posted on the diff (any critical or high finding, and a
medium or low one above low confidence), else the more severe. So a medium
finding at low confidence that a later round raises again as low at higher
confidence is listed as low, with its thread, where the earlier round counted a
medium.
The ribbon costs no model call. An **Impact** line names the highest severity
still open, taken from the findings, not from a model's confidence score;
`REVIEW_SUMMARY_IMPACT_LINE_ENABLED=false` leaves it out. A review-time estimate
(`🕐 <15 min`, `🕐 15-30 min` or `🕐 30+ min`) is computed as
`2 + filesChanged + (additions + deletions) / 50 + openFindings * 2` minutes,
times `0.6` on a follow-up review; `REVIEW_SUMMARY_REVIEW_TIME_ENABLED=false`
leaves it out. `REVIEW_SUMMARY_RIBBON_ENABLED=false` leaves the whole ribbon out.

The ribbon also shows a **Review confidence** score from 1 to 5, with the one
reason that caps it; `REVIEW_CONFIDENCE_ENABLED=false` leaves it out. It is
computed from the review's own results, costs no model call and changes neither
the verdict nor the check run. The score is the lowest that any of these allows:

| What the review holds | Score |
|---|---|
| a critical finding open | 1 |
| a high finding open | 2 |
| a medium finding open | 3 |
| part of the diff not reviewed, earlier rounds unreadable, or an earlier finding unresolved but not listed | 3 |
| a failing CI check, when CI alone holds approval | 3 |
| a low finding open | 4 |
| findings that were not all verified | 4 |
| CI pending or unreadable, when CI alone holds approval | 4 |
| none of the above | 5 |

The score counts a finding by its severity alone, while the verdict also weighs
its confidence. When a critical or high finding caps the score and no finding of
that severity blocks, the line reads "a critical finding is open, not blocking";
the score and the marker stay the same.

Findings open since an earlier review count. CI counts only when it alone holds
approval, because that is the one summary rewritten when CI completes. The
rewrite changes only what CI says: a score lowered by anything else stays that
low. A coding agent reads the same score from a hidden marker, with or without
the ribbon:
`<!-- thrillhousebot:review-confidence v=1 score=3 max=5 reason=partial-coverage -->`.
It is the first such marker in the comment, and the commit it covers is the `head`
of the findings line described below. This score is not the `confidence` of a
finding.

The summary also has a short **Agent next steps** block near the top, under the
heading (or under the ribbon when there is one) and above the overview. It gives
the head SHA and whether it changed since the last edit, how many findings are
still open, the required checks that are not green yet, command hints for the
current situation, and a fixed **on this pull request** list of commands titled
with the bot's name: `/review`, `/summary`, `/help`, `resolved` versus
`/resolve`, and automatic reviews. It is built without a model call, so a coding
agent needs no repository AGENTS.md to act on it. When the findings line lists
open findings, the block points at that line instead of repeating file paths.
`REVIEW_AGENT_NEXT_STEPS_ENABLED=false` leaves it out. In that list, in the
summary footer and in the fixed replies and notices the bot writes itself, the
bot's name is `ThrillhouseBot` under the default logins. Otherwise it is the
first `GITHUB_BOT_LOGINS` slug with its first letter upper-cased
(`Acme-reviewer` for `acme-reviewer[bot]`). The summary and follow-up headings,
the check name, the outgoing webhook's `X-Thrillhousebot-*` headers, its
`bot.name` (`thrillhousebot`) and its User-Agent (`ThrillhouseBot/<version>`)
are the same on every installation, and a reply the model writes, such as an
answer to a question on a thread, can still call the bot `ThrillhouseBot`.

When a round closes findings, the summary lists them folded under **Closed this
round**: each title struck through with its file and line, whether it was
resolved or superseded, and the commit the round reviewed. That commit is where
the closure was checked, not necessarily the one that fixed it. A reason is shown
only when it is one of the bot's fixed sentences (a maintainer's `resolved`, the
suggested change landing, the code leaving the diff, the model reporting the
finding fixed on a file that changed); the model's own wording is not repeated.
The list covers the latest round only. `REVIEW_SUMMARY_CLOSED_LIST_ENABLED=false`
leaves it out.

`REVIEW_DIAGRAM_ENABLED=true` adds a small Mermaid diagram of the affected
control flow to the summary of a non-trivial change, shown folded. It is off by
default, because only the diagram's syntax and file paths are checked unless
`REVIEW_SUMMARY_VERIFICATION_ENABLED` is on. Whatever that setting, a diagram that
fails the bot's syntax checks is left out. They cover the common flowchart errors, so
a diagram of another type can still fail to render. A file path in the diagram is
removed when it names no file of the pull request or the repository and the pull
request's text, linked issues and patches do not mention it. No path is removed when
the repository tree cannot be read in full, or when the summary was recovered from an
answer that was cut off. The diagram adds a few output tokens to the summary call.

A large pull request that the review found clean gets a note in the summary that
points at `/review` and `/improve`. It applies when the review opened no inline
finding, no earlier finding is still open, and the PR changes at least
`REVIEW_LARGE_PR_NUDGE_MIN_FILES` files (default `20`) or
`REVIEW_LARGE_PR_NUDGE_MIN_CHANGED_LINES` lines (default `1000`); `0` turns that
threshold off. It makes no model call and does not change the verdict.
`REVIEW_LARGE_PR_NUDGE_ENABLED=false` turns it off.

A folded **Merge Risk** section under **Risk Assessment** gives a risk level
(`🔴 Critical`, `🟠 High`, `🟡 Medium` or `🟢 Low`), the affected path prefixes
with their file counts, the size of the change and the open findings, with no
model call. It is left out on a docs-only PR and when fewer files than
`REVIEW_SUMMARY_MERGE_RISK_MIN_FILES` (default `2`) changed, renames not counted.
`REVIEW_SUMMARY_MERGE_RISK_ENABLED=false` leaves it out.

The summary footer has a `[View session]` link to the review's dashboard session
and `Last reviewed commit: <sha>`. The link is built from `DASHBOARD_URL`. While
`DASHBOARD_URL` is unset (it defaults to `http://localhost:8080`) or names
another loopback host or the unspecified address (`0.0.0.0`, `::`), no session
link is posted anywhere: not in the footer, the check run's details link or the
notifications. The link may ask for a dashboard login.
`REVIEW_SUMMARY_DEEP_LINKS_ENABLED=false` leaves out both footer lines.

The bot's comments carry its icon in their headings and links to the
documentation site in their footers. The icon is an image hosted on
`devops-thiago.github.io`, so a reader's browser loads it from there.
`REVIEW_BRANDING_ICON_ENABLED=false` replaces it with plain text, and
`REVIEW_BRANDING_SITE_LINKS_ENABLED=false` drops the documentation links, for
example on a GitHub Enterprise Server with no internet access or for a
white-label deployment.

Each PR has one summary comment. The first round posts it; every later round
finds it by its `<!-- thrillhousebot:summary -->` marker (or, for a summary
posted before 0.7.0, by its heading) and replaces its body, so it always
describes the current head. A round that renders the same body makes no write.
If the summary was deleted, or GitHub does not let the bot edit it, the round
posts a new one. If the edit fails for another reason, such as a GitHub outage,
the old comment stays and the review of that round says that the summary could
not be updated for its head. GitHub keeps the edit history. Inline
findings and review bodies stay per round. When a follow-up round raises or closes
findings, its review body also carries new, resolved and still-open counts and names each closed finding
once, with no separate delta comment (`REVIEW_FOLLOW_UP_SUMMARY_ENABLED`, default
`true`). It also names the threads a
round posted for earlier "Things to double-check" items, and says how many new findings
went only under "Things to double-check". A review that raises findings while
earlier ones are open then lists the open ones under those counts. The review keeps its verdict;
a definite review refusal preserves the same outcome as a regular comment.

The comment also carries one hidden, machine-readable line listing the open
findings: `<!-- thrillhousebot:findings v=1 head=<sha> [...] -->`. `head` is the
commit that review covered: when it differs from the pull request's head, the
list is behind the latest push. Each entry gives the
finding's `key` (the one in its thread marker), `file`, `line`, `risk`,
`confidence`, `status` (`open`), `thread`, `hasSuggestion` and `carried` (open
since an earlier review), most severe first. `thread` is `true` when the review
opens an inline thread for the finding: it posts inline, its file is part of the
pull request and it is within the per-run comment cap. It is `false` for a
finding listed under "Things to double-check", on a file outside the pull
request, past the cap, or whose thread GitHub refused; the review body lists a
refused finding. The summary is written before the review posts, so the line
first holds the threads the review expects, and the bot edits it once the review
has posted if GitHub refused a thread or a refusal let a finding past the cap
take the freed slot. For a finding carried from an earlier review it is `true`
when the pull request carries the bot's thread for it. When the bot could not
tell (it could not read the pull request's inline comments, or read the first
1,000 of them without finding the thread), `thread` is `false` and the entry
ends with one more member, `"threadRead":false`. No other entry has that member:
`thread` is always `true` or `false`. A reader must pass over header attributes
and entry members it does not know: adding one keeps `v=1`, and only removing
one, renaming one or changing its type raises `v` (the rule is in
`docs/VERSIONING.md`). An empty list is `[]`.
The list stops at 100 entries or 16,000 characters, and `omitted=N` after `v=1`
counts the entries left out. It contains no model-written text.

The risk counts, Key Findings and "Things to double-check" cover the round's
new findings and every earlier finding still open, each listed once and marked
"open since an earlier review". Key Findings ranks both together by severity. A
finding leaves the summary once it is resolved, declined, cleared with
`@thrillhousebot resolved`, or its code leaves the diff. A later finding replaces
an open double-check item only when it is the same defect, and a thread posted
for the item replaces it whatever the two severities. A finding about one
config key does not replace an item about the key on the next row, but the same
key restated on its paired doc or code file does. The same test decides when a
double-check item is marked "Same issue as" an inline finding; location or a
few shared words are not enough. The verdict
is computed over the same open set, so an earlier CRITICAL still open keeps a
follow-up round at `REQUEST_CHANGES` under the configured strictness. When a
follow-up opens nothing new while earlier findings are open, its review body
leads with "No new issues in this revision, but N previous finding(s) remain
unresolved" and lists those N by `path:line` and title, most severe first, each
with a link to its review thread or a mark saying it has none. A list too long for
GitHub's comment limit says how many rows it left out. A round with no stored
response to read the findings from states only the count. When a first review or a
follow-up finds nothing, nothing is open and CI is green, but part of the diff was
not reviewed, its review body says that approval is held because the review is
partial, as the check run does, and names the files.

The Description vs. Implementation section appears only when the PR
description and the change disagree. A summary with model prose ("What this PR
does", per-file summaries) and no such section means the check ran and found
nothing; a counts-only summary means it did not run, and says why. Each gap
names what the description or a linked issue says. A gap that quotes the
description is dropped when the quoted words are not in it. A finding that
reports a mismatch with the description is named in the section by title and
location.

Such a finding sits on a line of code, but it is fixed by editing the
description. Once the description no longer holds the words the finding quotes
from it, any later review accepts the model's report that the finding is
resolved, even though the finding's file is unchanged and whichever review
raised it. At least one of those quoted passages must be two words or more, or
one name that runs words together such as `retryForever`. A single plain word,
or a passage with no letter or digit, is too short to show it was taken out, so
a finding that quotes only such passages still needs its file to change. A
maintainer's reply on its thread does not turn that fix into a decline. While
the description still holds any of the quoted passages, the finding stays open
and its status note says so. Once a maintainer has replied on its thread, the
review body also names what settles it, editing the description first (see
[Re-checking declines](#re-checking-declines)).

A finding counts as one about the description only when its title says what the
PR, or its description, title or body, states, says, claims or promises. Two of
them named together count too ("the PR title and description say"). Only the
words the finding quotes as the PR's are weighed. A finding about the
code, one with a suggested code change, and one rated high or critical still
need their file to change. A finding whose title says what the PR description
states but quotes words the description never held reads as fixed once the model
reports it resolved.

A gap stays listed on later rounds until one of these happens: the summary call
says what resolved it, the same gap is reported again, the quoted claim leaves
the description, or the PR stops linking the issue the gap names. On the head
the previous round reviewed, the summary call cannot resolve a gap, because
nothing it reads has changed. The exception is an edited title or description:
then the call may release a description gap (never a linked-issue gap), and a
gap saying the description omits something leaves once the edited text holds it.

A follow-up on the head the previous round reviewed also keeps that round's
overview where its own summary has none. When the summary call returns no
overview, or is skipped, cut or fails, the whole overview is carried, and a
banner says so and that only the counts are new. Otherwise the new summary keeps
each earlier file summary and the diagram that its answer leaves out.

### Re-checking declines

When a maintainer replies to a finding to decline it, the next review records
the finding justified. Only someone with write access to the repository can
decline a finding. Each review asks GitHub for the permission of the people who
replied or wrote a directive, once per person, and counts a reply as a
maintainer's only when the answer is write, maintain or admin. A reply from
anyone else, such as a pull request author without write access, is shown to
the model marked "no write access, context only" and declines nothing: if a
review still reports such a finding justified, the bot keeps it open and the
review body says
"Decline not accepted, finding kept open: …" with the two ways to keep the
decline (a reply on the thread from someone with write access, or their
`@thrillhousebot declined` comment). When GitHub cannot be asked, or the call
fails, nobody is confirmed for that review, so findings stay open and the next
review asks again.

A decline is a claim, though, and a correct finding
can be closed by a wrong rebuttal that names the very mechanism making the bug
real ("it only runs after the webhook is acked, so there's no race", on an
executor that starts a thread per event).

With `REVIEW_DECLINE_RECHECK_ENABLED=true` (the default), the bot traces the
stated reason against the code the review saw. When the reviewed diff plainly
contradicts it, the finding stays open for one more round with a note quoting
the claim and the contradicting line. The check is conservative:

- The maintainer is trusted by default. A reason about style, intent, accepted
  risk or priority, or one whose supporting code is not in the diff, is
  respected.
- It pushes back once. The re-check runs only while the thread has a single
  maintainer reply; a second reply always ends it.
- A re-opened finding is not posted again. It stays in Previous Findings
  Status and counts toward the verdict at its own severity.
- When the review keeps a finding open after a maintainer replied on its
  thread, the review body says why, while the decline re-check is enabled. A
  decline the re-check overturns reads "Decline re-checked against the code
  and not accepted: …" with the code (a line, or a comment that says the path
  runs concurrently) that refutes the reply. Otherwise the status note is
  quoted under "Reply on this finding's thread weighed, finding kept open:
  …", since the reply may decline the finding or acknowledge it. That note is
  the model's reason, or, when the model reported the finding resolved and the
  bot kept it open because its file is unchanged or its flagged code is still
  in the diff, the bot's reason. It ends with what settles the finding: "To
  settle it, change the code, reply `@thrillhousebot resolved` on its thread,
  or decline it on the PR conversation with
  `@thrillhousebot declined <path>:<line> — <title>` and the reason on the
  next line." For a finding about the PR description it names editing the
  description first. It does not ask for another reply on the thread: the
  review weighs that like the first. A finding nobody replied to, or whose
  status note is empty, gets no such note.

A follow-up round's model reports on the findings of the newest round that
raised any. A decline on a finding from an older round is weighed by the
approval backstop under the same one-push-back rule: a lone reply the reviewed
diff contradicts keeps the finding open, and so does a lone "this cannot run
concurrently" reply to a concurrency finding, because what makes a path
concurrent (a server that handles each request on its own thread, an executor
in another file) is rarely in the diff. Any other reply, or a second one,
stands: the finding is counted justified, its thread is resolved, and with
review learnings on the reply is offered to the store under the same rules as
any other decline.

Every older round's finding gets a status, so the summary's counts add up to
the findings carried in. One whose code left the diff is counted superseded,
and one cleared or declined from the PR conversation is counted resolved or
justified. One whose flagged line is still there is closed as resolved when
every line its suggestion adds is now an added line of the file beside the
flagged code, with at least one real line of code among them; otherwise it
stays open until a reply or a directive closes it.

A finding whose code left the diff, whose suggested fix landed, or that a
maintainer cleared is closed once, whichever review raised it. Its review thread
is resolved, the review body names it under the round's closed findings, and the
round records the close so later rounds neither name it nor count it again. A
clear wins over the code leaving the diff, so the thread still gets the reply
that records the clear.
None of these re-post the summary.

Set it to `false` to make a maintainer's reply final.

### Clearing a finding with no thread

A finding listed under "Things to double-check" has no review thread to reply
on, yet follow-up reviews keep it unresolved and it holds approval (`APPROVE`
becomes `COMMENT`). To close one, comment on the PR conversation:

```
@thrillhousebot resolved src/main/java/com/example/Widget.java:42 — Missing null check
```

The bot gives this comment, and the `declined` one described below, wherever it
lists an open finding that has no thread: at the end of the summary's "Things to
double-check" list when one of the listed findings has none (or in the Agent next
steps block when that is on), and once
in a review body that names a blocking finding with no thread, lists findings it
could not post on the diff, or lists earlier findings still open of which one
has no thread link. It gives it as well for an open finding whose thread it could
not look for (it could not read the pull request's inline comments, or there are
more than 1,000 of them), without saying that the finding has none. It names the
bot by the login the deployment answers to.

Closing a finding by mistake is worse than leaving it open, so the match is
strict, and an ambiguous comment leaves the finding held:

- **Write `@thrillhousebot resolved` as plain text.** `resolve` is a different
  command, and a mention alone does nothing. A question mark straight after the
  directive (`resolved?`) makes it a question; one later in the comment is fine.
  Directive words in backticks, in a fenced block or on a `>` quoted line are
  read as documentation and clear nothing.
- **Name the finding by its `path:line` and its title** (or its description when
  it has no title). Each "Things to double-check" row prints both, title first
  and then the locator, so copying the row is the reliable way. Naming only one
  clears nothing. The path is written from the repository root and matched
  whole, so `Widget.java:42` never closes `Widget.java:4`. The locator and title
  may be in backticks.
- **Hold write access.** The review confirms the author's permission on the
  repository with GitHub (write, maintain or admin). An `author_association` of
  `OWNER`, `MEMBER` or `COLLABORATOR` is needed first but is not enough: a
  member or collaborator with read or triage access clears nothing. Comments
  from fork authors, drive-by commenters and the bot itself are ignored, and so
  is every directive in a review that could not reach GitHub for the answer.
- **Quoted text never counts.** Blockquotes and fenced code are dropped before
  matching, so a *Quote reply* of the summary names nothing.

One comment may name several findings; each is matched on its own. A finding
with neither title nor description cannot be named, so fix it or reply on its
thread if it has one. The next review records a named finding resolved.

While the finding's file, and any other changed file its text names, is
unchanged since the round that raised it, a later review does not raise the same
defect again, even worded differently. After a change to one of them, or when
the bot cannot tell whether the finding's file changed (a force push, for
example), the finding can be raised again. A comment covers only what was on the
pull request when it was written: if the finding comes back after a change,
clear it again with a new comment. That includes a finding posted after your
comment by a review that was already running when you wrote it. Editing an old
comment does not count, since it keeps its date.

The bot replies at once, and answers each directive in the comment:

| The directive names | The reply |
|---|---|
| An open finding, by `path:line` and title | Says what the next review will do with it |
| The `path:line` of an open finding, with another title | Shows the directive to paste, with the title on record and, for `declined`, a line for the reason. When the comment already matched the finding at that line, it says that the title is not on record there |
| A range of lines, such as `Widget.java:42-45` | Says that a range is not matched. When the first line has a finding, shows the directive with that line alone; otherwise the directives for the open findings in the file. A finding in the range that is no longer open is listed with its status |
| A finding that is no longer open | Says so, with its status: fixed or cleared, declined, its code left the diff, or raised again as another finding |
| A file on record, but no finding at that line | Says so, and shows the directives for the open findings in that file |
| Nothing on record, or no `path:line` | Says so. For `declined`, it adds that the lines below the directive are its reason |

When a directive names nothing that is open, the reply also shows the directives
for the other open findings, or points to the summary comment when there are more
than five. The directives it shows are in code blocks, so a *Quote reply* of it
clears nothing. The line for the reason, pasted as shown, counts as no reason.
When the bot could not read its stored findings, the reply says that instead of
what matched.

Each directive starts with the mention. A comment that is only a mention and a
list of `resolved` or `declined` items, each with a `path:line`, holds no
directive, so the reply shows the form and the directives for the findings the
items name. With any other text beside the list, or an item that ends in a
question mark, the comment is a question and gets a generated answer, for which
the bot is given the open findings the comment names by `path:line`.

When the line of a `resolved` directive has no `path:line`, the first other line
of its text that gives one is answered in its place. Of the other lines around
a directive, the reply answers only these:

- One that opens with the `path:line` of an open finding the comment did not
  match: the reply shows the directive for that finding. Below a `declined`
  directive, it says that the line was read as part of the reason.
- In a `resolved` comment, one that names a finding no longer open by `path:line`
  and title: the reply lists it with its status.

A title also matches as the summary comment's source holds it (`&#96;` for a backtick,
`&lt;` for `<`, `\|` for `|`), so text copied through the API names its finding.

**On a finding's own review thread**, reply `@thrillhousebot resolved` (the
`path:line` and title are optional there, since the thread names the finding).
The bot resolves the thread straight away and replies with a fixed
acknowledgement, not a generated answer; if GitHub does not confirm the
resolution, the reply says the next review closes the finding instead. The next
review records the finding resolved either way. The same write-access rule
applies, and a reply whose `path:line` is not that finding's own (another file,
or another line of the same file) closes nothing on that thread.

The bot answers the directive when it sees it, from its stored findings, and
clears nothing itself: the next review does. With no finding stored for the pull
request, the reply says what that review will evaluate, and shows the format when
the directive has no `path:line`.

**Conversation read limit.** A review reads at most 1000 PR conversation
comments (10 pages of 100). GitHub returns them oldest first, so on a longer PR
the newest comments are the ones left unread, and a directive among them does
nothing that round. The bot logs a warning when it hits the limit; push a commit
to re-review, or reply on the finding's thread if it has one.

### Declining a finding with no thread

Declining says "this is fine, and here is why". On a review thread it is the
maintainer's reply. For a finding with no thread, write it on the PR
conversation: the directive line names the finding and the lines below it give
the reason. The directive may wrap once, before or after `declined`; the line
carrying the `path:line` and title still belongs to the directive.

```
@thrillhousebot declined src/main/java/com/example/Widget.java:42 — Missing null check

The value is validated two frames up, in `RequestGuard`, and this helper is
private to that path.
```

The same comment also declines a finding that has a thread, when the review
keeps that finding open after a reply there. The review body's note on such a
finding names this comment among the ways to settle it (see
[Re-checking declines](#re-checking-declines)).

`@thrillhousebot declined` replied on a finding's own thread does not settle the
finding by itself. While the finding is open, the next review weighs the reply
as the maintainer's answer, and the summary still counts a finding it keeps
open. The bot answers with a fixed acknowledgement that says so and shows the
form to post on the PR conversation, never with a generated answer. When the
finding was raised again on a newer thread, the answer says to reply there,
since the finding's status follows the replies on that thread. On a thread that
is not one of the review's findings, it says there is nothing to decline.

The word is `declined`, not `decline`. All the rules for `resolved` apply
unchanged: plain-text directive, both locator and title, write access, quoted
blocks dropped, `declined?` declines nothing, an ambiguous naming holds the
finding, and the conversation read limit applies.

The next review records the named finding justified, unless the reviewed code
plainly contradicts the reason; then the finding stays open for one more round
with the same note a thread re-check writes. Fenced code, blockquotes and inline
code inside the reason are quoted material, not the maintainer's claim, and the
directive line is never read as the reason. With several directives in one
comment, each reason runs to the next directive. A directive with no reason is
still a decline and is recorded as is. Unlike `resolved`, a `declined` comment
says the finding is wrong, so it also covers the same finding (same file, line
and title) raised again later, whatever was pushed since.

A second `declined` comment naming the same finding always wins and is recorded
justified with no further check, as a second thread reply is.
`REVIEW_DECLINE_RECHECK_ENABLED=false` makes the first comment final. The bot
acknowledges the directive the same way it acknowledges `resolved`.

### Files whose content is withheld

Some files hold credentials as their whole content. For a file on
`REVIEW_WITHHELD_FILES` the model gets the path, the change type and the line
counts, with a note that the content was left out. Nothing else of the file is
sent: not in a review, its verification or its summary, not in `/describe`,
`/changelog`, `/add-docs`, `/improve`, `/generate-tests` or `/fix`, and not in a
reply on a thread or to a mention. The file is not read at the head commit for a
prompt either, also when the pull request does not change it. One thing is still
used: the names of the configuration keys its added lines assign, never their
values, to look up the keys' definitions in other files.

The default list is `.env`, `.env.*`, `.npmrc`, `.netrc`, `.pypirc`, `id_rsa`,
`id_dsa`, `id_ecdsa`, `id_ed25519`, `*.key`, `*.p12`, `*.pfx` and `*.jks`, at any
depth and in any case (`.ENV`, `server.KEY`). Files named `.env.example`,
`.env.sample` and `.env.template` are always reviewed. `*.pem` is not on the
list, because it often holds a public certificate. A renamed file is withheld
when its old or its new name is on the list, and is then not read under either
name. Setting `REVIEW_WITHHELD_FILES` replaces the list, an empty value sends
every file as before, and a repository can add patterns under
`review.withheld-files` (see
[Repository configuration](https://github.com/devops-thiago/ThrillhouseBot#repository-configuration)).

The bot checks these files itself, with the secret scan on or off:

| Rule | Matches | Risk |
|---|---|---|
| Key file added | a file named `id_rsa`, `id_dsa`, `id_ecdsa` or `id_ed25519`, or ending in `.key`, `.p12`, `.pfx` or `.jks`, that the pull request adds, or renames or copies from a name that is none of these | high |
| Credential in a settings file | an added line of a withheld file that writes out a credential, read as the review reads one to avoid repeating it (below) | high |

These two rules raise one finding for a file at most. It shows no value, not
even a redacted one. The key file rule goes by the name alone, so decline its
finding for a test key or a store of public certificates (`@thrillhousebot
declined` on the thread). An `.npmrc` that holds only a registry address, a
`.env` whose values are references such as `${API_TOKEN}`, and a removed file
raise nothing.

With `REVIEW_SECRET_SCAN_ENABLED` on the scan reads these files too. On a
withheld file its finding names the rule only (`Security scan: hardcoded GitHub
token`), with no first characters, length or key name. The fixed rule then stays
quiet about the lines the scan reports and still reports a credential on a line
it does not. `thrillhousebot:allow-secret` and
`REVIEW_SECURITY_SCAN_SKIPPED_FILES` apply as they do to the scan, and a finding
is followed across rounds, closed and declined like a scan finding.

The summary's scope note names every withheld file, in up to three groups:

- checked by the fixed rules;
- not checked, because GitHub gave no diff content for it (a binary key store
  that is changed or copied, a file too large to show). Nothing read such a
  file, so the review does not approve, as for any file without diff content.
  GitHub reports a file whose mode alone changed the same way as one whose
  content changed with no diff, so that holds the approval too, unless the file
  is empty;
- not checked, because `REVIEW_SECURITY_SCAN_SKIPPED_FILES` lists it. This does
  not hold the approval.

A pull request that changes only withheld files is reviewed without any model
call and is not approved, since no model read anything. What an earlier review
stored or posted about a withheld file, which may quote it if the file was not
on the list then, is given to the model as the finding's place and, for a
finding of these rules or the scan, the rule's name.

When a repository's `.github/thrillhousebot.yml` cannot be read or parsed, or is
over 1 MB, the `review.withheld-files` list read last for that repository is
used. With none read since the bot started, the deployment's list alone applies
and the scope note says so. Only a config file that is really absent ends the
list.

A reply on a review thread lists the pull request's files first, to know a
withheld file under a name a rename gave it. When that listing fails the reply
is written without the thread's code and says so, and `/fix` asks to be run
again.

### Security scan

`REVIEW_SECRET_SCAN_ENABLED` and `REVIEW_IAC_SCAN_ENABLED` turn on a scan of the
lines a pull request adds, for leaked credentials and risky
infrastructure-as-code settings. It is a fixed list of regular expressions: no
model call, no extra dependency, and the same input always gives the same
findings. Both halves are off by default, because each adds findings that can
request changes. Linter and Code Scanning annotations are a separate opt-in,
the [static-analysis context](#static-analysis-context)
([#34](https://github.com/devops-thiago/ThrillhouseBot/issues/34)).

Secret rules (high confidence):

| Rule | Matches | Risk |
|---|---|---|
| AWS access key ID | `AKIA`/`ASIA`/`ABIA`/`ACCA` + 16 characters | critical |
| GitHub token | `ghp_`, `gho_`, `ghu_`, `ghs_`, `ghr_` tokens and `github_pat_` fine-grained tokens | critical |
| Slack token | `xoxb-`, `xoxp-`, `xoxa-`, `xoxo-`, `xoxs-`, `xoxr-` tokens | critical |
| Google API key | `AIza` + 35 characters | critical |
| Stripe live key | `sk_live_` / `rk_live_` keys (test keys are ignored) | critical |
| Private key | a PEM `BEGIN … PRIVATE KEY` header followed by a key body (a header alone is code that parses keys) | critical |
| JSON Web Token | three base64url segments whose first two start `eyJ` | high |
| Credential assignment | a quoted literal assigned to a key named like `password`, `secret`, `token`, `api_key`, `access_key`, `private_key` or `client_secret`, with `=`, `:`, `:=` or `=>`, including typed and array declarations (C `char API_TOKEN[] =`, Rust `const API_TOKEN: &str =`, Zig `const api_token: []const u8 =`, TypeScript, Kotlin, Scala, Swift and Python `apiToken: String =`, Go `var apiToken string =`). The literal must have at least 8 characters, a non-letter, two character classes and entropy at or above `REVIEW_SECRET_SCAN_ENTROPY_THRESHOLD`, and must not be a URL, a path or an identifier such as `DB_PASSWORD` | high |

IaC rules (high confidence):

| Rule | Files | Matches | Risk |
|---|---|---|---|
| Admin port open to the internet | `.tf`, `.yaml`/`.yml`, `.json` | an ingress rule admitting `0.0.0.0/0` or `::/0` to port 22, 23, 3389, 5985 or 5986, to a range containing one, or to every protocol | high |
| S3 bucket made public | `.tf`, `.yaml`/`.yml`, `.json` | a `public-read`/`public-read-write` ACL (`AccessControl: PublicRead…`), or a Block Public Access setting set to `false` | high |
| IAM wildcard | `.tf`, `.yaml`/`.yml`, `.json` | `Action: "*"` with `Resource: "*"` in the same statement and no `Effect: Deny`; a `"*"` anywhere in a valid one-line list counts, with no element-count or element-width limit; scalar wildcards allow trailing Terraform `#`/`//` and whitespace-separated YAML `#` comments | high |
| Privileged container | `.yaml`/`.yml`, `.json` | `privileged: true` (in YAML also `yes`, `on`, `y`, any case) | high |
| Host namespace | `.yaml`/`.yml`, `.json` | `hostNetwork`, `hostPID` or `hostIPC` set to `true` (in YAML also `yes`, `on`, `y`) | high |
| Final stage runs as root | Dockerfiles | `USER root` (or `0`) with no later `FROM` or `USER`, in a new file or in a last hunk that reaches the end of the file | medium |
| Storage encryption off | `.tf` | `encrypted = false` or `storage_encrypted = false` | medium |

**A review does not repeat a credential, with the scan on or off.** Before a
review is stored and posted, the credentials its diff holds are replaced in the
findings, the notes on earlier findings and the summary by their first
characters and length (`[redacted: ghp_…, 40 chars]`). This covers more than the
secret rules above, because a match here raises no finding: also a value without
quotes assigned to a credential-named key (`.env`, `.npmrc`, YAML, properties,
shell scripts), the `password` entry of a `.netrc` file, the password in a URL
(`postgres://app:<password>@db/orders`) and npm tokens. References and
placeholders stay as they are, and so does a line under
`thrillhousebot:allow-secret`. A replacement that repeats such a line is not
offered as a committable suggestion. A credential in a form none of these
patterns know can still be quoted, and so can one that reads as a name or a word
(`password: production`) outside `.env`, `.npmrc`, `.netrc` and properties
files, or one that is a word with a mark in the middle of one line of JSON. In
those four kinds of file the value of a credential-named key is hidden even when
it is a plain word. The exception is a properties file named like one of
translated messages (`messages.properties`, `login_de.properties`), where a
plain word stays visible; translated messages under any other name are hidden
like settings. Files matching `REVIEW_SECURITY_SCAN_SKIPPED_FILES` raise no
finding, but their credentials are hidden too. A URL password that is a plain
word is hidden in the URL and stays visible elsewhere in the text. Replies to
commands such as `/improve` are not covered.

A Dockerfile is a file named `Dockerfile` or `Containerfile`, alone, with a
part before or after a dot (`prod.Dockerfile`, `Dockerfile.prod`), or with a
qualifier joined by `-` or `_` (`Dockerfile-prod`, `prod_Dockerfile`), but not
one ending in a documentation extension such as `.md`.

A rule that needs context (a firewall rule's direction and port, an IAM
statement's resource, what follows a `USER`) reads it from the same hunk. When
the context is not in the patch the rule does not fire, and the model review
still covers the line.

**What is skipped.** Files the review ignores (the deployment list and the
repository's `review.ignored-files`), files matching
`REVIEW_SECURITY_SCAN_SKIPPED_FILES`, files GitHub sends no patch for, comment
lines for the IaC rules, and placeholder values: anything containing `example`,
`sample`, `dummy`, `placeholder`, `changeme`, `redacted`, `your_`/`your-`,
`fake`, `xxxx`, `****`, `<`/`>`, `${`, `{{`, `$(`, `%s` or an ellipsis, a run of
six identical characters, and for assignments any value starting with `$` or
written as a Windows `%VAR%` reference, a
regular expression (a value holding `(?`, a character-class range such as
`[A-Z0-9]` or an escape such as `\d`, with at least a quarter of its characters
regex syntax), and sample text quoted inside another complete string, including
the explicit prose leaders `before`, `text before` or `prefix` before the
credential name in a raw list or a `List.of`, `Set.of`, `Arrays.asList` or
`Stream.of` builder, and a string
assigned to a fixture/sample/example-named variable
(`String fixture = "prefix client_secret: 'abc…'";`). New sample forms require
a bare key or one of those prose leaders and whitespace only after the
assignment inside the string, and a standalone literal/factory or simple
fixture/sample/example-named assignment or collection declaration. Unknown outer
calls, other assignment targets, expressions and additional statements on the
same line, including preceding comma-separated sibling entries, remain scanned;
closing delimiters and further quoted inputs are
allowed. Unknown prefixes and trailing command text
stay scanned even with a sample-named variable. Other calls, including
`Map.of` and `fixtures.add`, retain scanning for prefixed strings because
their values can be executable command text. An assignment in a
direct or assigned command string, or a prefixed execution call such as
`Runtime.exec("export API_KEY='…'")`, is still reported. Bare command strings
written as list elements can read exactly like samples, as before. Known
token formats are reported wherever they appear. To
accept a line, put `thrillhousebot:allow-secret` (or `thrillhousebot:allow-iac`)
in a comment on that line or the line above; above is the only place a
Dockerfile instruction can take one. JSON cannot hold a comment, so put such a
JSON file in the skipped globs. Anyone who can push to the pull request can
write the marker, so the summary's review scope note counts the lines it
exempts and names them by `path:line` and marker (never by content): the first
30 are named and the rest are given as a count. Check that each one is
deliberate.

IAM list elements use their file format: YAML ARN/URL slashes, non-whitespace
`#` fragments, and quotes or parentheses inside plain scalars do not start
comments or expressions. Nested or tagged stars do not prove a literal wildcard.
Block-comment trivia belongs to Terraform, and an unclosed comment proves no
wildcard.

**The secret is never repeated.** A secret finding shows only the value's first
characters and its length: the four-character provider prefix for a known
format (`ghp_…, 40 chars`), at most one character in four for a generic value.
It carries no quoted code, so the inline comment, check run, notification,
stored session and dashboard never hold the value, and logs carry only counts.
Every verbatim copy of a matched value in the same review's model findings,
status notes and summary is replaced with the redacted form. Those texts also
have any secret-looking quoted literal redacted when its line assigns it to a
credential-named key through the first `=` or `:` after the name, whatever sits
between (`static API_TOKEN: Lazy<&str> = Lazy::new(|| "…")`), as long as the
literal passes the same placeholder, identifier and entropy checks. A
declaration with no `=` or `:` before the literal (Kotlin
`val apiToken by lazy { "…" }`), a fragment or an altered copy is not covered.
Treat a reported credential as leaked even after it is removed from the branch:
it is still in the git history.

**How scan findings join the review.** They are added after the verifier and
severity calibration, so no model re-grades them, and they are never marked
unverified. A model finding in the same file is dropped as a duplicate in these
cases:

- It is within three lines and reports the same defect: the same title by the
  deduplicator's measure, or a title using two of the rule's words.
- For a secret, it sits on the matched line and its title uses one of the
  rule's words.
- For a generic secret assigned to a distinctive name (`apiToken`,
  `SCHEDULER_API_TOKEN`), its title makes a secret claim and its text names
  that identifier, at any distance. A finding in a documentation or
  configuration file of the same pull request that names the identifier with a
  credential word, or names the environment key it stands in for with a
  credential claim in its title, is dropped the same way.
- For an IaC rule, it is within three lines and its title uses a word that
  names that rule's defect (`root`, `privileged`,
  `hostNetwork`/`hostPID`/`hostIPC`, `SSH`/`RDP`/`WinRM`/`Telnet`, `public`,
  `wildcard`/`administrator`, `encryption`/`encrypted`/`unencrypted`) and no
  word naming a neighbouring defect (`filesystem`, `read-only`, `writable`,
  `root-owned`, `subnet`).

A title that only names a key (`PAYMENT_API_KEY is never read`) is a different
defect and is kept. Nearby detections are indexed by file and line; distant
secret duplicates are looked up by the identifiers their text names.

An
environment key aliases a secret only when its fallback expression reads that
secret's simple identifier, or a comment directly above the declaration names
the key. SQL/Lua `--` and HTML/XML/SVG `<!--` comments are recognized in
those file types, along with `//`, `#`, `/*` and `*` comment lines. INI and
systemd unit files accept `;`, including unit drop-in `.conf` files under
`name.service.d/` or `service.d/` (and the other unit types); an arbitrary
`.conf` extension does not establish this syntax. Properties files accept `!`.
A complete standalone Python triple-quoted string (plain, raw or Unicode)
may document the next declaration, with only whitespace or a trailing `#`
comment after its closing delimiter. Assigned, concatenated or unclosed
strings and Java operators do not supply aliases. A different call argument
does not tie the key to the secret.

**Grades.** Every scan finding is high confidence, so none carries the "verify
before acting" note: a match settles whether the pattern is on the line. The
risk is the rule's, from the tables above. A final stage running as root is
medium, the grade the review gives the same defect when the model raises it: a
container that starts as root breaks nothing by itself, but a compromise of it
starts with root. Medium never requests changes under any strictness, so it
informs the verdict without deciding it. Under `balanced` strictness a critical
or high scan finding requests changes on its own.

**Model secret findings on a stand-in.** Whether or not the scan is on, a model
finding that reports a secret is dropped when the lines it stands on assign
every credential-named key an interpolation (`${VAR}`, `$VAR`, `%VAR%`, `$(…)`,
`{{ … }}`, `${{ secrets.VAR }}`) or a placeholder (the list under "What is
skipped"), and no scan rule matches them. Angle brackets mark a placeholder
there only when no letter or digit stands outside them (`<API_TOKEN>`).
`ENV API_TOKEN=${API_TOKEN}` names
where a credential comes from, and `API_TOKEN=changeme` in a sample stands in
for one. A finding is read on its own file only: one on a file the pull request
removes, or on a path no changed file has, is kept, and so is one raised on the
lines the pull request removes, such as one quoting a written-out value the
change replaced. Every finding on a workflow that `pull_request_target` or
`workflow_run` can start is kept, since such a run can hand the repository's
secrets to a pull request's code. The lines read are:

- the finding's own line and the lines its suggestion quotes;
- in a Dockerfile, the whole instructions they belong to, and the later
  instructions of the stage that name a build argument declared with no value
  (`ARG API_TOKEN`) or a key an `ENV` or `ARG` instruction copies it into. The
  same goes for a later stage built on that one (`FROM base`), which keeps what
  its `ENV` instructions set, and for one that declares the argument again, with
  or without a default;
- in YAML, the lines below an `env:` key with no value, with the `run:` values
  of the step, job or workflow that key sets them for, and the value of a `run:`
  key. A step that runs an action (`uses:`) passes the entries to it, so the
  finding is kept.

When those lines run past what the diff shows, the file is read at the head
commit; when it cannot be read, the finding is kept. The screen spends at most
128 KB on one file in a review. Each line counts twice, once when it is parsed
and once when it is judged, up to 1000 characters each time, so about 64 KB of
lines are read. A file is read whole for a copied variable only up to 512 KB.
Past either limit, the finding is kept.

A finding reports a secret when its title
uses a secret word ("token", "password", "hardcoded" and the like), or when its
description uses two and its title names a key its own line assigns. A title
that names a key another of those lines assigns or a variable they copy, or that
uses a secret word while the finding's own line assigns no credential-named key
(a bare `ARG`, an `env:` key), must also say the value is baked, persisted,
exported, injected, exposed, leaked, hardcoded, committed or embedded. The
finding is kept when any of these holds:

- one of those lines writes out a value that reads as a credential under any
  key, whatever marks it holds (a value made only of lower-case words and
  numbers, such as an image reference or a host and port, or an ARN, does not
  read as one);
- one of them runs a command that uses the key, such as a `RUN` or `run:` line
  naming it, or hands it to an action, as a `with:` input naming it does;
- one of them builds another value on the build argument instead of copying it,
  as `ENV AUTH="Bearer $API_TOKEN"` does;
- one beyond the finding's own line takes a credential's value from a source the
  screen does not read, such as a workflow input (`${{ inputs.api_token }}`),
  another step's output, a template or a command;
- a line of the file gives the copied variable a written-out value.

For the last one, the file is read at the head commit when the diff does not show all of it,
and when it cannot be read there, only the lines the diff shows are checked.

An open finding from an earlier review is held to the same rule on every later
review. When it matches, it is closed as `resolved` with that reason, its review
thread is resolved, and the counts drop; it is not closed or counted again. A
finding a maintainer replied to on its thread, cleared or declined keeps the
state that gives it; here a reply or directive from anyone whose association
could give them write access counts even when the bot could not confirm it, and
nothing is closed this way when the review threads could not all be read. A
clear or decline in the PR conversation counts only when the review read it: one
past the conversation read limit, or in a conversation that could not be read,
does not stop the close. More conditions apply to such a finding: no line it
reads, its own included, may give a credential a value from a command or an
expression the screen does not follow, such as `${{ inputs.X }}`; its line is
read only when its file is unchanged since the review that raised it, or when
the lines its suggestion quotes stand once in the file, on that line, and never
when it was raised on lines the pull request removes; and, in any file, every
variable those lines copy must be declared above the copy, with every line from
the top of the file down to the copy readable in the diff or at the head commit.
In any file other than a Dockerfile, where a value written below the copy can
still be the one used (a workflow's keys come in any order, and a later
definition wins in a properties file), the whole file must be readable once
those lines copy any variable, a secret included. A value read from a `${{
secrets.X }}` or `${{ vars.X }}` reference needs no declaration; one read from
`${{ env.X }}` copies `X` and needs one. A file larger than the part of a file
the screen judges keeps such a finding open whenever either condition needs the
whole of it.

**Later rounds.** A scan finding an earlier round raised is not posted again. It
stays `unresolved` while the pattern is still on an added line, and becomes
`resolved` once the line is gone or carries the allow marker. A declined scan
finding stays declined: once a round has recorded the decline `justified`, the
finding is not raised again while the rule matches the same content (same file,
title and anchor, and for a secret the same line). A secret finding ends with a
hidden `thrillhousebot:scan-content` marker holding the first eight hex digits
of an HMAC-SHA-256 of the flagged line (for a private key, its block), keyed
from `GITHUB_PRIVATE_KEY`, which is how a later round tells a new value with
the same prefix and length from the declined one. The key means a reader of the
pull request cannot test a guessed value against the marker. The same App
private key gives the same marker across rounds and restarts; replacing it
makes each declined secret finding come back once, and the next decline stores
the new marker. A GitHub App can hold several private keys; instances that
share a database must be given the same one, for the same reason. Before 0.10.0
the marker was keyed from `GITHUB_WEBHOOK_SECRET`. A decline recorded under
such a marker keeps matching its line while the webhook secret stays the same.
From 0.10.0 the marker also names the scheme it was made under (`v2:` before the
digits), and a stored marker is compared only under the scheme it names. The
marker of 0.7.0 was not keyed, so anyone could compute it for a line of their
choosing; it is no longer compared, and a secret finding declined on 0.7.0 comes
back once. Those older markers stay in the comments they were posted in, and a
short webhook secret can be guessed from them, so replace a short one (see
"Startup checks" below). A new
value, or any other change to the line apart from leading and trailing
whitespace, is raised again. A secret finding declined
before 0.7.0 has no fingerprint, so its decline holds only until the head moves;
it is then raised once more, with the marker.

### CI-failure context

`REVIEW_CI_CONTEXT_ENABLED=true` gives the review the checks that had already
failed on the head commit when it started, so a finding can name the test or
build step the change breaks. The checks come from the CI gate's own read (with
`REVIEW_CI_GATING=off` that read is still made for this, and never holds
approval). For each failing check, required or not, the prompt gets its name,
conclusion, output title and summary, and up to eight annotations from one page,
failures first; the runner's own notices on the workflow (a deprecated Node.js
version, a cache miss) are left out. Five checks are described in full and any
others by name. A failed GitHub Actions job's annotations rarely name the test
(they say "Process completed with exit code 1"), so the log of up to two failing
jobs is read and the lines that name a failed test (Surefire, Gradle, TAP and
`node --test`, Jest, Vitest, pytest, unittest, `go test`, `cargo test`,
`dotnet test`, ScalaTest, munit, CTest, Zig, RSpec) are listed, up to ten per job.
`REVIEW_CI_CONTEXT_INCLUDE_LOGS=true` also adds the last 30 lines of those logs.
The extra cost is one annotations request per detailed check that has
annotations, plus one log download per failing Actions job (at most two). Job
logs use the `Actions: Read` permission the app already has.

Check output is written by the PR's own code, so it is handled like the PR
description: ANSI codes and control and bidi characters are stripped, each field
is clipped, and the list sits inside the untrusted-data fence. The model is told
to use a failure to find the changed line that causes it, to name the failing
test in the finding that explains it, to quote the failure it relied on, and not
to report a failure the diff does not explain. The summary's overview then
says, for each failing check, which open finding explains it, or states the
failure alone. That sentence is computed rather than written by the model: a
finding explains a check when it names the check or one of the failing tests
listed for it, and findings still open from earlier reviews count. A finding
that names the test to say the failure is reported separately does not explain
it, and neither does one that uses a word such as "passes" without saying that
anything fails; only such a word inside the test's own name, written as one
identifier like `test_pass_through_quota`, is not counted. Each failing test is
tied to the one finding that names it; a test that more than one finding names
is tied to none of them. Two entries with the same file, title and description
are one finding.

Checks still running add only a count next to a failure. An automatic review
usually starts before CI finishes, so the review call often sees no failure.
When a check was still running at the start, or no check had appeared yet,
the head's check runs are read once more after the model call. A check that
has failed by then is added before the summary is rendered: the overview's sentence names it
and the open findings that cite it, and a finding that cites it is raised from
low to medium confidence. A CI failure after the review is posted does not start
a new one; comment `/review` to get a review whose findings see it.

### Static-analysis context

`REVIEW_STATIC_ANALYSIS_ENABLED=true` gives the review the annotations that
completed checks attached to the files the PR changes. GitHub publishes Code
Scanning alerts on a pull request as annotations of a check run named after the
tool (such as "CodeQL"). That check passes unless an alert reaches its failure
threshold, so the CI-failure context, which reads only failing checks, usually
never sees them. Linters that annotate (ESLint, Checkstyle, reviewdog and the
like) are covered the same way. With `REVIEW_CI_CONTEXT_ENABLED` on, a failing
check run whose annotations the CI-failure section already reads (one of the
five it describes in full) is not repeated here; every other failing run, and
all of them with that context off, is kept.

The checks come from the CI gate's own read (with `REVIEW_CI_GATING=off` that
read is still made for this, and never holds approval). For up to five completed
checks that report annotations, other apps before GitHub Actions jobs (a passing
job often carries only the runner's notices), one page of annotations is read.
Only those on a reviewable changed file are kept, up to ten per check, failures
first, less an Actions job's runner notices on the workflow, so an alert on a
file the PR does not touch never reaches the prompt.
`REVIEW_STATIC_ANALYSIS_MAX_CHARS` caps the section (500 to 20000, default
3000). The extra cost is one annotations request per annotated check (at most
five), and the `Checks: Read` permission the app already has covers it: no new
permission.

Tool output can quote the PR's code, so it is handled like check output: control
and bidi characters are stripped, each field is clipped, and the list sits
inside the untrusted-data fence. The model is told to use an annotation only to
find a defect the changed code itself shows, to argue the finding from that
code (naming the tool as attribution at most, never one that is not in the
list), and not to repeat a style remark the tool already reports. Only the review call gets the section, and the
verifier does not see it, so a finding raised from it stands on the diff. A
review that starts before the analysis finishes sees nothing from it; comment
`/review` once the checks are done.

### Linked-issue context

`REVIEW_TICKET_CONTEXT_ENABLED=true` gives the review the issue the PR says it
implements. Issues are read from GitHub Issues through a provider interface
(`REVIEW_TICKET_CONTEXT_PROVIDER`), so another tracker can be added later. Links
are taken in this order:

1. Closing keywords in the PR body (`Closes #57`, `fixes owner/repo#57`,
   `resolves https://github.com/owner/repo/issues/57`), in order. An issue URL
   counts only on the configured GitHub web address (`GITHUB_URL`,
   `https://github.com` by default). Code spans, fenced blocks and HTML
   comments are skipped, so a template's commented-out `Closes #` is not a
   link. GitHub records these links only when the base is the default branch,
   so for a PR into a release branch the body is the only source.
2. GitHub's closing references for the PR (one GraphQL read), which add issues
   linked from the Development panel.
3. The head branch name (`issue-57`, `fix/57-short-name`), only with
   `REVIEW_TICKET_CONTEXT_FROM_BRANCH=true` and only when the first two link
   nothing.

Only issues in the PR's own repository are read. Pull requests, the PR's own
number and missing or unreadable issues are skipped. At most
`REVIEW_TICKET_CONTEXT_MAX_ISSUES` issues are used, and a review makes at most
ten issue reads plus the one GraphQL read. The issue is never modified. Reading
uses the `Issues` permission the app already has.

For each issue the prompt gets its title, acceptance criteria and body. The
criteria are the list items under a heading such as "Acceptance criteria" or
"Definition of done", or else the issue's task-list items, leaving out an issue
form's code-of-conduct checkbox. Issue text is stripped of control, ANSI and
bidi characters, lines are clipped, each issue gets an equal share of
`REVIEW_TICKET_CONTEXT_MAX_CHARS` with criteria ahead of the body, and the
section sits inside the untrusted-data fence.

The review call reads the issue as intent: a changed line that contradicts a
criterion is a finding and must quote it, but work the diff does not contain is
not. The summary call checks each criterion against the PR description, the
list of changed files and the findings, and lists the ones the change shows it does
not address under Description vs. Implementation, each starting with
`Linked issue #N:`. A missing criterion is a question of scope, so it never
becomes a finding or changes the verdict. The summary call does not see the
diff, so it reports only what it can show (a file the criterion names that the
change never touches, or a description that defers it). An entry naming an
issue the PR does not link is rewritten to the linked one. When this section is
present, the bug-fix efficacy check uses it instead of reading the issue again.

A criterion that an earlier pull request already met looks unmet to the summary
call, since no changed file touches it. When the PR description states such a
criterion in a paragraph or list item, says it is already met ("already",
"shipped", "existing code", "is met") with no negation earlier in that clause,
and cites the code as `path:line` or as a
`Type.member` code span (a method or a test), the bot checks each citation
against the repository: the file must exist, must not be added or renamed by
the pull request, and the cited line or member must not be one the pull request
adds. When every citation passes, the criterion moves from Description vs.
Implementation to a "Met by existing code" section that lists what was cited.
Text inside a fenced code block, a blockquote or an HTML comment is not read as
a claim. A criterion with no citation, a citation that cannot be found, or a
repository that cannot be read keeps the entry listed.

### Review learnings

`REVIEW_LEARNINGS_ENABLED=true` lets the bot remember what maintainers taught it
on one pull request when it reviews the next. Without it, a finding declined for
a stable reason (PR #159's "GitHub review threads are flat, every reply's
`in_reply_to_id` is the thread root") can come back on every later PR.
`.github/thrillhousebot.md` is still the place for facts you want to write down
yourself. The feature needs `REVIEW_DECLINE_RECHECK_ENABLED=true`.

**What becomes a learning.** Two things only:

- A decline of a finding, with its reason, once it has survived the
  [decline re-check](#re-checking-declines). The review must record the finding
  `justified`, the re-check must have run against the reviewed code, and the
  reason must not rest on a premise the code could refute. A "this cannot run
  concurrently" decline (only one caller, runs serially, single-threaded) is
  never stored, whatever the finding's title, because the code that refutes it
  (PR #160's unbounded executor) can be outside the diff. Nor is a decline that
  stood only because the maintainer answered the re-check a second time. The
  author must have write access, confirmed through the collaborator-permission
  API.
- A convention stated with `/remember <text>`.

A 👍/👎 or a bare "not useful" reply says a finding was unwelcome but not why, so
it is not a learning. It is still recorded as
[finding feedback](https://devops-thiago.github.io/ThrillhouseBot/feedback/).

**How it is used.** Before each review, the repository's active learnings are
ranked by how close their file is to the changed files: the same file, then the
same directory (and repository-wide conventions), then files of the same type. A
file's type is its extension, except that every container build file spelling
(`Dockerfile`, `Dockerfile.prod`, `prod.Dockerfile`, `Containerfile`) is one
type, `Makefile`, `GNUmakefile` and `*.mk` are one type, and any other name
without a dot (`Jenkinsfile`, `CODEOWNERS`) is its own type. A dotfile such as
`.env` has no type and matches by file and directory only. Learnings about
unrelated file types are left out. The best ones, within
`REVIEW_LEARNINGS_PROMPT_MAX_ITEMS` and `REVIEW_LEARNINGS_PROMPT_MAX_CHARS`, go
into the review call inside the untrusted-data fence, after the CI-failure and
linked-issue sections and before the repository instructions. The model is told
not to raise a declined finding again while its reason still holds, and to
describe a learning in plain words when the diff breaks it; a learning id that
reaches review text anyway is rewritten to "a maintainer's earlier decision".
The verifier and the summary call do not see learnings.

A deterministic check also recognizes one explicit policy: a selected active
decline saying "We don't pin images by digest in Dockerfiles" (or "We do not")
as its complete text, or followed by "the release pipeline resolves every image
to a digest at deploy time", optionally with "and the deployed manifest carries
that digest". Case, whitespace and a final period may vary. The contraction accepts
a straight or curly apostrophe, or the explicit `dont` spelling. The exact rationale
may follow whitespace or one colon, period, comma or semicolon. Other punctuation,
qualifiers, incomplete text and other rationales are left to the model. A low-risk
mutable-reference finding on that file type, anchored on a `FROM` or external
`COPY --from=` image it names, stays
visible under **Things to double-check** with a note naming the learning id.
The check uses the exact bounded selection sent to the review call. A disabled
feature, a decision outside those caps, another defect class or file type,
an unknown premise, an applicable current digest requirement, or independent
failure or security evidence leaves the finding alone. Linked-issue evidence
can still raise its confidence afterward. Deterministic scan findings skip this
check. Other policies continue to rely on the model's assessment.

The deterministic backstop recognizes complete policy-only titles and descriptions:
the unpinned-base-image title forms with the mutable-tag/rebuild claim or the
identical-image-content reproduction forms. Unknown wording, extra consequences
and linked acceptance-criterion claims leave the finding unchanged. Only case,
whitespace and a final period may vary; arbitrary prefixes, suffixes, punctuation
or negation are not removed. The verifier's exact appended unverified paragraph
stays visible as metadata. Other wording continues to rely on the model's
assessment of the selected learning.

A rebuild losing identical image contents is the accepted policy's own
consequence; a functional failure or a failed CI check still leaves the finding
unchanged. Current instructions mentioning an image, container, Dockerfile or
base subject, or a Dockerfile directive together with digest/SHA wording leave the
finding unchanged, including
declarative rules without a requirement keyword. Wrapped lines, headings and
implicit references across sentences stay together. A Dockerfile-scoped rule
already supplies the subject, so digest/SHA wording in an applicable scoped rule
also leaves the finding unchanged. SHA-family tokens include bare SHA, numeric
suffixes such as SHA1 and SHA512, and hyphenated forms; lookalike words do not
establish digest context. Global artifact-only digest prose and the
ordinary words "from" and "copy" do not make an image-pinning requirement;
ambiguous image requirements leave the finding unchanged.

**Governance.** `/learnings` lists active learnings with their ids, what each is
about, who taught it and a link to the source comment. `/forget <id>` retracts
one at once; the row is kept with who retracted it and when. The dashboard
serves the newest 200 learnings, retracted ones included, at
`GET /api/dashboard/learnings?repository=owner/repo` to signed-in users with
access to the repository.

**Safety.** Learnings belong to one repository under one GitHub App installation
and are never read by another. Text with anything credential-shaped (GitHub,
AWS, Slack, OpenAI and Google keys, private-key headers, JWTs, bearer values, a
value assigned to a key such as `secret_key` or `authToken`, and every format
the secret scan knows) is refused, and is filtered again before a learning is
shown to a review. Quoted lines and control and bidi characters are dropped, and
each learning is clipped to 1000 characters. The `review_learning` table is
created on first start, whether the feature is on or not.

### Outgoing notifications

The bot can tell another system when a review finishes, so a team can follow
outcomes in chat or a pipeline. It is off until `NOTIFICATIONS_WEBHOOK_URL` is
set.

**When it fires.** Once per review run, after the outcome is final:
`review.completed` once the verdict is on the PR, `review.failed` once a failed
review has been reported (check run and failure comment). A run abandoned
because the head moved sends nothing; the run for the new head sends its own. A
verdict held on pending CI is sent once, when posted, with
`review.held_on_ci: true`; the approval posted when CI turns green is not sent
again. Commands such as `/describe` or `/improve` send nothing.

**What is sent.** With the default `json` format:

```json
{
  "schema_version": 1,
  "event": "review.completed",
  "outcome": "completed",
  "timestamp": "2026-09-29T12:00:00Z",
  "bot": { "name": "thrillhousebot", "version": "0.11.0" },
  "repository": "octo/repo",
  "pull_request": { "number": 42, "head_sha": "0123abc…", "url": "https://github.com/octo/repo/pull/42" },
  "session_url": "https://bot.example/session/…",
  "review": {
    "verdict": "REQUEST_CHANGES",
    "check_conclusion": "failure",
    "highest_risk": "HIGH",
    "held_on_ci": false,
    "partial_coverage": false,
    "degraded": false,
    "degraded_reasons": [],
    "first_review": true,
    "findings": { "total": 3, "critical": 0, "high": 1, "medium": 2, "low": 0 },
    "previous_findings": { "resolved": 0, "unresolved": 0 }
  }
}
```

Every notification carries the top-level `outcome` (`completed`, `completed_degraded` or
`failed`), the same value as `reviewsession.status` in the database and the `outcome` tag of
the `thrillhouse.reviews.total` metric. When a completed review names something that degraded
it, `event` stays `review.completed` with `outcome: "completed_degraded"`, `review.degraded:
true`, and `review.degraded_reasons` listing any of `verifier_failed_open`, `summary_degraded`,
`token_spend_ceiling`, `response_truncated`, or `batch_call_failed`, in that order (and
Slack/Discord chat headlines append `(degraded: …)`). A `review.failed` payload carries
`failure.category` instead of `review`: one of `ai_response_truncated`,
`ai_context_window_exceeded`, `provider_key_rejected`, `ai_timeout`, `token_spend_ceiling`,
`interrupted_shutdown`, `provider_unavailable`, `ai_error`, `github_auth`, `publish_failed`,
`github_api` or `internal`. The error message is never sent, since it can quote provider or
GitHub responses. No code, diff, finding description, suggested fix, summary or PR title is
sent. `NOTIFICATIONS_WEBHOOK_INCLUDE_CONTENT=true` adds `pull_request.title` and
`review.finding_list` (up to 25 findings, most severe first, each with `severity`, `file`,
`line` and `title`); descriptions and code are never sent. `session_url` is built from
`DASHBOARD_URL`, and left out while `DASHBOARD_URL` is unset or names a loopback or unspecified
host.

`NOTIFICATIONS_WEBHOOK_INCLUDE_OPEN_FINDINGS=true` adds `review.open_findings`
to the `json` format, with or without content: every finding still open on the pull request, including ones carried from earlier
rounds, as the summary comment's findings manifest lists them.

```json
"open_findings": {
  "v": 1,
  "entries": [
    { "key": "1a2b3c4d", "file": "src/A.java", "line": 12, "risk": "high",
      "confidence": "high", "status": "open", "thread": true,
      "hasSuggestion": false, "carried": false }
  ]
}
```

The entry fields, order and limits are the manifest's, the optional
`threadRead` member included (present, as `false`, only on an entry whose thread
the bot could not look for); `omitted` gives how many
findings the limits left out, and is absent when none were. The entries hold file
paths and lines but no titles.

**Chat formats.** `slack` and `discord` send one message (verdict, counts, head
commit, links to the PR and the dashboard session) to an incoming-webhook URL.
With content on, the message also lists the PR title and up to five findings. PR
and model text is escaped so it cannot mention anyone or inject links, and
Discord messages disable mentions outright. One endpoint is supported; use a
relay to reach several.

**Verifying requests.** Every request carries `X-Thrillhousebot-Event`
(`review.completed` or `review.failed`) and `X-Thrillhousebot-Delivery` (the same
id on every retry of one notification, for de-duplication). With
`NOTIFICATIONS_WEBHOOK_SECRET` set, it also carries
`X-Thrillhousebot-Signature-256: sha256=<hex>`, the HMAC-SHA256 of the exact
body keyed by the secret, the same scheme GitHub uses for `X-Hub-Signature-256`.
Recompute it over the raw bytes, compare in constant time, and check `timestamp`
to refuse replays.

**Delivery.** Sending never delays or fails a review: it runs on a background
virtual thread. A timeout, connection failure, `429` or `5xx` is retried up to
`NOTIFICATIONS_WEBHOOK_MAX_ATTEMPTS`, then dropped with a WARN; any other status
is final. Nothing is queued across a restart.

**Security.** Notifications go only to the configured URL. Redirects are not
followed, so a receiver cannot bounce the payload and signature elsewhere.
`https://` is required unless `NOTIFICATIONS_WEBHOOK_ALLOW_HTTP=true`, and a URL
with credentials before the host is refused at boot. Slack and Discord webhook
URLs are credentials themselves, so logs and boot errors show only scheme, host
and port. The bot does not restrict which hosts it may reach, so point the URL
only at a receiver you trust with the metadata above.

### Startup checks

The app checks its configuration at startup and fails fast, naming every
problem in one message, when `GITHUB_APP_ID`, `GITHUB_PRIVATE_KEY`,
`GITHUB_WEBHOOK_SECRET` or `AI_API_KEY` is missing, or the private key is not a
valid PEM RSA key. A `GITHUB_WEBHOOK_SECRET` shorter than 16 characters does not
stop the start; it logs a warning, because whoever finds the secret out can
send deliveries the bot accepts as GitHub's. Generate one with
`openssl rand -hex 32`, set it in the GitHub App's settings and in the bot's
environment, then restart. Dashboard OAuth is optional: with `GITHUB_CLIENT_ID` and
`GITHUB_CLIENT_SECRET` unset, dashboard login is disabled. With it enabled, the
bot does not start without `DASHBOARD_SESSION_KEY`, which encrypts the GitHub
token each login holds in the sessions table; generate it with
`openssl rand -base64 32`, and keep it: rotating it signs every user out at their
next request.

The app also does not start when its listener would have nothing safe to
serve on: see [TLS](#tls).

A `GITHUB_BOT_LOGINS` entry that is not a GitHub login stops the start too. An
entry may hold only ASCII letters, digits, hyphens and underscores, optionally
followed by `[bot]`. The message shows the entry and its position among the
non-empty entries, so in `a,,b|c` the refused `b|c` is entry 2.

An input budget too small for the review prompt does not stop the start, but it
logs a warning, because reviews on it can skip files or the whole review call.
At startup the bot measures its fixed review prompt, with no pull request in it
and without calling the model. It warns when that prompt, plus what it sets
aside of the budget for previous findings (25%) and the description (10%),
leaves nothing for the diff. The 10% is an allowance, not a limit: the review
call carries the description whole, so a longer one takes more. The warning
names the model, the tokens left for input, the size of the prompt and the
settings the budget comes from with their values. More than one may need to
change. Unless the model has a separate output budget, the bot does not start
with an output buffer below `REVIEW_CONCISE_MAX_OUTPUT_TOKENS` or the model's
`max-output-tokens`. `AI_ROUTING_LOW_RISK_MODEL` and `AI_FALLBACK_MODEL` are
sent prompts sized for `AI_MODEL`, so each gets the warning too. With
`REVIEW_MAX_INPUT_TOKENS=0` there is no budget and no check.

### TLS

Webhook deliveries, the dashboard and its session cookie all arrive on one
listener. It serves HTTPS, or plain HTTP only when you ask for it:

| You set | The bot serves |
|---|---|
| `TLS_CERT_FILE` and `TLS_KEY_FILE` | HTTPS on `HTTPS_PORT` (8443). The plain port stays closed. |
| `ALLOW_PLAIN_HTTP=true` | Plain HTTP on `PORT` (8080), for a proxy in front that terminates TLS. |
| Both | HTTPS and plain HTTP. |
| Neither | Nothing: the bot does not start, and says which settings to add. |

`TLS_CERT_FILE` is the certificate chain and `TLS_KEY_FILE` its private key,
both PEM files the bot's user can read. Set `TLS_RELOAD_PERIOD` (for example
`1h`) to have renewed files picked up without a restart. `DASHBOARD_URL` is the
public `https://` address in both layouts.

The bundled `docker-compose.yml` is the proxy layout and sets
`ALLOW_PLAIN_HTTP=true` unless `.env` says otherwise. To serve HTTPS from the
container instead, set `ALLOW_PLAIN_HTTP=false`, `TLS_CERT_FILE` and
`TLS_KEY_FILE` in `.env`, mount the two files, and publish port 8443.

With `ALLOW_PLAIN_HTTP=true` the link between the proxy and the bot is not
encrypted, so keep it on one host or a private network, and do not publish
port 8080 beyond the proxy.

### Cost tracking

Cost uses per-model pricing keyed by model name:

```properties
thrillhousebot.ai.pricing.deepseek-chat.input-per-1k=0.00014
thrillhousebot.ai.pricing.deepseek-chat.output-per-1k=0.00028
```

When you change `AI_MODEL`, add a matching `thrillhousebot.ai.pricing.<model>.*`
pair. Without one, tokens are still recorded, a warning is logged once per model,
and its sessions are flagged "no pricing" in the dashboard instead of showing
`$0`. Adding the entry later fills in those sessions on the next restart.
<!-- docs:configuration:end -->

## Dashboard

After you sign in with GitHub, the dashboard shows an overview with summary
cards and a live activity feed, plus cost charts by model, input and output token
breakdowns, and a paginated session history with PR links on the configured
GitHub web address (`GITHUB_URL`).

A session ends as completed, completed with a degradation, failed, superseded or
skipped. The session list shows the failure category of a failed one and marks a
degraded one. The session detail lists the degradation reasons and says when a
restart started the review. On the overview, the Completed card counts degraded
reviews too and says how many, and the Total card says how many were superseded
or skipped. The names are those under [Observability](#observability).

The dashboard asks GitHub, with your own sign-in, which installations of the
app you can access and which of their repositories you can read: as a
collaborator of any role, through a team, or through your organization's base
permission. You see exactly those repositories, across every installation, and
anyone who can read none of them sees an access-denied screen. An outside
contributor, or an organization member whose base permission is none, does not
see a private repository GitHub would not show them. With several installations,
the overview and the session history offer an installation filter. Set
`thrillhousebot.dashboard.github.account-owner` to serve only one account's
installation.

Everything the dashboard shows is scoped this way: the session list and its
totals, session details, costs, tokens, the overview, feedback, learnings and
the live feed. Repository permissions are cached for five minutes, and live
connections refresh them in the background; uninstalling or suspending the App,
or removing a repository from it, applies at once. A `?repository=` you cannot
access returns 403, and a session id from such a repository returns 404. The overview's skip counts span a whole installation, so
they are shown for a personal account to that account, and for an organization
to its members. Checking membership needs the app's Organization → Members: read
permission; without it the counts stay hidden. Viewing never grants acting:
`/review` and anything else the bot does on request needs write, maintain or
admin on the repository.

A review cut off by a restart or crash would stay marked as running, so on
startup every session still in progress is marked failed with the reason
"Review interrupted before it finished (bot restart or crash)". The tokens and
cost it had already spent stay on the session. The bot then
[runs the review again](#reviews-a-restart-interrupts), as a session of its own
that says a restart started it.

| | |
|---|---|
| ![Cost analytics by model](docs/assets/dashboard-costs.png) | ![Token analytics: input vs. output](docs/assets/dashboard-tokens.png) |
| ![Session history table](docs/assets/dashboard-sessions.png) | ![Session detail with model output and findings](docs/assets/session-detail.png) |

The Overview's live panel streams the model's output as a review runs. On a
batched review, per-token streaming is off and the panel shows `review.batch`
progress (batch X/Y) instead:

<p align="center">
  <img src="docs/assets/live-streaming.png" alt="Dashboard Overview with summary cards, live model-output panel, and recent activity" width="800" />
</p>

The **Live** page follows one review at a time, from the moment it starts until
it ends. It shows the step the review is on (reading the pull request,
reviewing, checking the findings, summarizing, publishing), the tokens and cost
spent so far across every model call, the model's output, and, when enabled, its
reasoning. A review in batches shows its batch count instead of the output. The
page keeps the last ten reviews that ended, and a link from the Overview's live
panel opens a review on it.

The reasoning panel is off by default. Set `DASHBOARD_REASONING_STREAM_ENABLED=true`
to stream the review call's reasoning there. Only a provider that sends its
reasoning as `reasoning_content` on the OpenAI-compatible stream has any to
show; the flag reads what the provider already sends and changes nothing in the
request. The reasoning can quote the reviewed code, and every dashboard user who
can read the repository sees it.

## Repository instructions

Add a `.github/thrillhousebot.md` file to a repository to guide its reviews:

```markdown
## Review Priorities
1. Payment calculations must be exact; flag any floating-point usage
2. All DB queries must use the repository pattern, never raw SQL

## Known Gotchas
- The `price` field in Product is in cents, not dollars
```

Fallback chain: `.github/thrillhousebot.md` → `.github/copilot-instructions.md` → `CLAUDE.md` → `AGENTS.md` → `AGENT.md`

<!-- docs:repository-configuration:start -->
## Repository configuration

The instructions file (`.github/thrillhousebot.md`) is prose for the model.
Structured settings go in an optional `.github/thrillhousebot.yml` (or `.yaml`).
They are kept apart because the instructions fallback may land on a file owned by
another tool, and that whole file reaches the model as untrusted prose.

```yaml
review:
  # Extra paths this repository never wants reviewed, on top of the deployment default.
  ignored-files:
    - "docs/generated/**"
    - "**/*.snap"
    - "testdata/**"

  # Extra files whose content is never sent to the model, on top of the deployment default.
  withheld-files:
    - "config/secrets.yml"
    - "*.tfvars"

  # Review rules for one path only, on top of the prose in .github/thrillhousebot.md
  # (which keeps applying everywhere).
  path-instructions:
    - path: "payments/**"
      instructions: |
        Money is handled in integer cents; flag any floating-point arithmetic.
        Every state change must be idempotent under retry.
    - path: "**/generated/**"
      instructions: "Generated code: style and naming findings do not apply."

  # Name of the workflow artifact holding this repository's JaCoCo XML coverage report.
  # Only read when the deployment sets REVIEW_PATCH_COVERAGE_ENABLED=true.
  coverage-artifact: "coverage-report"

  # Language for review prose (default: English). Supported: en (or en-*), pt / pt-BR.
  language: "pt-BR"
  # Which open findings fail the ThrillhouseBot Review check run: blocking, medium, or any.
  # Overrides REVIEW_CHECK_FAIL_ON; read from the default branch so a PR cannot loosen it.
  check-fail-on: "medium"
```

**Ignore list: deployment list plus repository list.** A file is skipped if it
matches the deployment's `thrillhousebot.review.ignored-files` or a glob the
repository declares. A repository can take more files out of review but never
put back one the deployment excludes. A repository with no config file gets the
deployment list unchanged.

**Withheld list: deployment list plus repository list.** A file matching
`REVIEW_WITHHELD_FILES` or a glob under `withheld-files` is still checked, and
its content is never sent to the model: see
[Files whose content is withheld](https://github.com/devops-thiago/ThrillhouseBot#files-whose-content-is-withheld).
A repository can add files and never take one off the deployment's list. A file
on both lists is ignored.

**Globs are gitignore-style**, with the same meaning as in a root `.gitignore`,
here and in the deployment setting:

| Pattern | Matches |
|---|---|
| `build/` | everything under any directory named `build`, at any depth |
| `vendor` | a file or directory called `vendor` at any depth, and its tree |
| `*.lock` | every lockfile at any depth |
| `generated/**` | the top-level `generated` tree only (a pattern with a `/` is anchored to the root) |
| `**/generated/**` | a `generated` tree at any depth |
| `/Makefile` | only the root `Makefile` |
| `**/*.{js,ts}` | brace alternation, in the YAML form |

`*` never crosses a `/`; use `**` to span directories. Negation (`!path`) is not
supported and is dropped with a warning, since nothing may put back an excluded
file. A glob longer than 500 characters is dropped with a warning too, like one
that cannot be parsed. When the repository tree can be read in full, a glob that
matched no file in the repository is named in the review summary, so a declaration
that does nothing is visible. A dropped glob (negated, too long or not parseable) is
named there even when the tree cannot be read.

**Review rules: global instructions plus every matching path scope.** The prose
in `.github/thrillhousebot.md` (or whichever file the fallback lands on) applies
to every file. Each `path-instructions` scope whose glob matches a changed file
adds its rules for that file only; the model sees each scope next to the files it
governs, so `payments/` rules never reach generated code. Scopes may overlap: a
file matching two gets both, in declaration order, and a scope wins over the
global instructions for its own files. A scope matching nothing in the PR is not
sent, and ignored files are never scoped. Path globs use the same syntax and
matcher as `ignored-files`.

**Patch coverage needs a named report.** The bot never builds the PR, so it
cannot measure coverage itself. When the deployment sets
`REVIEW_PATCH_COVERAGE_ENABLED=true` and the repository names an artifact here,
each review looks for that artifact on a completed workflow run for the exact
head commit, downloads it, and intersects the report's never-executed lines with
the lines the diff adds. The reviewer gets a short list of uncovered changed
lines and is told that changed logic nothing runs is reportable, and that a
correctness claim about such a line must not be softened by "a test in this diff
covers it". The workflow must upload the report:

```yaml
- run: ./mvnw clean test jacoco:report
- uses: actions/upload-artifact@v7
  with:
    name: coverage-report          # must match review.coverage-artifact
    path: target/site/jacoco/jacoco.xml
```

Only JaCoCo XML is understood. A repository that names no artifact gets the same
review as before, and so does one whose run uploaded nothing by that name, whose
artifact expired or failed to download, or whose report is in another format:
the section is left out. Coverage is never inferred from the diff, a line's
absence from the list is not evidence that a test covers it, and ignored files
are never reported. Uploading the whole `target/site/jacoco/` tree is fine: only
`.xml` entries count toward the 512-entry limit. An artifact the bot found but
refused (more `.xml` entries than that, or more than 128 MB unpacked) is named
in the summary's scope note.

**Check-run failure threshold.** `review.check-fail-on` overrides the
deployment's `REVIEW_CHECK_FAIL_ON` (`blocking`, `medium`, or `any`) without
changing the pull request review event. `medium` fails when an open finding's
confidence-weighted grade is MEDIUM or higher (see [Blocking strictness](#blocking-strictness)),
when its risk is unknown, or when an unresolved earlier status has no matching
finding record; `any` also fails for that status-only case. Because the file is
read from the default branch, a pull request cannot loosen the threshold for
itself; an unrecognized value logs a warning and falls back to the deployment
setting.

**Review language (`review.language`).** Set `language` to a supported BCP 47 tag
(currently `pt-BR` or `pt` for Brazilian Portuguese, or `en` / `en-*` for the
default English) to ask the model to write its review prose in that language
while keeping JSON fields, code, and internal parser markers in English.
Blank, missing, or English values leave prompts unchanged; an unknown or
malformed tag falls back to English with a single warning.

The setting reaches the review call and the summary call only. Finding titles
and descriptions, the overview, the description gap explanations and the file
summaries follow it. Everything else stays in English: the verifier (its
verdict shows in a finding's Basis block), the repair call (a review answer it
had to repair may come back in English), the summary check, `/describe`,
`/improve`, `/changelog`, `/generate-tests`, `/add-docs` and the other
generators, replies to maintainers, and the bot's fixed text such as headings,
tables, labels and notices (translating it is tracked in
[#1256](https://github.com/devops-thiago/ThrillhouseBot/issues/1256) to
[#1259](https://github.com/devops-thiago/ThrillhouseBot/issues/1259)). With a
non-English language set, one review can mix both languages. With `pt-BR`, three
checks read Portuguese as well as English: the one that holds findings to a
linked issue's acceptance criteria, the one that cuts finding counts and
change sizes from the overview, and the one that cuts from "What this PR does"
that the change delivers what the description says while the summary lists a
mismatch. A criterion quoted or named in a different
language from its issue is kept as written rather than judged, since a
translation cannot be told from an invented criterion. With the default English
setting all three read English only. Four checks recognise English
wording only: the overview
screen's reading of file summaries (a placeholder, a clause about the review's
findings rather than the file, or one saying the file leaves a setting out),
the invented-artifact check (a page, screen, migration or endpoint the change
does not add), the scrub of prompt wording copied into the review, and the
check that lets a finding about the PR description close once the description
is fixed. A Portuguese sentence of the first three kinds is posted as the model
wrote it, and a finding about the description written in Portuguese stays open
until its file changes or a maintainer clears or declines it.

**Loading and limits.** The file is read from the default branch and cached for
five minutes. YAML anchors, aliases and merge keys are resolved; an oversized or
deeply nested document, one built on a runaway alias expansion, or one with a
mapping or a list used as a key is refused whole. Everything else fails soft: a missing file, invalid YAML, an unexpected
shape, an uncompilable glob, a repeated key (the last value wins) or a malformed
`path-instructions` entry is logged and skipped, and the deployment's ignore list
and instructions stay in force. A read that fails for another reason than "no
such file" (a 5xx, a rate limit) is retried on the next review. A repository may
declare at most 25 scopes of at most 4000 characters each; the rest is dropped
with a warning. Set `THRILLHOUSEBOT_REVIEW_REPO_CONFIG_ENABLED=false` to turn the
whole mechanism off.
<!-- docs:repository-configuration:end -->

<!-- docs:pr-labels:start -->
## PR labels

With `REVIEW_LABELS_ENABLED=true`, the summary call suggests a few labels (area,
change type, risk) from the repository's existing labels. A suggestion that
matches no existing label is dropped, unless `REVIEW_LABELS_ALLOW_CREATE=true`
lets the bot create it. `REVIEW_LABELS_APPLY` decides what happens next:

- `false` (default): the labels are posted as a one-line comment on the first
  review for a maintainer to apply.
- `true`: the labels are added to the PR.

`REVIEW_LABELS_MAX` caps the number of labels (default `3`).
`REVIEW_LABELS_BLOCKED` lists labels the bot never suggests, applies or creates
(comma-separated, case-insensitive), such as a label your team sets by hand to
ask for a review. Labelling never blocks or fails a review.
<!-- docs:pr-labels:end -->

## Observability

Traces and metrics are exported over OTLP (gRPC) to `OTEL_EXPORTER_ENDPOINT`
(default `http://localhost:4317`). A Quarkus per-signal variable such as
`QUARKUS_OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` sends that one signal elsewhere.

| Signal | Metric |
|---|---|
| Traces | One trace per review: a `review` span, linked to the webhook deliveries it serves (the first 32; `thrillhouse.review.requests` counts all of them), with a span per LLM call (request and response events) inside it |
| `gen_ai.client.token.usage` | Histogram: input and output tokens |
| `gen_ai.client.operation.duration` | Histogram: latency in seconds |
| `thrillhouse.ai.cost.total` | Counter: USD cost by model |
| `thrillhouse.review.skips` | Counter: automatic reviews skipped, tagged with `reason`. It carried a `repository` label through v0.9.2; that label is gone, so update any dashboard or alert that groups by it |
| `thrillhouse.reviews.total` | Counter: finished reviews by `outcome` (`completed`, `completed_degraded`, `failed`, `superseded`, `skipped`) and bounded `category` where applicable |
| `thrillhouse.review.degradations` | Counter: degradation reasons recorded on `completed_degraded` reviews, tagged with `reason` |

The same values are used in `thrillhouse.reviews.total`, the database `reviewsession` row
(`status`, `failurecategory`, `degradedreasons`) and the outgoing webhook:

- **`outcome` (`reviewsession.status`):** `completed` (clean completion), `completed_degraded`
  (posted with disclosed degradations), `failed`, `superseded` (abandoned because a newer head
  took over; session row and metric only, no notification), `skipped` (a label filter stopped
  the review before it posted: session row and metric; a rate-limit or full-queue skip: metric
  only).
- **`category` (`failure.category` / `failurecategory`):** `provider_key_rejected` (401/403 API
  key error), `provider_unavailable` (provider 5xx, 429 throttle, or network failure after
  retries), `ai_timeout`, `ai_context_window_exceeded`, `ai_response_truncated`,
  `token_spend_ceiling`, `ai_error`, `github_auth`, `publish_failed`, `github_api`,
  `interrupted_shutdown` (interrupted by a shutdown, or found unfinished on the next start),
  `interrupted_after_posting` (session only: an interrupted review that had started posting its
  result), `superseded` (session/metric only, never sent
  on `review.failed`), `budget_skipped` (metric-only for auto-review rate window or repository
  queue full), `internal`.
- **`reason` (`degraded_reasons` / `degradedreasons`):** `verifier_failed_open`,
  `summary_degraded`, `token_spend_ceiling`, `response_truncated`, `batch_call_failed`.

Spans and metrics carry `gen_ai.provider.name`, derived from `AI_BASE_URL`
(`deepseek`, `openai`, `groq`, `openrouter`, …). Loopback and unrecognized
endpoints report `unknown`; set `AI_PROVIDER` to name them (a local `ollama` or
`vllm` server, a proxy, a gateway).

Quarkus also records JVM metrics (`jvm.*`) and HTTP server metrics
(`http.server.request.duration`). They are exported over OTLP and, with the
Prometheus endpoint on, served on `/metrics` too. Turn them off with
`OTEL_JVM_METRICS_ENABLED=false` and
`OTEL_HTTP_SERVER_METRICS_ENABLED=false`.

Requests that reach the bot over HTTP/2 are missing from the traces and from
`http.server.request.duration`
([#1936](https://github.com/devops-thiago/ThrillhouseBot/issues/1936)). That
concerns a bot that serves HTTPS itself, or a proxy that speaks HTTP/2 to it.
`QUARKUS_HTTP_HTTP2=false` turns HTTP/2 off, and the requests are recorded again.

Log records stay on the console. Set `OTEL_LOGS_ENABLED=true` to export them
over OTLP to the same endpoint as well.

Every span, metric and log record carries `service.name` (`thrillhousebot`),
`service.version` and `service.instance.id`. The instance id is the `HOSTNAME`
environment variable (the pod name on Kubernetes, the container hostname under
Docker), or a random id generated at startup when `HOSTNAME` is unset, so two
instances exporting to one backend keep separate series and sums across them add
up. To choose it, or to add other resource attributes, set
`OTEL_RESOURCE_ATTRIBUTES`, for example
`OTEL_RESOURCE_ATTRIBUTES=service.instance.id=bot-eu-1,deployment.environment.name=prod`.
A random id changes on every restart, which starts new series; set `HOSTNAME` or
`service.instance.id` to a fixed value if you need continuous series.

OTLP export is at-least-once: when an export fails after the collector has
received it, Quarkus sends the batch again (up to three attempts, not logged),
so a span or metric point can reach the backend twice. Quarkus also uses the
export timeout as the connection's idle timeout, and below the collector's
60-second HTTP/2 keep-alive that closes a connection right after an export
written after a quiet spell, which duplicates it
([quarkusio/quarkus#57107](https://github.com/quarkusio/quarkus/issues/57107)).
`OTEL_EXPORTER_TIMEOUT` therefore defaults to `65s` for traces, metrics and
logs; keep it above 60 seconds.

### Prometheus

With `PROMETHEUS_METRICS_ENABLED=true`, the same metrics are also served in
Prometheus text format at `GET /metrics` on the main HTTP port, with no OTLP
collector needed:

```yaml
scrape_configs:
  - job_name: thrillhousebot
    static_configs:
      - targets: ["your-bot-host:8080"]
```

Metric names follow the Prometheus conversion of the OTel names above (e.g.
`thrillhouse_ai_cost_total`, `gen_ai_client_token_usage`,
`thrillhouse_reviews_total`).

The endpoint is off by default because it is unauthenticated and reveals model
names, token counts, spend, and how many reviews ran, failed or were skipped
and why. It names no repository, pull request or user. On an internet-facing
deployment, restrict `/metrics` at your reverse proxy or firewall before
enabling it. While it is disabled, scrapes return `404`; OTLP export is
unaffected.

### Turning telemetry off

Set `OTEL_SDK_DISABLED=true` to turn telemetry off. Nothing is exported, the
bot makes no connection to `OTEL_EXPORTER_ENDPOINT`, and `/metrics` returns
`404` even with `PROMETHEUS_METRICS_ENABLED=true`. The dashboard's cost and
token figures come from the database, so they still work.

## Restricted-network deployment

To keep code inside your network, run the model yourself and allow only the
connections the bot needs. The bot is a GitHub App, so it can never be fully
offline: it must reach your GitHub. The table below names the `github.com`
addresses. With `GITHUB_URL` set, the bot's calls go to that GitHub instead.
See [GitHub Enterprise](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/GITHUB_ENTERPRISE.md).

### Outbound connections

| Destination | When | Required |
|---|---|---|
| `api.github.com` | Every review: reading the pull request and posting the review | Yes |
| `AI_BASE_URL` | Every review and command. Diffs and context are sent here | Yes. Point it inside your network to keep code there |
| `github.com/login/oauth` (`GITHUB_OAUTH_URL`) | Dashboard login | Only with the dashboard (`GITHUB_CLIENT_ID` set) |
| The Actions artifact and log storage GitHub redirects to | Patch coverage and CI-failure logs | Only with `REVIEW_PATCH_COVERAGE_ENABLED` or `REVIEW_CI_CONTEXT_ENABLED` |
| `NOTIFICATIONS_WEBHOOK_URL` | After a review | Only when set |
| `OTEL_EXPORTER_ENDPOINT` | Telemetry export | No. Point it at your own collector, or set `OTEL_SDK_DISABLED=true` |

The database is the only other connection. The bot does not phone home or check
for updates. GitHub must also be able to send webhooks to the bot, so its
`/api/webhook` must be reachable from GitHub (directly, or through a relay such
as Smee).

### Local model

Run [Ollama](https://ollama.com/) (or any OpenAI-compatible server such as vLLM)
on your network and point the bot at it:

```bash
AI_BASE_URL=http://ollama.internal:11434/v1
AI_MODEL=llama3.2
AI_API_KEY=unused   # required at boot; Ollama ignores it
AI_PROVIDER=ollama  # label for telemetry; loopback and unknown hosts report "unknown"
OTEL_SDK_DISABLED=true
```

From Docker Compose, a server on the host is `http://host.docker.internal:11434/v1`
(on Linux, add `extra_hosts: ["host.docker.internal:host-gateway"]` to the bot's
service). Do not use Ollama's cloud endpoint (`https://ollama.com/v1`) here: it
sends the code off your network. Size `REVIEW_MAX_INPUT_TOKENS` for the local
model's context window, and raise `AI_TIMEOUT` if it is slow.

### Dashboard

The dashboard is served by the bot itself and loads no fonts, scripts or styles
from a CDN. In the viewer's browser, two things reach GitHub: the signed-in
user's avatar (`avatars.githubusercontent.com`) and the links to pull requests.
Login goes through GitHub OAuth, so leave `GITHUB_CLIENT_ID` and
`GITHUB_CLIENT_SECRET` unset to run without the dashboard.

The bot's GitHub comments show its icon, an image on `devops-thiago.github.io`
that each reader's browser loads, and link to the documentation site. Set
`REVIEW_BRANDING_ICON_ENABLED=false` and `REVIEW_BRANDING_SITE_LINKS_ENABLED=false`
to leave both out.

### Installing

The [manifest install](#option-a-manifest-install-recommended) can be served
locally (see **Offline alternative** there). The container images come from
`ghcr.io`; mirror them into your own registry and set the image in
`docker-compose.yml` if the host cannot pull from it.

## Troubleshooting

### PR opened but no review posted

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
   [Limits on automatic reviews](#limits-on-automatic-reviews).
10. **Closed while a review was kept for later** (`reason=PULL_REQUEST_CLOSED`): the pull
    request was closed or merged before the review a limit had held back for it started. Nothing
    to do.
11. **Already reviewed by a `/review`** (`reason=ALREADY_REVIEWED`): a manual `/review` of the
    same commit was posted while the automatic review waited, so the commit was not reviewed a
    second time. Nothing to do.
12. **Interrupted and not run again** (`reason=INTERRUPTED_NOT_RERUN`): a restart interrupted the
    review, and GitHub could not be read, or refused, when the bot wanted to run it again. Push
    again or comment `/review`. See
    [Reviews a restart interrupts](#reviews-a-restart-interrupts).

A review that seems slow to start may be waiting for one of the repository's
`AUTO_REVIEW_MAX_CONCURRENT_PER_REPO` slots.

A `/review` from a user with write access bypasses the draft, label,
base-branch and rate-window gates, but not `/pause`, and it does not review a
closed or merged pull request.

## Responsible use and security

AI review is advisory. The model raises false positives and misses real bugs, so
confirm a finding before acting on it.

The opt-in `/fix` command follows the same rule. It is off by default and runs
only when someone with write access asks for it on one finding. It writes only to
bot-owned `thrillhousebot/fix-*` branches and delivers its change as a pull
request attributed to the bot, which a person reviews and merges. The bot never
pushes to your branches or merges anything itself.

Pull request diffs go to the endpoint you configure. Use an HTTPS endpoint with
an API key, and read the provider's data-retention policy before sending it
private code. To keep code on your network, see
[Restricted-network deployment](#restricted-network-deployment).

Set `AI_API_KEY`, `GITHUB_PRIVATE_KEY` and the webhook secret through your
environment or a secret manager, and never commit them. Treat
`NOTIFICATIONS_WEBHOOK_URL` and `NOTIFICATIONS_WEBHOOK_SECRET` the same way; see
[Outgoing notifications](#outgoing-notifications) for exactly what a
notification sends.

To report a vulnerability, see [SECURITY.md](SECURITY.md).

## Known limitations

- **GitHub only.** No GitLab or Bitbucket.
- **Large diffs.** A review splits a big PR into up to `REVIEW_MAX_AI_CALLS - 1`
  batch calls, keeping one for the summary; files that still do not fit are named,
  not dropped. See [AI call budget](#ai-call-budget) and **Batching** under
  Commands.
- **Pure renames.** Files GitHub reports as `renamed` with no changes and no
  patch are left out of the review input; the summary lists a short rollup
  (`N pure renames omitted…`). A rename with edits is reviewed.
- **Single process.** The WebSocket replay buffer, the per-PR
  auto-review window, the per-repository review slots, the findings a superseded review hands to its replacement,
  verdicts held on pending CI and the claims the verifier rejected on a head are
  kept in memory: lost on restart and not shared between replicas. Dashboard
  OAuth login sessions and the tickets that open live sockets are stored in
  PostgreSQL, so a restart keeps logins; every REST lookup reads the
  database, so a logout on any replica ends access at once, and each replica
  re-checks the sessions of its live WebSocket connections every 5 seconds, so a
  logout on another replica stops live events there within about 5 seconds. If
  the database cannot be read for 30 seconds, live events stop until it answers,
  and the events sent in between are not replayed, so reload the page. Review
  history and cost totals are stored in PostgreSQL. Multiple replicas are still
  not supported, because of the other in-memory state.
- **Dashboard access.** GitHub OAuth only, for users who can read a repository
  where the app is installed; no admin UI or guest mode. Access is checked
  against GitHub's repository permissions and cached for five minutes; an
  uninstall, a suspension or a removed repository applies at once. GitHub lets
  only the owner of a private app sign in with it, so anyone else needs the app to be public; set
  `GITHUB_ALLOWED_ACCOUNTS` then, because anyone can install a public app.
- **Production database.** Container and native builds use PostgreSQL. H2 is for
  `quarkus:dev` and the tests only, and its driver is not packaged in the image.
- **OpenAI-compatible APIs only.** The endpoint must implement the
  chat-completions API that LangChain4j expects.
- **Review output.** At most `THRILLHOUSEBOT_REVIEW_MAX_REVIEW_COMMENTS` (50)
  inline comments per review. Lockfiles (`*.lock`, `package-lock.json`,
  `pnpm-lock.yaml`, `go.sum`), minified bundles and sourcemaps, generated code
  (`*.generated.*`, protobuf output) and build or vendor directories (`target/`,
  `node_modules/`, `dist/`, `build/`, `out/`, `.next/`, `vendor/`,
  `__pycache__/`, `.venv/`, `bin/`, `obj/`) are skipped by default and named in
  the summary's scope note; build manifests (`pom.xml`, `build.gradle`,
  `Cargo.toml`, `package.json`, `build.zig`) are reviewed. See
  `THRILLHOUSEBOT_REVIEW_IGNORED_FILES` and
  [Repository configuration](#repository-configuration). Credential files such
  as `.env` and private keys are checked by fixed rules and their content is not
  sent to the model: see
  [Files whose content is withheld](#files-whose-content-is-withheld).
- **Security scan.** The [security scan](#security-scan) matches a short list of
  patterns on added lines. It does not replace GitHub secret scanning or push
  protection: it reads neither git history nor unchanged lines, and a credential
  in another format is left to the model review. A secret finding has no code
  anchor (that would store the value), so when an older round's finding is no
  longer in the round the bot compares against, it counts as present while its
  file stays in the diff; a reply on its thread or `@thrillhousebot resolved`
  clears it.
- **Self-hosted.** There is no managed offering.

## Verifying a release

Release images and binary tarballs are signed with cosign (keyless, through
Sigstore) and carry build-provenance attestations. To check a release, name the
workflow and the tag that must have produced it. A check that accepts anything
signed from the repository would also accept an artifact signed by another
workflow or from another branch.

```bash
# Signature: signed by the release workflow, for this tag
cosign verify \
  --certificate-identity-regexp='^https://github\.com/devops-thiago/ThrillhouseBot/\.github/workflows/release\.yml@refs/(tags/v0\.11\.0|heads/main)$' \
  --certificate-oidc-issuer='https://token.actions.githubusercontent.com' \
  ghcr.io/devops-thiago/thrillhousebot:v0.11.0

# Provenance (image)
gh attestation verify oci://ghcr.io/devops-thiago/thrillhousebot:v0.11.0 \
  --repo devops-thiago/ThrillhouseBot \
  --signer-workflow devops-thiago/ThrillhouseBot/.github/workflows/release.yml \
  --source-ref refs/tags/v0.11.0

# Provenance (a downloaded binary)
gh attestation verify thrillhousebot-v0.11.0-linux-amd64.tar.gz \
  --repo devops-thiago/ThrillhouseBot \
  --signer-workflow devops-thiago/ThrillhouseBot/.github/workflows/release.yml \
  --source-ref refs/tags/v0.11.0
```

Put the version you are checking in all three places it appears in each command.
The pattern is anchored with `^` and `$` and its dots are escaped, because cosign
matches it anywhere in the identity otherwise. A release is signed from its tag.
One that a maintainer ran again by hand is signed from `main` as well, which is
why the cosign pattern accepts `heads/main`; for such a release, the `gh`
commands pass with `--source-ref refs/heads/main`.

To deploy exactly what you verified, pull by the digest `cosign verify` prints
(`ghcr.io/devops-thiago/thrillhousebot@sha256:…`), not by the tag.

From v0.10.0 on, the release workflow publishes an image only
when it carries provenance showing that CI built it on `main` from the tagged
commit, and only for a signed tag on `main`;
[docs/RELEASING.md](docs/RELEASING.md) describes the checks.

## Operations

[docs/OPERATIONS.md](docs/OPERATIONS.md) covers what the bot stores and what
it keeps only in memory, the single-replica limit, the health endpoints with
Compose and Kubernetes probes, restarts, backups, and going back to an earlier
release.

## Upgrading

Only the latest release receives fixes, including security fixes.
[docs/UPGRADING.md](docs/UPGRADING.md) is the guide for an existing installation:
the versions you can start from, the settings and App permissions each release
needs, what happens to the database, and how to go back. Follow it before you
point your deployment at the new image tag and restart it:

```bash
docker compose pull && docker compose up -d
```

Each release's notes start with what changes for an existing installation:
new or renamed settings, changed defaults and database changes. Database
changes are Flyway migrations that run on startup; back up the database first.
Flyway arrived in v0.9.0: a database created before it is recorded as version 1
(the v0.8.0 schema) on its first v0.9.0 start, so upgrade to v0.9.0 from v0.8.x
(see [docs/OPERATIONS.md](docs/OPERATIONS.md#upgrades-and-database-changes)).
New settings default to the previous behaviour unless the notes say otherwise. If
you pin a version with `IMAGE_TAG` in `.env`, set it to the new tag before
pulling.

[docs/VERSIONING.md](docs/VERSIONING.md) describes what each kind of release
can change, what counts as the public contract, how a setting is deprecated
and which releases get fixes.

## Development

Local development without Docker needs Java 25+, Node.js 22+ (dashboard) and a
[Smee.io](https://smee.io/) channel to forward webhooks. Use the included Maven
wrapper, `./mvnw`.

### Dev mode

Dev mode reads a `.env` file in the project root. Create it first:

```bash
cp .env.example .env
```

The bot does not start until `GITHUB_APP_ID`, `GITHUB_PRIVATE_KEY`,
`GITHUB_WEBHOOK_SECRET` and `AI_API_KEY` are set. `.env.example` also sets
`GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET`, so it needs
`DASHBOARD_SESSION_KEY` too: generate one with `openssl rand -base64 32`, or
comment those two out to run without dashboard login.

Fill it in from your GitHub App (see [GitHub App setup](#github-app-setup)).
`GITHUB_PRIVATE_KEY` must be a real PEM RSA key; placeholder text fails at boot.
Use the `.pem` GitHub gives you, or generate a throwaway key for local work:

```bash
openssl genrsa -traditional 2048 | awk '{printf "%s\\n", $0}'
```

`-traditional` writes the PKCS#1 format (`BEGIN RSA PRIVATE KEY`) that GitHub's
keys use and the bot parses; OpenSSL 3 otherwise writes PKCS#8. The `awk` step
puts the key on one line with literal `\n` escapes, as `.env` needs. Paste it
unquoted, since quotes are read as part of the key:

```dotenv
GITHUB_PRIVATE_KEY=-----BEGIN RSA PRIVATE KEY-----\nMIIEow...\n-----END RSA PRIVATE KEY-----
```

`GITHUB_WEBHOOK_SECRET` and `AI_API_KEY` only need to be non-empty to boot, but
webhooks and reviews need the real values. A webhook secret shorter than 16
characters logs a warning at start. Then:

```bash
# Terminal 1: Smee proxy
smee -u https://smee.io/YOUR_CHANNEL -t http://localhost:8080/api/webhook

# Terminal 2: Quarkus dev mode
./mvnw quarkus:dev
```

Dev mode serves plain HTTP on port 8080 without `ALLOW_PLAIN_HTTP`; a packaged
build does not.

### Build the dashboard

```bash
cd frontend
npm ci
npm run build
cp -r out/* ../src/main/resources/META-INF/resources/dashboard/
```

### Build the native image

```bash
./mvnw package -Pnative -DskipTests -Dquarkus.native.container-build=true
```

### Run tests and checks

```bash
./mvnw verify
./mvnw spotless:check
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for the full workflow.

## Community

Ask questions and get setup help in [GitHub Discussions](https://github.com/devops-thiago/ThrillhouseBot/discussions) (see the pinned welcome post). Use [Issues](https://github.com/devops-thiago/ThrillhouseBot/issues/new/choose) for bugs and feature requests.

[GOVERNANCE.md](GOVERNANCE.md) explains how decisions are made, who holds
which role, and how the project continues if the maintainer cannot.

## Architecture

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Tech stack

| Layer | Choice |
|---|---|
| Framework | Quarkus 4.0 (REST) |
| LLM | Quarkus LangChain4j 2.0 (OpenAI-compatible API) |
| Frontend | Next.js 16 + React 19 (static export) |
| Database | H2 (dev) / PostgreSQL 16 or later (prod) + Panache |
| Observability | OpenTelemetry |
| Native | GraalVM / Mandrel |
| Container | UBI9-micro (default) / distroless (`-distroless`) |

## Container images

Both images are built from the same native binary and published to GHCR:

- `ghcr.io/devops-thiago/thrillhousebot:latest`: UBI9-micro (default).
- `ghcr.io/devops-thiago/thrillhousebot:latest-distroless`: distroless base
  (`:v0.11.0-distroless`, and so on).
- Snapshot tags: `:snapshot`, `:v<version>-<short-sha>-snapshot` and
  `:<full-sha>`, each with a `-distroless` variant.
  A weekly job keeps the 10 newest snapshot builds of each variant and
  deletes the older ones; pin a release tag, not a snapshot, for anything
  that must keep pulling. `test-*` images are deleted after 30 days.
  The counts and ages are repository variables (`GHCR_KEEP_SNAPSHOTS`,
  `GHCR_TEST_MAX_AGE_DAYS`, `GHCR_MIN_AGE_HOURS`, plus `GHCR_KEEP_TAGS` for
  tags to always keep), listed in `.github/workflows/ghcr-prune.yml`.

Both are multi-arch (linux/amd64, linux/arm64), signed with cosign, and carry
build-provenance attestations (see [Verifying a release](#verifying-a-release)).

## License

Licensed under the [Apache License 2.0](LICENSE) (SPDX: `Apache-2.0`).
