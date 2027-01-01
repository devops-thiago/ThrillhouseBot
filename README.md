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

See [docs/FEATURES.md](docs/FEATURES.md).

## Provider support

See [docs/PROVIDERS.md](docs/PROVIDERS.md).

## Commands

See [docs/COMMANDS.md](docs/COMMANDS.md).

## Quick start

See [docs/GITHUB_APP_SETUP.md](docs/GITHUB_APP_SETUP.md).

## Configuration

See [docs/CONFIGURATION_GUIDE.md](docs/CONFIGURATION_GUIDE.md).

## Dashboard

See [docs/DASHBOARD.md](docs/DASHBOARD.md).

## Observability

See [docs/OBSERVABILITY.md](docs/OBSERVABILITY.md).

## Restricted-network deployment

See [docs/RESTRICTED_NETWORK.md](docs/RESTRICTED_NETWORK.md).

## Troubleshooting

See [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md).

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

See [docs/LIMITATIONS.md](docs/LIMITATIONS.md).

## Verifying a release

See [docs/RELEASE_ARTIFACTS.md](docs/RELEASE_ARTIFACTS.md).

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

See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## Community

Ask questions and get setup help in [GitHub Discussions](https://github.com/devops-thiago/ThrillhouseBot/discussions) (see the pinned welcome post). Use [Issues](https://github.com/devops-thiago/ThrillhouseBot/issues/new/choose) for bugs and feature requests.

[GOVERNANCE.md](GOVERNANCE.md) explains how decisions are made, who holds
which role, and how the project continues if the maintainer cannot.

## Architecture

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## License

Licensed under the [Apache License 2.0](LICENSE) (SPDX: `Apache-2.0`).
