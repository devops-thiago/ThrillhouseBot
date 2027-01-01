# ThrillhouseBot

ThrillhouseBot is a self-hosted GitHub App that reviews pull requests with a model you choose, hosted or local, for teams that want code review to run on their own host. It posts findings as inline comments with suggestions you can apply, follows them across pushes, and approves the pull request or requests changes.

<p align="center">
  <img src="icon.png" alt="ThrillhouseBot" width="80" /><br />
  <em>"Everything's coming up Thrillhouse!"</em>
</p>

<p align="center">
  <a href="https://github.com/devops-thiago/ThrillhouseBot/actions/workflows/ci.yml"><img src="https://github.com/devops-thiago/ThrillhouseBot/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="https://codecov.io/gh/devops-thiago/ThrillhouseBot"><img src="https://codecov.io/gh/devops-thiago/ThrillhouseBot/branch/main/graph/badge.svg" alt="Coverage" /></a>
  <a href="https://sonarcloud.io/dashboard?id=devops-thiago_ThrillhouseBot"><img src="https://sonarcloud.io/api/project_badges/measure?project=devops-thiago_ThrillhouseBot&metric=alert_status" alt="Quality Gate" /></a>
  <a href="https://securityscorecards.dev/viewer/?uri=github.com/devops-thiago/ThrillhouseBot"><img src="https://api.securityscorecards.dev/projects/github.com/devops-thiago/ThrillhouseBot/badge" alt="OpenSSF Scorecard" /></a>
  <a href="https://www.bestpractices.dev/projects/13330"><img src="https://www.bestpractices.dev/projects/13330/badge" alt="OpenSSF Best Practices" /></a>
  <a href="https://github.com/devops-thiago/ThrillhouseBot/releases"><img src="https://img.shields.io/github/v/release/devops-thiago/ThrillhouseBot" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/devops-thiago/ThrillhouseBot" alt="License" /></a>
</p>

<p align="center">
  <a href="https://devops-thiago.github.io/ThrillhouseBot/">Documentation site</a> ·
  <a href="https://devops-thiago.github.io/ThrillhouseBot/install.html">GitHub App installer</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#examples">Examples</a> ·
  <a href="https://github.com/devops-thiago/ThrillhouseBot/discussions">Questions</a>
</p>

