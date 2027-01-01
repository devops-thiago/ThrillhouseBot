# Restricted-network deployment
<!-- docs:restricted-network:start -->

To keep code inside your network, run the model yourself and allow only the
connections the bot needs. The bot is a GitHub App, so it can never be fully
offline: it must reach your GitHub. The table below names the `github.com`
addresses. With `GITHUB_URL` set, the bot's calls go to that GitHub instead.
See [GitHub Enterprise](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/GITHUB_ENTERPRISE.md).

## Outbound connections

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

## Local model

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

## Dashboard

The dashboard is served by the bot itself and loads no fonts, scripts or styles
from a CDN. In the viewer's browser, two things reach GitHub: the signed-in
user's avatar (`avatars.githubusercontent.com`) and the links to pull requests.
Login goes through GitHub OAuth, so leave `GITHUB_CLIENT_ID` and
`GITHUB_CLIENT_SECRET` unset to run without the dashboard.

The bot's GitHub comments show its icon, an image on `devops-thiago.github.io`
that each reader's browser loads, and link to the documentation site. Set
`REVIEW_BRANDING_ICON_ENABLED=false` and `REVIEW_BRANDING_SITE_LINKS_ENABLED=false`
to leave both out.

## Installing

The [manifest install](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/GITHUB_APP_SETUP.md#option-a-manifest-install-recommended) can be served
locally (see **Offline alternative** there). The container images come from
`ghcr.io`; mirror them into your own registry and set the image in
`docker-compose.yml` if the host cannot pull from it.

<!-- docs:restricted-network:end -->
