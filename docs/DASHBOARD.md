# Dashboard

After you sign in with GitHub, the dashboard shows an overview with summary
cards and a live activity feed, plus cost charts by model, input and output token
breakdowns, and a paginated session history with PR links on the configured
GitHub web address (`GITHUB_URL`).

A session ends as completed, completed with a degradation, failed, superseded or
skipped. The session list shows the failure category of a failed one and marks a
degraded one. The session detail lists the degradation reasons and says when a
restart started the review. On the overview, the Completed card counts degraded
reviews too and says how many, and the Total card says how many were superseded
or skipped. The names are those under [Observability](OBSERVABILITY.md#observability).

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
[runs the review again](CONFIGURATION_GUIDE.md#reviews-a-restart-interrupts), as a session of its own
that says a restart started it.

| | |
|---|---|
| ![Cost analytics by model](assets/dashboard-costs.png) | ![Token analytics: input vs. output](assets/dashboard-tokens.png) |
| ![Session history table](assets/dashboard-sessions.png) | ![Session detail with model output and findings](assets/session-detail.png) |

The Overview's live panel streams the model's output as a review runs. On a
batched review, per-token streaming is off and the panel shows `review.batch`
progress (batch X/Y) instead:

<p align="center">
  <img src="assets/live-streaming.png" alt="Dashboard Overview with summary cards, live model-output panel, and recent activity" width="800" />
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