Two things can be looked at without installing anything: the
[documentation site](https://devops-thiago.github.io/ThrillhouseBot/), which
keeps the setup, configuration and operations pages for each release, and the
[hosted installer](https://devops-thiago.github.io/ThrillhouseBot/install.html),
the page that registers the GitHub App for your own deployment.

<p align="center">
  <img src="docs/assets/pr-approval.png" alt="ThrillhouseBot approving a clean pull request" width="800" />
</p>

## Who this is for

- Teams that want automated pull-request review on GitHub and want to run it
  themselves: their own GitHub App, their own host, their own database and logs.
- Teams that need to choose where the code goes. Diffs are sent to the
  OpenAI-compatible endpoint you configure, which can be a hosted provider or a
  server on your network such as Ollama, so the code stays there.
- Maintainers who want the review to follow repository rules: instructions in
  `.github/thrillhousebot.md`, and ignore globs and per-path rules in
  `.github/thrillhousebot.yml`.

It is not for you if:

- You want a managed service. There is none; you run the bot.
- Your code is on GitLab or Bitbucket. Only GitHub is supported.
- GitHub cannot reach a host of yours. The bot receives webhooks, so it needs a
  public HTTPS address or a relay in front of it.
- You need more than one replica. The bot runs as a single process today.
- Your model has no OpenAI-compatible chat-completions API.

The full list is in [Known limitations](docs/LIMITATIONS.md), and
[how it compares](docs/COMPARISON.md) sets it beside other review tools.

## What it does
<a id="features"></a>

When a pull request is opened or updated, ThrillhouseBot:

1. Reads the diff from GitHub and sends it to the chat endpoint you configured.
   A large diff is split into batches that fit a token budget, and files that
   do not fit are named in the summary.
2. Checks each finding against the diff in a second pass and drops or
   downgrades what it cannot confirm.
3. Posts the findings as inline comments graded `critical`, `high`, `medium` or
   `low`, with suggestions you can apply from the pull request, and keeps one
   summary comment that it edits on every round.
4. On later pushes, works out which earlier findings were fixed, declined or
   are still open.
5. Approves the pull request or requests changes, and reports a
   `ThrillhouseBot Review` check run.

It also answers comment commands such as `/review`, `/describe` and
`/generate-tests`, and has a dashboard with a live activity feed and cost and
token charts.

<p align="center">
  <img src="docs/assets/dashboard-overview.png" alt="Dashboard overview: review counts, total cost, and top model" width="800" />
</p>

ThrillhouseBot is built with Quarkus and distributed as a GraalVM native binary
in a container image. The model you configure determines which languages it can
review. Every feature, including the optional ones that are off by default, is
in the [feature list](docs/FEATURES.md).

## Before you start
<a id="prerequisites"></a>

| You need | Details |
|---|---|
| A host GitHub can reach | GitHub delivers webhooks to `https://<your-host>/api/webhook`, so the bot needs a public HTTPS hostname, usually a reverse proxy or tunnel in front of port 8080. Only that path has to be public; the [dashboard can stay private](docs/GITHUB_APP_SETUP.md#public-webhook-private-dashboard). For local development a [Smee.io](https://smee.io/) channel forwards the webhooks instead. |
| [Docker and Docker Compose](https://docs.docker.com/compose/install/) | The Compose file starts the bot and a PostgreSQL database. |
| A model endpoint | An API key for any [OpenAI-compatible provider](docs/PROVIDERS.md), or a local server such as Ollama (see [Examples](#examples)). |
| An account or organization where you can register a GitHub App | Each deployment creates its own app, because the bot signs API calls with your app's private key and receives webhooks on your host. |

## Quick start

### 1. Create the GitHub App

Follow [GitHub App setup](docs/GITHUB_APP_SETUP.md). You get an App ID, a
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
bot a certificate instead (see [TLS](docs/CONFIGURATION_GUIDE.md#tls)). Set `DB_USER`
and `DB_PASSWORD` in `.env` before you expose the database, or `DATABASE_URL`
to use a managed PostgreSQL. The server has to be PostgreSQL 16 or later: the
bot refuses to start against an older one.

Install the app on a repository and open a pull request. If no review appears,
see [Troubleshooting](docs/TROUBLESHOOTING.md).

## Examples

### Review with a local Ollama model

Set these in `.env` to send diffs to a model on your own network:

```bash
AI_BASE_URL=http://ollama.internal:11434/v1
AI_MODEL=llama3.2
AI_API_KEY=unused   # required at boot; Ollama ignores it
```

From Docker Compose, a server on the host is
`http://host.docker.internal:11434/v1`.
[Restricted-network deployment](docs/RESTRICTED_NETWORK.md#local-model) has the
rest: the Linux host mapping, sizing the token budget for the model, and the
outbound connections the bot makes.

### Give a repository its own rules

Prose for the model goes in `.github/thrillhousebot.md`. Structured settings go
in `.github/thrillhousebot.yml`, read from the default branch:

```yaml
review:
  ignored-files:
    - "docs/generated/**"
  path-instructions:
    - path: "payments/**"
      instructions: |
        Money is handled in integer cents; flag any floating-point arithmetic.
```

See [Repository instructions](docs/CONFIGURATION_GUIDE.md#repository-instructions)
and [Repository configuration](docs/CONFIGURATION_GUIDE.md#repository-configuration)
for the other keys, the glob syntax and the limits.

### Ask for a review or a fix in a comment

Comment on the pull request:

```text
/review
```

The bot reacts with 👀 and reviews the current commit. `/describe`,
`/changelog`, `/add-docs`, `/improve` and `/generate-tests` are asked for the
same way, and a plain `@thrillhousebot` mention with a question gets a written
answer.

To have the bot draft the change for one finding, reply `/fix` on that
finding's thread. It opens a pull request against your branch and merges
nothing itself. `/fix` is off until the deployment sets
`REVIEW_FIX_ENABLED=true` and the app has the Contents: Read and write
permission. [Commands](docs/COMMANDS.md) lists every command and who may run it.

## Documentation

Most of these pages are also on the
[documentation site](https://devops-thiago.github.io/ThrillhouseBot/), kept per
release.

| Set it up | |
|---|---|
| <a id="github-app-setup"></a><a id="option-a-manifest-install-recommended"></a><a id="option-b-manual-registration"></a><a id="public-webhook-private-dashboard"></a>[GitHub App setup](docs/GITHUB_APP_SETUP.md) | The installer and its optional fields, manual registration with the permissions and events, and a public webhook with a private dashboard |
| <a id="provider-support"></a>[AI providers](docs/PROVIDERS.md) | Endpoints and model names for common providers, with notes on their limits |
| [GitHub Enterprise](docs/GITHUB_ENTERPRISE.md) | What to set up on GitHub to run the bot for an organization |
| <a id="restricted-network-deployment"></a><a id="outbound-connections"></a><a id="local-model"></a><a id="dashboard-1"></a><a id="installing"></a>[Restricted-network deployment](docs/RESTRICTED_NETWORK.md) | Every outbound connection, a local model, and installing without the hosted pages |

| Use it | |
|---|---|
| <a id="commands"></a>[Commands](docs/COMMANDS.md) | Every comment command and directive, who may run each, and what `/fix` does |
| <a id="configuration"></a><a id="most-used-settings"></a>[Configuration guide](docs/CONFIGURATION_GUIDE.md) | The most-used settings and what each feature does; its topics are listed below |
| [Configuration reference](docs/CONFIGURATION.md) | Every setting with its environment variable, type and default, generated from the code |
| <a id="dashboard"></a>[Dashboard](docs/DASHBOARD.md) | What the dashboard shows, who can see which repositories, and the live review page |
| [Finding feedback](docs/FEEDBACK.md) | What a 👍, a 👎 or a "not useful" reply records, and how long it is kept |

| Configuration topic | Sections of the guide |
|---|---|
| Per repository | <a id="repository-instructions"></a>[Repository instructions](docs/CONFIGURATION_GUIDE.md#repository-instructions) · <a id="repository-configuration"></a>[Repository configuration](docs/CONFIGURATION_GUIDE.md#repository-configuration) · <a id="pr-labels"></a>[PR labels](docs/CONFIGURATION_GUIDE.md#pr-labels) |
| Model calls and cost | <a id="ai-call-budget"></a>[AI call budget](docs/CONFIGURATION_GUIDE.md#ai-call-budget) · <a id="per-model-ai-settings"></a>[Per-model AI settings](docs/CONFIGURATION_GUIDE.md#per-model-ai-settings) · <a id="model-routing-and-fallback"></a>[Model routing and fallback](docs/CONFIGURATION_GUIDE.md#model-routing-and-fallback) · <a id="dimension-routing"></a>[Dimension routing](docs/CONFIGURATION_GUIDE.md#dimension-routing) · <a id="file-triage"></a>[File triage](docs/CONFIGURATION_GUIDE.md#file-triage) · <a id="cost-tracking"></a>[Cost tracking](docs/CONFIGURATION_GUIDE.md#cost-tracking) |
| When a review runs | <a id="limits-on-automatic-reviews"></a>[Limits on automatic reviews](docs/CONFIGURATION_GUIDE.md#limits-on-automatic-reviews) · <a id="reviews-a-restart-interrupts"></a>[Reviews a restart interrupts](docs/CONFIGURATION_GUIDE.md#reviews-a-restart-interrupts) |
| Verdict and check run | <a id="blocking-strictness"></a>[Blocking strictness](docs/CONFIGURATION_GUIDE.md#blocking-strictness) · <a id="check-run-failure-threshold"></a>[Check-run failure threshold](docs/CONFIGURATION_GUIDE.md#check-run-failure-threshold) · <a id="ci-gating"></a>[CI gating](docs/CONFIGURATION_GUIDE.md#ci-gating) · <a id="withdrawing-an-earlier-approval"></a>[Withdrawing an earlier approval](docs/CONFIGURATION_GUIDE.md#withdrawing-an-earlier-approval) · <a id="earlier-reviews-that-cannot-be-read"></a>[Earlier reviews that cannot be read](docs/CONFIGURATION_GUIDE.md#earlier-reviews-that-cannot-be-read) |
| Findings across rounds | <a id="re-checking-declines"></a>[Re-checking declines](docs/CONFIGURATION_GUIDE.md#re-checking-declines) · <a id="clearing-a-finding-with-no-thread"></a>[Clearing a finding with no thread](docs/CONFIGURATION_GUIDE.md#clearing-a-finding-with-no-thread) · <a id="declining-a-finding-with-no-thread"></a>[Declining a finding with no thread](docs/CONFIGURATION_GUIDE.md#declining-a-finding-with-no-thread) |
| What a review posts | <a id="summary-comment"></a>[Summary comment](docs/CONFIGURATION_GUIDE.md#summary-comment) · <a id="hiding-outdated-output"></a>[Hiding outdated output](docs/CONFIGURATION_GUIDE.md#hiding-outdated-output) · <a id="outgoing-notifications"></a>[Outgoing notifications](docs/CONFIGURATION_GUIDE.md#outgoing-notifications) |
| Optional review context | <a id="security-scan"></a>[Security scan](docs/CONFIGURATION_GUIDE.md#security-scan) · <a id="ci-failure-context"></a>[CI-failure context](docs/CONFIGURATION_GUIDE.md#ci-failure-context) · <a id="static-analysis-context"></a>[Static-analysis context](docs/CONFIGURATION_GUIDE.md#static-analysis-context) · <a id="linked-issue-context"></a>[Linked-issue context](docs/CONFIGURATION_GUIDE.md#linked-issue-context) · <a id="review-learnings"></a>[Review learnings](docs/CONFIGURATION_GUIDE.md#review-learnings) |
| Starting the bot | <a id="startup-checks"></a>[Startup checks](docs/CONFIGURATION_GUIDE.md#startup-checks) · <a id="tls"></a>[TLS](docs/CONFIGURATION_GUIDE.md#tls) |

| Run it | |
|---|---|
| <a id="operations"></a>[Operations](docs/OPERATIONS.md) | What the bot stores and what it keeps only in memory, the single-replica limit, the health endpoints with Compose and Kubernetes probes, restarts, backups, and going back to an earlier release |
| <a id="upgrading"></a>[Upgrading](docs/UPGRADING.md) | The versions you can start from, the settings and App permissions each release needs, what happens to the database, and how to go back |
| <a id="observability"></a><a id="prometheus"></a><a id="turning-telemetry-off"></a>[Observability](docs/OBSERVABILITY.md) | Traces, metrics and logs over OTLP, the Prometheus endpoint, and turning telemetry off |
| <a id="troubleshooting"></a><a id="pr-opened-but-no-review-posted"></a>[Troubleshooting](docs/TROUBLESHOOTING.md) | Why a pull request was opened and no review was posted, by skip reason |
| <a id="container-images"></a><a id="verifying-a-release"></a>[Release artifacts](docs/RELEASE_ARTIFACTS.md) | The image tags, and how to verify a release's signature and provenance |
| <a id="known-limitations"></a>[Known limitations](docs/LIMITATIONS.md) | What the bot does not do, and the limits of what it does |
| [Security model](docs/SECURITY_MODEL.md) | What you can and cannot expect, the threat model and the trust boundaries |

| Project | |
|---|---|
| <a id="architecture"></a>[Architecture](docs/ARCHITECTURE.md) | How a review flows through the code, and how to add a provider |
| <a id="development"></a><a id="dev-mode"></a><a id="build-the-dashboard"></a><a id="build-the-native-image"></a><a id="run-tests-and-checks"></a><a id="tech-stack"></a>[Development](docs/DEVELOPMENT.md) | Dev mode with a Smee channel, building the dashboard and the native image, and the tech stack |
| [Versioning and support](docs/VERSIONING.md) | What each kind of release can change, the public contract, and which releases get fixes |
| [Releasing](docs/RELEASING.md) | The release process and the checks a release must pass |
| [How it compares](docs/COMPARISON.md) · [Governance](GOVERNANCE.md) · [Changelog](CHANGELOG.md) | |

## Project status and roadmap

ThrillhouseBot is at 0.x and in active development. Until 1.0.0, a minor
release can add settings, change defaults, change the database schema, need new
GitHub App permissions or events, and change or remove anything in the public
contract. Each such change is listed at the start of the release's notes with
what an existing installation has to do. A patch release fixes bugs and
security issues. Only the latest release gets fixes.
[Versioning and support](docs/VERSIONING.md) has the full rules, and
[Upgrading](docs/UPGRADING.md) lists what each release needs.

The `/fix` command is experimental: it is opt-in and off by default.

Planned work is grouped by release on the
[milestones page](https://github.com/devops-thiago/ThrillhouseBot/milestones).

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
[Restricted-network deployment](docs/RESTRICTED_NETWORK.md).

Set `AI_API_KEY`, `GITHUB_PRIVATE_KEY` and the webhook secret through your
environment or a secret manager, and never commit them. Treat
`NOTIFICATIONS_WEBHOOK_URL` and `NOTIFICATIONS_WEBHOOK_SECRET` the same way; see
[Outgoing notifications](docs/CONFIGURATION_GUIDE.md#outgoing-notifications) for exactly what a
notification sends.

To report a vulnerability, see [SECURITY.md](SECURITY.md).

## Contributing and community
<a id="community"></a>

Ask questions and get setup help in [GitHub Discussions](https://github.com/devops-thiago/ThrillhouseBot/discussions) (see the pinned welcome post). Use [Issues](https://github.com/devops-thiago/ThrillhouseBot/issues/new/choose) for bugs and feature requests.

Contributions are welcome. [CONTRIBUTING.md](CONTRIBUTING.md) has the setup,
the checks a pull request must pass and the issues that are ready to pick up,
and the project follows the [Code of Conduct](CODE_OF_CONDUCT.md).

[GOVERNANCE.md](GOVERNANCE.md) explains how decisions are made, who holds
which role, and how the project continues if the maintainer cannot.

## License

Licensed under the [Apache License 2.0](LICENSE) (SPDX: `Apache-2.0`).
