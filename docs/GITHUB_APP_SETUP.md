# Getting started

## Quick start

### Prerequisites

- [Docker and Docker Compose](https://docs.docker.com/compose/install/)
- An API key for any [OpenAI-compatible provider](PROVIDERS.md#provider-support)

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
bot a certificate instead (see [TLS](CONFIGURATION_GUIDE.md#tls)). Set `DB_USER`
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
