---
title: Getting started
description: Create the GitHub App, configure the bot, and start it with Docker Compose.
---

Create the GitHub App, configure credentials and start the bot with Docker Compose.

## Prerequisites

- [Docker & Docker Compose](https://docs.docker.com/compose/install/)
- An API key for any [OpenAI-compatible provider](/ThrillhouseBot/providers/)
- A public hostname where GitHub can reach the bot (for local development,
  a [Smee.io](https://smee.io/) channel works)

## 1. Create the GitHub App

The bot authenticates as a GitHub App, so the app must exist before the bot
starts. Unlike SaaS reviewers where the vendor owns and operates one shared App,
a self-hosted instance signs API calls with your own App private key and
receives webhooks directly from GitHub on your host — so each self-hosted
deployment creates its own GitHub App.

Open the **[hosted installer](/ThrillhouseBot/install.html)**, enter the bot's
public hostname and click **Create ThrillhouseBot GitHub App**. The page builds
the app manifest and sends it to GitHub; you can register the app before
starting the bot.

Five fields are optional:

- **App name** (default `ThrillhouseBot`) sets the GitHub App name. GitHub
  derives the App slug from it; when the slug differs from the default
  (`thrillhousebot` / `thrillhouse-bot`), set `GITHUB_BOT_LOGINS=<slug>[bot]`
  in `.env` (multiple logins are comma-separated) so loop protection,
  `/resolve` and summary deduplication recognize the bot's own activity.
- **Webhook host** overrides the public HTTPS host (or Smee channel URL) where
  GitHub delivers `/api/webhook`.
- **Dashboard / OAuth callback host** overrides the host used for the App URL,
  setup redirect and OAuth callback (`/api/auth/callback`) — useful when the
  dashboard stays private behind Cloudflare Access or Tailscale.
- **Organization** registers the app under that organization instead of your
  personal account.
- **GitHub address** (default `https://github.com`) takes a plain
  `https://host` and changes where the manifest is sent. For another address the
  page also shows the `GITHUB_URL` line to set in the bot's `.env`, from which
  the bot derives its API addresses. Other addresses have not been tested on a
  real GitHub Enterprise instance
  ([#1487](https://github.com/devops-thiago/ThrillhouseBot/issues/1487)).

Installing for an organization on GitHub Enterprise? Read
[GitHub Enterprise](/ThrillhouseBot/github-enterprise/) too.

After GitHub creates the app:

1. Note the **App ID** (app settings → About).
2. Generate a **private key** (downloads a `.pem` file).
3. Set a **webhook secret**.
4. Copy the **Client ID** and **Client secret** from *Identifying and
   authorizing users* (needed for dashboard login).
5. Install the app on your account or organization.

Alternatively, grab the `code` query parameter GitHub appends to the
post-creation redirect and generate `.env` automatically from the manifest
conversion response:

```bash
gh api --method POST /app-manifests/<code>/conversions \
  | java scripts/GenEnv.java --host <your-host>
```

When webhooks and the dashboard live on separate hosts, pass the **dashboard
host** to `--host` (it sets `DASHBOARD_URL`; loopback hosts like
`localhost:8080` default to `http://`, and an explicit `https://` scheme — or
`http://` on loopback hosts `localhost`, `127.0.0.1` and `[::1]` — is
preserved). When the App slug differs from the
default (`thrillhousebot` / `thrillhouse-bot`), the script also writes
`GITHUB_BOT_LOGINS=<slug>[bot]`. It also writes a new random
`DASHBOARD_SESSION_KEY`, which dashboard login needs, and leaves `AI_API_KEY`
and `DB_PASSWORD` for you to fill in. It overwrites an existing `.env`, so
running it again on a bot in use rotates the key and signs every dashboard user
out.

For an app registered on another GitHub address, ask that GitHub for the
conversion and pass its web address, so the `.env` gets `GITHUB_URL` (`gh` must
be signed in there: `gh auth login --hostname <github-host>`). The address must
be `https`, or the script writes no `.env`:

```bash
gh api --hostname <github-host> --method POST /app-manifests/<code>/conversions \
  | java scripts/GenEnv.java --host <your-host> --github-url https://<github-host>
```

:::note[Smee setups]
The hosted installer registers Smee webhooks at the channel root and the
OAuth callback at `http://localhost:8080/api/auth/callback`. The redirect that
carries the one-time `?code=` also goes to `http://localhost:8080`, not to
smee.io. If you use
`GenEnv.java`, don't pass the Smee URL as `--host` (that writes
`DASHBOARD_URL=https://<host>`); run it without `--host` and then set
`DASHBOARD_URL=http://localhost:8080` in the generated `.env` — dashboard
login only works when `DASHBOARD_URL` matches the registered callback.

Webhooks land on the Smee channel, so also run the relay client to
forward them to the bot (keep it running alongside the bot):

```bash
npx smee-client -u https://smee.io/YOUR_CHANNEL -t http://localhost:8080/api/webhook
```
:::

:::note[Manual registration instead]
To register the app manually, open
<https://github.com/settings/apps/new> (for an organization,
`https://github.com/organizations/<org>/settings/apps/new`) with these settings:

| Setting | Value |
|---|---|
| Webhook URL | `https://<your-host>/api/webhook` |
| Webhook Secret | Random string |
| Repository Permissions | Pull Requests: R/W, Checks: R/W, Contents: R/W (thread resolution and the opt-in `/fix`), Issues: R/W, Actions: Read, Commit Statuses: Read |
| Organization Permissions | Members: Read (shows installation-wide dashboard counters to organization members) |
| Subscribe to Events | Pull Request, Issue comment, Pull request review comment, Check suite, Status, Repository |
| Identifying & authorizing users | Enabled (for dashboard login) |
| Callback URL | `https://<your-host>/api/auth/callback` |

For a Smee channel, register the channel URL itself as the Webhook URL (no
`/api/webhook` suffix — Smee delivers only at the channel root) and
`http://localhost:8080/api/auth/callback` as the Callback URL, since OAuth
redirects happen in your browser against the local bot.
:::

:::tip[Re-registering later]
Once the bot is running, `install.html` on the bot's own URL
(`https://<your-host>/install.html` behind a reverse proxy, or
`http://localhost:8080/install.html` when hitting it directly) builds the
manifest from the detected host when adding the app to another account. It has
the same optional fields (App name, Webhook host, Dashboard host, Organization
and GitHub address); left empty, its GitHub address uses the address the bot is
configured with. Smee-based dev setups should re-register through the
[hosted installer](/ThrillhouseBot/install.html) instead: the bot's own page
registers the origin it's served from, without the Smee webhook-root handling.
:::

### Public webhook, private dashboard

In a homelab or private-network setup you do not need to expose the dashboard on
the public internet:

- **Public host (tunnel or reverse proxy):** expose **only**
  `POST /api/webhook` to GitHub (`https://<webhook-host>/api/webhook`). GitHub
  signs every delivery with `GITHUB_WEBHOOK_SECRET`, and the bot verifies the
  HMAC signature before processing.
- **Private host (Cloudflare Access, Tailscale, VPN or internal proxy):** serve
  the dashboard and register `https://<dashboard-host>/api/auth/callback` as the
  App's OAuth **Callback URL**. Set `DASHBOARD_URL=https://<dashboard-host>` in
  `.env` (or pass `--host <dashboard-host>` to `scripts/GenEnv.java`).
- **Keep `/metrics` private:** when `PROMETHEUS_METRICS_ENABLED=true`,
  `GET /metrics` is **unauthenticated** and belongs behind the same private gate
  as the dashboard — never expose `/metrics` on the public webhook host.
- **Custom App name/slug:** if you set a custom **App name** in the installer,
  keep `GITHUB_BOT_LOGINS=<slug>[bot]` in `.env` (`scripts/GenEnv.java` writes
  it automatically) so loop protection, `/resolve` and summary deduplication
  recognize the bot's own activity.

## 2. Clone and configure

```bash
git clone https://github.com/devops-thiago/ThrillhouseBot.git && cd ThrillhouseBot
cp .env.example .env
```

Edit `.env` with the credentials from step 1:

| Variable | Value |
|---|---|
| `GITHUB_APP_ID` | From GitHub App settings → About |
| `GITHUB_PRIVATE_KEY` | The `.pem` downloaded when you generated a private key — on one line, newlines as `\n`, unquoted |
| `GITHUB_WEBHOOK_SECRET` | The webhook secret you set |
| `GITHUB_CLIENT_ID` | From app settings → Identifying and authorizing users |
| `GITHUB_CLIENT_SECRET` | From app settings → Identifying and authorizing users |
| `DASHBOARD_SESSION_KEY` | Generate one with `openssl rand -base64 32`. Required whenever `GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET` are both set |
| `AI_API_KEY` | Your AI provider's API key |

## 3. Start the bot

```bash
docker compose up -d
```

The bot is running on `http://localhost:8080`, because the Compose file sets
`ALLOW_PLAIN_HTTP=true`. Point your reverse proxy at it to receive GitHub
webhooks, or give the bot a certificate with `TLS_CERT_FILE` and
`TLS_KEY_FILE` to serve HTTPS itself. Eligible pull requests on installed repositories
are reviewed automatically; drafts and configured filters can prevent a review.

## Next steps

- Tune the bot with the
  [configuration reference](/ThrillhouseBot/configuration/) — auto-review
  triggers, labels, timeouts, and more.
- Drive it from a PR with the [comment commands](/ThrillhouseBot/commands/).
- Customize reviews per repository with a `.github/thrillhousebot.md`
  instructions file (fallback chain: `.github/copilot-instructions.md` →
  `CLAUDE.md` → `AGENTS.md` → `AGENT.md`).
